package dev.motonavhud.install

import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.LinkedBlockingQueue

/**
 * Đồng hồ giả hiện thực spec 04 phía đồng hồ: trả lời v1, cấu hình phiên, bắt tay, lệnh mã hóa, nhận chunk (go-back-N),
 * ráp payload mass và kiểm CRC-32 + MD5. Các cờ cấu hình mô phỏng lỗi.
 */
class FakeWatch(private val authKey: ByteArray) : RfcommLink {
    private object Eof

    private val toPhone = LinkedBlockingQueue<Any>()
    private var pendingRead: ByteArray? = null
    private val decoder = FrameDecoder(expectV1 = true)
    private var wSeq = 0
    private var phoneNonce: ByteArray? = null
    private var watchNonce: ByteArray? = null
    private var keys: SessionKeys? = null
    @Volatile var closed = false
        private set

    // Cấu hình
    var window = 8
    var maxFrame = 64512
    var rejectAuth = false
    var sliceLen = 1024
    var resumeOffset = 0
    /** Phần đầu file đồng hồ còn giữ từ lần trước (dùng khi [resumeOffset] > 0). */
    var storedPrefix = ByteArray(0)
    /** NACK lần đầu nhận chunk số này (1-based). */
    var nackChunkOnce: Int? = null
    /** Lờ đi (không ACK) lần đầu nhận chunk số này, buộc phía điện thoại hết hạn và gửi lại. */
    var dropChunkOnce: Int? = null
    /** Ngắt link sau khi nhận đủ chừng này chunk. */
    var disconnectAfterChunks: Int? = null
    /** Số lần liệt kê đầu tiên sau khi nhận xong vẫn trả trạng thái cũ (đồng hồ cài ở nền). */
    var listLag = 0
    var prepareStatus = 0L
    /** Đóng link (không trả lời) khi nhận lệnh liệt kê lần thứ n trên kết nối này (1-based). */
    var dropOnList: Int? = null

    // Ghi nhận
    var installed = LinkedHashMap<String, Long>()
    var a3Received = false
    var deviceInfo: PbMsg? = null
    var chunksAccepted = 0
    var retransmitsSeen = 0
    var declaredMd5: ByteArray? = null
    val commands = ArrayList<String>()

    private var prepPkg: String? = null
    private var prepVersion = 0L
    private var expectedChunk = 1
    private var nacked = false
    private var dropped = false
    private var assembled = java.io.ByteArrayOutputStream()
    private var staleList: Map<String, Long>? = null
    private var lagLeft = 0
    private var listCount = 0

    override fun read(buf: ByteArray): Int {
        val cur = pendingRead ?: run {
            val x = toPhone.take()
            if (x === Eof) { toPhone.put(Eof); return -1 }
            x as ByteArray
        }
        val n = minOf(buf.size, cur.size)
        cur.copyInto(buf, 0, 0, n)
        pendingRead = if (n < cur.size) cur.copyOfRange(n, cur.size) else null
        return n
    }

    override fun write(data: ByteArray) {
        if (closed) throw IOException("closed")
        decoder.feed(data)
        while (true) {
            val f = decoder.next() ?: break
            when (f) {
                is Frame.V1 -> send(byteArrayOf(0xBA.toByte(), 0xDC.toByte(), 0xFE.toByte(), 0, 0, 4, 0, 0, 1, 0, 2, 0xEF.toByte()))
                is Frame.V2 -> onFrame(f)
            }
            if (closed) return
        }
    }

    override fun close() {
        if (!closed) {
            closed = true
            toPhone.put(Eof)
        }
    }

    private fun send(b: ByteArray) {
        if (!closed) toPhone.put(b)
    }

    private fun onFrame(f: Frame.V2) {
        when (f.type) {
            Frames.TYPE_SESSION -> if (f.payload[0].toInt() == 1) {
                send(Frames.v2(Frames.TYPE_SESSION, 0, byteArrayOf(2) + Frames.tlv(2, le16(maxFrame)) + Frames.tlv(3, le16(window)) + Frames.tlv(4, le16(10000))))
            }
            Frames.TYPE_DATA -> {
                val ch = f.payload.u8(0)
                val op = f.payload.u8(1)
                val body = f.payload.copyOfRange(2, f.payload.size)
                if (ch == Frames.CH_MASS) onChunk(f.seq, body) else {
                    ack(f.seq)
                    val plain = if (op == Frames.OP_ENCRYPTED) keys!!.let { WatchCrypto.aesCtr(it.encKey, it.encKey, body) } else body
                    onCommand(PbMsg.parse(plain))
                }
            }
        }
    }

    private fun ack(seq: Int) = send(Frames.v2(Frames.TYPE_ACK, seq))

    private fun reply(cmd: ByteArray, encrypted: Boolean = true) {
        val body = if (encrypted) WatchCrypto.aesCtr(keys!!.decKey, keys!!.decKey, cmd) else cmd
        send(Frames.data(wSeq, Frames.CH_COMMAND, if (encrypted) Frames.OP_ENCRYPTED else Frames.OP_PLAIN, body))
        wSeq = (wSeq + 1) and 0xFF
    }

