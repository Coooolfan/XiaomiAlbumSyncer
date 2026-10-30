package com.coooolfan.xiaomialbumsyncer.xiaomicloud

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory

class MiPushProtocolTest {

    @Test
    fun frameRoundTripVerifiesMagicAndAdler32() {
        val header = MiPushProtocol.encodeClientHeader(
            MiPushProtocol.ClientHeader(
                chid = 2,
                uuid = 1234567890L,
                server = "xiaomi.com",
                resource = "MiClaw-Shared-dev1",
                cmd = "CBIND",
                id = "xas_1_0",
                dirFlag = 2,
                cipher = 0,
            )
        )
        val payload = "hello-mipush".toByteArray(StandardCharsets.UTF_8)
        val encoded = MiPushProtocol.encodeFrame(header, payload)

        val decoded = MiPushProtocol.readFrame(ByteArrayInputStream(encoded))
        assertNotNull(decoded)
        assertArrayEquals(header, decoded!!.header)
        assertArrayEquals(payload, decoded.payload)

        val parsedHeader = MiPushProtocol.decodeClientHeader(decoded.header)
        assertEquals(2, parsedHeader.chid)
        assertEquals(1234567890L, parsedHeader.uuid)
        assertEquals("xiaomi.com", parsedHeader.server)
        assertEquals("MiClaw-Shared-dev1", parsedHeader.resource)
        assertEquals("CBIND", parsedHeader.cmd)
        assertEquals("xas_1_0", parsedHeader.id)
        assertEquals(2, parsedHeader.dirFlag)
        assertEquals(0, parsedHeader.cipher)

        // EOF on next read returns null cleanly
        assertNull(MiPushProtocol.readFrame(ByteArrayInputStream(ByteArray(0))))
    }

    @Test
    fun readFrameRejectsCorruptedChecksumOrMagic() {
        val frame = MiPushProtocol.encodePingFrame()

        val badCrc = frame.copyOf()
        badCrc[badCrc.lastIndex] = (badCrc[badCrc.lastIndex].toInt() xor 0xFF).toByte()
        assertThrows(IOException::class.java) {
            MiPushProtocol.readFrame(ByteArrayInputStream(badCrc))
        }

        val badMagic = frame.copyOf()
        badMagic[0] = 0x00
        assertThrows(IOException::class.java) {
            MiPushProtocol.readFrame(ByteArrayInputStream(badMagic))
        }
    }

    @Test
    fun cbindSignatureMatchesExpectedSha1Base64() {
        val sig = MiPushProtocol.computeCBindSignature(
            userId = "100001",
            resource = "MiClaw-Shared-dev0",
            packetId = "xas_1700000000_0",
            serviceToken = "tok123",
            ssecurity = "sec456",
        )
        val expected = XiaomiTokenManager.sha1Base64(
            "XIAOMI-PASS&chid=2&client_attrs=&cloud_attrs=&from=100001@xiaomi.com/MiClaw-Shared-dev0&id=xas_1700000000_0&kick=0&to=xiaomi.com&token=tok123&sec456"
        )
        assertEquals(expected, sig)
    }

    @Test
    fun parsesWatermarkXmlAndDistinguishesSnapshotVsLivePush() {
        val snapshotXml =
            """<iq type="result" from="100001@xiaomi.com/res" to="100001@xiaomi.com/res" id="a1" chid="2"><watermark xmlns="xm:pns"><item name="micloud.note.sync">111</item><item name="micloud.gallery.sync">27270479439932512</item></watermark></iq>"""
        val liveXml =
            """<iq type="set" from="100001@xiaomi.com" to="100001@xiaomi.com" id="a2" chid="2"><watermark xmlns="xm:pns"><item name="micloud.gallery.sync">27270479999999999</item></watermark></iq>"""

        assertTrue(MiPushProtocol.isSnapshotIq(snapshotXml))
        assertFalse(MiPushProtocol.isSnapshotIq(liveXml))
        assertEquals(27270479439932512L, MiPushProtocol.extractGalleryWatermark(snapshotXml))
        assertEquals(27270479999999999L, MiPushProtocol.extractGalleryWatermark(liveXml))
        assertFalse(MiPushProtocol.maskSensitiveXml(snapshotXml).contains("100001"))
    }

