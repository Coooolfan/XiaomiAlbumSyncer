package com.coooolfan.xiaomialbumsyncer.platform.ugos

import com.coooolfan.xiaomialbumsyncer.config.AppRuntimeConfig
import com.coooolfan.xiaomialbumsyncer.platform.AppPlatform
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class UgosStorageTest {
    private val mapper = ObjectMapper()
    private val storage = UgosStorage(AppRuntimeConfig(AppPlatform.UGOS), mapper)

    @Test
    fun acceptsGrantedLinkButRejectsTraversalAndNestedLinks(@TempDir dir: Path) {
        val root = Files.createDirectory(dir.resolve("shared"))
        storage.shared = root
        storage.socket = dir.resolve("missing.sock")
        val allowed = Files.createSymbolicLink(root.resolve("相册"), Files.createDirectory(dir.resolve("photos")))
        Files.createSymbolicLink(allowed.resolve("redirect"), dir)
        Files.createDirectory(root.resolve("ordinary"))
        assertEquals(listOf(allowed), storage.folders())
        storage.validate(allowed.toString(), template = true)
        storage.validate("$allowed/new/image.jpg")
        for (value in listOf("relative", "$allowed", "$allowed/../file", "$allowed/redirect/image.jpg", "${allowed}2/image.jpg")) {
            assertThrows(IllegalArgumentException::class.java) { storage.validate(value) }
        }
        Files.delete(allowed)
        assertThrows(IllegalArgumentException::class.java) { storage.validate("$allowed/new/image.jpg") }
    }

    @Test
    fun readsLiveOpenApiPermissionsAndDetectsRevocation(@TempDir dir: Path) {
        val root = Files.createDirectory(dir.resolve("shared"))
        val photos = Files.createDirectory(root.resolve("photos"))
        val other = Files.createDirectory(root.resolve("readonly"))
        storage.shared = root
        storage.socket = dir.resolve("api.sock")
        val entries = listOf(
            mapOf("path" to photos.toString(), "permission" to "rw", "nas_path" to "/private/original"),
            mapOf("path" to other.toString(), "permission" to "ro"),
            mapOf("path" to dir.toString(), "permission" to "rw"),
        )
        ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { server ->
            server.bind(UnixDomainSocketAddress.of(storage.socket))
            val requests = CompletableFuture.runAsync {
                for (grants in listOf(entries, emptyList())) {
                    server.accept().use { peer ->
                        val input = Channels.newInputStream(peer).bufferedReader()
                        assertEquals("GET /v1/storage/shared-directories HTTP/1.1", input.readLine())
                        while (!input.readLine().isNullOrBlank()) { /* read all headers */ }
                        val body = mapper.writeValueAsBytes(mapOf("code" to 0, "data" to mapOf("directories" to grants)))
                        val out = Channels.newOutputStream(peer)
                        out.write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        out.write(body)
                    }
                }
            }
            assertEquals(listOf(photos), storage.folders())
            assertEquals("/private/original", storage.mappings(refresh = false).single().label)
            assertThrows(IllegalArgumentException::class.java) { storage.validate("/private/original/a.jpg") }
            storage.validate("$photos/album/a.jpg")
            assertThrows(IllegalArgumentException::class.java) { storage.validate("$other/a.jpg") }
            assertEquals(emptyList<Path>(), storage.folders())
            assertThrows(IllegalArgumentException::class.java) { storage.validate("$photos/album/a.jpg") }
            requests.get(5, TimeUnit.SECONDS)
        }
    }
}
