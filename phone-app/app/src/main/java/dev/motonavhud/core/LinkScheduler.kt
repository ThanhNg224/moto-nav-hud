package dev.motonavhud.core

/**
 * Lịch gửi BLE thuần (không Android), docs/protocol.md "BLE link v2" mục Sending rules.
 * - Toàn server chỉ một notify đang bay; gói kế tiếp chỉ sau [sent].
 * - Mỗi peer: hàng điều khiển (ưu tiên) + khung đang gửi + một bộ dựng NAV mới nhất (latest wins, dựng lúc khung bắt đầu).
 * - Peer v1 (không HELLO): một JSON mỗi notify trên NAV, giới hạn min(180, MTU-3). Peer v2: khung trên DATA.
 * - Kẹt (không có [sent] sau [stallMs]): nhả slot, bỏ phần còn lại của khung, thử lại bằng trạng thái mới nhất;
 *   [maxStalls] lần liên tiếp thì loại peer ([Action.Drop]). Peer v2 không có ghi CTRL nào quá [keepaliveTimeoutMs] cũng bị loại,
 *   kể cả khi notify vẫn được stack BLE xác nhận (watch bị OS đóng băng vẫn ack ở tầng link: liên kết "zombie").
 * Peer đã kết nối mà chưa subscribe/ghi CTRL sau [noSubscribeTimeoutMs] cũng bị loại ("no_subscribe"): liên kết mồ côi làm phone ngừng quảng bá.
 * Không thread-safe: bên gọi giữ khóa.
 */
