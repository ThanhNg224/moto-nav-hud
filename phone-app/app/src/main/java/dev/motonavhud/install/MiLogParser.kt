package dev.motonavhud.install

import java.io.InputStream
import java.util.Locale
import java.util.zip.ZipInputStream

/** Một khóa tìm thấy trong log, kèm MAC/did/model gần nhất nếu có. [order] lớn hơn = xuất hiện muộn hơn. */
class KeyCandidate(val key: ByteArray, val mac: String?, val did: String?, val model: String?, val order: Int) {
    /** Model hoặc tên gợi ý Xiaomi Watch S3/S4/S5 (spec 9: p62/o62/n62, "watch s5/s4/s3"). */
    val looksLikeWatch: Boolean get() = model?.let { MiLogParser.WATCH_HINT.containsMatchIn(it) } == true
}

/**
 * Đọc file zip log Mi Fitness theo luồng (không giải nén ra đĩa), có giới hạn kích thước, để tìm khóa ghép 16 byte (spec 9).
 * Không bao giờ log nội dung hay khóa.
 */
object MiLogParser {
    /** Mỗi entry chỉ quét tối đa chừng này byte; phần dư bỏ qua. */
    const val MAX_ENTRY_BYTES = 32L * 1024 * 1024
    /** Tổng số byte đã giải nén được quét trên cả file. */
    const val MAX_TOTAL_BYTES = 192L * 1024 * 1024
    const val MAX_ENTRIES = 4096
    private const val BLOCK = 64 * 1024
    /** Khối kế tiếp mang theo phần đuôi khối trước để không cắt đôi một mẫu. */
    private const val OVERLAP = 512
    /** Khoảng cách tối đa (ký tự) để gắn MAC/did/model vào một khóa. */
    private const val NEAR = 1500

    private val SKIP_EXT = setOf("png", "jpg", "jpeg", "webp", "bin", "so", "db")
    internal val WATCH_HINT = Regex("(?i)p62|o62|n62|watch\\s*s[345]")

    private const val HEX32 = "([0-9a-fA-F]{32})(?![0-9a-fA-F])"
    private const val MAC = "([0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5})"
    private const val Q = "\\\\?\""

    // spec 9: tên khóa kiểu JSON (cả dạng escape). Bỏ "token" (dạng công khai) vì quá chung, dễ bắt nhầm token đám mây.
    private val KEY_JSON = Regex("$Q(?:encryptKey|authKey|auth_key|secretKey|encrypt_key|huamiAuthKey)$Q\\s*:\\s*$Q$HEX32$Q")
    private val KEY_LOOSE = Regex("(?<![A-Za-z0-9_])(?:encryptKey|authKey|auth_key|key)\\s*[=:]\\s*$HEX32")
    private val MAC_KEY = Regex("$MAC(?![0-9A-Fa-f:])\\s*[,;|=:\\s]\\s*$HEX32")
    private val MAC_ANY = Regex("(?i)(?:${Q}mac$Q\\s*:\\s*$Q|(?<![A-Za-z0-9_])mac\\s*[=:]\\s*)$MAC")
    private val DID = Regex("${Q}did$Q\\s*:\\s*(?:$Q)?(\\d{4,24})(?!\\d)")
    private val MODEL = Regex("$Q(?:model|name)$Q\\s*:\\s*$Q([^\"\\\\]{1,64})")

    fun isTextEntry(name: String): Boolean {
        val base = name.substringAfterLast('/').lowercase(Locale.ROOT)
        if (base.isEmpty()) return false
        val ext = base.substringAfterLast('.', "")
        if (ext in SKIP_EXT) return false
        return ext.isEmpty() || ext == "log" || ext == "txt" || ext == "json" || ".log." in base || ".bak" in base
    }

