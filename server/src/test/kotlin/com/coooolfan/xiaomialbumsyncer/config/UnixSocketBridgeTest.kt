package com.coooolfan.xiaomialbumsyncer.config

import com.coooolfan.xiaomialbumsyncer.platform.AppPlatform
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class UnixSocketBridgeTest {

    @Test
    fun validatesLoopbackSourcePortAllowlist() {
        val bridge = UnixSocketBridge(AppRuntimeConfig(AppPlatform.STANDALONE))

        assertFalse(bridge.isTrustedLoopbackOrigin("127.0.0.1", 54321))

        bridge.registerAllowedSourcePort(54321)
        assertTrue(bridge.isTrustedLoopbackOrigin("127.0.0.1", 54321))
        assertFalse(bridge.isTrustedLoopbackOrigin("192.168.1.10", 54321))
        assertFalse(bridge.isTrustedLoopbackOrigin("127.0.0.1", 54322))

        bridge.unregisterAllowedSourcePort(54321)
        assertFalse(bridge.isTrustedLoopbackOrigin("127.0.0.1", 54321))
    }

    @Test
    fun relaysBytesAndTracksTrustedSourcePortOverUnixSocket() {
        val tempDir = Files.createTempDirectory(Path.of("/tmp"), "xas-uds-")
        val socketPath = tempDir.resolve("app.sock")
        val bridge = UnixSocketBridge(AppRuntimeConfig(AppPlatform.STANDALONE))
        val server = ServerSocket(0, 0, InetAddress.getLoopbackAddress())
        val observedTrusted = CompletableFuture<Boolean>()
        val observedPort = CompletableFuture<Int>()

        val serverThread = Thread.ofVirtual().start {
            server.accept().use { client ->
                val remoteIp = client.inetAddress.hostAddress
                val remotePort = client.port
                observedPort.complete(remotePort)
                observedTrusted.complete(bridge.isTrustedLoopbackOrigin(remoteIp, remotePort))

                val input = client.getInputStream().readNBytes(5)
                val reply = "echo:" + String(input, StandardCharsets.UTF_8)
                client.getOutputStream().write(reply.toByteArray(StandardCharsets.UTF_8))
                client.getOutputStream().flush()
            }
        }

        try {
            bridge.start(socketPath, server.localPort)
            assertTrue(Files.exists(socketPath))

            SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
                channel.connect(UnixDomainSocketAddress.of(socketPath))
                val outBuf = ByteBuffer.wrap("hello".toByteArray(StandardCharsets.UTF_8))
                while (outBuf.hasRemaining()) {
                    channel.write(outBuf)
                }
                channel.shutdownOutput()

                val inBuf = ByteBuffer.allocate(64)
                val sb = StringBuilder()
                while (true) {
                    inBuf.clear()
                    val n = channel.read(inBuf)
                    if (n < 0) break
                    sb.append(String(inBuf.array(), 0, n, StandardCharsets.UTF_8))
                }
                assertEquals("echo:hello", sb.toString())
            }

            assertTrue(observedTrusted.get(5, TimeUnit.SECONDS))
            val usedPort = observedPort.get(5, TimeUnit.SECONDS)

            // Wait briefly for relay finally block to remove source port from allowlist
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (bridge.isTrustedLoopbackOrigin("127.0.0.1", usedPort) && System.nanoTime() < deadline) {
                Thread.sleep(20)
            }
            assertFalse(bridge.isTrustedLoopbackOrigin("127.0.0.1", usedPort))
        } finally {
            bridge.stop()
            server.close()
            serverThread.join(2000)
            assertFalse(Files.exists(socketPath))
            Files.deleteIfExists(tempDir)
        }
    }
}