class LinkScheduler(
    private val stallMs: Long = 2000,
    private val maxStalls: Int = 2,
    private val keepaliveTimeoutMs: Long = 45_000,
    private val noSubscribeTimeoutMs: Long = 15_000,
) {
    enum class Channel { NAV_V1, DATA }

    class Out(val peer: String, val channel: Channel, val bytes: ByteArray)

    sealed class Action {
        data class Stall(val peer: String, val ms: Long, val stalls: Int) : Action()
        data class Drop(val peer: String, val reason: String, val ms: Long) : Action()
        data class Released(val peer: String, val ms: Long) : Action()
    }

    class Peer(val id: String, now: Long) {
        val connectedAt = now
        var engaged = false
        var mtu = 23
        var mtuKnown = false
        var v1Subscribed = false
        var dataSubscribed = false
        var v2 = false
        var lastRxAt = now
        var ctrlRx = 0
        var ctrlGapMax = 0L
        var stalls = 0
        var frameId = 0
        var lastFrameId = -1
        var frameStartAt = 0L
        var activeKind = 0
        val ctrl = ArrayDeque<ByteArray>()
        val frame = ArrayDeque<ByteArray>()
        var pending: ((Int) -> ByteArray?)? = null
        var mapPending: Pair<Int, ByteArray>? = null
        val subscribed get() = v1Subscribed || dataSubscribed
        val receiving get() = if (v2) dataSubscribed else v1Subscribed
        val v1Limit get() = minOf(PayloadBuilder.MAX_BYTES, mtu - 3)
    }

    val peers = LinkedHashMap<String, Peer>()
    /** Peer -> giới hạn byte không đủ cho lõi payload v1. */
    val warnings = HashMap<String, Int>()
    var inFlight: String? = null
        private set
    private var inFlightAt = 0L
    private var orphaned = false
    private var rr = 0
    private var lastBuild: ((Int) -> ByteArray?)? = null

    val subscriberCount get() = peers.values.count { it.subscribed }

    fun connect(id: String, now: Long): Peer = Peer(id, now).also { peers[id] = it }

    fun disconnect(id: String) {
        peers.remove(id)
        warnings.remove(id)
        if (inFlight == id) orphaned = true
    }

    fun mtu(id: String, mtu: Int) {
        peers[id]?.let { it.mtu = mtu; it.mtuKnown = true }
    }

    /** CCCD của NAV (v1) hoặc DATA (v2). Bật NAV thì nhận ngay snapshot mới nhất. */
    fun subscribe(id: String, channel: Channel, enable: Boolean, now: Long): Peer {
        val p = peers.getOrPut(id) { Peer(id, now) }
        if (enable) p.engaged = true
        if (channel == Channel.NAV_V1) {
            p.v1Subscribed = enable
            if (!enable) warnings.remove(id)
        } else {
            p.engaged = true
            p.dataSubscribed = enable
            if (!enable) {
                p.ctrl.clear()
                p.frame.clear()
                p.activeKind = 0
                p.mapPending = null
            }
        }
        if (inFlight == id && !p.receiving) orphaned = true
        p.pending = if (p.receiving) lastBuild else null
        return p
    }

    /** Áp dụng gói CTRL. Trả độ trễ khứ hồi (ms) khi là ACK của khung vừa gửi xong, ngược lại null. */
    fun control(id: String, c: FrameCodec.Control, now: Long): Long? {
        val p = peers[id] ?: return null
        p.engaged = true
        p.ctrlGapMax = maxOf(p.ctrlGapMax, now - p.lastRxAt)
        p.lastRxAt = now
        if (c is FrameCodec.Control.Hello) p.ctrlRx = 0
        p.ctrlRx++
        when (c) {
            is FrameCodec.Control.Hello -> if (c.version >= FrameCodec.VERSION) {
                p.v2 = true
                warnings.remove(id)
                p.ctrl.addLast(FrameCodec.helloAck(if (p.mtuKnown) p.mtu else 23))
                p.pending = lastBuild
            }
            is FrameCodec.Control.Keepalive -> if (p.v2) p.ctrl.addLast(FrameCodec.keepaliveAck(c.seq))
            is FrameCodec.Control.Ack -> if (c.frameId == p.lastFrameId && p.frameStartAt > 0L) {
                val rtt = now - p.frameStartAt
                p.frameStartAt = 0L
                return rtt
            }
            is FrameCodec.Control.Command -> Unit // Phase 4: chỉ ghi log ở bên gọi
            is FrameCodec.Control.WatchLog -> Unit // chỉ ghi log ở bên gọi
        }
        return null
    }

    /** Trạng thái NAV mới: thay bộ dựng đang chờ của mọi peer đang nhận (khung đã bắt đầu vẫn gửi nốt). */
    fun offer(build: (Int) -> ByteArray?) {
        lastBuild = build
        for (p in peers.values) if (p.receiving) p.pending = build
    }

    /** Trạng thái MAP mới (KIND_VECTOR / KIND_IMAGE): latest-wins cho mọi peer v2 đang subscribe DATA. */
    fun offerMap(kind: Int, payload: ByteArray) {
        if (payload.isEmpty()) return
        for (p in peers.values) if (p.v2 && p.dataSubscribed) p.mapPending = kind to payload
    }

    /** Bỏ mọi thứ đang xếp hàng (đổi nguồn demo/live). Gói đang bay không thu hồi được. */
    fun invalidate() {
        lastBuild = null
        for (p in peers.values) {
            p.pending = null
            p.mapPending = null
            p.frame.clear()
            p.activeKind = 0
        }
    }

    /** Phiên server đóng: quên mọi peer, hàng đợi và slot đang bay. */
    fun reset() {
        peers.clear()
        warnings.clear()
        inFlight = null
        orphaned = false
        lastBuild = null
    }

    /** Gói kế tiếp nếu slot rảnh; bên gọi gửi rồi báo [sent] hoặc [rejected]. */
    fun next(now: Long): Out? {
        if (inFlight != null) return null
        val list = peers.values.toList()
        for (n in list.indices) {
            val p = list[(rr + n) % list.size]
            val out = take(p, now) ?: continue
            inFlight = p.id
            inFlightAt = now
            orphaned = false
            rr = (rr + n + 1) % list.size
            return out
        }
        return null
    }

    private fun take(p: Peer, now: Long): Out? {
        if (p.v2) {
            if (!p.dataSubscribed) return null
            p.ctrl.removeFirstOrNull()?.let { return Out(p.id, Channel.DATA, it) }
            // Khung MAP đang gửi dở bị nhường chỗ nếu có NAV hoặc MAP mới hơn đang chờ (trừ khi sắp xong <= 4 gói để tránh lãng phí/đói MAP).
            if (p.frame.size > 4 && p.activeKind != FrameCodec.KIND_NAV && (p.pending != null || p.mapPending != null)) {
                p.frame.clear()
                p.activeKind = 0
            }
            p.frame.removeFirstOrNull()?.let {
                if (p.frame.isEmpty()) p.activeKind = 0
                return Out(p.id, Channel.DATA, it)
            }
            val build = p.pending
            if (build != null) {
                p.pending = null
                val json = build(PayloadBuilder.MAX_BYTES)
                if (json != null && json.isNotEmpty()) {
                    p.frameId = (p.frameId + 1) and 0xFF
                    p.lastFrameId = p.frameId
                    p.frameStartAt = now
                    p.activeKind = FrameCodec.KIND_NAV
                    p.frame.addAll(FrameCodec.encode(FrameCodec.KIND_NAV, p.frameId, json, FrameCodec.packetSize(p.mtu, p.mtuKnown)))
                    val first = p.frame.removeFirst()
                    if (p.frame.isEmpty()) p.activeKind = 0
                    return Out(p.id, Channel.DATA, first)
                }
            }
            val map = p.mapPending ?: return null
            p.mapPending = null
            p.frameId = (p.frameId + 1) and 0xFF
            p.lastFrameId = p.frameId
            p.frameStartAt = now
            p.activeKind = map.first
            p.frame.addAll(FrameCodec.encode(map.first, p.frameId, map.second, FrameCodec.packetSize(p.mtu, p.mtuKnown)))
            val first = p.frame.removeFirst()
            if (p.frame.isEmpty()) p.activeKind = 0
            return Out(p.id, Channel.DATA, first)
        }
        val build = p.pending ?: return null
        p.pending = null
        if (!p.v1Subscribed) return null
        val bytes = build(p.v1Limit)
        if (bytes == null) {
            warnings[p.id] = p.v1Limit
            return null
        }
        if (bytes.isEmpty()) return null
        warnings.remove(p.id)
        return Out(p.id, Channel.NAV_V1, bytes)
    }

    /** Stack từ chối notify: nhả slot, bỏ phần còn lại của khung (khung sau sẽ mang trạng thái mới nhất). */
    fun rejected(id: String) {
        if (inFlight != id) return
        inFlight = null
        peers[id]?.frame?.clear()
    }

    /** onNotificationSent. Trả thời gian từ lúc gửi tới xác nhận (ms) nếu là gói đang bay của peer còn hợp lệ. */
    fun sent(id: String, ok: Boolean, now: Long): Long? {
        if (inFlight != id) return null
        inFlight = null
        val p = peers[id]
        if (orphaned || p == null) return null
        if (ok) p.stalls = 0 else p.frame.clear()
        return now - inFlightAt
    }

    /** Cho link_stats: (khoảng lặng CTRL dài nhất kể từ lần gọi trước, khoảng lặng hiện tại) của peer v2, -1 nếu không có. Reset bộ đo. */
    fun takeCtrlGaps(now: Long): Pair<Long, Long> {
        var gap = -1L
        var silent = -1L
        for (p in peers.values) if (p.v2) {
            val cur = now - p.lastRxAt
            gap = maxOf(gap, p.ctrlGapMax, cur)
            silent = maxOf(silent, cur)
            p.ctrlGapMax = 0L
        }
        return gap to silent
    }

    /** Gọi định kỳ: phát hiện kẹt và peer v2 im lặng. Peer bị [Action.Drop] đã được gỡ khỏi lịch. */
    fun poll(now: Long): List<Action> {
        val out = ArrayList<Action>()
        val id = inFlight
        if (id != null && now - inFlightAt > stallMs) {
            val ms = now - inFlightAt
            inFlight = null
            val p = peers[id]
            if (orphaned || p == null) {
                out += Action.Released(id, ms)
            } else {
                p.stalls++
                p.frame.clear()
                if (p.pending == null) p.pending = lastBuild
                out += Action.Stall(id, ms, p.stalls)
                if (p.stalls >= maxStalls) {
                    disconnect(id)
                    out += Action.Drop(id, "stall", ms)
                }
            }
        }
        for (p in peers.values.toList()) {
            if (!p.engaged && now - p.connectedAt > noSubscribeTimeoutMs) {
                disconnect(p.id)
                out += Action.Drop(p.id, "no_subscribe", now - p.connectedAt)
                continue
            }
            val silent = now - p.lastRxAt
            if (p.v2 && silent > keepaliveTimeoutMs) {
                disconnect(p.id)
                out += Action.Drop(p.id, "keepalive", silent)
            }
        }
        return out
    }
}