    /** Ứng viên, mỗi cặp (khóa, MAC) một lần, giữ lần xuất hiện cuối. */
    fun parse(input: InputStream): List<KeyCandidate> {
        val found = LinkedHashMap<String, KeyCandidate>()
        var order = 0
        var total = 0L
        var entries = 0
        ZipInputStream(input).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                if (++entries > MAX_ENTRIES) break
                if (e.isDirectory || !isTextEntry(e.name)) continue
                var entryBytes = 0L
                val buf = ByteArray(BLOCK)
                var carry = ""
                // Vị trí (tính trong entry) các khóa đã nhận, để phần chồng lấn không bị đếm hai lần.
                val seen = HashSet<Long>()
                while (entryBytes < MAX_ENTRY_BYTES && total < MAX_TOTAL_BYTES) {
                    val n = z.read(buf, 0, minOf(BLOCK.toLong(), MAX_ENTRY_BYTES - entryBytes, MAX_TOTAL_BYTES - total).toInt())
                    if (n < 0) break
                    entryBytes += n
                    total += n
                    // ISO-8859-1: mỗi byte một ký tự, không lỗi giải mã; các mẫu cần tìm đều là ASCII.
                    val text = carry + String(buf, 0, n, Charsets.ISO_8859_1)
                    val base = entryBytes - text.length
                    for ((pos, c) in scan(text)) {
                        if (!seen.add(base + pos)) continue
                        order++
                        val id = c.key.toHex() + "|" + (c.mac ?: "")
                        found.remove(id)
                        found[id] = KeyCandidate(c.key, c.mac, c.did, c.model, order)
                    }
                    carry = text.takeLast(OVERLAP)
                }
                if (total >= MAX_TOTAL_BYTES) break
            }
        }
        return found.values.toList()
    }

    private class Hit(val key: ByteArray, val mac: String?, val did: String?, val model: String?)

    /** Các khóa trong [text], kèm vị trí bắt đầu của khóa. */
    private fun scan(text: String): List<Pair<Int, Hit>> {
        val keys = ArrayList<Pair<Int, Hit>>()
        fun near(r: Regex, pos: Int): String? = r.findAll(text)
            .filter { kotlin.math.abs(it.range.first - pos) <= NEAR }
            .minByOrNull { kotlin.math.abs(it.range.first - pos) }?.groupValues?.get(1)

        for (m in MAC_KEY.findAll(text)) {
            val keyStart = m.groups[2]!!.range.first
            val k = validKey(m.groupValues[2]) ?: continue
            keys += keyStart to Hit(k, m.groupValues[1].uppercase(Locale.ROOT), near(DID, keyStart), near(MODEL, keyStart))
        }
        for (r in listOf(KEY_JSON, KEY_LOOSE)) {
            for (m in r.findAll(text)) {
                val keyStart = m.groups[1]!!.range.first
                if (keys.any { it.first == keyStart }) continue
                val k = validKey(m.groupValues[1]) ?: continue
                keys += keyStart to Hit(k, near(MAC_ANY, keyStart)?.uppercase(Locale.ROOT), near(DID, keyStart), near(MODEL, keyStart))
            }
        }
        return keys.sortedBy { it.first }
    }

    private fun validKey(hex: String): ByteArray? {
        if (hex.all { it == '0' } || hex.all { it == 'f' || it == 'F' }) return null
        return hexToBytes(hex)
    }
}

/** Chọn khóa cho đồng hồ đã ghép. */
object KeySelector {
    sealed class Result {
        class Chosen(val key: ByteArray, val mac: String, val did: String?) : Result()
        /** Không tự xác định được: người dùng chọn đồng hồ trong [bonded]. */
        object NeedDevice : Result()
        object NoKey : Result()
    }

    /** [bonded] là MAC (in hoa) các thiết bị đã ghép trên điện thoại. */
    fun choose(cands: List<KeyCandidate>, bonded: Collection<String>): Result {
        if (cands.isEmpty()) return Result.NoKey
        val withBonded = cands.filter { it.mac != null && it.mac in bonded }
        val best = withBonded.maxWithOrNull(compareBy({ it.looksLikeWatch }, { it.order }))
        if (best != null) return Result.Chosen(best.key, best.mac!!, best.did)
        return Result.NeedDevice
    }

    /** Sau khi người dùng chọn [mac]: khóa gắn với MAC đó, nếu không có thì khóa cuối (ưu tiên khóa gợi ý đồng hồ). */
    fun forDevice(cands: List<KeyCandidate>, mac: String): Result {
        val m = cands.filter { it.mac == mac }.maxByOrNull { it.order }
            ?: cands.filter { it.mac == null }.maxWithOrNull(compareBy({ it.looksLikeWatch }, { it.order }))
            ?: return Result.NoKey
        return Result.Chosen(m.key, mac, m.did)
    }
}
