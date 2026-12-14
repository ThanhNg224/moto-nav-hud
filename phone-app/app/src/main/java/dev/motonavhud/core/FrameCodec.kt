package dev.motonavhud.core

import java.util.zip.CRC32

/** BLE link v2 (docs/protocol.md "BLE link v2"): khung META + CHUNK có CRC32, gói điều khiển CTRL. Số nhiều byte là little-endian. */
object FrameCodec {
    const val VERSION = 2
    const val META: Byte = 0x01
    const val CHUNK: Byte = 0x02
    const val HELLO: Byte = 0x10
    const val HELLO_ACK: Byte = 0x11
    const val KEEPALIVE: Byte = 0x12
    const val KEEPALIVE_ACK: Byte = 0x13
    const val ACK: Byte = 0x14
    const val COMMAND: Byte = 0x15
    const val WATCH_LOG: Byte = 0x16

    const val KIND_NAV = 0x01
    const val KIND_VECTOR = 0x02
    const val KIND_IMAGE = 0x03

    const val CHUNK_HEADER = 4
    /** Kích thước gói DATA trước khi biết MTU (ATT MTU 23 - 3). */
    const val DEFAULT_PACKET = 20
    const val MAX_PACKET = 512

    /** Gói CTRL từ đồng hồ. */
    sealed class Control {
        data class Hello(val version: Int) : Control()
        data class Keepalive(val seq: Int) : Control()
        data class Ack(val frameId: Int, val status: Int) : Control()
        data class Command(val cmd: Int, val arg: Int) : Control()
        /** Nhật ký chẩn đoán của đồng hồ: `[0x16, seq, ascii text...]`, các dòng cách nhau bằng '\n'. */
        data class WatchLog(val seq: Int, val lines: List<String>) : Control()
    }

    fun crc32(bytes: ByteArray): Long = CRC32().apply { update(bytes) }.value

    /** Kích thước gói DATA cho peer: <= 20 byte tới khi có onMtuChanged, sau đó min(MTU-3, 512). */
    fun packetSize(mtu: Int, mtuKnown: Boolean): Int = if (mtuKnown) (mtu - 3).coerceIn(DEFAULT_PACKET, MAX_PACKET) else DEFAULT_PACKET

    /** Một khung = META + chunkCount gói CHUNK, mỗi gói <= [packetSize] byte. [payload] không rỗng. */
    fun encode(kind: Int, frameId: Int, payload: ByteArray, packetSize: Int): List<ByteArray> {
        require(payload.isNotEmpty() && packetSize > CHUNK_HEADER)
        val size = packetSize - CHUNK_HEADER
        val count = (payload.size + size - 1) / size
        val id = (frameId and 0xFF).toByte()
        val crc = crc32(payload)
        val out = ArrayList<ByteArray>(count + 1)
        out += byteArrayOf(META, kind.toByte(), id) + le32(payload.size.toLong()) + le16(count) + le16(size) + le32(crc)
        for (i in 0 until count) {
            val from = i * size
            out += byteArrayOf(CHUNK, id) + le16(i) + payload.copyOfRange(from, minOf(payload.size, from + size))
        }
        return out
    }

    fun helloAck(mtu: Int) = byteArrayOf(HELLO_ACK, VERSION.toByte()) + le16(mtu)

    fun keepaliveAck(seq: Int) = byteArrayOf(KEEPALIVE_ACK, seq.toByte())

    /** null nếu gói sai dạng (loại lạ hoặc thiếu byte). Byte thừa phía sau được bỏ qua. */
    fun parseControl(b: ByteArray?): Control? {
        if (b == null || b.isEmpty()) return null
        fun u(i: Int) = b[i].toInt() and 0xFF
        return when (b[0]) {
            HELLO -> if (b.size >= 2) Control.Hello(u(1)) else null
            KEEPALIVE -> if (b.size >= 2) Control.Keepalive(u(1)) else null
            ACK -> if (b.size >= 3) Control.Ack(u(1), u(2)) else null
            COMMAND -> if (b.size >= 3) Control.Command(u(1), b[2].toInt()) else null
            WATCH_LOG -> if (b.size >= 2) Control.WatchLog(u(1), String(b, 2, b.size - 2, Charsets.UTF_8).split('\n').filter { it.isNotBlank() }) else null
            else -> null
        }
    }

    private fun le16(v: Int) = byteArrayOf(v.toByte(), (v ushr 8).toByte())
    private fun le32(v: Long) = byteArrayOf(v.toByte(), (v ushr 8).toByte(), (v ushr 16).toByte(), (v ushr 24).toByte())
}
