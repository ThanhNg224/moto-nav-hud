package dev.motonavhud.install

/** Khung v1 (chỉ dùng cho bước dò phiên bản) và khung v2 (mọi lưu lượng sau đó). Spec 04, mục 2 và 3. */
object Frames {
    /** Gói dò v1 điện thoại gửi đúng một lần ngay sau khi mở socket (spec 2). */
    val V1_PROBE = byteArrayOf(0xBA.toByte(), 0xDC.toByte(), 0xFE.toByte(), 0x00, 0xC0.toByte(), 0x03, 0x00, 0x00, 0x01, 0x00, 0xEF.toByte())

    const val TYPE_NACK = 0
    const val TYPE_ACK = 1
    const val TYPE_SESSION = 2
    const val TYPE_DATA = 3

    const val CH_COMMAND = 1
    const val CH_MASS = 2
    const val OP_PLAIN = 1
    const val OP_ENCRYPTED = 2

    const val V2_HEADER = 8

    fun v2(type: Int, seq: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        val out = ByteArray(V2_HEADER + payload.size)
        out[0] = 0xA5.toByte()
        out[1] = 0xA5.toByte()
        out[2] = (type and 0x0F).toByte()
        out[3] = seq.toByte()
        out[4] = payload.size.toByte()
        out[5] = (payload.size ushr 8).toByte()
        val crc = if (payload.isEmpty()) 0 else Checksums.crc16Arc(payload)
        out[6] = crc.toByte()
        out[7] = (crc ushr 8).toByte()
        payload.copyInto(out, V2_HEADER)
        return out
    }

    fun data(seq: Int, channel: Int, opcode: Int, body: ByteArray): ByteArray =
        v2(TYPE_DATA, seq, byteArrayOf(channel.toByte(), opcode.toByte()) + body)

    /** Payload cấu hình phiên điện thoại gửi (spec 3.2). */
    val SESSION_START: ByteArray = byteArrayOf(0x01) +
        tlv(1, byteArrayOf(1, 0, 0)) +
        tlv(2, le16(64512)) +
        tlv(3, le16(32)) +
        tlv(4, le16(10000))

    fun tlv(key: Int, value: ByteArray) = byteArrayOf(key.toByte()) + le16(value.size) + value

    /** Đọc TLV `[key u8][len LE u16][value]` từ [from]; TLV hỏng ở cuối thì bỏ qua. */
    fun parseTlv(p: ByteArray, from: Int): Map<Int, ByteArray> {
        val m = HashMap<Int, ByteArray>()
        var i = from
        while (i + 3 <= p.size) {
            val k = p.u8(i)
            val n = p.le16(i + 1)
            if (i + 3 + n > p.size) break
            m[k] = p.copyOfRange(i + 3, i + 3 + n)
            i += 3 + n
        }
        return m
    }
}

sealed class Frame {
    class V1(val channel: Int, val payload: ByteArray) : Frame()
    class V2(val type: Int, val flags: Int, val seq: Int, val payload: ByteArray) : Frame()
}

/**
 * Bộ ráp khung từ luồng byte: khung có thể bị cắt hoặc dính nhau. Quét magic, chờ đủ khung, kiểm tra
 * (v1: độ dài + EF, v2: CRC-16), sai thì lùi một byte và quét lại. Ban đầu ở chế độ v1; sau khi nhận
 * được khung v1 trên kênh 0 thì chuyển sang v2 và byte còn lại trong bộ đệm được hiểu là v2.
 */
class FrameDecoder(var expectV1: Boolean = true) {
    private var buf = ByteArray(4096)
    private var start = 0
    private var end = 0

    fun feed(data: ByteArray, n: Int = data.size) {
        if (end + n > buf.size) {
            val live = end - start
            val nb = if (live + n > buf.size) ByteArray(maxOf(buf.size * 2, live + n)) else buf
            buf.copyInto(nb, 0, start, end)
            buf = nb
            start = 0
            end = live
        }
        data.copyInto(buf, end, 0, n)
        end += n
    }

    /** Khung kế tiếp đã đủ byte, hoặc null nếu cần thêm dữ liệu. */
    fun next(): Frame? {
        while (true) {
            val avail = end - start
            if (expectV1) {
                if (avail < 8) return null
                if (!(buf[start] == 0xBA.toByte() && buf[start + 1] == 0xDC.toByte() && buf[start + 2] == 0xFE.toByte())) { start++; continue }
                val flags = buf.le16(start + 3)
                val len = buf.le16(start + 5)
                if (len < 3 || len > 32767) { start++; continue }
                val total = 7 + len + 1
                if (avail < total) return null
                if (buf[start + 7 + len] != 0xEF.toByte()) { start++; continue }
                val payload = buf.copyOfRange(start + 10, start + 7 + len)
                start += total
                // Chỉ trả lời trên kênh 0 mới kết thúc bước dò v1 (spec 2).
                if ((flags and 0x0F) == 0) expectV1 = false
                return Frame.V1(flags and 0x0F, payload)
            } else {
                if (avail < Frames.V2_HEADER) return null
                if (!(buf[start] == 0xA5.toByte() && buf[start + 1] == 0xA5.toByte())) { start++; continue }
                val len = buf.le16(start + 4)
                val total = Frames.V2_HEADER + len
                if (avail < total) return null
                val crc = buf.le16(start + 6)
                val p0 = start + Frames.V2_HEADER
                // Spec ghi CRC = 0 khi payload rỗng; không có gì để bảo vệ nên chấp nhận mọi giá trị (ACK/NACK không bị rơi vì chi tiết này).
                val ok = len == 0 || Checksums.crc16Arc(buf, p0, p0 + len) == crc
                if (!ok) { start++; continue }
                val b2 = buf.u8(start + 2)
                val f = Frame.V2(b2 and 0x0F, b2 ushr 4, buf.u8(start + 3), buf.copyOfRange(p0, p0 + len))
                start += total
                return f
            }
        }
    }
}
