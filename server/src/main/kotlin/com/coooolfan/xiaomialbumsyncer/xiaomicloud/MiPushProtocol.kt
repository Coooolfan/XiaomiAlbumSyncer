package com.coooolfan.xiaomialbumsyncer.xiaomicloud

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.Adler32

/**
 * MiPush 二进制长连接协议编解码工具（TLS 帧封装、极简 Protobuf、Adler-32、CBIND 签名与水位 XML 解析）。
 */
internal object MiPushProtocol {

    const val DEFAULT_HOST = "app.chat.xiaomi.net"
    const val FALLBACK_HOST = "cn.app.chat.xiaomi.net"
    const val DEFAULT_PORT = 5170

    const val FRAME_MAGIC = 0xC2FE
    const val FRAME_VERSION = 6
    const val FRAME_FLAGS = 2
    const val MAX_FRAME_SIZE = 16 * 1024 * 1024

    const val CHANNEL_ID = 2
    const val SERVER_DOMAIN = "xiaomi.com"
    const val AUTH_METHOD = "XIAOMI-PASS"
    const val PROTOCOL_VERSION = 106
    const val SDK_VERSION = 33
    const val DEFAULT_MODEL = "MiClaw-Desktop"
    const val DEFAULT_RESOURCE_PREFIX = "MiClaw-Shared"
    const val GALLERY_WATERMARK_KEY = "micloud.gallery.sync"

