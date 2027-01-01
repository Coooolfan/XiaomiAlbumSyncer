package com.coooolfan.xiaomialbumsyncer.utils

import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class DownloadProgressTest {
    private fun ResponseBody.writeDownload(path: Path) {
        byteStream().use { input ->
            Files.newOutputStream(path).use { output -> input.copyDownloadTo(output) }
        }
    }

    @Test fun recordsOnlyWrittenBytesAndReleasesFailedTransfer(@TempDir directory: Path) {
        val progress = DownloadProgress()
        val path = directory.resolve("partial")
        val source = object : Source {
            var first = true
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (first) {
                    first = false
                    sink.writeUtf8("part")
                    return 4L
                }
                assertEquals(4L, Files.size(path))
                assertEquals(4L, progress.snapshot().downloadedBytes)
                assertEquals(1, progress.snapshot().activeDownloads)
                throw IOException("interrupted")
            }
            override fun timeout() = Timeout.NONE
            override fun close() = Unit
        }
        assertThrows(IOException::class.java) {
            progress.track { source.buffer().asResponseBody(contentLength = 1000).writeDownload(path) }
        }
        assertNull(DownloadProgress.current())
        assertEquals(0, progress.snapshot().activeDownloads)
        "outside".toResponseBody().writeDownload(directory.resolve("other"))
        assertEquals(4L, progress.snapshot().downloadedBytes)
    }

    @Test fun speedExpiresEvenWithoutPollingOrNewWrites() {
        var time = 0L
        val progress = DownloadProgress { time }
        progress.written(1000)
        time = 2_000_000_000L
        assertEquals(500L, progress.snapshot().bytesPerSecond)
        progress.written(500)
        time = 5_000_000_000L
        assertEquals(100L, progress.snapshot().bytesPerSecond)
        time = 7_000_000_000L
        assertEquals(0L, progress.snapshot().bytesPerSecond)
        progress.written(250)
        assertEquals(50L, progress.snapshot().bytesPerSecond)
        assertEquals(1750L, progress.snapshot().downloadedBytes)
    }

    @Test fun overlappingDownloadsBelongOnlyToTheirOwnRun(@TempDir directory: Path) {
        val runs = listOf(DownloadProgress(), DownloadProgress())
        val started = CountDownLatch(4)
        val release = CountDownLatch(1)
        Executors.newFixedThreadPool(4).use { pool ->
            val tasks = (0..3).map { i ->
                pool.submit {
                    runs[i % 2].track {
                        started.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                        ByteArray((i + 1) * 16384).toResponseBody().writeDownload(directory.resolve("$i.bin"))
                    }
                    assertNull(DownloadProgress.current())
                }
            }
            try {
                assertTrue(started.await(10, TimeUnit.SECONDS))
                runs.forEach { assertEquals(2, it.snapshot().activeDownloads) }
            } finally {
                release.countDown()
            }
            tasks.forEach { it.get(10, TimeUnit.SECONDS) }
        }
        assertEquals(4 * 16384L, runs[0].snapshot().downloadedBytes)
        assertEquals(6 * 16384L, runs[1].snapshot().downloadedBytes)
        runs.forEach { assertEquals(0, it.snapshot().activeDownloads) }
    }
}
