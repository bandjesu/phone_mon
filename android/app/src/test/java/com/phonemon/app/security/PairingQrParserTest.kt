package com.phonemon.app.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PairingQrParserTest {
    @Test
    fun parsesPhonemonPairUriWithAndWithoutDeviceId() {
        val withDev = PairingQrParser.parse("phonemon://pair?token=abc123_XYZ&device_id=kid-pixel")
        assertNotNull(withDev)
        assertEquals("abc123_XYZ", withDev!!.token)
        assertEquals("kid-pixel", withDev.deviceId)

        val tokenOnly = PairingQrParser.parse("phonemon://pair?token=only-token-999")
        assertNotNull(tokenOnly)
        assertEquals("only-token-999", tokenOnly!!.token)
        assertNull(tokenOnly.deviceId)
        assertNull(tokenOnly.ingestUrl)
    }

    @Test
    fun parsesFullPairingSettingsFromQrUri() {
        val uri = "phonemon://pair?token=tok_full_1&url=https%3A%2F%2Fmon.example.com%2Fingest%2Fv1" +
            "&device_id=alex-pixel&label=Alex+Pixel+8a&interval=30&wifi=0"
        val parsed = PairingQrParser.parse(uri)
        assertNotNull(parsed)
        assertEquals("tok_full_1", parsed!!.token)
        assertEquals("https://mon.example.com/ingest/v1", parsed.ingestUrl)
        assertEquals("alex-pixel", parsed.deviceId)
        assertEquals("Alex Pixel 8a", parsed.deviceLabel)
        assertEquals(30, parsed.reportIntervalMinutes)
        assertEquals(false, parsed.wifiOnly)
    }

    @Test
    fun parsesPlainTokenAndRejectsInvalidPayloads() {
        val plain = PairingQrParser.parse("  rawBase64UrlToken123  ")
        assertNotNull(plain)
        assertEquals("rawBase64UrlToken123", plain!!.token)
        assertNull(plain.deviceId)

        assertNull(PairingQrParser.parse(""))
        assertNull(PairingQrParser.parse("phonemon://pair"))
        assertNull(PairingQrParser.parse("phonemon://pair?device_id=kid-pixel"))
        assertNull(PairingQrParser.parse("https://example.com/not-a-token"))
    }

    @Test
    fun rejectsMalformedPercentEncodingWithoutCrashing() {
        val malformedPayloads = listOf(
            "phonemon://pair?token=tok%ZZ123",
            "phonemon://pair?token=tok123&label=Alex%",
            "phonemon://pair?bad%ZZkey=1&token=tok123",
            "phonemon://pair?trailing%=1&token=tok123"
        )
        for (raw in malformedPayloads) {
            assertNull(PairingQrParser.parse(raw))
        }
    }
}
