package dev.motonavhud.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkSchedulerTest {
    private var now = 1_000L
    private val s = LinkScheduler(stallMs = 2000, maxStalls = 2, keepaliveTimeoutMs = 45_000)
    private fun json(q: Int, size: Int = 60) = ("{\"q\":$q,\"s\":\"" + "x".repeat(size) + "\"}").toByteArray()
    private fun build(q: Int, size: Int = 60): (Int) -> ByteArray? = { limit -> json(q, size).takeIf { it.size <= limit } }

    /** Gửi hết những gì đang chờ, xác nhận từng gói; trả danh sách gói đã ra. */
    private fun drain(): List<LinkScheduler.Out> {
        val out = ArrayList<LinkScheduler.Out>()
        while (true) {
            val o = s.next(now) ?: break
            out += o
            now += 10
            s.sent(o.peer, true, now)
        }
        return out
    }

    private fun v2Peer(id: String = "A", mtu: Int? = null) {
        s.connect(id, now)
        mtu?.let { s.mtu(id, it) }
        s.subscribe(id, LinkScheduler.Channel.DATA, true, now)
        s.control(id, FrameCodec.Control.Hello(2), now)
    }

    @Test fun v1PeerGetsOneJsonPerNotifyWithinMtuLimit() {
        s.connect("A", now)
        s.subscribe("A", LinkScheduler.Channel.NAV_V1, true, now)
        s.offer(build(1, 60))
        assertTrue(drain().isEmpty()) // MTU 23: 20 byte không đủ -> cảnh báo, không gửi
        assertEquals(20, s.warnings["A"])
        s.mtu("A", 185)
        s.offer(build(2, 60))
        val out = drain()
        assertEquals(1, out.size)
        assertEquals(LinkScheduler.Channel.NAV_V1, out[0].channel)
        assertArrayEquals(json(2, 60), out[0].bytes)
        assertTrue(s.warnings.isEmpty())
    }

    @Test fun v1PeerNeverDroppedForSilence() {
        s.connect("A", now)
        s.subscribe("A", LinkScheduler.Channel.NAV_V1, true, now)
        now += 60_000
        assertTrue(s.poll(now).isEmpty())
        assertEquals(1, s.subscriberCount)
    }

    @Test fun nothingOnDataBeforeHello() {
        s.connect("A", now)
        s.subscribe("A", LinkScheduler.Channel.DATA, true, now)
        s.offer(build(1))
        assertNull(s.next(now))
        s.control("A", FrameCodec.Control.Keepalive(1), now) // keepalive trước hello không được trả lời
        assertNull(s.next(now))
    }

    @Test fun helloAckThenChunkedFrameWith20ByteChunksBeforeMtu() {
        s.offer(build(1, 60))
        v2Peer()
        val out = drain()
        assertArrayEquals(FrameCodec.helloAck(23), out[0].bytes)
        assertTrue(out.all { it.channel == LinkScheduler.Channel.DATA && it.bytes.size <= 20 })
        assertEquals(FrameCodec.META, out[1].bytes[0])
        val payload = out.drop(2).fold(ByteArray(0)) { a, x -> a + x.bytes.copyOfRange(4, x.bytes.size) }
        assertArrayEquals(json(1, 60), payload)
    }

    @Test fun largePacketsAfterMtuChanged() {
        v2Peer(mtu = 247)
        s.offer(build(1, 150))
        val out = drain()
        assertArrayEquals(FrameCodec.helloAck(247), out[0].bytes)
        assertEquals(3, out.size) // ack + META + 1 chunk
        assertTrue(out[2].bytes.size > 20)
    }

    @Test fun v2FrameMayExceedV1MtuLimit() {
        v2Peer() // MTU 23 vẫn nhận được khung 180 byte (chia chunk)
        s.offer(build(1, 160))
        val out = drain()
        assertTrue(out.size > 5)
        assertTrue(s.warnings.isEmpty())
    }

    @Test fun oneNotificationInFlightAcrossPeers() {
        v2Peer("A"); v2Peer("B")
        s.offer(build(1))
        val first = s.next(now)!!
        assertNull(s.next(now))
        s.sent(first.peer, true, now + 5)
        assertNotNull(s.next(now))
    }

    @Test fun latestWinsWithoutAbortingStartedFrame() {
        v2Peer()
        drain() // hello ack
        s.offer(build(1))
        val meta = s.next(now)!!
        s.sent(meta.peer, true, now)
        s.offer(build(2)); s.offer(build(3)) // hai trạng thái mới trong lúc khung 1 đang gửi
        val rest = drain()
        val metas = rest.filter { it.bytes[0] == FrameCodec.META }
        assertEquals(1, metas.size) // khung 1 gửi nốt, rồi chỉ khung 3 (2 bị thay)
        val payload3 = rest.dropWhile { it.bytes[0] != FrameCodec.META }.drop(1).fold(ByteArray(0)) { a, x -> a + x.bytes.copyOfRange(4, x.bytes.size) }
        assertArrayEquals(json(3), payload3)
    }

    @Test fun ackOfLastFrameGivesRtt() {
        v2Peer()
        s.offer(build(1))
        drain()
        now += 100
        val id = s.peers["A"]!!.lastFrameId
        assertNull(s.control("A", FrameCodec.Control.Ack((id + 1) and 0xFF, 0), now))
        val rtt = s.control("A", FrameCodec.Control.Ack(id, 0), now)
        assertNotNull(rtt)
        assertTrue(rtt!! > 0)
        assertNull(s.control("A", FrameCodec.Control.Ack(id, 0), now)) // chỉ một lần
    }

    @Test fun stallRetriesWithNewestStateThenDropsOnlyThatPeer() {
        v2Peer("A"); v2Peer("B")
        drain()
        s.offer(build(1))
        val o = s.next(now)!!
        now += 2001
        val a1 = s.poll(now)
        assertEquals(listOf(LinkScheduler.Action.Stall(o.peer, 2001, 1)), a1)
        // thử lại: khung mới bắt đầu bằng META
        val retry = s.next(now)!!
        assertEquals(FrameCodec.META, retry.bytes[0])
        val stalled = if (retry.peer == o.peer) retry else { s.sent(retry.peer, true, now); s.next(now)!! }
        now += 2001
        val a2 = s.poll(now)
        assertTrue(a2.contains(LinkScheduler.Action.Drop(stalled.peer, "stall", 2001)))
        assertFalse(s.peers.containsKey(stalled.peer))
        assertEquals(1, s.peers.size) // peer kia còn nguyên
        assertNull(s.inFlight)
    }

    @Test fun successfulSendResetsStallCount() {
        v2Peer()
        s.offer(build(1))
        s.next(now); now += 2001; s.poll(now)
        val o = s.next(now)!!
        s.sent(o.peer, true, now)
        assertEquals(0, s.peers["A"]!!.stalls)
    }

    @Test fun silentV2PeerDroppedAfterKeepaliveTimeout() {
        v2Peer()
        now += 10_000
        s.control("A", FrameCodec.Control.Keepalive(1), now)
        now += 14_000
        assertTrue(s.poll(now).isEmpty())
        now += 26_000
        assertTrue(s.poll(now).isEmpty()) // 40 s im lặng vẫn sống
        now += 5_000
        assertTrue(s.poll(now).isEmpty()) // đúng 45 s
        now += 1
        assertEquals(listOf(LinkScheduler.Action.Drop("A", "keepalive", 45_001)), s.poll(now))
        assertTrue(s.peers.isEmpty())
    }

    @Test fun connectedPeerNotSubscribedIsDroppedAfter15s() {
        s.connect("A", now)
        now += 14_900
        assertTrue(s.poll(now).isEmpty())
        now += 200
        assertEquals(listOf(LinkScheduler.Action.Drop("A", "no_subscribe", 15_100)), s.poll(now))
        assertTrue(s.peers.isEmpty())
    }

    @Test fun subscribedPeerNotDroppedAsNoSubscribe() {
        s.connect("A", now)
        s.subscribe("A", LinkScheduler.Channel.DATA, true, now)
        now += 30_000
        assertTrue(s.poll(now).isEmpty())
    }

    @Test fun silentPeerWithFreshNotifyAcksIsDroppedAfterKeepaliveTimeout() {
        v2Peer()
        now += 44_900
        assertNotNull(s.next(now))
        s.sent("A", true, now) // stack vẫn ack notify nhưng không có CTRL write
        assertTrue(s.poll(now).isEmpty()) // 44,9 s
        now += 200
        assertEquals(listOf(LinkScheduler.Action.Drop("A", "keepalive", 45_100)), s.poll(now))
    }

    @Test fun anyCtrlWriteResetsKeepaliveTimer() {
        v2Peer()
        val writes = listOf(
            FrameCodec.Control.Keepalive(1),
            FrameCodec.Control.Ack(0, 0),
            FrameCodec.Control.WatchLog(1, listOf("x")),
        )
        for (c in writes) {
            now += 44_900
            assertTrue(s.poll(now).isEmpty())
            s.control("A", c, now)
        }
        now += 44_900
        assertTrue(s.poll(now).isEmpty())
    }

    @Test fun ctrlGapMaxTracksLongestGapAndResets() {
        v2Peer()
        now += 3_000
        s.control("A", FrameCodec.Control.Keepalive(1), now)
        now += 8_000
        s.control("A", FrameCodec.Control.Keepalive(2), now)
        now += 2_000
        assertEquals(8_000L to 2_000L, s.takeCtrlGaps(now))
        assertEquals(2_000L to 2_000L, s.takeCtrlGaps(now))
    }

    @Test fun keepaliveAckedBeforeFramePackets() {
        v2Peer()
        drain()
        s.offer(build(1))
        val meta = s.next(now)!!
        s.control("A", FrameCodec.Control.Keepalive(9), now)
        s.sent(meta.peer, true, now)
        assertArrayEquals(FrameCodec.keepaliveAck(9), s.next(now)!!.bytes)
    }

    @Test fun disconnectWhileInFlightReleasesOnTimeoutWithoutStall() {
        v2Peer()
        s.offer(build(1))
        s.next(now)
        s.disconnect("A")
        assertNull(s.sent("B", true, now))
        now += 2001
        assertEquals(listOf(LinkScheduler.Action.Released("A", 2001)), s.poll(now))
        assertNull(s.inFlight)
    }

    @Test fun rejectedNotifyDropsRestOfFrame() {
        v2Peer()
        drain()
        s.offer(build(1))
        val meta = s.next(now)!!
        s.rejected(meta.peer)
        assertNull(s.next(now))
        s.offer(build(2))
        assertEquals(FrameCodec.META, s.next(now)!!.bytes[0])
    }

    @Test fun staleFrameAndInvalidateSendNothing() {
        v2Peer()
        drain()
        s.offer { ByteArray(0) }
        assertNull(s.next(now))
        s.offer(build(1))
        s.invalidate()
        assertNull(s.next(now))
    }

    @Test fun subscribeGetsLatestSnapshotImmediately() {
        s.offer(build(4, 10))
        s.connect("A", now)
        s.mtu("A", 185)
        s.subscribe("A", LinkScheduler.Channel.NAV_V1, true, now)
        assertArrayEquals(json(4, 10), s.next(now)!!.bytes)
    }

    @Test fun defaultKeepaliveTimeoutIs45s() {
        val d = LinkScheduler()
        d.connect("A", now)
        d.subscribe("A", LinkScheduler.Channel.DATA, true, now)
        d.control("A", FrameCodec.Control.Hello(2), now)
        now += 45_000
        assertTrue(d.poll(now).isEmpty())
        now += 1
        assertEquals(listOf(LinkScheduler.Action.Drop("A", "keepalive", 45_001)), d.poll(now))
    }

    @Test fun mapPreemptedByNavAndCtrlDoesNotAbortMap() {
        v2Peer(mtu = 23) // packetSize 20 -> payload 16 bytes/chunk
        drain() // helloAck
        val mapBytes = ByteArray(160) { (it and 0xFF).toByte() } // 1 META + 10 CHUNK (> 4 packets remaining)
        s.offerMap(FrameCodec.KIND_VECTOR, mapBytes)
        val meta = s.next(now)!!
        assertEquals(FrameCodec.META, meta.bytes[0])
        assertEquals(FrameCodec.KIND_VECTOR.toByte(), meta.bytes[1])
        s.sent(meta.peer, true, now)

        // CTRL keepalive chen vào giữa khung MAP đang gửi nhưng KHÔNG hủy khung MAP
        s.control("A", FrameCodec.Control.Keepalive(7), now)
        val kaAck = s.next(now)!!
        assertArrayEquals(FrameCodec.keepaliveAck(7), kaAck.bytes)
        s.sent(kaAck.peer, true, now)
        val chunk0 = s.next(now)!!
        assertEquals(FrameCodec.CHUNK, chunk0.bytes[0])
        s.sent(chunk0.peer, true, now)

        // Khi còn > 4 gói và có NAV mới, khung MAP bị nhường chỗ ngay cho NAV
        s.offer(build(9, 10))
        val navMeta = s.next(now)!!
        assertEquals(FrameCodec.META, navMeta.bytes[0])
        assertEquals(FrameCodec.KIND_NAV.toByte(), navMeta.bytes[1])
        s.sent(navMeta.peer, true, now)
        val rest = drain()
        val navPayload = rest.fold(ByteArray(0)) { a, x -> a + x.bytes.copyOfRange(4, x.bytes.size) }
        assertArrayEquals(json(9, 10), navPayload)
    }

    @Test fun mapAlmostDoneFinishesBeforeNav() {
        v2Peer(mtu = 247) // 1 META + 1 CHUNK (<= 4 packets remaining sau META)
        drain()
        val mapBytes = ByteArray(100) { 1 }
        s.offerMap(FrameCodec.KIND_VECTOR, mapBytes)
        val meta = s.next(now)!!
        assertEquals(FrameCodec.KIND_VECTOR.toByte(), meta.bytes[1])
        s.sent(meta.peer, true, now)
        s.offer(build(5, 10))
        val chunk0 = s.next(now)!!
        assertEquals(FrameCodec.CHUNK, chunk0.bytes[0]) // hoàn tất nốt MAP trước khi gửi NAV
        s.sent(chunk0.peer, true, now)
        val navMeta = s.next(now)!!
        assertEquals(FrameCodec.KIND_NAV.toByte(), navMeta.bytes[1])
    }

    @Test fun dataDisableDoesNotMarkPeerEngaged() {
        s.connect("A", now)
        s.subscribe("A", LinkScheduler.Channel.DATA, false, now)
        now += 15_100
        assertEquals(listOf(LinkScheduler.Action.Drop("A", "no_subscribe", 15_100)), s.poll(now))
    }
}
