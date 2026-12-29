package com.coooolfan.xiaomialbumsyncer.config

import com.coooolfan.xiaomialbumsyncer.App
import org.noear.solon.Solon
import org.noear.solon.annotation.Component
import org.noear.solon.annotation.Destroy
import org.noear.solon.core.event.AppLoadEndEvent
import org.noear.solon.core.event.EventListener
import org.noear.solon.core.handle.Context
import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.InetSocketAddress
import java.net.StandardProtocolFamily
import java.net.StandardSocketOptions
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.AsynchronousCloseException
import java.nio.channels.ClosedChannelException
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

@Component
class UnixSocketBridge(
    private val runtimeConfig: AppRuntimeConfig,
) : EventListener<AppLoadEndEvent> {

    private val allowedSourcePorts = ConcurrentHashMap<Int, Boolean>()
    private val running = AtomicBoolean(false)

    @Volatile
    private var serverChannel: ServerSocketChannel? = null

    @Volatile
    private var boundSocketPath: Path? = null

    private var shutdownHook: Thread? = null

    override fun onEvent(event: AppLoadEndEvent) {
        val rawSocketPath = runtimeConfig.unixSocketPath ?: return
        val internalPort = App.internalHttpPort ?: Solon.cfg().serverPort()
        start(Path.of(rawSocketPath), internalPort)
    }

    fun start(socketPath: Path, targetPort: Int) {
        if (!running.compareAndSet(false, true)) return

        try {
            socketPath.parent?.let { Files.createDirectories(it) }
            Files.deleteIfExists(socketPath)

            val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
            server.bind(UnixDomainSocketAddress.of(socketPath))
            applySocketPermissions(socketPath)

            serverChannel = server
            boundSocketPath = socketPath

            val hook = Thread({ stop() }, "uds-bridge-shutdown")
            shutdownHook = hook
            try {
                Runtime.getRuntime().addShutdownHook(hook)
            } catch (_: IllegalStateException) {
                // JVM is already shutting down
            }

            Thread.ofVirtual().name("uds-bridge-accept").start {
                acceptLoop(server, targetPort)
            }
            log.info("Unix Domain Socket 桥接已启动: {} -> 127.0.0.1:{}", socketPath, targetPort)
        } catch (e: Exception) {
            running.set(false)
            cleanupSocket()
            throw e
        }
    }

    fun isFromUnixSocket(ctx: Context): Boolean {
        return isTrustedLoopbackOrigin(ctx.remoteIp(), ctx.remotePort())
    }

    internal fun isTrustedLoopbackOrigin(remoteIp: String?, remotePort: Int): Boolean {
        if (remoteIp != LOOPBACK_IP) return false
        return allowedSourcePorts.containsKey(remotePort)
    }

    internal fun registerAllowedSourcePort(port: Int) {
        allowedSourcePorts[port] = true
    }

    internal fun unregisterAllowedSourcePort(port: Int) {
        allowedSourcePorts.remove(port)
    }

    private fun acceptLoop(server: ServerSocketChannel, targetPort: Int) {
        while (running.get() && server.isOpen) {
            val client = try {
                server.accept()
            } catch (_: AsynchronousCloseException) {
                break
            } catch (_: ClosedChannelException) {
                break
            } catch (e: IOException) {
                if (running.get()) {
                    log.warn("UDS accept 异常", e)
                }
                continue
            }

            Thread.ofVirtual().name("uds-bridge-conn").start {
                relayConnection(client, targetPort)
            }
        }
    }

    private fun relayConnection(client: SocketChannel, targetPort: Int) {
        var upstream: SocketChannel? = null
        var localPort: Int? = null
        try {
            val target = SocketChannel.open(StandardProtocolFamily.INET)
            upstream = target
            target.setOption(StandardSocketOptions.TCP_NODELAY, true)
            target.bind(InetSocketAddress(LOOPBACK_IP, 0))
            val boundPort = (target.localAddress as InetSocketAddress).port
            localPort = boundPort
            allowedSourcePorts[boundPort] = true

            target.connect(InetSocketAddress(LOOPBACK_IP, targetPort))

            val downstreamThread = Thread.ofVirtual().name("uds-bridge-down").start {
                pump(target, client)
            }
            pump(client, target)
            try {
                downstreamThread.join()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        } catch (e: IOException) {
            log.debug("UDS 桥接连接关闭: {}", e.message)
        } finally {
            if (localPort != null) {
                allowedSourcePorts.remove(localPort)
            }
            closeQuietly(upstream)
            closeQuietly(client)
        }
    }

    private fun pump(source: SocketChannel, destination: SocketChannel) {
        val buffer = ByteBuffer.allocate(BUFFER_SIZE)
        try {
            while (true) {
                buffer.clear()
                val read = source.read(buffer)
                if (read < 0) {
                    shutdownOutputQuietly(destination)
                    return
                }
                if (read == 0) continue
                buffer.flip()
                while (buffer.hasRemaining()) {
                    destination.write(buffer)
                }
            }
        } catch (_: IOException) {
            closeQuietly(destination)
        }
    }

    private fun applySocketPermissions(socketPath: Path) {
        try {
            Files.setPosixFilePermissions(socketPath, PosixFilePermissions.fromString("rw-rw-rw-"))
        } catch (_: UnsupportedOperationException) {
            // Non-POSIX filesystem
        } catch (e: IOException) {
            log.warn("设置 UDS 权限失败: {}", socketPath, e)
        }
    }

    @Destroy
    fun stop() {
        if (!running.compareAndSet(true, false)) return
        val hook = shutdownHook
        shutdownHook = null
        if (hook != null && Thread.currentThread() !== hook) {
            try {
                Runtime.getRuntime().removeShutdownHook(hook)
            } catch (_: IllegalStateException) {
                // JVM is already shutting down
            }
        }
        closeQuietly(serverChannel)
        serverChannel = null
        cleanupSocket()
        allowedSourcePorts.clear()
    }

    private fun cleanupSocket() {
        val path = boundSocketPath ?: return
        boundSocketPath = null
        try {
            Files.deleteIfExists(path)
        } catch (e: IOException) {
            log.warn("删除 UDS 文件失败: {}", path, e)
        }
    }

    private fun shutdownOutputQuietly(channel: SocketChannel) {
        try {
            channel.shutdownOutput()
        } catch (_: IOException) {
        }
    }

    private fun closeQuietly(channel: AutoCloseable?) {
        try {
            channel?.close()
        } catch (_: Exception) {
        }
    }

    companion object {
        private val log = LoggerFactory.getLogger(UnixSocketBridge::class.java)
        private const val LOOPBACK_IP = "127.0.0.1"
        private const val BUFFER_SIZE = 16 * 1024
    }
}
