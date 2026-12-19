package com.coooolfan.xiaomialbumsyncer.xiaomicloud

import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.SocketFactory
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * 单个小米账号的 MiPush TLS 长连接客户端。
 *
 * 负责维护连接、CBIND 握手、180s 心跳、指数退避重连及 token 过期刷新，
 * 并将收到的相册水位变更通知回调给上层管理器。
 */
internal class MiPushClient(
    val accountId: Long,
    private val authProvider: (forceRefresh: Boolean) -> MiPushAuth,
    private val scheduler: ScheduledExecutorService,
    private val onGalleryWatermark: (watermark: Long, isSnapshot: Boolean) -> Unit,
    private val host: String = MiPushProtocol.DEFAULT_HOST,
    private val port: Int = MiPushProtocol.DEFAULT_PORT,
    private val socketFactory: SocketFactory = SSLSocketFactory.getDefault(),
    private val connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
    private val cbindTimeoutMs: Int = CBIND_TIMEOUT_MS,
    private val heartbeatIntervalMs: Long = HEARTBEAT_INTERVAL_MS,
    private val pongGraceMs: Long = PONG_GRACE_MS,
    private val reconnectBackoffMs: LongArray = RECONNECT_BACKOFF_MS,
) {
    private val log = LoggerFactory.getLogger(MiPushClient::class.java)

    private val stopped = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val packetSeq = AtomicLong(0)

    private val writeLock = Any()

    @Volatile
    private var currentSocket: Socket? = null

    @Volatile
    private var heartbeatFuture: ScheduledFuture<*>? = null

    @Volatile
    private var workerThread: Thread? = null

    @Volatile
    private var lastConnectedIp: String? = null

    fun start() {
        if (!started.compareAndSet(false, true)) return
        val thread = Thread(::runLoop, "mipush-account-$accountId").apply {
            isDaemon = true
        }
        workerThread = thread
        thread.start()
    }

    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        cancelHeartbeat()
        closeQuietly(currentSocket)
        workerThread?.interrupt()
    }

    private fun runLoop() {
        var attempt = 0
        var forceRefreshNext = false
        log.info("账号 {} 的 MiPush 监听线程已启动", accountId)

        while (!stopped.get()) {
            var shouldForceRefreshAfter = false
            var bound = false
            try {
                val auth = authProvider(forceRefreshNext)
                forceRefreshNext = false

                val socket = openSocket()
                currentSocket = socket
                try {
                    socket.soTimeout = cbindTimeoutMs
                    sendCBind(socket, auth)
                    val input = socket.getInputStream()

                    while (!stopped.get()) {
                        val frame = MiPushProtocol.readFrame(input)
                        if (frame == null) {
                            if (!stopped.get()) {
                                log.info("账号 {} 的 MiPush 连接被对端关闭 (EOF)", accountId)
                            }
                            break
                        }
                        val header = MiPushProtocol.decodeClientHeader(frame.header)
                        when (header.cmd) {
                            "CBIND" -> {
                                val resp = MiPushProtocol.decodeCBindResponse(frame.payload)
                                if (resp.result) {
                                    bound = true
                                    attempt = 0
                                    socket.soTimeout = readTimeoutMs()
                                    log.info(
                                        "账号 {} 的 MiPush 通道建立成功 (peer={}:{}, node={})",
                                        accountId,
                                        socket.inetAddress?.hostAddress ?: host,
                                        port,
                                        resp.host ?: "-",
                                    )
                                    startHeartbeat(socket)
                                } else {
                                    val reason = resp.errorReason ?: resp.errorType ?: "unknown"
                                    log.warn(
                                        "账号 {} 的 MiPush CBIND 失败: type={}, reason={}, desc={}",
                                        accountId,
                                        resp.errorType,
                                        resp.errorReason,
                                        resp.errorDesc,
                                    )
                                    if (isTokenError(reason)) {
                                        shouldForceRefreshAfter = true
                                    }
                                    break
                                }
                            }

                            "KICK" -> {
                                val kick = MiPushProtocol.decodeKickPayload(frame.payload)
                                log.warn(
                                    "账号 {} 收到 MiPush KICK: type={}, reason={}, desc={}",
                                    accountId,
                                    kick.type,
                                    kick.reason,
                                    kick.desc,
                                )
                                if (isTokenError(kick.reason)) {
                                    shouldForceRefreshAfter = true
                                }
                                break
                            }

                            "SECMSG" -> {
                                val xml = String(frame.payload, StandardCharsets.UTF_8)
                                val watermark = MiPushProtocol.extractGalleryWatermark(xml)
                                val isSnapshot = MiPushProtocol.isSnapshotIq(xml)
                                log.debug(
                                    "账号 {} 收到 MiPush SECMSG (snapshot={}, galleryTag={}, raw={})",
                                    accountId,
                                    isSnapshot,
                                    watermark,
                                    MiPushProtocol.maskSensitiveXml(xml),
                                )
                                if (watermark != null) {
                                    onGalleryWatermark(watermark, isSnapshot)
                                }
                            }

                            "PING", null -> {
                                log.debug("账号 {} 收到 MiPush 心跳响应", accountId)
                            }

                            else -> {
                                log.debug("账号 {} 收到未知 MiPush 指令: {}", accountId, header.cmd)
                            }
                        }
                    }
                } finally {
                    cancelHeartbeat()
                    closeQuietly(socket)
                    if (currentSocket === socket) {
                        currentSocket = null
                    }
                }
            } catch (e: PassTokenExpiredException) {
                log.error("账号 {} 的 passToken 已失效，停止 MiPush 重连，待更新凭据后自动恢复: {}", accountId, e.message)
                return
            } catch (e: InterruptedException) {
                if (stopped.get()) break
                Thread.currentThread().interrupt()
                break
            } catch (e: Exception) {
                if (stopped.get()) break
                log.warn("账号 {} 的 MiPush 连接异常: {}", accountId, e.message)
            }

            if (stopped.get()) break

            if (shouldForceRefreshAfter) {
                forceRefreshNext = true
            }
            val delayMs = if (bound && shouldForceRefreshAfter) {
                reconnectBackoffMs.first()
            } else {
                val idx = attempt.coerceAtMost(reconnectBackoffMs.lastIndex)
                attempt++
                reconnectBackoffMs[idx]
            }
            log.info("账号 {} 的 MiPush 将在 {}ms 后重连 (forceRefresh={})", accountId, delayMs, forceRefreshNext)
            try {
                Thread.sleep(delayMs)
            } catch (_: InterruptedException) {
                break
            }
        }

        log.info("账号 {} 的 MiPush 监听线程已停止", accountId)
    }

    private fun openSocket(): Socket {
        val candidates = resolveCandidates()
        var lastError: Exception? = null

        for ((candidateHost, address) in candidates) {
            if (stopped.get()) throw InterruptedException("MiPush client stopped")
            var socket: Socket? = null
            try {
                log.debug(
                    "账号 {} 尝试连接 MiPush {}:{} (host={})",
                    accountId,
                    address.hostAddress,
                    port,
                    candidateHost,
                )
                socket = connectCandidate(candidateHost, address)
                lastConnectedIp = address.hostAddress
                return socket
            } catch (e: Exception) {
                closeQuietly(socket)
                lastError = e
                if (stopped.get()) throw InterruptedException("MiPush client stopped")
                log.debug(
                    "账号 {} 连接 MiPush {}:{} (host={}) 失败: {}",
                    accountId,
                    address.hostAddress,
                    port,
                    candidateHost,
                    e.message,
                )
            }
        }

        lastConnectedIp = null
        throw lastError ?: IOException("无法连接 MiPush 节点: $host:$port")
    }

    private fun resolveCandidates(): List<Pair<String, InetAddress>> {
        val candidateHosts = buildList {
            add(host)
            if (host == MiPushProtocol.DEFAULT_HOST) {
                add(MiPushProtocol.FALLBACK_HOST)
            }
        }

        val resolved = LinkedHashMap<String, Pair<String, InetAddress>>()
        var lastResolveError: UnknownHostException? = null
        for (candidateHost in candidateHosts) {
            try {
                for (addr in InetAddress.getAllByName(candidateHost)) {
                    resolved.putIfAbsent(addr.hostAddress, candidateHost to addr)
                }
            } catch (e: UnknownHostException) {
                lastResolveError = e
                log.debug("账号 {} 解析 MiPush 域名 {} 失败: {}", accountId, candidateHost, e.message)
            }
        }

        if (resolved.isEmpty()) {
            throw lastResolveError ?: UnknownHostException(host)
        }

        val preferredIp = lastConnectedIp
        val preferred = preferredIp?.let { resolved.remove(it) }
        return buildList {
            if (preferred != null) add(preferred)
            addAll(resolved.values)
        }
    }

    private fun connectCandidate(candidateHost: String, address: InetAddress): Socket {
        if (socketFactory is SSLSocketFactory) {
            val raw = Socket()
            currentSocket = raw
            try {
                if (stopped.get()) throw InterruptedException("MiPush client stopped")
                raw.keepAlive = true
                raw.connect(InetSocketAddress(address, port), connectTimeoutMs)
                raw.soTimeout = connectTimeoutMs
                val sslSocket = socketFactory.createSocket(raw, candidateHost, port, true) as SSLSocket
                currentSocket = sslSocket
                if (stopped.get()) throw InterruptedException("MiPush client stopped")
                val params = sslSocket.sslParameters
                params.endpointIdentificationAlgorithm = "HTTPS"
                if (candidateHost.any { it.isLetter() }) {
                    params.serverNames = listOf(SNIHostName(candidateHost))
                }
                sslSocket.sslParameters = params
                sslSocket.startHandshake()
                return sslSocket
            } catch (e: Exception) {
                if (currentSocket === raw) currentSocket = null
                closeQuietly(raw)
                throw e
            }
        }

        val socket = socketFactory.createSocket()
        currentSocket = socket
        try {
            if (stopped.get()) throw InterruptedException("MiPush client stopped")
            socket.keepAlive = true
            socket.connect(InetSocketAddress(address, port), connectTimeoutMs)
            return socket
        } catch (e: Exception) {
            if (currentSocket === socket) currentSocket = null
            closeQuietly(socket)
            throw e
        }
    }

    private fun readTimeoutMs(): Int =
        (heartbeatIntervalMs + pongGraceMs)
            .coerceAtLeast(1L)
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()

    private fun sendCBind(socket: Socket, auth: MiPushAuth) {
        val resource = "${MiPushProtocol.DEFAULT_RESOURCE_PREFIX}-${auth.deviceId}"
        val packetId = "xas_${System.currentTimeMillis()}_${packetSeq.getAndIncrement()}"
        val header = MiPushProtocol.encodeClientHeader(
            MiPushProtocol.ClientHeader(
                chid = MiPushProtocol.CHANNEL_ID,
                uuid = auth.userId.toLongOrNull() ?: 0L,
                server = MiPushProtocol.SERVER_DOMAIN,
                resource = resource,
                cmd = "CBIND",
                id = packetId,
                dirFlag = 2,
                cipher = 0,
            )
        )
        val payload = MiPushProtocol.encodeCBindPayload(auth, resource, packetId)
        sendRaw(socket, MiPushProtocol.encodeFrame(header, payload))
    }

    private fun startHeartbeat(socket: Socket) {
        cancelHeartbeat()
        heartbeatFuture = scheduler.scheduleAtFixedRate(
            {
                if (stopped.get() || socket.isClosed) return@scheduleAtFixedRate
                try {
                    sendRaw(socket, MiPushProtocol.encodePingFrame())
                    log.debug("账号 {} 已发送 MiPush 心跳 PING", accountId)
                } catch (e: IOException) {
                    log.warn("账号 {} 发送 MiPush 心跳失败，关闭连接触发重连: {}", accountId, e.message)
                    closeQuietly(socket)
                }
            },
            heartbeatIntervalMs,
            heartbeatIntervalMs,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun cancelHeartbeat() {
        heartbeatFuture?.cancel(false)
        heartbeatFuture = null
    }

    private fun sendRaw(socket: Socket, bytes: ByteArray) {
        synchronized(writeLock) {
            val out = socket.getOutputStream()
            out.write(bytes)
            out.flush()
        }
    }

    private fun closeQuietly(socket: Socket?) {
        if (socket == null) return
        try {
            socket.close()
        } catch (_: Exception) {
        }
    }

    private fun isTokenError(reason: String?): Boolean =
        reason == "token-expired" || reason == "invalid-token" || reason == "invalid-sig"

    companion object {
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val CBIND_TIMEOUT_MS = 15_000
        private const val HEARTBEAT_INTERVAL_MS = 180_000L
        private const val PONG_GRACE_MS = 30_000L
        private val RECONNECT_BACKOFF_MS = longArrayOf(3_000L, 6_000L, 12_000L, 30_000L, 60_000L)
    }
}
