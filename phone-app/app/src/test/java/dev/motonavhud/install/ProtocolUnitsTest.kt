package dev.motonavhud.install

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolUnitsTest {
    private val check = "123456789".toByteArray()

    @Test
    fun crcVectors() {
        assertEquals(0xBB3D, Checksums.crc16Arc(check))
        assertEquals(0xCBF43926L, Checksums.crc32(check))
        assertEquals("e10adc3949ba59abbe56e057f20f883e", Checksums.md5("123456".toByteArray()).toHex())
    }

    @Test
    fun v1ProbeAndSessionConfigMatchSpecBytes() {
        assertEquals("badcfe00c003000001 00ef".replace(" ", ""), Frames.V1_PROBE.toHex())
        assertEquals("01010300010000020200 00fc0302002000040200 1027".replace(" ", ""), Frames.SESSION_START.toHex())
    }

    @Test
    fun v2HeaderLayout() {
        val f = Frames.data(7, Frames.CH_COMMAND, Frames.OP_ENCRYPTED, byteArrayOf(0x10, 0x20))
        assertEquals(0xA5, f.u8(0)); assertEquals(0xA5, f.u8(1))
        assertEquals(3, f.u8(2)); assertEquals(7, f.u8(3)); assertEquals(4, f.le16(4))
        assertEquals(Checksums.crc16Arc(byteArrayOf(1, 2, 0x10, 0x20)), f.le16(6))
        assertEquals("a5a5010500000000", Frames.v2(Frames.TYPE_ACK, 5).toHex())
    }

    @Test
    fun decoderHandlesSplitCoalescedGarbageAndBadCrc() {
        val d = FrameDecoder(expectV1 = true)
        val v1Reply = hexToBytes("badcfe0000040000010002ef")
        val a = Frames.data(1, 1, 1, byteArrayOf(1, 2, 3))
        val bad = Frames.data(2, 1, 1, byteArrayOf(9, 9)).also { it[9] = 0 } // CRC sai
        val b = Frames.v2(Frames.TYPE_ACK, 9)
        val stream = byteArrayOf(0x00, 0x13) + v1Reply + a + byteArrayOf(0x77) + bad + b
        // Cho ăn từng byte: khung bị cắt bất kỳ.
        val out = ArrayList<Frame>()
        for (x in stream) {
            d.feed(byteArrayOf(x))
            while (true) out += d.next() ?: break
        }
        assertEquals(3, out.size)
        val v1 = out[0] as Frame.V1
        assertEquals(0, v1.channel)
        assertEquals(2, v1.payload[0].toInt())
        assertEquals(1, (out[1] as Frame.V2).seq)
        assertArrayEquals(byteArrayOf(1, 1, 1, 2, 3), (out[1] as Frame.V2).payload)
        assertEquals(Frames.TYPE_ACK, (out[2] as Frame.V2).type)

        // Dính nhau trong một lần đọc.
        val d2 = FrameDecoder(expectV1 = false)
        d2.feed(a + b)
        assertEquals(1, (d2.next() as Frame.V2).seq)
        assertEquals(9, (d2.next() as Frame.V2).seq)
        assertNull(d2.next())
    }

    @Test
    fun protobufRoundTrip() {
        val b = PbWriter().varint(1, 20).varint(2, 0).varint(100, 300).msg(22, PbWriter().string(1, "dev.x").bytes(2, byteArrayOf(1, 2))).fixed32(5, 0x42080000).build()
        // tag trường 100 kiểu varint = 0x320 -> A0 06
        assertTrue(b.toHex().contains("a006ac02"))
        val m = PbMsg.parse(b)
        assertEquals(20L, m.varint(1)); assertEquals(0L, m.varint(2)); assertEquals(300L, m.varint(100))
        assertEquals("dev.x", m.msg(22)!!.string(1))
        assertEquals(0x42080000L, m.varint(5))
    }

    @Test
    fun sliceClampAndChunking() {
        assertEquals(64, MassChunker.sliceSize(10, 64512))
        assertEquals(4096, MassChunker.sliceSize(4096, 64512))
        assertEquals(64500, MassChunker.sliceSize(70000, 65535))
        assertEquals(256, MassChunker.sliceSize(1000, 100))

        val file = ByteArray(1000) { it.toByte() }
        val md5 = Checksums.md5(file)
        val p = MassChunker.payload(file, md5, 100)
        assertEquals(0, p.u8(0)); assertEquals(64, p.u8(1))
        assertArrayEquals(md5, p.copyOfRange(2, 18))
        assertEquals(900L, p.le32(18))
        assertArrayEquals(file.copyOfRange(100, 1000), p.copyOfRange(22, 922))
        assertEquals(Checksums.crc32(p, 0, 922), p.le32(922))

        val chunks = MassChunker.chunks(p, 260)
        val per = 256
        assertEquals((p.size + per - 1) / per, chunks.size)
        chunks.forEachIndexed { i, c ->
            assertEquals(chunks.size, c.le16(0))
            assertEquals(i + 1, c.le16(2))
        }
        assertArrayEquals(p, chunks.map { it.copyOfRange(4, it.size) }.reduce { x, y -> x + y })
    }

    @Test
    fun rpkRejectsNonZip() {
        try {
            Rpk.parse("hello".toByteArray())
            throw AssertionError()
        } catch (e: WatchException) {
            assertEquals(FailKind.BAD_RPK, e.kind)
        }
    }
}
