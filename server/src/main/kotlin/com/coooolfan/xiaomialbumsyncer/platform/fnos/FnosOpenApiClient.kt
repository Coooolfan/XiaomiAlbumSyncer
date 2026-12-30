package com.coooolfan.xiaomialbumsyncer.platform.fnos

import com.coooolfan.xiaomialbumsyncer.config.AppRuntimeConfig
import com.coooolfan.xiaomialbumsyncer.utils.client
import com.coooolfan.xiaomialbumsyncer.utils.readTree
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.noear.solon.annotation.Managed
import org.slf4j.LoggerFactory
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

@Managed
class FnosOpenApiClient(
    private val runtimeConfig: AppRuntimeConfig,
    private val objectMapper: ObjectMapper,
) {
    internal var socketPath: Path = DEFAULT_SOCKET_PATH
    internal var envProvider: (String) -> String? = System::getenv
    internal var timeoutMs: Long = DEFAULT_TIMEOUT_MS

    private val httpClient: OkHttpClient by lazy {
        client().newBuilder()
            .proxy(Proxy.NO_PROXY)
            .dns(Dns { listOf(InetAddress.getLoopbackAddress()) })
            .socketFactory(UnixDomainSocketFactory { socketPath })
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .writeTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .build()
    }

    /**
     * 实时查询当前应用已授权的共享目录列表。
     * 返回 null 表示开放 API 不可用或调用失败；返回空列表表示尚无已授权目录。
     */
    fun getSharedAccessibleFolders(): List<String>? {
        val data = callApi(REQ_GET_SHARED_ACCESSIBLE_FOLDERS, emptyMap()) ?: return null
        return parseSharedAccessibleFolders(data)
    }

    /**
     * 批量将物理存储路径转换为飞牛语义化展示路径。
     * 返回 null 表示开放 API 不可用或调用失败。
     */
    fun convertPaths(paths: List<String>, language: String): Map<String, String>? {
        val sanitizedPaths = paths.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (sanitizedPaths.isEmpty()) return emptyMap()

        val normalizedLang = language.trim().ifEmpty { DEFAULT_LANGUAGE }
        val payload = mapOf(
            "path" to sanitizedPaths,
            "language" to normalizedLang,
        )
        val data = callApi(REQ_CONVERT_PATH, payload) ?: return null
        return parseConvertedPaths(data)
    }

    private fun callApi(req: String, data: Map<String, Any>): JsonNode? {
        if (!runtimeConfig.isFnos) return null
        val token = envProvider(ENV_API_TOKEN)?.trim()
        if (token.isNullOrEmpty()) return null
        if (!Files.exists(socketPath)) return null

        val appName = envProvider(ENV_APP_NAME)?.trim().takeIf { !it.isNullOrEmpty() } ?: DEFAULT_APP_NAME
        val bodyBytes = objectMapper.writeValueAsBytes(
            mapOf(
                "reqId" to UUID.randomUUID().toString(),
                "req" to req,
                "appName" to appName,
                "data" to data,
            )
        )
        val request = Request.Builder()
            .url("http://localhost$API_ENDPOINT")
            .header("Authorization", "Bearer $token")
            .header("Connection", "close")
            .post(bodyBytes.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        return try {
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    log.warn("飞牛开放 API HTTP 异常: req={}, status={}", req, response.code)
                    return null
                }
                val root = objectMapper.readTree(response.body)
                val code = root.path("code").asInt(-1)
                if (code != 0) {
                    log.warn("飞牛开放 API 业务失败: req={}, code={}, msg={}", req, code, root.path("msg").asText(""))
                    return null
                }
                root.path("data")
            }
        } catch (e: Exception) {
            log.warn("调用飞牛开放 API 失败: req={}, error={}", req, e.message)
            null
        }
    }

    private class UnixDomainSocketFactory(private val pathProvider: () -> Path) : SocketFactory() {
        override fun createSocket(): Socket = UnixDomainSocket(pathProvider())
        override fun createSocket(host: String?, port: Int): Socket = throw UnsupportedOperationException()
        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
            throw UnsupportedOperationException()
        override fun createSocket(host: InetAddress?, port: Int): Socket = throw UnsupportedOperationException()
        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
            throw UnsupportedOperationException()
    }

    private class UnixDomainSocket(private val socketPath: Path) : Socket() {
        @Volatile
        private var channel: SocketChannel? = null

        @Volatile
        private var closed = false

        override fun connect(endpoint: SocketAddress?, timeout: Int) {
            val ch = SocketChannel.open(StandardProtocolFamily.UNIX)
            channel = ch
            try {
                ch.connect(UnixDomainSocketAddress.of(socketPath))
            } catch (e: IOException) {
                close()
                throw e
            }
        }

        override fun getInputStream(): InputStream =
            Channels.newInputStream(channel ?: throw IOException("Socket not connected"))

        override fun getOutputStream(): OutputStream =
            Channels.newOutputStream(channel ?: throw IOException("Socket not connected"))

        override fun shutdownInput() {
            channel?.shutdownInput()
        }

        override fun shutdownOutput() {
            channel?.shutdownOutput()
        }

        override fun isConnected(): Boolean = channel?.isConnected == true

        override fun isClosed(): Boolean = closed || channel?.isOpen == false

        override fun isInputShutdown(): Boolean = isClosed

        override fun isOutputShutdown(): Boolean = isClosed

        override fun setSoTimeout(timeout: Int) = Unit

        override fun getSoTimeout(): Int = 0

        override fun setTcpNoDelay(on: Boolean) = Unit

        override fun close() {
            closed = true
            try { channel?.close() } catch (_: IOException) {}
        }
    }

    companion object {
        private val log = LoggerFactory.getLogger(FnosOpenApiClient::class.java)
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        val DEFAULT_SOCKET_PATH: Path = Path.of("/var/run/trim_open_gateway_apiscope.socket")
        const val API_ENDPOINT = "/api/v1/trimapp"
        const val ENV_API_TOKEN = "TRIM_API_TOKEN"
        const val ENV_APP_NAME = "TRIM_APPNAME"
        const val DEFAULT_APP_NAME = "com.coooolfan.xas"
        const val DEFAULT_LANGUAGE = "zh-CN"
        const val REQ_GET_SHARED_ACCESSIBLE_FOLDERS = "trim.file.getSharedAccessibleFolders"
        const val REQ_CONVERT_PATH = "trim.file.convertPath"
        private const val DEFAULT_TIMEOUT_MS = 5_000L

        internal fun parseSharedAccessibleFolders(data: JsonNode): List<String> {
            val pathsNode = data.path("paths")
            if (!pathsNode.isArray) return emptyList()
            return pathsNode.mapNotNull { node ->
                val text = node.asText("").trim()
                if (text.isEmpty()) null else text.trimEnd('/').ifEmpty { "/" }
            }.distinct()
        }

        internal fun parseConvertedPaths(data: JsonNode): Map<String, String> {
            val resultNode = when {
                data.isArray -> data
                else -> {
                    if (data.has("status") && data.path("status").asInt(0) != 0) {
                        return emptyMap()
                    }
                    data.path("result")
                }
            }
            if (!resultNode.isArray) return emptyMap()
            val mapping = LinkedHashMap<String, String>()
            for (item in resultNode) {
                val path = item.path("path").asText("").trim()
                val semanticPath = item.path("semanticPath").asText("").trim()
                if (path.isNotEmpty() && semanticPath.isNotEmpty()) {
                    mapping[path] = semanticPath
                }
            }
            return mapping
        }
    }
}
