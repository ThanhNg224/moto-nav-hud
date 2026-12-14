package dev.motonavhud.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameCodecTest {
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    /** Vector dùng chung với watch-app/test/link-v2.test.js: đổi ở một bên phải đổi bên kia. */
    private val vectorJson = """{"v":1,"z":7,"q":1,"i":1,"a":0,"k":1,"m":3,"x":0,"d":180,"p":"MOTONAV1","s":"Nguyễn Văn Linh"}"""

    @Test fun crc32CheckValue() {
        assertEquals(0xCBF43926L, FrameCodec.crc32("123456789".toByteArray()))
    }

    @Test fun sharedVectorMatchesWatch() {
        val b = vectorJson.toByteArray(Charsets.UTF_8)
        assertEquals(97, b.size)
        assertEquals(0x9ca216daL, FrameCodec.crc32(b))
        val p = FrameCodec.encode(FrameCodec.KIND_NAV, 5, b, 20)
        assertEquals(8, p.size)
        assertEquals("0101056100000007001000da16a29c", hex(p[0]))
        assertEquals("020500007b2276223a312c227a223a372c227122", hex(p[1]))
        assertEquals("020506007d", hex(p[7]))
        assertTrue(p.all { it.size <= 20 })
    }

    @Test fun chunksReassembleToPayload() {
        val b = vectorJson.toByteArray(Charsets.UTF_8)
        for (size in listOf(5, 20, 64, 244)) {
            val p = FrameCodec.encode(FrameCodec.KIND_NAV, 300, b, size)
            assertEquals(44, p[0][2].toInt() and 0xFF) // frameId wrap 300 -> 44
            val joined = p.drop(1).fold(ByteArray(0)) { acc, x -> acc + x.copyOfRange(4, x.size) }
            assertEquals(vectorJson, String(joined, Charsets.UTF_8))
            assertTrue(p.drop(1).all { it.size <= size } && p[0].size == 15) // META luôn 15 byte (gói thật >= 20)
        }
    }

    @Test fun packetSizeIs20UntilMtuKnown() {
        assertEquals(20, FrameCodec.packetSize(247, false))
        assertEquals(244, FrameCodec.packetSize(247, true))
        assertEquals(20, FrameCodec.packetSize(23, true))
        assertEquals(512, FrameCodec.packetSize(600, true))
    }

    @Test fun parseControlPackets() {
        assertEquals(FrameCodec.Control.Hello(2), FrameCodec.parseControl(byteArrayOf(0x10, 2)))
        assertEquals(FrameCodec.Control.Keepalive(200), FrameCodec.parseControl(byteArrayOf(0x12, 200.toByte())))
        assertEquals(FrameCodec.Control.Ack(7, 1), FrameCodec.parseControl(byteArrayOf(0x14, 7, 1)))
        assertEquals(FrameCodec.Control.Command(2, -1), FrameCodec.parseControl(byteArrayOf(0x15, 2, -1)))
        assertEquals(
            FrameCodec.Control.WatchLog(9, listOf("12 a x=1", "30 b")),
            FrameCodec.parseControl(byteArrayOf(0x16, 9) + "12 a x=1\n\n30 b\n".toByteArray()),
        )
        assertNull(FrameCodec.parseControl(byteArrayOf(0x16)))
        assertNull(FrameCodec.parseControl(null))
        assertNull(FrameCodec.parseControl(ByteArray(0)))
        assertNull(FrameCodec.parseControl(byteArrayOf(0x10)))
        assertNull(FrameCodec.parseControl(byteArrayOf(0x14, 1)))
        assertNull(FrameCodec.parseControl(byteArrayOf(0x01, 1, 2, 3)))
        assertEquals("11020f00", hex(FrameCodec.helloAck(15 + 0)))
        assertEquals("1305", hex(FrameCodec.keepaliveAck(5)))
    }
}
