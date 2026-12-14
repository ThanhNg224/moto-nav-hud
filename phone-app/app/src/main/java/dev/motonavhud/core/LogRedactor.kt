package dev.motonavhud.core

/**
 * Lọc log chẩn đoán trước khi chia sẻ (thuần, không Android). Bỏ: khóa/dữ liệu xác thực, địa chỉ MAC (chỉ giữ 2 octet cuối),
 * nội dung thông báo và tên đường. Log của MotoNav vốn không ghi các thứ này; bộ lọc là lớp bảo vệ thứ hai.
 */
object LogRedactor {
    private const val MASK = "<redacted>"

    private val mac = Regex("(?<![0-9A-Fa-f])(?:[0-9A-Fa-f]{2}[:-]){4}([0-9A-Fa-f]{2}[:-][0-9A-Fa-f]{2})(?![0-9A-Fa-f])")
    private val longHex = Regex("(?<![0-9A-Fa-f])[0-9A-Fa-f]{24,}(?![0-9A-Fa-f])")

    // Trường JSON chứa chữ tự do hoặc mã ghép: s (tên đường/chỉ dẫn), p (mã ghép), e (giờ đến).
    private val jsonText = Regex("\"(s|p|e)\"\\s*:\\s*\"(?:[^\"\\\\]|\\\\.)*\"")

    // key=value hoặc "key":"value" với tên nhạy cảm; giá trị là chuỗi trong ngoặc kép hoặc tới khoảng trắng.
    private val secretField = Regex(
        "(?i)(?<![A-Za-z0-9])(\"?(?:auth[_-]?key|enc[_-]?key|key|token|nonce|secret|password|did|mac)\"?\\s*[:=]\\s*)(\"(?:[^\"\\\\]|\\\\.)*\"|[^\\s,}]+)",
    )

    // Nội dung thông báo / tên đường dạng key=value: bỏ tới hết dòng vì giá trị có thể chứa khoảng trắng.
    private val freeText = Regex("(?i)\\b(title|text|subtext|bigtext|street|instruction|summary)\\s*=.*")

    fun redact(text: String): String {
        var s = jsonText.replace(text) { "\"${it.groupValues[1]}\":\"$MASK\"" }
        s = secretField.replace(s) { m ->
            val v = m.groupValues[2]
            // Giữ địa chỉ MAC dạng đầy đủ cho bước che MAC bên dưới (mac=AA:BB:..:FF -> chỉ còn 2 octet cuối).
            if (m.groupValues[1].lowercase().startsWith("mac") && mac.containsMatchIn(v)) m.value else m.groupValues[1] + MASK
        }
        s = freeText.replace(s) { "${it.groupValues[1]}=$MASK" }
        s = longHex.replace(s, MASK)
        s = mac.replace(s) { "**:**:**:**:${it.groupValues[1].replace('-', ':')}" }
        return s
    }
}