    private val ITEM_REGEX = Regex("""<item\b[^>]*\bname=(?:"([^"]+)"|'([^']+)')[^>]*>([^<]*)</item>""")
    private val IQ_RESULT_REGEX = Regex("""<iq\b[^>]*\btype=(?:"result"|'result')""")
    private val MASK_JID_REGEX = Regex("""(from|to)="\d+(@[^"]+)"""")

    data class Frame(val header: ByteArray, val payload: ByteArray)

    data class ClientHeader(
        val chid: Int? = null,
        val uuid: Long? = null,
        val server: String? = null,
        val resource: String? = null,
        val cmd: String? = null,
        val id: String? = null,
        val dirFlag: Int? = null,
        val cipher: Int? = null,
        val errCode: Int? = null,
        val errStr: String? = null,
    )

    data class CBindResponse(
        val challenge: String?,
        val host: String?,
        val result: Boolean,
        val errorType: String?,
        val errorReason: String?,
        val errorDesc: String?,
    )

    data class KickPayload(
        val type: String?,
        val reason: String?,
        val desc: String?,
    )

    fun adler32(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Long {
        val crc = Adler32()
        crc.update(data, offset, length)
        return crc.value
    }

    fun encodeFrame(header: ByteArray, payload: ByteArray): ByteArray {
        require(header.size <= 0xFFFF) { "MiPush header too large: ${header.size}" }
        val totalSize = 12 + header.size + payload.size + 4
        require(totalSize <= MAX_FRAME_SIZE) { "MiPush frame too large: $totalSize" }

        val buf = ByteBuffer.allocate(totalSize).order(ByteOrder.BIG_ENDIAN)
        buf.putShort(FRAME_MAGIC.toShort())
        buf.putShort(FRAME_VERSION.toShort())
        buf.putShort(FRAME_FLAGS.toShort())
        buf.putShort(header.size.toShort())
        buf.putInt(payload.size)
        buf.put(header)
        buf.put(payload)

        val raw = buf.array()
        val checksum = adler32(raw, 0, totalSize - 4)
        buf.putInt(checksum.toInt())
        return raw
    }

    /**
     * 从流中阻塞读取一帧完整数据；流正常关闭（首字节前 EOF）时返回 null。
     */
    fun readFrame(input: InputStream): Frame? {
        val prefix = ByteArray(12)
        val first = input.read()
        if (first == -1) return null
        prefix[0] = first.toByte()
        readFully(input, prefix, 1, 11)

        val headBuf = ByteBuffer.wrap(prefix).order(ByteOrder.BIG_ENDIAN)
        val magic = headBuf.short.toInt() and 0xFFFF
        if (magic != FRAME_MAGIC) {
            throw IOException("Invalid MiPush magic: 0x${magic.toString(16)}")
        }
        headBuf.short // version
        headBuf.short // flags
        val headerLen = headBuf.short.toInt() and 0xFFFF
        val payloadLen = headBuf.int
        if (payloadLen < 0 || 12L + headerLen + payloadLen + 4L > MAX_FRAME_SIZE) {
            throw IOException("Invalid MiPush frame size: header=$headerLen, payload=$payloadLen")
        }

        val bodyAndCrc = ByteArray(headerLen + payloadLen + 4)
        readFully(input, bodyAndCrc, 0, bodyAndCrc.size)

        val crc = Adler32()
        crc.update(prefix)
        crc.update(bodyAndCrc, 0, headerLen + payloadLen)
        val expected = ByteBuffer.wrap(bodyAndCrc, headerLen + payloadLen, 4)
            .order(ByteOrder.BIG_ENDIAN)
            .int
            .toLong() and 0xFFFFFFFFL
        if (crc.value != expected) {
            throw IOException(
                "MiPush CRC mismatch: 0x${crc.value.toString(16)} != 0x${expected.toString(16)}"
            )
        }

        val header = bodyAndCrc.copyOfRange(0, headerLen)
        val payload = bodyAndCrc.copyOfRange(headerLen, headerLen + payloadLen)
        return Frame(header, payload)
    }

    fun encodeClientHeader(header: ClientHeader): ByteArray {
        val out = ByteArrayOutputStream()
        header.chid?.let { writeVarintField(out, 1, it.toLong()) }
        header.uuid?.let { writeVarintField(out, 2, it) }
        header.server?.let { writeStringField(out, 3, it) }
        header.resource?.let { writeStringField(out, 4, it) }
        header.cmd?.let { writeStringField(out, 5, it) }
        header.id?.let { writeStringField(out, 7, it) }
        header.dirFlag?.let { writeVarintField(out, 8, it.toLong()) }
        header.cipher?.let { writeVarintField(out, 9, it.toLong()) }
        return out.toByteArray()
    }

    fun decodeClientHeader(bytes: ByteArray): ClientHeader {
        val fields = decodePb(bytes)
        return ClientHeader(
            chid = fields.intOf(1),
            uuid = fields.longOf(2),
            server = fields.stringOf(3),
            resource = fields.stringOf(4),
            cmd = fields.stringOf(5),
            id = fields.stringOf(7),
            dirFlag = fields.intOf(8),
            cipher = fields.intOf(9),
            errCode = fields.intOf(10),
            errStr = fields.stringOf(11),
        )
    }

    fun computeCBindSignature(
        userId: String,
        resource: String,
        packetId: String,
        serviceToken: String,
        ssecurity: String,
    ): String {
        val raw = buildString {
            append(AUTH_METHOD).append('&')
            append("chid=").append(CHANNEL_ID).append('&')
            append("client_attrs=").append('&')
            append("cloud_attrs=").append('&')
            append("from=").append(userId).append('@').append(SERVER_DOMAIN).append('/').append(resource).append('&')
            append("id=").append(packetId).append('&')
            append("kick=0&")
            append("to=").append(SERVER_DOMAIN).append('&')
            append("token=").append(serviceToken).append('&')
            append(ssecurity)
        }
        val digest = MessageDigest.getInstance("SHA-1").digest(raw.toByteArray(StandardCharsets.UTF_8))
        return Base64.getEncoder().encodeToString(digest)
    }

    fun encodeCBindPayload(
        auth: MiPushAuth,
        resource: String,
        packetId: String,
        osName: String = detectOsName(),
        model: String = DEFAULT_MODEL,
        locale: String = "zh_CN",
    ): ByteArray {
        val sig = computeCBindSignature(
            userId = auth.userId,
            resource = resource,
            packetId = packetId,
            serviceToken = auth.serviceToken,
            ssecurity = auth.ssecurity,
        )
        val out = ByteArrayOutputStream()
        writeVarintField(out, 1, PROTOCOL_VERSION.toLong())
        writeStringField(out, 2, model)
        writeStringField(out, 3, osName)
        writeStringField(out, 4, auth.deviceId)
        writeVarintField(out, 5, SDK_VERSION.toLong())
        writeStringField(out, 6, "")
        writeStringField(out, 7, SERVER_DOMAIN)
        writeStringField(out, 8, locale)
        writeVarintField(out, 10, 0L)
        writeStringField(out, 11, auth.serviceToken)
        writeStringField(out, 12, "0")
        writeStringField(out, 13, AUTH_METHOD)
        writeStringField(out, 14, "")
        writeStringField(out, 15, "")
        writeStringField(out, 16, sig)
        return out.toByteArray()
    }

    fun decodeCBindResponse(bytes: ByteArray): CBindResponse {
        val fields = decodePb(bytes)
        return CBindResponse(
            challenge = fields.stringOf(1),
            host = fields.stringOf(2),
            result = (fields.longOf(4) ?: 0L) != 0L,
            errorType = fields.stringOf(5),
            errorReason = fields.stringOf(6),
            errorDesc = fields.stringOf(7),
        )
    }

    fun decodeKickPayload(bytes: ByteArray): KickPayload {
        val fields = decodePb(bytes)
        return KickPayload(
            type = fields.stringOf(1),
            reason = fields.stringOf(2),
            desc = fields.stringOf(3),
        )
    }

    fun encodePingFrame(): ByteArray = encodeFrame(ByteArray(0), ByteArray(0))

    fun parseWatermarkItems(xml: String): Map<String, String> {
        val items = LinkedHashMap<String, String>()
        for (match in ITEM_REGEX.findAll(xml)) {
            val name = match.groupValues[1].ifEmpty { match.groupValues[2] }
            items[name] = match.groupValues[3].trim()
        }
        return items
    }

    fun extractGalleryWatermark(xml: String): Long? =
        parseWatermarkItems(xml)[GALLERY_WATERMARK_KEY]?.toLongOrNull()

    fun isSnapshotIq(xml: String): Boolean = IQ_RESULT_REGEX.containsMatchIn(xml)

    fun maskSensitiveXml(xml: String): String =
        MASK_JID_REGEX.replace(xml, """$1="******$2"""")

    fun detectOsName(): String {
        val os = System.getProperty("os.name", "").lowercase()
        return when {
            os.contains("mac") || os.contains("darwin") -> "macOS"
            os.contains("win") -> "Windows"
            os.contains("nux") || os.contains("nix") -> "Linux"
            else -> "Unknown"
        }
    }

    // ---- Minimal Protobuf codec (varint + length-delimited) ----

    private data class PbField(
        val fieldNumber: Int,
        val wireType: Int,
        val varint: Long = 0L,
        val bytes: ByteArray? = null,
    )

    private fun writeVarint(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while (true) {
            val b = (v and 0x7FL).toInt()
            v = v ushr 7
            if (v == 0L) {
                out.write(b)
                return
            }
            out.write(b or 0x80)
        }
    }

    private fun writeVarintField(out: ByteArrayOutputStream, fieldNumber: Int, value: Long) {
        writeVarint(out, ((fieldNumber shl 3) or 0).toLong())
        writeVarint(out, value)
    }

    private fun writeStringField(out: ByteArrayOutputStream, fieldNumber: Int, value: String) {
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        writeVarint(out, ((fieldNumber shl 3) or 2).toLong())
        writeVarint(out, bytes.size.toLong())
        out.write(bytes)
    }

    private fun decodePb(data: ByteArray): List<PbField> {
        val result = mutableListOf<PbField>()
        var pos = 0
        while (pos < data.size) {
            val (tag, tagRead) = readVarint(data, pos)
            pos += tagRead
            val fieldNumber = (tag ushr 3).toInt()
            val wireType = (tag and 0x7L).toInt()
            when (wireType) {
                0 -> {
                    val (v, n) = readVarint(data, pos)
                    pos += n
                    result.add(PbField(fieldNumber, wireType, varint = v))
                }

                2 -> {
                    val (lenLong, n) = readVarint(data, pos)
                    pos += n
                    val len = lenLong.toInt()
                    if (len < 0 || pos + len > data.size) {
                        throw IOException("Truncated protobuf length-delimited field #$fieldNumber")
                    }
                    result.add(PbField(fieldNumber, wireType, bytes = data.copyOfRange(pos, pos + len)))
                    pos += len
                }

                1 -> {
                    if (pos + 8 > data.size) throw IOException("Truncated protobuf fixed64 field #$fieldNumber")
                    pos += 8
                }

                5 -> {
                    if (pos + 4 > data.size) throw IOException("Truncated protobuf fixed32 field #$fieldNumber")
                    pos += 4
                }

                else -> throw IOException("Unsupported protobuf wireType=$wireType for field #$fieldNumber")
            }
        }
        return result
    }

    private fun readVarint(data: ByteArray, offset: Int): Pair<Long, Int> {
        var value = 0L
        var shift = 0
        var pos = offset
        while (pos < data.size && shift < 64) {
            val b = data[pos++].toInt() and 0xFF
            value = value or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) return value to (pos - offset)
            shift += 7
        }
        throw IOException("Malformed protobuf varint at offset $offset")
    }

    private fun List<PbField>.stringOf(fieldNumber: Int): String? =
        firstOrNull { it.fieldNumber == fieldNumber && it.wireType == 2 }
            ?.bytes
            ?.let { String(it, StandardCharsets.UTF_8) }

    private fun List<PbField>.longOf(fieldNumber: Int): Long? =
        firstOrNull { it.fieldNumber == fieldNumber && it.wireType == 0 }?.varint

    private fun List<PbField>.intOf(fieldNumber: Int): Int? = longOf(fieldNumber)?.toInt()

    private fun readFully(input: InputStream, target: ByteArray, offset: Int, length: Int) {
        var read = 0
        while (read < length) {
            val n = input.read(target, offset + read, length - read)
            if (n == -1) throw EOFException("Unexpected EOF while reading MiPush frame")
            read += n
        }
    }
}
