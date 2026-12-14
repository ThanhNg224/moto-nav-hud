package dev.motonavhud.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkStatsTest {
    @Test fun percentileNearestRank() {
        val v = (1L..100L).toList().shuffled()
        assertEquals(50L, LinkStats.percentile(v, 50))
        assertEquals(95L, LinkStats.percentile(v, 95))
        assertEquals(7L, LinkStats.percentile(listOf(7L), 95))
        assertEquals(-1L, LinkStats.percentile(emptyList(), 50))
    }

    @Test fun summaryHasStableKeys() {
        val s = LinkStats(maxSamples = 3)
        s.disconnect(8); s.disconnect(8); s.disconnect(133)
        listOf(1L, 2L, 3L, 400L).forEach { s.reconnect(it) }
        val line = s.summary()
        assertTrue(line, line.startsWith("link_stats "))
        assertTrue(line, line.contains(" disconnects=3 by_status=8:2,133:1 "))
        assertTrue(line, line.contains(" reconnect_n=3 reconnect_p50=3 reconnect_p95=400"))
        assertTrue(line, line.contains(" notify_p50=-1 "))
    }

    @Test fun watchLogDroppedOnlyWhenNonZero() {
        val s = LinkStats()
        assertTrue(s.summary(), !s.summary().contains("wl_dropped"))
        s.watchLogDropped += 3
        assertTrue(s.summary(), s.summary().endsWith(" wl_dropped=3"))
    }

    @Test fun gattStatusNames() {
        assertEquals("GATT_ERROR", LinkStats.gattStatusName(133))
        assertEquals("CONN_TIMEOUT", LinkStats.gattStatusName(8))
        assertEquals("REMOTE_USER_TERMINATED", LinkStats.gattStatusName(19))
        assertEquals("LOCAL_HOST_TERMINATED", LinkStats.gattStatusName(22))
        assertEquals("UNKNOWN", LinkStats.gattStatusName(62))
    }
}
