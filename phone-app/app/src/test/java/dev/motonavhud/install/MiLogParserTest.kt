package dev.motonavhud.install

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Dữ liệu tổng hợp, không phải log thật. */
class MiLogParserTest {
    private val k1 = "0123456789abcdef0123456789abcdef"
    private val k2 = "fedcba9876543210fedcba9876543210"
    private val mac = "AA:BB:CC:DD:EE:01"

    private fun zip(vararg entries: Pair<String, ByteArray>): ByteArrayInputStream {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { z ->
            for ((name, data) in entries) {
                z.putNextEntry(ZipEntry(name))
                z.write(data)
                z.closeEntry()
            }
        }
        return ByteArrayInputStream(bos.toByteArray())
    }

    private fun parse(vararg entries: Pair<String, String>) = MiLogParser.parse(zip(*entries.map { it.first to it.second.toByteArray() }.toTypedArray()))

    @Test
    fun jsonKeyWithMacDidModel() {
        val log = """12-11 10:00 device={"did":"123456789","mac":"$mac","model":"xiaomi.watch.p62","encryptKey":"$k1"}"""
        val c = parse("XiaomiFit.device.log" to log).single()
        assertEquals(k1, c.key.toHex())
        assertEquals(mac, c.mac)
        assertEquals("123456789", c.did)
        assertTrue(c.looksLikeWatch)
    }

    @Test
    fun escapedJsonAndLooseAndMacPairForms() {
        val escaped = """{\"mac\":\"$mac\",\"authKey\":\"$k1\"}"""
        val loose = "sync ok auth_key=$k2 done"
        val pair = "AA:BB:CC:DD:EE:02 | ${k1.uppercase()}"
        val cands = parse("a.txt" to escaped, "b" to loose, "c.log.1" to pair)
        assertEquals(3, cands.size)
        assertEquals(mac, cands[0].mac)
        assertNull(cands[1].mac)
        assertEquals(k2, cands[1].key.toHex())
        assertEquals("AA:BB:CC:DD:EE:02", cands[2].mac)
    }

    @Test
    fun rejectsPlaceholderKeysWrongLengthsAndBinaryEntries() {
        val bad = """"authKey":"00000000000000000000000000000000" "authKey":"FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF" "authKey":"${k1}ab" key=${k1.substring(2)}"""
        assertTrue(parse("x.log" to bad).isEmpty())
        assertTrue(parse("img.png" to "\"authKey\":\"$k1\"", "lib.so" to "key=$k1").isEmpty())
        assertTrue(parse("notes.log" to "nothing here").isEmpty())
    }

    @Test
    fun keySpanningBlockBoundaryIsFoundOnce() {
        val pad = "x".repeat(64 * 1024 - 20)
        val c = parse("big.log" to "$pad \"authKey\":\"$k1\" tail")
        assertEquals(1, c.size)
        assertEquals(k1, c[0].key.toHex())
    }

    @Test
    fun oversizedEntryIsCappedAndLaterEntriesStillScanned() {
        val big = ByteArray((MiLogParser.MAX_ENTRY_BYTES + 1024).toInt()) { 'a'.code.toByte() }
        // Khóa nằm sau giới hạn của entry lớn: không được đọc.
        val tail = "\"authKey\":\"$k2\"".toByteArray()
        val cands = MiLogParser.parse(zip("huge.log" to big + tail, "small.log" to "\"authKey\":\"$k1\"".toByteArray()))
        assertEquals(listOf(k1), cands.map { it.key.toHex() })
    }

    @Test
    fun selectorPrefersBondedMacAndLatest() {
        val log = """{"mac":"AA:BB:CC:DD:EE:09","encryptKey":"$k2"} ${"y".repeat(4000)} {"mac":"$mac","model":"Xiaomi Watch S5","encryptKey":"$k1"}"""
        val cands = parse("d.log" to log)
        val r = KeySelector.choose(cands, setOf(mac))
        assertTrue(r is KeySelector.Result.Chosen)
        assertEquals(k1, (r as KeySelector.Result.Chosen).key.toHex())
        assertEquals(mac, r.mac)

        assertTrue(KeySelector.choose(cands, setOf("11:22:33:44:55:66")) is KeySelector.Result.NeedDevice)
        assertTrue(KeySelector.choose(emptyList(), setOf(mac)) is KeySelector.Result.NoKey)
    }

    @Test
    fun forDeviceFallsBackToLatestUnboundKey() {
        val cands = parse("e.log" to "authKey=$k1 later authKey=$k2")
        val r = KeySelector.forDevice(cands, mac) as KeySelector.Result.Chosen
        assertEquals(k2, r.key.toHex())
        assertEquals(mac, r.mac)
        assertFalse(cands.any { it.mac != null })
    }

    @Test
    fun textEntryFilter() {
        assertTrue(MiLogParser.isTextEntry("log/XiaomiFit.device.log"))
        assertTrue(MiLogParser.isTextEntry("log/app.log.2"))
        assertTrue(MiLogParser.isTextEntry("x.bak1"))
        assertTrue(MiLogParser.isTextEntry("README"))
        assertFalse(MiLogParser.isTextEntry("a/b.db"))
        assertFalse(MiLogParser.isTextEntry("dir/"))
    }
}
