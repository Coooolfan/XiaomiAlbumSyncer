package com.coooolfan.xiaomialbumsyncer.platform.ugos

import com.coooolfan.xiaomialbumsyncer.config.AppRuntimeConfig
import com.coooolfan.xiaomialbumsyncer.platform.AppPlatform
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.file.FileAlreadyExistsException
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
        Files.createSymbolicLink(allowed.resolve("broken"), dir.resolve("missing"))
        Files.createDirectory(allowed.resolve("folder"))
        assertEquals(listOf(allowed), storage.mappings().map { it.path })
        storage.validateTarget(allowed.toString())
        storage.validateTarget("$allowed/\${album}/\${fileName}")
        storage.validateFile(allowed.resolve("new/image.jpg"))
        val temp = allowed.resolve("image.jpg.1.tmp")
        storage.openDownload(temp).use { it.write(7) }
        assertThrows(FileAlreadyExistsException::class.java) { storage.openDownload(temp).close() }
        assertEquals(7, Files.readAllBytes(temp).single().toInt())
        storage.validateFile(Files.createFile(allowed.resolve("existing.jpg")))
        for (value in listOf("relative", "$allowed", "$allowed/../file", "$allowed/redirect/image.jpg",
            "$allowed/broken", "$allowed/folder", "${allowed}2/image.jpg")) {
            assertThrows(IllegalArgumentException::class.java) { storage.validateFile(Path.of(value)) }
        }
        Files.delete(allowed)
        Files.createDirectory(allowed)
        assertThrows(IllegalArgumentException::class.java) { storage.openDownload(temp).close() }
        assertThrows(IllegalArgumentException::class.java) { storage.validateFile(allowed.resolve("new/image.jpg")) }
    }

    @Test
    fun otherPlatformsKeepTheirOwnPathRules() {
        for (platform in listOf(AppPlatform.FNOS, AppPlatform.STANDALONE)) {
            val other = UgosStorage(AppRuntimeConfig(platform), mapper)
            assertEquals(emptyList<UgosStorage.Folder>(), other.mappings())
            other.validateTarget("relative")
            other.validateFile(Path.of("../existing.jpg"))
            other.validateFiles(listOf(Path.of("/unmapped/history.jpg")))
        }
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
                for (grants in listOf(entries, entries, entries, entries, emptyList())) {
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
            assertEquals(listOf(UgosStorage.Folder(photos, "/private/original")), storage.mappings())
            assertThrows(IllegalArgumentException::class.java) { storage.validateFile(Path.of("/private/original/a.jpg")) }
            assertThrows(IllegalArgumentException::class.java) { storage.validateFile(other.resolve("a.jpg")) }
            val image = photos.resolve("album/a.jpg")
            storage.validateFile(image)
            assertThrows(IllegalArgumentException::class.java) { storage.validateFile(image) }
            requests.get(5, TimeUnit.SECONDS)
        }
        Files.deleteIfExists(storage.socket)
        Files.createSymbolicLink(root.resolve("old-grant"), photos)
        assertThrows(IOException::class.java) { storage.mappings() }
    }
}
