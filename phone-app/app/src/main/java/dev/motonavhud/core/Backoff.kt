package dev.motonavhud.core

/** Backoff lũy thừa có trần: lần thử thứ n (từ 1) chờ min(cap, base * 2^(n-1)). */
class Backoff(private val baseMs: Long = 1000, private val capMs: Long = 30_000) {
    fun delayMs(attempt: Int): Long {
        val n = attempt.coerceIn(1, 31)
        return minOf(capMs, baseMs shl (n - 1).coerceAtMost(20))
    }
}

/** Khoảng tối thiểu giữa hai lần làm một việc (khởi động quảng bá). */
class Cooldown(private val intervalMs: Long) {
    private var lastAt = Long.MIN_VALUE

    /** 0 nếu được làm ngay, ngược lại số ms còn phải chờ. */
    fun waitMs(now: Long): Long = if (lastAt == Long.MIN_VALUE) 0 else (lastAt + intervalMs - now).coerceAtLeast(0)

    fun mark(now: Long) { lastAt = now }

    fun reset() { lastAt = Long.MIN_VALUE }
}
