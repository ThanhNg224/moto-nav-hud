package dev.motonavhud.install

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Random
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class InstallFlowTest {
    private val key = hexToBytes("00112233445566778899aabbccddeeff")
    private val fast = Timing(stepMs = 3_000, controlAckMs = 300, controlRetries = 2, chunkAckMs = 300, chunkRetries = 4, transferIdleMs = 3_000, verifyAttempts = 3, verifyDelayMs = 20)
    private val device = DeviceInfo(34, "Pixel Test")

    private fun rpk(version: Long = 12, fillerBytes: Int = 20_000): Rpk {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { z ->
            z.putNextEntry(ZipEntry("manifest.json"))
            z.write("""{"package":"dev.motonavhud.app","name":"MotoNav","versionName":"0.5.0","versionCode":$version}""".toByteArray())
            z.closeEntry()
            z.setLevel(0)
            z.putNextEntry(ZipEntry("pages/index/index.js"))
            z.write(ByteArray(fillerBytes).also { Random(7).nextBytes(it) })
            z.closeEntry()
        }
        return Rpk.parse(bos.toByteArray())
    }

    private fun flow(w: FakeWatch, k: ByteArray = key) = InstallFlow(object : LinkOpener { override fun open() = w }, k, device, fast, connectRetryDelayMs = 10)

    /** Mỗi lần open() tạo một FakeWatch mới dùng chung danh sách app; [configure] nhận (số lần mở 1-based, đồng hồ). */
    private class Reopener(val key: ByteArray, val shared: LinkedHashMap<String, Long> = LinkedHashMap(), val configure: (Int, FakeWatch) -> Unit) : LinkOpener {
        val watches = ArrayList<FakeWatch>()
        override fun open(): RfcommLink {
            val w = FakeWatch(key).also { it.installed = shared; configure(watches.size + 1, it) }
            watches += w
            return w
        }
    }

    private fun flow(o: LinkOpener) = InstallFlow(o, key, device, fast, connectRetryDelayMs = 10)

    private val noop = object : FlowListener {}

    private fun expectFail(kind: FailKind, block: () -> Unit) {
        try {
            block()
            fail("expected $kind")
        } catch (e: WatchException) {
            assertEquals(e.message, kind, e.kind)
        }
    }

    @Test
    fun installSuccessAndVerify() {
        val w = FakeWatch(key)
        val r = rpk()
        val progress = ArrayList<Long>()
        val out = flow(w).install(r, object : FlowListener {
            override fun progress(done: Long, total: Long) { progress += done }
        })
        assertTrue(out is Outcome.Installed)
        assertEquals(12L, (out as Outcome.Installed).versionCode)
        assertEquals(12L, w.installed["dev.motonavhud.app"])
        assertArrayEquals(r.md5, w.declaredMd5)
        assertTrue(w.chunksAccepted > 10)
        assertEquals(r.bytes.size.toLong(), progress.last())
        // DeviceInfo trong A3 giải mã được bằng CCM và đúng trường.
        assertEquals("Pixel Test", w.deviceInfo!!.string(3))
        assertEquals(34f, java.lang.Float.intBitsToFloat(w.deviceInfo!!.varint(2)!!.toInt()), 0f)
        assertEquals("VN", w.deviceInfo!!.string(5))
        assertTrue(w.closed)
    }

    @Test
    fun installWaitsForBackgroundInstallInList() {
        val w = FakeWatch(key).apply { listLag = 2 }
        assertTrue(flow(w).install(rpk(), noop) is Outcome.Installed)
    }

    @Test
    fun upToDateSkipsTransfer() {
        val w = FakeWatch(key).apply { installed["dev.motonavhud.app"] = 12 }
        val out = flow(w).install(rpk(), noop)
        assertTrue(out is Outcome.UpToDate)
        assertFalse(w.commands.contains("20/1"))
    }

    @Test
    fun nackTriggersRetransmitAndCompletes() {
        val w = FakeWatch(key).apply { nackChunkOnce = 3 }
        assertTrue(flow(w).install(rpk(), noop) is Outcome.Installed)
        assertTrue(w.retransmitsSeen > 0)
    }

    @Test
    fun ackTimeoutTriggersRetransmitAndCompletes() {
        val w = FakeWatch(key).apply { dropChunkOnce = 5 }
        assertTrue(flow(w).install(rpk(), noop) is Outcome.Installed)
    }

    @Test
    fun resumeSendsOnlyRemainder() {
        val r = rpk()
        val w = FakeWatch(key).apply {
            resumeOffset = 8_000
            storedPrefix = r.bytes.copyOf(8_000)
        }
        assertTrue(flow(w).install(r, noop) is Outcome.Installed)
        val full = FakeWatch(key)
        flow(full).install(r, noop)
        assertTrue(w.chunksAccepted < full.chunksAccepted)
    }

    @Test
    fun md5MismatchOnWatchIsReportedAsVerifyFailure() {
        val r = rpk()
        val w = FakeWatch(key).apply {
            resumeOffset = 8_000
            storedPrefix = ByteArray(8_000) // phần đầu cũ trên đồng hồ khác file -> MD5 sai, đồng hồ không cài
        }
        expectFail(FailKind.VERIFY_FAILED) { flow(w).install(r, noop) }
        assertFalse(w.installed.containsKey("dev.motonavhud.app"))
    }

    @Test
    fun wrongKeyFailsBeforeSendingProof() {
        val w = FakeWatch(key)
        expectFail(FailKind.AUTH_FAILED) { flow(w, hexToBytes("ffeeddccbbaa99887766554433221100")).install(rpk(), noop) }
        assertFalse(w.a3Received)
    }

    @Test
    fun watchRejectsAuth() {
        val w = FakeWatch(key).apply { rejectAuth = true }
        expectFail(FailKind.AUTH_REJECTED) { flow(w).install(rpk(), noop) }
    }

    @Test
    fun disconnectMidTransferIsLinkLost() {
        val w = FakeWatch(key).apply { disconnectAfterChunks = 4 }
        expectFail(FailKind.LINK_LOST) { flow(w).install(rpk(), noop) }
    }

    @Test
    fun prepareStatusMapsToBusy() {
        val w = FakeWatch(key).apply { prepareStatus = 1 }
        expectFail(FailKind.INSTALL_BUSY) { flow(w).install(rpk(), noop) }
    }

    @Test
    fun silentWatchTimesOut() {
        val silent = object : RfcommLink {
            private val q = java.util.concurrent.LinkedBlockingQueue<Int>()
            override fun read(buf: ByteArray): Int = q.take()
            override fun write(data: ByteArray) {}
            override fun close() { q.put(-1) }
        }
        val t = fast.copy(stepMs = 200)
        expectFail(FailKind.TIMEOUT) { InstallFlow(object : LinkOpener { override fun open() = silent }, key, device, t).install(rpk(), noop) }
    }

    @Test
    fun cancelDuringTransfer() {
        val w = FakeWatch(key).apply { sliceLen = 64 }
        lateinit var f: InstallFlow
        f = flow(w)
        expectFail(FailKind.CANCELLED) {
            f.install(rpk(), object : FlowListener {
                override fun progress(done: Long, total: Long) { if (done > 2_000) f.cancel() }
            })
        }
    }

    @Test
    fun uninstallRemovesPackage() {
        val w = FakeWatch(key).apply { installed["dev.motonavhud.app"] = 11 }
        assertTrue(flow(w).uninstall("dev.motonavhud.app", noop) is Outcome.Uninstalled)
        assertTrue(w.installed.isEmpty())
        assertTrue(flow(FakeWatch(key)).uninstall("dev.motonavhud.app", noop) is Outcome.NotInstalled)
    }

    @Test
    fun smallWatchWindowIsRespected() {
        val w = FakeWatch(key).apply { window = 1 }
        assertTrue(flow(w).install(rpk(fillerBytes = 5_000), noop) is Outcome.Installed)
    }

    @Test
    fun linkDropDuringVerifyReconnectsAndSucceeds() {
        val o = Reopener(key) { n, w -> if (n == 1) w.dropOnList = 2 } // lần liệt kê 1 = CHECKING, 2 = verify đầu
        val out = flow(o).install(rpk(), noop)
        assertEquals(12L, (out as Outcome.Installed).versionCode)
        assertEquals(2, o.watches.size)
        assertEquals(0, o.watches[1].chunksAccepted)
        assertFalse(o.watches[1].commands.contains("20/1"))
        assertTrue(o.watches.all { it.closed })
    }

    @Test
    fun persistentLinkDropAfterTransferFailsVerifyWithoutResending() {
        val logs = ArrayList<String>()
        val o = Reopener(key) { n, w -> w.dropOnList = if (n == 1) 2 else 1 }
        val f = InstallFlow(o, key, device, fast, log = { logs += it }, connectRetryDelayMs = 10)
        expectFail(FailKind.VERIFY_FAILED) { f.install(rpk(), noop) }
        assertEquals(1 + fast.verifyAttempts, o.watches.size)
        assertTrue(o.watches.drop(1).all { it.chunksAccepted == 0 && !it.commands.contains("20/1") })
        assertTrue(logs.contains("verify-reconnect 1/3") && logs.contains("verify-reconnect 3/3"))
    }

    @Test
    fun firstConnectRetriesAfterConnectFailures() {
        var opens = 0
        val w = FakeWatch(key)
        val o = object : LinkOpener {
            override fun open(): RfcommLink {
                if (++opens <= 2) throw WatchException(FailKind.CONNECT_FAILED, "read ret -1")
                return w
            }
        }
        assertTrue(flow(o).install(rpk(), noop) is Outcome.Installed)
        assertEquals(3, opens)
    }

    @Test
    fun firstConnectGivesUpAfterThreeAttempts() {
        var opens = 0
        val o = object : LinkOpener {
            override fun open(): RfcommLink { opens++; throw WatchException(FailKind.CONNECT_FAILED, "read ret -1") }
        }
        expectFail(FailKind.CONNECT_FAILED) { flow(o).install(rpk(), noop) }
        assertEquals(3, opens)
    }
}
