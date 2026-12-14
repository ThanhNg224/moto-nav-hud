package dev.motonavhud.install

import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream

/** Gói .rpk đã đọc: byte, manifest và MD5 cả file (spec 6). */
class Rpk(val bytes: ByteArray, val pkg: String, val versionCode: Long, val versionName: String?) {
    val md5: ByteArray by lazy { Checksums.md5(bytes) }

    companion object {
        const val MAX_SIZE = 10 * 1024 * 1024
        private const val MAX_MANIFEST = 256 * 1024

        fun parse(bytes: ByteArray): Rpk {
            if (bytes.size < 4 || bytes[0] != 'P'.code.toByte() || bytes[1] != 'K'.code.toByte()) throw WatchException(FailKind.BAD_RPK, "not a zip")
            if (bytes.size > MAX_SIZE) throw WatchException(FailKind.BAD_RPK, "rpk larger than 10 MiB")
            ZipInputStream(ByteArrayInputStream(bytes)).use { z ->
                while (true) {
                    val e = z.nextEntry ?: break
                    if (e.name != "manifest.json") continue
                    val text = readCapped(z, MAX_MANIFEST) ?: throw WatchException(FailKind.BAD_RPK, "manifest too large")
                    val j = try { JSONObject(text.toString(Charsets.UTF_8)) } catch (ex: Exception) { throw WatchException(FailKind.BAD_RPK, "manifest not JSON", ex) }
                    val pkg = j.optString("package").takeIf { it.isNotBlank() } ?: throw WatchException(FailKind.BAD_RPK, "manifest has no package")
                    val vc = j.optLong("versionCode", -1)
                    if (vc < 0) throw WatchException(FailKind.BAD_RPK, "manifest has no versionCode")
                    return Rpk(bytes, pkg, vc, j.optString("versionName").takeIf { it.isNotBlank() })
                }
            }
            throw WatchException(FailKind.BAD_RPK, "no manifest.json")
        }

        private fun readCapped(z: ZipInputStream, cap: Int): ByteArray? {
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (true) {
                val n = z.read(buf)
                if (n < 0) return out.toByteArray()
                out.write(buf, 0, n)
                if (out.size() > cap) return null
            }
        }
    }
}

class InstalledApp(val pkg: String, val versionCode: Long, val name: String?, val signature: ByteArray?)

/** Payload mass và cắt chunk (spec 6.1). Thuần, để test. */
object MassChunker {
    const val DATA_TYPE_RPK = 64

    fun sliceSize(fromWatch: Int, maxFrame: Int): Int = fromWatch.coerceIn(64, (maxFrame - 2).coerceIn(256, 64500))

    fun payload(file: ByteArray, md5: ByteArray, offset: Int, dataType: Int = DATA_TYPE_RPK): ByteArray {
        val rest = file.size - offset
        val head = byteArrayOf(0, dataType.toByte()) + md5 + le32(rest.toLong())
        val body = head + file.copyOfRange(offset, file.size)
        return body + le32(Checksums.crc32(body))
    }

    fun chunks(payload: ByteArray, slice: Int): List<ByteArray> {
        val per = slice - 4
        val total = (payload.size + per - 1) / per
        if (total > 0xFFFF) throw WatchException(FailKind.BAD_RPK, "too many chunks for slice $slice")
        return List(total) { i ->
            val from = i * per
            le16(total) + le16(i + 1) + payload.copyOfRange(from, minOf(payload.size, from + per))
        }
    }
}

/** Cài / liệt kê / gỡ app trên một phiên đã xác thực (spec 6, 7). */
class RpkInstaller(private val s: WatchSession, private val timing: Timing = Timing(), private val log: (String) -> Unit = {}) {
    companion object {
        /**
         * spec 6.1 khuyến nghị: bắt đầu bằng cửa sổ đồng hồ quảng bá (khóa 3), không quá 32, chưa nới rộng khi chưa có capture.
         * Chọn trần 8 để thận trọng hơn cho lần chạy đầu (khớp thí nghiệm E8); chỉnh sau khi đo.
         */
        const val MAX_CHUNK_WINDOW = 8
        const val UNINSTALL_TIMEOUT_MS = 10_000L
    }

    fun list(): List<InstalledApp> {
        val r = s.request(s.command(20, 0), 20, 0)
        if (r.status != 0L) throw WatchException(FailKind.PROTOCOL, "list failed (status ${r.status})")
        return r.msg.msg(22)?.msg(1)?.repeatedMsg(1).orEmpty().map {
            InstalledApp(it.string(1).orEmpty(), it.varint(3) ?: -1, it.string(5), it.bytes(2))
        }
    }

