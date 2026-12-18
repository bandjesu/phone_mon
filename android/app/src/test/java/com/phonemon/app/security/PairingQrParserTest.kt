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
}
