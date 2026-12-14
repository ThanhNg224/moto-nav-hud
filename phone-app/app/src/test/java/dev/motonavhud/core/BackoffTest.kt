package dev.motonavhud.core

import org.junit.Assert.assertEquals
import org.junit.Test

class BackoffTest {
    @Test fun exponentialWithCapNeverGivesUp() {
        val b = Backoff(baseMs = 1000, capMs = 30_000)
        assertEquals(listOf(1000L, 2000L, 4000L, 8000L, 16_000L, 30_000L, 30_000L), (1..7).map { b.delayMs(it) })
        assertEquals(30_000L, b.delayMs(1000))
        assertEquals(1000L, b.delayMs(0))
    }

    @Test fun cooldownSpacesStarts() {
        val c = Cooldown(1000)
        assertEquals(0L, c.waitMs(5000))
        c.mark(5000)
        assertEquals(1000L, c.waitMs(5000))
        assertEquals(400L, c.waitMs(5600))
        assertEquals(0L, c.waitMs(6000))
        c.reset()
        assertEquals(0L, c.waitMs(5001))
    }
}
