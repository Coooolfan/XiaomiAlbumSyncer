package com.coooolfan.xiaomialbumsyncer.platform.fnos

import com.coooolfan.xiaomialbumsyncer.config.AppRuntimeConfig
import com.coooolfan.xiaomialbumsyncer.platform.AppPlatform
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.KotlinModule
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class FnosOpenApiClientTest {

    private val objectMapper = ObjectMapper().registerModule(KotlinModule.Builder().build())

    @Test
    fun parsesSharedFoldersAndConvertedPaths() {
        val foldersJson = objectMapper.readTree(
            """{"paths":["/vol1/1000/Photos/","  /vol2/media  ","/vol1/1000/Photos","/",""]}"""
        )
        assertEquals(
            listOf("/vol1/1000/Photos", "/vol2/media", "/"),
            FnosOpenApiClient.parseSharedAccessibleFolders(foldersJson),
        )

        val convertJson = objectMapper.readTree(
            """
            {
              "status": 0,
              "result": [
                {"path": "/vol1/1000/photo", "semanticPath": "存储空间1/admin 的文件/photo"},
                {"path": "/vol1/1000/video", "semanticPath": "存储空间1/admin 的文件/video"}
              ]
            }
            """.trimIndent()
        )
        assertEquals(
            mapOf(
                "/vol1/1000/photo" to "存储空间1/admin 的文件/photo",
                "/vol1/1000/video" to "存储空间1/admin 的文件/video",
            ),
            FnosOpenApiClient.parseConvertedPaths(convertJson),
        )

        val directArrayJson = objectMapper.readTree(
            """[{"path": "/vol1/1000/我的相册", "semanticPath": "存储空间 1/coolfan 的文件/我的相册"}]"""
        )
        assertEquals(
            mapOf("/vol1/1000/我的相册" to "存储空间 1/coolfan 的文件/我的相册"),
            FnosOpenApiClient.parseConvertedPaths(directArrayJson),
        )
    }

    @Test
    fun handlesChunkedResponseAndRejectsNonZeroCodeOverUnixSocket() {
        val body1 = """{"reqId":"1","code":0,"msg":"","data":{"paths":["/vol1/photos"]}}"""
        val chunkHex = body1.toByteArray(StandardCharsets.UTF_8).size.toString(16)
        val rawChunked = (
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/json\r\n" +
                "Transfer-Encoding: chunked\r\n" +
                "Connection: close\r\n" +
                "\r\n" +
                "$chunkHex\r\n$body1\r\n0\r\n\r\n"
            ).toByteArray(StandardCharsets.UTF_8)

        val errorBody = """{"reqId":"2","code":200003,"msg":"forbidden","data":{}}"""
        val rawError = (
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/json\r\n" +
                "Content-Length: ${errorBody.toByteArray(StandardCharsets.UTF_8).size}\r\n" +
                "Connection: close\r\n" +
                "\r\n$errorBody"
            ).toByteArray(StandardCharsets.UTF_8)

        val responses = ArrayDeque(listOf(rawChunked, rawError))
        val tempDir = Files.createTempDirectory(Path.of("/tmp"), "xas-fnos-chunk-")
        val socketPath = tempDir.resolve("api.sock")
        val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
        server.bind(UnixDomainSocketAddress.of(socketPath))

        val serverThread = Thread.ofVirtual().start {
            repeat(2) {
                server.accept().use { channel ->
                    val buf = ByteBuffer.allocate(4096)
                    channel.read(buf)
                    val out = ByteBuffer.wrap(responses.removeFirst())
                    while (out.hasRemaining()) {
                        channel.write(out)
                    }
                }
            }
        }

        try {
            val client = FnosOpenApiClient(AppRuntimeConfig(AppPlatform.FNOS), objectMapper)
            client.socketPath = socketPath
            client.envProvider = { if (it == "TRIM_API_TOKEN") "token" else null }

            assertEquals(listOf("/vol1/photos"), client.getSharedAccessibleFolders())
            assertNull(client.getSharedAccessibleFolders())
        } finally {
            server.close()
            serverThread.join(2000)
            Files.deleteIfExists(socketPath)
            Files.deleteIfExists(tempDir)
        }
    }

    @Test
    fun staysInactiveInStandaloneMode() {
        val client = FnosOpenApiClient(AppRuntimeConfig(AppPlatform.STANDALONE), objectMapper)
        client.envProvider = { if (it == "TRIM_API_TOKEN") "secret-token" else null }

        assertNull(client.getSharedAccessibleFolders())
        assertNull(client.convertPaths(listOf("/vol1/1000/photo"), "zh-CN"))
    }

    @Test
    fun callsRealUnixSocketWithDynamicTokenAndParsesResponse() {
        val tempDir = Files.createTempDirectory(Path.of("/tmp"), "xas-fnos-")
        val socketPath = tempDir.resolve("api.sock")
        val receivedRequest = CompletableFuture<String>()

        val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
        server.bind(UnixDomainSocketAddress.of(socketPath))

        val serverThread = Thread.ofVirtual().start {
            server.accept().use { channel ->
                val buf = ByteBuffer.allocate(4096)
                val read = channel.read(buf)
                val reqText = String(buf.array(), 0, read.coerceAtLeast(0), StandardCharsets.UTF_8)
                receivedRequest.complete(reqText)

                val respBody = """{"reqId":"ok","code":0,"msg":"","data":{"paths":["/vol1/1000/Photos"]}}"""
                val respBytes = (
                    "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: application/json\r\n" +
                        "Content-Length: ${respBody.toByteArray(StandardCharsets.UTF_8).size}\r\n" +
                        "Connection: close\r\n" +
                        "\r\n$respBody"
                    ).toByteArray(StandardCharsets.UTF_8)
                val out = ByteBuffer.wrap(respBytes)
                while (out.hasRemaining()) {
                    channel.write(out)
                }
            }
        }

        try {
            val client = FnosOpenApiClient(AppRuntimeConfig(AppPlatform.FNOS), objectMapper)
            client.socketPath = socketPath
            client.envProvider = { key ->
                when (key) {
                    "TRIM_API_TOKEN" -> "live-trim-token"
                    "TRIM_APPNAME" -> "com.coooolfan.xas"
                    else -> null
                }
            }

            val folders = client.getSharedAccessibleFolders()
            assertEquals(listOf("/vol1/1000/Photos"), folders)

            val rawReq = receivedRequest.get(5, TimeUnit.SECONDS)
            assertTrue(rawReq.startsWith("POST /api/v1/trimapp HTTP/1.1\r\n"))
            assertTrue(rawReq.contains("Authorization: Bearer live-trim-token\r\n"))
            assertTrue(rawReq.contains("\"req\":\"trim.file.getSharedAccessibleFolders\""))
            assertTrue(rawReq.contains("\"appName\":\"com.coooolfan.xas\""))
        } finally {
            server.close()
            serverThread.join(2000)
            Files.deleteIfExists(socketPath)
            Files.deleteIfExists(tempDir)
        }
    }
}