    private fun cmd(type: Int, sub: Int, body: PbWriter.() -> Unit = {}) = PbWriter().varint(1, type.toLong()).varint(2, sub.toLong()).apply(body).build()

    private fun onCommand(m: PbMsg) {
        val type = m.varint(1)!!.toInt()
        val sub = m.varint(2)!!.toInt()
        commands += "$type/$sub"
        when ("$type/$sub") {
            "1/26" -> {
                if (rejectAuth) { reply(cmd(1, 26) { varint(100, 5) }, false); return }
                val pn = m.msg(3)!!.msg(30)!!.bytes(1)!!
                val wn = ByteArray(16).also { SecureRandom().nextBytes(it) }
                phoneNonce = pn
                watchNonce = wn
                val k = SessionKeys.derive(authKey, pn, wn)
                keys = k
                val hmac = WatchCrypto.hmacSha256(k.decKey, wn, pn)
                reply(cmd(1, 26) { msg(3, PbWriter().msg(31, PbWriter().bytes(1, wn).bytes(2, hmac))) }, false)
            }
            "1/27" -> {
                a3Received = true
                val k = keys!!
                val proof = m.msg(3)!!.msg(32)!!
                val ok = proof.bytes(1)!!.contentEquals(WatchCrypto.hmacSha256(k.encKey, phoneNonce!!, watchNonce!!))
                val info = WatchCrypto.ccmDecrypt(k.encKey, k.encNonce + ByteArray(8), proof.bytes(2)!!, 4)
                deviceInfo = info?.let { PbMsg.parse(it) }
                val status = if (ok && info != null) 0L else 1L
                reply(cmd(1, 27) { msg(3, PbWriter().varint(3, status)) }, false)
            }
            "20/0" -> {
                if (dropOnList == ++listCount) { close(); return }
                val view = if (lagLeft > 0) { lagLeft--; staleList!! } else installed
                val list = PbWriter()
                view.forEach { (p, v) -> list.msg(1, PbWriter().string(1, p).bytes(2, byteArrayOf(1, 2, 3)).varint(3, v).varint(4, 1).string(5, "MotoNav")) }
                reply(cmd(20, 0) { varint(100, 0).msg(22, PbWriter().msg(1, list)) })
            }
            "20/1" -> {
                val p = m.msg(22)!!.msg(2)!!
                prepPkg = p.string(1)
                prepVersion = p.varint(2)!!
                reply(cmd(20, 1) { msg(22, PbWriter().msg(3, PbWriter().varint(1, prepareStatus).varint(2, sliceLen.toLong()))) })
            }
            "22/0" -> {
                val p = m.msg(24)!!.msg(1)!!
                check(p.varint(1) == 64L)
                declaredMd5 = p.bytes(2)
                expectedChunk = 1
                assembled = java.io.ByteArrayOutputStream()
                reply(cmd(22, 0) { msg(24, PbWriter().msg(2, PbWriter().bytes(1, byteArrayOf(9)).varint(2, 0).varint(3, 0).varint(4, resumeOffset.toLong()).varint(5, sliceLen.toLong()))) })
            }
            "20/3" -> {
                val p = m.msg(22)!!.msg(5)!!
                val removed = installed.remove(p.string(1)) != null
                reply(cmd(20, 3) { varint(100, if (removed) 0 else 1) })
            }
        }
    }

    private fun onChunk(seq: Int, body: ByteArray) {
        val total = body.le16(0)
        val idx = body.le16(2)
        if (idx < expectedChunk) { retransmitsSeen++; ack(seq); return }
        if (idx > expectedChunk) return // go-back-N: bỏ, không ACK
        if (idx == nackChunkOnce && !nacked) {
            nacked = true
            send(Frames.v2(Frames.TYPE_NACK, seq))
            return
        }
        if (idx == dropChunkOnce && !dropped) {
            dropped = true
            return
        }
        if (nacked || dropped) retransmitsSeen++
        assembled.write(body, 4, body.size - 4)
        expectedChunk++
        chunksAccepted++
        ack(seq)
        if (disconnectAfterChunks == chunksAccepted) { close(); return }
        if (idx == total) finish()
    }

    private fun finish() {
        val p = assembled.toByteArray()
        check(p[0].toInt() == 0 && p.u8(1) == 64)
        val md5 = p.copyOfRange(2, 18)
        val remaining = p.le32(18).toInt()
        check(p.size == 22 + remaining + 4) { "payload length" }
        check(Checksums.crc32(p, 0, p.size - 4) == p.le32(p.size - 4)) { "crc32" }
        val file = storedPrefix.copyOf(resumeOffset) + p.copyOfRange(22, 22 + remaining)
        staleList = LinkedHashMap(installed)
        lagLeft = listLag
        if (Checksums.md5(file).contentEquals(md5) && md5.contentEquals(declaredMd5)) installed[prepPkg!!] = prepVersion
    }
}