    fun uninstall(pkg: String, signature: ByteArray?) {
        val cmd = s.command(20, 3) {
            msg(22, PbWriter().msg(5, PbWriter().string(1, pkg).apply { if (signature != null) bytes(2, signature) }))
        }
        val r = s.request(cmd, 20, 3, UNINSTALL_TIMEOUT_MS)
        if (r.status != 0L) throw WatchException(FailKind.UNINSTALL_FAILED, "uninstall refused (status ${r.status})")
    }

    /** R1-R5. [progress] nhận (byte đã ACK, tổng byte cần gửi). Không xác nhận cài; gọi [verify] sau đó. */
    fun transfer(rpk: Rpk, progress: (Long, Long) -> Unit) {
        val size = rpk.bytes.size.toLong()
        val r2 = s.request(
            s.command(20, 1) { msg(22, PbWriter().msg(2, PbWriter().string(1, rpk.pkg).varint(2, rpk.versionCode).varint(3, size))) },
            20, 1,
        )
        if (r2.status != 0L) throw WatchException(FailKind.INSTALL_REJECTED, "prepare refused (status ${r2.status})")
        // spec UNKNOWN: khi status 100 = 0 mà thiếu trường 22.3 thì coi như status 0.
        val prep = r2.msg.msg(22)?.msg(3)
        when (val st = prep?.varint(1) ?: 0L) {
            0L -> Unit
            1L -> throw WatchException(FailKind.INSTALL_BUSY, "watch storage full or busy")
            2L -> throw WatchException(FailKind.INSTALL_INCOMPATIBLE, "incompatible package or version")
            else -> throw WatchException(FailKind.INSTALL_REJECTED, "prepare status $st")
        }
        val sliceR2 = (prep?.varint(2) ?: 0L).toInt()

        val r4 = s.request(
            s.command(22, 0) { msg(24, PbWriter().msg(1, PbWriter().varint(1, MassChunker.DATA_TYPE_RPK.toLong()).bytes(2, rpk.md5).varint(3, size))) },
            22, 0,
        )
        val sliceFromWatch: Int
        val offset: Int
        if (r4.status == 1L) {
            // spec UNKNOWN (13.5): ý nghĩa status 1; mẫu đi tiếp từ offset 0 với slice của R2.
            sliceFromWatch = sliceR2
            offset = 0
        } else {
            val mass = r4.msg.msg(24)?.msg(2)
            if (r4.status != 0L || mass == null || (mass.varint(2) ?: 0L) != 0L) {
                throw WatchException(FailKind.INSTALL_REJECTED, "mass transfer refused (status ${r4.status}/${mass?.varint(2)})")
            }
            val s5 = (mass.varint(5) ?: 0L).toInt()
            sliceFromWatch = if (s5 > 0) s5 else if (sliceR2 > 0) sliceR2 else 4096
            offset = (mass.varint(4) ?: 0L).coerceIn(0L, size).toInt()
            log("mass ok, compressMode=${mass.varint(3)} resume=$offset")
        }
        if (offset >= size) {
            progress(size, size)
            return
        }
        val slice = MassChunker.sliceSize(sliceFromWatch, s.maxFrame)
        val payload = MassChunker.payload(rpk.bytes, rpk.md5, offset)
        val chunks = MassChunker.chunks(payload, slice)
        val window = minOf(s.watchWindow, MAX_CHUNK_WINDOW)
        log("sending ${chunks.size} chunks, slice=$slice window=$window offset=$offset")
        val per = (slice - 4).toLong()
        progress(offset.toLong(), size)
        s.sendChunks(chunks, window) { acked -> progress(minOf(size, offset + acked * per), size) }
    }

    /** Liệt kê lại tới khi thấy [rpk] đúng versionCode (spec R7; không có thông báo cài xong). */
    fun verify(rpk: Rpk): InstalledApp {
        var last: InstalledApp? = null
        repeat(timing.verifyAttempts) { i ->
            if (i > 0) s.idle(timing.verifyDelayMs)
            last = list().firstOrNull { it.pkg == rpk.pkg }
            log("verify ${i + 1}/${timing.verifyAttempts} want=${rpk.versionCode} got=${last?.versionCode ?: "absent"}")
            if (last?.versionCode == rpk.versionCode) return last!!
        }
        throw WatchException(FailKind.VERIFY_FAILED, if (last == null) "package not listed after transfer" else "watch reports versionCode ${last!!.versionCode}")
    }
}
