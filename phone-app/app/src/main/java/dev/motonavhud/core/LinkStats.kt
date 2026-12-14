package dev.motonavhud.core

/**
 * Bộ đếm liên kết BLE cho đo baseline (docs/research/05-baseline-method.md). Bên gọi giữ khóa.
 * [summary] là một dòng `link_stats key=value ...` để tools/soak.sh đọc.
 */
class LinkStats(private val maxSamples: Int = 2000) {
    var connects = 0
    var disconnects = 0
    var linkUps = 0
    var stalls = 0
    var stallDrops = 0
    var keepaliveDrops = 0
    var rejected = 0
    var crcErrors = 0
    var watchLogDropped = 0
    val disconnectStatus = sortedMapOf<Int, Int>()
    private val notifyMs = ArrayList<Long>()
    private val rttMs = ArrayList<Long>()
    private val reconnectMs = ArrayList<Long>()

    fun disconnect(status: Int) {
        disconnects++
        disconnectStatus[status] = (disconnectStatus[status] ?: 0) + 1
    }

    fun notifyLatency(ms: Long) = add(notifyMs, ms)
    fun frameRtt(ms: Long) = add(rttMs, ms)
    fun reconnect(ms: Long) = add(reconnectMs, ms)

    private fun add(list: ArrayList<Long>, v: Long) {
        if (list.size >= maxSamples) list.removeAt(0)
        list.add(v)
    }

    fun summary(): String {
        val st = disconnectStatus.entries.joinToString(",") { "${it.key}:${it.value}" }.ifEmpty { "-" }
        return "link_stats connects=$connects disconnects=$disconnects by_status=$st link_ups=$linkUps stalls=$stalls " +
            "stall_drops=$stallDrops ka_drops=$keepaliveDrops rejected=$rejected crc_err=$crcErrors " +
            "notify_n=${notifyMs.size} notify_p50=${percentile(notifyMs, 50)} notify_p95=${percentile(notifyMs, 95)} " +
            "rtt_n=${rttMs.size} rtt_p50=${percentile(rttMs, 50)} rtt_p95=${percentile(rttMs, 95)} " +
            "reconnect_n=${reconnectMs.size} reconnect_p50=${percentile(reconnectMs, 50)} reconnect_p95=${percentile(reconnectMs, 95)}" +
            if (watchLogDropped > 0) " wl_dropped=$watchLogDropped" else ""
    }

    companion object {
        /** Nearest-rank; -1 nếu rỗng. */
        fun percentile(values: List<Long>, p: Int): Long {
            if (values.isEmpty()) return -1
            val s = values.sorted()
            val rank = Math.ceil(p / 100.0 * s.size).toInt().coerceIn(1, s.size)
            return s[rank - 1]
        }

        /** Tên mã trạng thái GATT thường gặp khi đổi trạng thái kết nối (log). */
        fun gattStatusName(status: Int): String = when (status) {
            0 -> "SUCCESS"
            8 -> "CONN_TIMEOUT"
            19 -> "REMOTE_USER_TERMINATED"
            22 -> "LOCAL_HOST_TERMINATED"
            133 -> "GATT_ERROR"
            else -> "UNKNOWN"
        }
    }
}
