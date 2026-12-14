package dev.motonavhud.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogRedactorTest {
    @Test fun fullMacKeepsLastTwoOctets() {
        assertEquals("peer_connect addr=**:**:**:**:EE:FF status=0", LogRedactor.redact("peer_connect addr=AA:BB:CC:DD:EE:FF status=0"))
    }

    @Test fun dashedAndLowercaseMac() {
        assertEquals("x **:**:**:**:ee:ff y", LogRedactor.redact("x aa-bb-cc-dd-ee-ff y"))
    }

    @Test fun shortAddrFromEventLogIsUntouched() {
        val line = "link_up addr=EE:FF proto=v2 reconnect_ms=1200"
        assertEquals(line, LogRedactor.redact(line))
    }

    @Test fun macInsideLongerHexIsNotMangled() {
        val out = LogRedactor.redact("blob 00112233445566778899aabbccddeeff00 end")
        assertFalse(out.contains("00112233"))
        assertTrue(out.contains("<redacted>"))
    }

    @Test fun key32HexRemovedEverywhere() {
        val key = "0123456789abcdef0123456789ABCDEF"
        val out = LogRedactor.redact("auth_key=$key and bare $key and \"k\":\"$key\"")
        assertFalse(out.contains("0123456789"))
        assertFalse(out.contains("ABCDEF"))
    }

    @Test fun secretFieldNamesRedacted() {
        assertEquals("authKey=<redacted> x", LogRedactor.redact("authKey=abc123 x"))
        assertEquals("{\"token\":<redacted>}", LogRedactor.redact("{\"token\":\"hunter 2\"}"))
        assertEquals("did=<redacted>", LogRedactor.redact("did=1234567890"))
        assertEquals("nonce: <redacted>", LogRedactor.redact("nonce: 9f"))
    }

    @Test fun jsonStreetFieldRemoved() {
        val json = "{\"v\":1,\"p\":\"MOTONAV1\",\"q\":42,\"d\":180,\"s\":\"Nguyễn Văn \\\"Linh\\\"\",\"e\":\"12:45\",\"r\":4200}"
        val out = LogRedactor.redact(json)
        assertFalse(out.contains("Nguyễn"))
        assertFalse(out.contains("Linh"))
        assertFalse(out.contains("MOTONAV1"))
        assertFalse(out.contains("12:45"))
        assertTrue(out.contains("\"q\":42"))
        assertTrue(out.contains("\"d\":180"))
        assertTrue(out.contains("\"s\":\"<redacted>\""))
    }

    @Test fun notificationTextDroppedToEndOfLine() {
        val out = LogRedactor.redact("notif title=Rẽ trái vào Lê Lợi text=Trên đường Hai Bà Trưng d=5")
        assertFalse(out.contains("Lê Lợi"))
        assertFalse(out.contains("Hai Bà"))
        assertTrue(out.startsWith("notif title=<redacted>"))
    }

    @Test fun macFieldWithFullMacIsMaskedNotDropped() {
        assertEquals("mac=**:**:**:**:EE:FF", LogRedactor.redact("mac=AA:BB:CC:DD:EE:FF"))
    }

    @Test fun macFieldWithoutSeparatorsIsDropped() {
        assertEquals("mac=<redacted>", LogRedactor.redact("mac=AABBCCDDEEFF"))
    }

    @Test fun plainCountersSurvive() {
        val line = "link_stats connects=3 disconnects=2 by_status=19:1,133:1 link_ups=3 stalls=0 notify_p50=45"
        assertEquals(line, LogRedactor.redact(line))
    }
}