    @Test
    fun clientCompletesCBindReceivesSecmsgAndRefreshesOnTokenExpiredKick() {
        val serverSocket = ServerSocket(0)
        val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "test-mipush-scheduler").apply { isDaemon = true }
        }
        val received = CopyOnWriteArrayList<Pair<Long, Boolean>>()
        val refreshCalls = AtomicInteger(0)
        val allDone = CountDownLatch(2)

        val serverThread = Thread {
            try {
                // Connection 1: accept CBIND -> send OK -> send snapshot -> send KICK(token-expired)
                serverSocket.accept().use { s1 ->
                    val f1 = MiPushProtocol.readFrame(s1.getInputStream())!!
                    assertEquals("CBIND", MiPushProtocol.decodeClientHeader(f1.header).cmd)

                    val okHeader = MiPushProtocol.encodeClientHeader(MiPushProtocol.ClientHeader(cmd = "CBIND"))
                    // Field 2 host="n1", Field 4 result=1
                    val okPayload = buildRawPb(2 to "n1", 4 to 1L)
                    s1.getOutputStream().write(MiPushProtocol.encodeFrame(okHeader, okPayload))

                    val secHeader = MiPushProtocol.encodeClientHeader(MiPushProtocol.ClientHeader(cmd = "SECMSG"))
                    val snapXml = """<iq type="result" chid="2"><watermark xmlns="xm:pns"><item name="micloud.gallery.sync">100</item></watermark></iq>"""
                    s1.getOutputStream().write(MiPushProtocol.encodeFrame(secHeader, snapXml.toByteArray()))

                    val kickHeader = MiPushProtocol.encodeClientHeader(MiPushProtocol.ClientHeader(cmd = "KICK"))
                    val kickPayload = buildRawPb(1 to "auth", 2 to "token-expired", 3 to "expired")
                    s1.getOutputStream().write(MiPushProtocol.encodeFrame(kickHeader, kickPayload))
                    s1.getOutputStream().flush()
                }

                // Connection 2: accept refreshed CBIND -> send OK -> send live SECMSG
                serverSocket.accept().use { s2 ->
                    val f2 = MiPushProtocol.readFrame(s2.getInputStream())!!
                    assertEquals("CBIND", MiPushProtocol.decodeClientHeader(f2.header).cmd)

                    val okHeader = MiPushProtocol.encodeClientHeader(MiPushProtocol.ClientHeader(cmd = "CBIND"))
                    s2.getOutputStream().write(MiPushProtocol.encodeFrame(okHeader, buildRawPb(2 to "n2", 4 to 1L)))

                    val secHeader = MiPushProtocol.encodeClientHeader(MiPushProtocol.ClientHeader(cmd = "SECMSG"))
                    val liveXml = """<iq type="set" chid="2"><watermark xmlns="xm:pns"><item name="micloud.gallery.sync">200</item></watermark></iq>"""
                    s2.getOutputStream().write(MiPushProtocol.encodeFrame(secHeader, liveXml.toByteArray()))
                    s2.getOutputStream().flush()
                    allDone.await(5, TimeUnit.SECONDS)
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }

        val client = MiPushClient(
            accountId = 1L,
            authProvider = { forceRefresh ->
                if (forceRefresh) refreshCalls.incrementAndGet()
                MiPushAuth(
                    userId = "100001",
                    serviceToken = if (forceRefresh) "tok-new" else "tok-old",
                    ssecurity = "sec123",
                    deviceId = "wb_test",
                )
            },
            scheduler = scheduler,
            onGalleryWatermark = { wm, isSnapshot ->
                received.add(wm to isSnapshot)
                allDone.countDown()
            },
            host = "127.0.0.1",
            port = serverSocket.localPort,
            socketFactory = SocketFactory.getDefault(),
            heartbeatIntervalMs = 60_000L,
            reconnectBackoffMs = longArrayOf(50L),
        )

        try {
            client.start()
            assertTrue(allDone.await(5, TimeUnit.SECONDS), "Should receive both initial snapshot and post-refresh live SECMSG")
            assertEquals(listOf(100L to true, 200L to false), received.toList())
            assertEquals(1, refreshCalls.get())
        } finally {
            client.stop()
            serverSocket.close()
            scheduler.shutdownNow()
            serverThread.join(2000)
        }
    }

    @Test
    fun clientReconnectsWhenSilentHalfOpenConnectionMissesHeartbeat() {
        val serverSocket = ServerSocket(0)
        val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "test-mipush-timeout-scheduler").apply { isDaemon = true }
        }
        val received = CopyOnWriteArrayList<Long>()
        val reconnected = CountDownLatch(1)
        val connections = AtomicInteger(0)

        val serverThread = Thread {
            try {
                // Connection 1: CBIND OK 后保持静默（不回 PONG 也不关闭），模拟 NAT 老化半开连接
                val s1 = serverSocket.accept()
                connections.incrementAndGet()
                val f1 = MiPushProtocol.readFrame(s1.getInputStream())!!
                assertEquals("CBIND", MiPushProtocol.decodeClientHeader(f1.header).cmd)
                val okHeader = MiPushProtocol.encodeClientHeader(MiPushProtocol.ClientHeader(cmd = "CBIND"))
                s1.getOutputStream().write(MiPushProtocol.encodeFrame(okHeader, buildRawPb(2 to "n1", 4 to 1L)))
                s1.getOutputStream().flush()

                // Connection 2: 客户端读超时重连后下发新水位
                serverSocket.accept().use { s2 ->
                    connections.incrementAndGet()
                    val f2 = MiPushProtocol.readFrame(s2.getInputStream())!!
                    assertEquals("CBIND", MiPushProtocol.decodeClientHeader(f2.header).cmd)
                    s2.getOutputStream().write(MiPushProtocol.encodeFrame(okHeader, buildRawPb(2 to "n2", 4 to 1L)))
                    val secHeader = MiPushProtocol.encodeClientHeader(MiPushProtocol.ClientHeader(cmd = "SECMSG"))
                    val liveXml = """<iq type="set" chid="2"><watermark xmlns="xm:pns"><item name="micloud.gallery.sync">300</item></watermark></iq>"""
                    s2.getOutputStream().write(MiPushProtocol.encodeFrame(secHeader, liveXml.toByteArray()))
                    s2.getOutputStream().flush()
                    reconnected.await(5, TimeUnit.SECONDS)
                }
                s1.close()
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }

        val client = MiPushClient(
            accountId = 2L,
            authProvider = {
                MiPushAuth(
                    userId = "100001",
                    serviceToken = "tok",
                    ssecurity = "sec123",
                    deviceId = "wb_test",
                )
            },
            scheduler = scheduler,
            onGalleryWatermark = { wm, _ ->
                received.add(wm)
                reconnected.countDown()
            },
            host = "127.0.0.1",
            port = serverSocket.localPort,
            socketFactory = SocketFactory.getDefault(),
            heartbeatIntervalMs = 100L,
            pongGraceMs = 150L,
            reconnectBackoffMs = longArrayOf(50L),
        )

        try {
            client.start()
            assertTrue(reconnected.await(5, TimeUnit.SECONDS), "Client should time out silent socket and reconnect")
            assertEquals(2, connections.get())
            assertEquals(listOf(300L), received.toList())
        } finally {
            client.stop()
            serverSocket.close()
            scheduler.shutdownNow()
            serverThread.join(2000)
        }
    }

    private fun buildRawPb(vararg entries: Pair<Int, Any>): ByteArray {
        val out = ByteArrayOutputStream()
        for ((fn, value) in entries) {
            when (value) {
                is Long -> {
                    out.write((fn shl 3) or 0)
                    out.write(value.toInt())
                }

                is String -> {
                    val bytes = value.toByteArray(StandardCharsets.UTF_8)
                    out.write((fn shl 3) or 2)
                    out.write(bytes.size)
                    out.write(bytes)
                }
            }
        }
        return out.toByteArray()
    }
}
