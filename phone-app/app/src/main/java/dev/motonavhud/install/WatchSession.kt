package dev.motonavhud.install

import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Lệnh protobuf đã nhận từ đồng hồ (đã giải mã nếu opcode 2). */
class WatchCommand(val type: Int, val subtype: Int, val msg: PbMsg, val len: Int) {
    /** Trường status 100 của Command (0 = OK; vắng = 0). */
    val status: Long get() = msg.varint(100) ?: 0
}

/** Thông tin điện thoại gửi trong A3 (spec 4.3). */
class DeviceInfo(val apiLevel: Int, val model: String)

/**
 * Phiên v2 trên một [RfcommLink]: dò v1, cấu hình phiên, ACK/NACK, gửi lại, bắt tay, lệnh mã hóa, gửi chunk có cửa sổ.
 * Mọi thao tác chạy trên một luồng gọi duy nhất; một luồng đọc riêng chỉ ráp khung và đẩy vào hàng đợi.
 */
class WatchSession(
    private val link: RfcommLink,
    private val timing: Timing = Timing(),
    private val random: SecureRandom = SecureRandom(),
    private val log: (String) -> Unit = {},
) {
    companion object {
        /**
         * spec UNKNOWN: spec nói cấu hình phiên dùng seq 0 và có một bộ đếm chung cho khung dữ liệu, nhưng không nói
         * khung dữ liệu đầu tiên bắt đầu từ đâu. Chọn 0 (cấu hình phiên không phải khung dữ liệu).
         */
        const val FIRST_DATA_SEQ = 0

        /**
         * spec UNKNOWN (4.3, 13.3): mẫu gửi cứng "VN"; chưa rõ đồng hồ có dùng không.
         */
        const val REGION = "VN"

        /** Mặc định khi đồng hồ không gửi khóa TLV tương ứng (spec 3.2). */
        const val DEFAULT_MAX_FRAME = 64512
        const val DEFAULT_WINDOW = 4
    }

    private class Pending(val seq: Int, val bytes: ByteArray, val chunk: Boolean, var deadline: Long, var retriesLeft: Int)

    private object Eof

    private val events = LinkedBlockingQueue<Any>()
    private val outstanding = LinkedHashMap<Int, Pending>()
    private val inbox = ArrayDeque<WatchCommand>()
    private var seq = FIRST_DATA_SEQ
    private var lastInboundSeq = -1
    private var keys: SessionKeys? = null
    private var sessionReply: ByteArray? = null
    private var v1Version: Int? = null
    private var reader: Thread? = null

    @Volatile private var cancelled = false

    /** Gọi khi phải gửi lại (NACK hoặc hết hạn ACK) – bộ gửi chunk dùng để thu cửa sổ. */
    private var onLoss: () -> Unit = {}

    var maxFrame = DEFAULT_MAX_FRAME
        private set
    var watchWindow = DEFAULT_WINDOW
        private set
    var protocolVersion: Int? = null
        private set
    val authenticated get() = keys != null

    private fun now() = System.nanoTime() / 1_000_000

    /** Mở luồng đọc, dò v1, cấu hình phiên v2. */
    fun start() {
        val decoder = FrameDecoder(expectV1 = true)
        reader = Thread({
            val buf = ByteArray(8192)
            try {
                while (true) {
                    val n = link.read(buf)
                    if (n < 0) break
                    decoder.feed(buf, n)
                    while (true) events.put(decoder.next() ?: break)
                }
            } catch (_: IOException) {
            }
            events.put(Eof)
        }, "watch-rfcomm-reader").apply { isDaemon = true; start() }

        write(Frames.V1_PROBE)
        waitFor(timing.stepMs, "v1 reply") { v1Version != null }
        protocolVersion = v1Version?.takeIf { it >= 0 }
        log("v1 reply, version=${protocolVersion ?: "?"}")

        write(Frames.v2(Frames.TYPE_SESSION, 0, Frames.SESSION_START))
        waitFor(timing.stepMs, "session config") { sessionReply != null }
        val tlv = Frames.parseTlv(sessionReply!!, 1)
        tlv[2]?.takeIf { it.size >= 2 }?.le16(0)?.takeIf { it in 64..65535 }?.let { maxFrame = it }
        tlv[3]?.takeIf { it.size >= 2 }?.le16(0)?.takeIf { it in 1..64 }?.let { watchWindow = it }
        log("session ok, maxFrame=$maxFrame window=$watchWindow")
    }

    /** Bắt tay A1-A4 (spec 4). Không tự thử lại. */
    fun authenticate(authKey: ByteArray, device: DeviceInfo) {
        require(authKey.size == 16)
        val phoneNonce = ByteArray(16).also { random.nextBytes(it) }
        sendCommand(command(1, 26) { msg(3, PbWriter().msg(30, PbWriter().bytes(1, phoneNonce))) }, encrypted = false)
        val a2 = await(1, 26, timing.stepMs)
        val auth = a2.msg.msg(3)
        if (a2.status != 0L || (auth?.varint(3) ?: 0L) != 0L) throw WatchException(FailKind.AUTH_REJECTED, "watch rejected auth request")
        val resp = auth?.msg(31) ?: throw WatchException(FailKind.PROTOCOL, "auth response missing nonce")
        val watchNonce = resp.bytes(1)
        val watchHmac = resp.bytes(2)
        if (watchNonce?.size != 16 || watchHmac?.size != 32) throw WatchException(FailKind.PROTOCOL, "invalid auth response")

        val k = SessionKeys.derive(authKey, phoneNonce, watchNonce)
        if (!MessageDigest.isEqual(WatchCrypto.hmacSha256(k.decKey, watchNonce, phoneNonce), watchHmac)) {
            throw WatchException(FailKind.AUTH_FAILED, "watch HMAC mismatch (wrong or stale key)")
        }
        val phoneHmac = WatchCrypto.hmacSha256(k.encKey, phoneNonce, watchNonce)
        val info = PbWriter()
            .varint(1, 0)
            .fixed32(2, java.lang.Float.floatToIntBits(device.apiLevel.toFloat()))
            .string(3, device.model.ifBlank { "Android" })
            .varint(4, 0)
            .string(5, REGION)
            .build()
        val sealed = WatchCrypto.ccmEncrypt(k.encKey, k.encNonce + ByteArray(8), info, 4)
        keys = k
        sendCommand(command(1, 27) { msg(3, PbWriter().msg(32, PbWriter().bytes(1, phoneHmac).bytes(2, sealed))) }, encrypted = false)
        val a4 = await(1, 27, timing.stepMs)
        val code = a4.msg.msg(3)?.varint(3) ?: a4.status
        if (code != 0L || a4.status != 0L) {
            keys = null
            throw WatchException(FailKind.AUTH_FAILED, "authentication failed (code $code)")
        }
        log("authenticated")
    }

    /**
     * PB Command. Luôn ghi type và subtype (kể cả 0) để hợp với cả proto2 `required` lẫn proto3.
     */
    fun command(type: Int, subtype: Int, body: PbWriter.() -> Unit = {}): ByteArray =
        PbWriter().varint(1, type.toLong()).varint(2, subtype.toLong()).apply(body).build()

    fun sendCommand(cmd: ByteArray, encrypted: Boolean = true) {
        val body = if (encrypted) (keys ?: error("not authenticated")).encryptOutgoing(cmd) else cmd
        sendData(Frames.CH_COMMAND, if (encrypted) Frames.OP_ENCRYPTED else Frames.OP_PLAIN, body, chunk = false)
    }

    /** Gửi lệnh mã hóa và chờ phản hồi cùng type/subtype. */
    fun request(cmd: ByteArray, type: Int, subtype: Int, timeoutMs: Long = timing.stepMs): WatchCommand {
        sendCommand(cmd)
        return await(type, subtype, timeoutMs)
    }

    fun await(type: Int, subtype: Int, timeoutMs: Long): WatchCommand {
        var found: WatchCommand? = null
        waitFor(timeoutMs, "response $type/$subtype") {
            while (found == null && inbox.isNotEmpty()) {
                val c = inbox.removeFirst()
                if (c.type == type && c.subtype == subtype) found = c else log("ignored command ${c.type}/${c.subtype} status=${c.status} len=${c.len}")
            }
            found != null
        }
        return found!!
    }

    /** Giữ link sống (vẫn ACK và gửi lại) trong [ms]. */
    fun idle(ms: Long) {
        val end = now() + ms
        while (now() < end) pump(end)
    }

    /**
     * Gửi các chunk trên kênh mass (plain), tối đa [window] khung chưa ACK; thu cửa sổ một nửa khi mất gói.
     * [onAcked] nhận số chunk đã được ACK liên tiếp từ đầu.
     */
    fun sendChunks(chunks: List<ByteArray>, window: Int, onAcked: (Int) -> Unit) {
        var w = window.coerceAtLeast(1)
        onLoss = { w = maxOf(1, w / 2) }
        try {
            val seqToIndex = HashMap<Int, Int>()
            var next = 0
            var done = 0
            var lastProgress = now()
            while (done < chunks.size) {
                checkCancelled()
                while (next < chunks.size && chunksInFlight() < w) {
                    seqToIndex[sendData(Frames.CH_MASS, Frames.OP_PLAIN, chunks[next], chunk = true)] = next
                    next++
                }
                pump(minOf(lastProgress + timing.transferIdleMs, now() + timing.chunkAckMs))
                val inFlightMin = outstanding.values.filter { it.chunk }.minOfOrNull { seqToIndex[it.seq] ?: Int.MAX_VALUE }
                val nowDone = inFlightMin ?: next
                if (nowDone > done) {
                    done = nowDone
                    lastProgress = now()
                    onAcked(done)
                } else if (now() - lastProgress > timing.transferIdleMs) {
                    throw WatchException(FailKind.TRANSFER_FAILED, "no transfer progress for ${timing.transferIdleMs} ms")
                }
            }
        } finally {
            onLoss = {}
        }
    }

    private fun chunksInFlight() = outstanding.values.count { it.chunk }

    fun cancel() {
        cancelled = true
        close()
    }

    fun close() {
        link.close()
    }

    private fun checkCancelled() {
        if (cancelled) throw WatchException(FailKind.CANCELLED, "cancelled")
    }

    private fun write(b: ByteArray) {
        try {
            link.write(b)
        } catch (e: IOException) {
            checkCancelled()
            throw WatchException(FailKind.LINK_LOST, "write failed", e)
        }
    }

    private fun sendData(channel: Int, opcode: Int, body: ByteArray, chunk: Boolean): Int {
        val s = seq
        seq = (seq + 1) and 0xFF
        val bytes = Frames.data(s, channel, opcode, body)
        write(bytes)
        val t = if (chunk) timing.chunkAckMs else timing.controlAckMs
        outstanding[s] = Pending(s, bytes, chunk, now() + t, if (chunk) timing.chunkRetries else timing.controlRetries)
        return s
    }

    private fun waitFor(timeoutMs: Long, what: String, done: () -> Boolean) {
        val end = now() + timeoutMs
        while (!done()) {
            if (now() >= end) throw WatchException(FailKind.TIMEOUT, "timeout waiting for $what")
            pump(end)
        }
    }

    /** Xử lý tối đa một sự kiện, chờ không quá [until] hoặc hạn ACK gần nhất; gửi lại khung quá hạn. */
    private fun pump(until: Long) {
        checkCancelled()
        val t = now()
        val expired = outstanding.values.filter { it.deadline <= t }.sortedBy { (it.seq - (outstanding.keys.first())) and 0xFF }
        if (expired.isNotEmpty()) {
            expired.forEach { retransmit(it, "ack timeout") }
            return
        }
        val wake = minOf(until, outstanding.values.minOfOrNull { it.deadline } ?: Long.MAX_VALUE)
        val ev = events.poll(maxOf(0, wake - t), TimeUnit.MILLISECONDS) ?: return
        handle(ev)
    }

    private fun retransmit(p: Pending, why: String) {
        if (p.retriesLeft <= 0) {
            throw WatchException(if (p.chunk) FailKind.TRANSFER_FAILED else FailKind.TIMEOUT, "no ACK for seq ${p.seq} after retries ($why)")
        }
        p.retriesLeft--
        write(p.bytes)
        p.deadline = now() + if (p.chunk) timing.chunkAckMs else timing.controlAckMs
        onLoss()
    }

    private fun handle(ev: Any) {
        when (ev) {
            Eof -> {
                checkCancelled()
                throw WatchException(FailKind.LINK_LOST, "link closed by watch")
            }
            is Frame.V1 -> if (ev.channel == 0 && v1Version == null) v1Version = if (ev.payload.isNotEmpty()) ev.payload.u8(0) else -1
            is Frame.V2 -> when (ev.type) {
                Frames.TYPE_ACK -> outstanding.values.removeIf { ((ev.seq - it.seq) and 0xFF) < 128 }
                Frames.TYPE_NACK -> {
                    outstanding.values.removeIf { ((ev.seq - it.seq) and 0xFF) in 1..127 }
                    outstanding.values.sortedBy { (it.seq - ev.seq) and 0xFF }.forEach { retransmit(it, "nack") }
                }
                Frames.TYPE_SESSION -> when (ev.payload.firstOrNull()?.toInt()) {
                    2 -> sessionReply = ev.payload
                    3 -> throw WatchException(FailKind.LINK_LOST, "watch stopped the session")
                    else -> Unit
                }
                Frames.TYPE_DATA -> onData(ev)
            }
        }
    }

    private fun onData(f: Frame.V2) {
        write(Frames.v2(Frames.TYPE_ACK, f.seq))
        // Đồng hồ gửi lại khung đã ACK (ACK bị mất): chỉ ACK lại, không xử lý hai lần.
        if (f.seq == lastInboundSeq) return
        lastInboundSeq = f.seq
        if (f.payload.size < 2) return
        val opcode = f.payload.u8(1)
        val raw = f.payload.copyOfRange(2, f.payload.size)
        val body = when (opcode) {
            Frames.OP_PLAIN -> raw
            Frames.OP_ENCRYPTED -> keys?.decryptIncoming(raw) ?: run {
                log("dropped inbound frame: undecryptable len=${raw.size}")
                return
            }
            else -> return
        }
        val msg = try { PbMsg.parse(body) } catch (_: IllegalArgumentException) {
            log("dropped inbound frame: unparseable len=${body.size}")
            return
        }
        inbox.addLast(WatchCommand((msg.varint(1) ?: -1).toInt(), (msg.varint(2) ?: -1).toInt(), msg, body.size))
    }
}
