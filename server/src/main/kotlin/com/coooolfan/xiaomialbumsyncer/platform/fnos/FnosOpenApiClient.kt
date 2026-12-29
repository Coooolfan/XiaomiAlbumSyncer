package com.coooolfan.xiaomialbumsyncer.platform.fnos

import com.coooolfan.xiaomialbumsyncer.config.AppRuntimeConfig
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.noear.solon.annotation.Managed
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

@Managed
class FnosOpenApiClient(
    private val runtimeConfig: AppRuntimeConfig,
    private val objectMapper: ObjectMapper,
) {
    internal var socketPath: Path = DEFAULT_SOCKET_PATH
    internal var envProvider: (String) -> String? = System::getenv
    internal var timeoutMs: Long = DEFAULT_TIMEOUT_MS

    fun isAvailable(): Boolean {
        if (!runtimeConfig.isFnos) return false
        val token = envProvider(ENV_API_TOKEN)?.trim()
        if (token.isNullOrEmpty()) return false
        return Files.exists(socketPath)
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
        val reqId = UUID.randomUUID().toString()
        val requestBodyMap = mapOf(
            "reqId" to reqId,
            "req" to req,
            "appName" to appName,
            "data" to data,
        )

        return try {
            val bodyBytes = objectMapper.writeValueAsBytes(requestBodyMap)
            val rawResponse = postOverUnixSocket(token, bodyBytes)
            parseOpenApiResponse(rawResponse, req)
        } catch (e: Exception) {
            log.warn("调用飞牛开放 API 失败: req={}, error={}", req, e.message)
            null
        }
    }

    private fun postOverUnixSocket(token: String, bodyBytes: ByteArray): ByteArray {
        val channel = SocketChannel.open(StandardProtocolFamily.UNIX)
        val timeoutTask = timeoutScheduler.schedule({
            try {
                channel.close()
            } catch (_: IOException) {
            }
        }, timeoutMs, TimeUnit.MILLISECONDS)

        try {
            channel.connect(UnixDomainSocketAddress.of(socketPath))
            val header = buildString {
                append("POST ").append(API_ENDPOINT).append(" HTTP/1.1\r\n")
                append("Host: localhost\r\n")
                append("Content-Type: application/json\r\n")
                append("Authorization: Bearer ").append(token).append("\r\n")
                append("Content-Length: ").append(bodyBytes.size).append("\r\n")
                append("Connection: close\r\n")
                append("\r\n")
            }.toByteArray(StandardCharsets.UTF_8)

            writeFully(channel, header)
            writeFully(channel, bodyBytes)

            val output = ByteArrayOutputStream()
            val buffer = ByteBuffer.allocate(8192)
            while (true) {
                buffer.clear()
                val read = channel.read(buffer)
                if (read < 0) break
                if (read > 0) {
                    output.write(buffer.array(), 0, read)
                }
            }
            return output.toByteArray()
        } finally {
            timeoutTask.cancel(false)
            try {
                channel.close()
            } catch (_: IOException) {
            }
        }
    }

    private fun writeFully(channel: SocketChannel, bytes: ByteArray) {
        val buf = ByteBuffer.wrap(bytes)
        while (buf.hasRemaining()) {
            channel.write(buf)
        }
    }

    internal fun parseOpenApiResponse(rawHttpResponse: ByteArray, req: String): JsonNode? {
        val httpResponse = parseHttpResponse(rawHttpResponse)
        if (httpResponse.statusCode !in 200..299) {
            log.warn("飞牛开放 API HTTP 异常: req={}, status={}", req, httpResponse.statusCode)
            return null
        }

        val root = objectMapper.readTree(httpResponse.body)
        val code = root.path("code").asInt(-1)
        if (code != 0) {
            log.warn("飞牛开放 API 业务失败: req={}, code={}, msg={}", req, code, root.path("msg").asText(""))
            return null
        }

        return root.path("data")
    }

    companion object {
        private val log = LoggerFactory.getLogger(FnosOpenApiClient::class.java)

        val DEFAULT_SOCKET_PATH: Path = Path.of("/var/run/trim_open_gateway_apiscope.socket")
        const val API_ENDPOINT = "/api/v1/trimapp"
        const val ENV_API_TOKEN = "TRIM_API_TOKEN"
        const val ENV_APP_NAME = "TRIM_APPNAME"
        const val DEFAULT_APP_NAME = "com.coooolfan.xas"
        const val DEFAULT_LANGUAGE = "zh-CN"
        const val REQ_GET_SHARED_ACCESSIBLE_FOLDERS = "trim.file.getSharedAccessibleFolders"
        const val REQ_CONVERT_PATH = "trim.file.convertPath"
        private const val DEFAULT_TIMEOUT_MS = 5_000L

        private val timeoutScheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "fnos-openapi-timeout").apply { isDaemon = true }
        }

        internal data class HttpResponsePayload(
            val statusCode: Int,
            val headers: Map<String, String>,
            val body: ByteArray,
        )

        internal fun parseHttpResponse(raw: ByteArray): HttpResponsePayload {
            val separatorIndex = findHeaderSeparator(raw)
                ?: throw IOException("Invalid HTTP response: missing header terminator")

            val headerText = String(raw, 0, separatorIndex, StandardCharsets.ISO_8859_1)
            val lines = headerText.split("\r\n")
            if (lines.isEmpty()) throw IOException("Invalid HTTP response: empty status line")

            val statusParts = lines[0].split(' ', limit = 3)
            if (statusParts.size < 2) throw IOException("Invalid HTTP status line: ${lines[0]}")
            val statusCode = statusParts[1].toIntOrNull()
                ?: throw IOException("Invalid HTTP status code: ${lines[0]}")

            val headers = LinkedHashMap<String, String>()
            for (i in 1 until lines.size) {
                val line = lines[i]
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val key = line.substring(0, colon).trim().lowercase()
                    val value = line.substring(colon + 1).trim()
                    headers[key] = value
                }
            }

            val bodyStart = separatorIndex + 4
            val rawBody = raw.copyOfRange(bodyStart, raw.size)
            val body = if (headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true) {
                decodeChunkedBody(rawBody)
            } else {
                val contentLength = headers["content-length"]?.toIntOrNull()
                if (contentLength != null && contentLength in 0..rawBody.size) {
                    rawBody.copyOfRange(0, contentLength)
                } else {
                    rawBody
                }
            }

            return HttpResponsePayload(statusCode, headers, body)
        }

        internal fun parseSharedAccessibleFolders(data: JsonNode): List<String> {
            val pathsNode = data.path("paths")
            if (!pathsNode.isArray) return emptyList()
            return pathsNode.mapNotNull { node ->
                val text = node.asText("").trim()
                if (text.isEmpty()) null else normalizePath(text)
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

        private fun normalizePath(path: String): String {
            val trimmed = path.trimEnd('/')
            return trimmed.ifEmpty { "/" }
        }

        private fun findHeaderSeparator(raw: ByteArray): Int? {
            for (i in 0..raw.size - 4) {
                if (raw[i] == '\r'.code.toByte() &&
                    raw[i + 1] == '\n'.code.toByte() &&
                    raw[i + 2] == '\r'.code.toByte() &&
                    raw[i + 3] == '\n'.code.toByte()
                ) {
                    return i
                }
            }
            return null
        }

        private fun decodeChunkedBody(raw: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            var pos = 0
            while (pos < raw.size) {
                var lineEnd = -1
                for (i in pos until raw.size - 1) {
                    if (raw[i] == '\r'.code.toByte() && raw[i + 1] == '\n'.code.toByte()) {
                        lineEnd = i
                        break
                    }
                }
                if (lineEnd < 0) break

                val sizeText = String(raw, pos, lineEnd - pos, StandardCharsets.ISO_8859_1)
                    .substringBefore(';')
                    .trim()
                val chunkSize = sizeText.toIntOrNull(16)
                    ?: throw IOException("Invalid chunk size: $sizeText")
                pos = lineEnd + 2
                if (chunkSize == 0) break
                if (pos + chunkSize > raw.size) {
                    throw IOException("Truncated chunked HTTP response")
                }
                out.write(raw, pos, chunkSize)
                pos += chunkSize + 2
            }
            return out.toByteArray()
        }
    }
}
