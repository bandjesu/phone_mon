package com.phonemon.app.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLEncoder
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.Base64

class UnlockQrVerifierTest {
    private fun generateServerKey(): KeyPair {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        return kpg.generateKeyPair()
    }

    private fun buildSignedQr(
        kp: KeyPair,
        issuedAtMs: Long,
        nonce: String,
        deviceId: String = ""
    ): String {
        val payload = UnlockQrVerifier.canonicalUnlockPayload(deviceId, issuedAtMs, nonce)
        val sig = RequestSigner.signEcdsaSha256(kp.private, payload)
        val sigB64u = Base64.getUrlEncoder().withoutPadding().encodeToString(sig)
        val sb = StringBuilder("phonemon://unlock?ts=$issuedAtMs&nonce=${URLEncoder.encode(nonce, "UTF-8")}&sig=$sigB64u")
        if (deviceId.isNotEmpty()) {
            sb.append("&device_id=").append(URLEncoder.encode(deviceId, "UTF-8"))
        }
        return sb.toString()
    }

    @Test
    fun acceptsValidUnlockQrWithinThreeMinuteWindow() {
        val kp = generateServerKey()
        val pubB64 = RequestSigner.encodeBase64(kp.public.encoded)
        val issuedAtMs = 1_700_000_000_000L
        val qr = buildSignedQr(kp, issuedAtMs, "nonce-abc-123456", "alex-pixel")

        val res = UnlockQrVerifier.verify(
            rawQr = qr,
            expectedDeviceId = "alex-pixel",
            unlockPublicKeySpkiB64 = pubB64,
            nowMs = issuedAtMs + 2 * 60 * 1000L, // 2 minutes later
            isNonceUsed = { false }
        )
        assertTrue(res is UnlockQrVerifier.VerifyResult.Valid)
        val valid = res as UnlockQrVerifier.VerifyResult.Valid
        assertEquals("nonce-abc-123456", valid.nonce)
        assertEquals(issuedAtMs, valid.issuedAtMs)
    }

    @Test
    fun rejectsExpiredUnlockQrPastThreeMinutes() {
        val kp = generateServerKey()
        val pubB64 = RequestSigner.encodeBase64(kp.public.encoded)
        val issuedAtMs = 1_700_000_000_000L
        val qr = buildSignedQr(kp, issuedAtMs, "nonce-exp-123456", "alex-pixel")

        val res = UnlockQrVerifier.verify(
            rawQr = qr,
            expectedDeviceId = "alex-pixel",
            unlockPublicKeySpkiB64 = pubB64,
            nowMs = issuedAtMs + 3 * 60 * 1000L + 1L,
            isNonceUsed = { false }
        )
        assertTrue(res is UnlockQrVerifier.VerifyResult.Rejected)
        assertTrue((res as UnlockQrVerifier.VerifyResult.Rejected).reason.contains("expired"))
    }

    @Test
    fun rejectsFutureTimestampBeyondSkewGuard() {
        val kp = generateServerKey()
        val pubB64 = RequestSigner.encodeBase64(kp.public.encoded)
        val nowMs = 1_700_000_000_000L
        val qr = buildSignedQr(kp, nowMs + 60_000L, "nonce-fut-123456")

        val res = UnlockQrVerifier.verify(
            rawQr = qr,
            expectedDeviceId = "alex-pixel",
            unlockPublicKeySpkiB64 = pubB64,
            nowMs = nowMs,
            isNonceUsed = { false }
        )
        assertTrue(res is UnlockQrVerifier.VerifyResult.Rejected)
    }

    @Test
    fun rejectsReusedNonceAndWrongDeviceAndTamperedSignature() {
        val kp = generateServerKey()
        val otherKp = generateServerKey()
        val pubB64 = RequestSigner.encodeBase64(kp.public.encoded)
        val issuedAtMs = 1_700_000_000_000L
        val qr = buildSignedQr(kp, issuedAtMs, "nonce-used-12345", "alex-pixel")

        val reused = UnlockQrVerifier.verify(
            rawQr = qr,
            expectedDeviceId = "alex-pixel",
            unlockPublicKeySpkiB64 = pubB64,
            nowMs = issuedAtMs + 5_000L,
            isNonceUsed = { it == "nonce-used-12345" }
        )
        assertTrue(reused is UnlockQrVerifier.VerifyResult.Rejected)
        assertTrue((reused as UnlockQrVerifier.VerifyResult.Rejected).reason.contains("already used"))

        val wrongDevice = UnlockQrVerifier.verify(
            rawQr = qr,
            expectedDeviceId = "other-pixel",
            unlockPublicKeySpkiB64 = pubB64,
            nowMs = issuedAtMs + 5_000L,
            isNonceUsed = { false }
        )
        assertTrue(wrongDevice is UnlockQrVerifier.VerifyResult.Rejected)

        val wrongKeyQr = buildSignedQr(otherKp, issuedAtMs, "nonce-bad-123456", "alex-pixel")
        val wrongSig = UnlockQrVerifier.verify(
            rawQr = wrongKeyQr,
            expectedDeviceId = "alex-pixel",
            unlockPublicKeySpkiB64 = pubB64,
            nowMs = issuedAtMs + 5_000L,
            isNonceUsed = { false }
        )
        assertTrue(wrongSig is UnlockQrVerifier.VerifyResult.Rejected)
    }

    @Test
    fun rejectsMalformedPercentEncodingWithoutCrashing() {
        val kp = generateServerKey()
        val pubB64 = RequestSigner.encodeBase64(kp.public.encoded)
        val malformedPayloads = listOf(
            "phonemon://unlock?ts=1700000000000&nonce=bad%ZZnonce&sig=AAAA",
            "phonemon://unlock?ts=1700000000000&nonce=trailing%&sig=AAAA",
            "phonemon://unlock?bad%ZZkey=1&ts=1700000000000&nonce=validnonce1&sig=AAAA",
            "phonemon://unlock?trailing%=1&ts=1700000000000&nonce=validnonce1&sig=AAAA"
        )
        for (raw in malformedPayloads) {
            assertNull(UnlockQrVerifier.parse(raw))
            val res = UnlockQrVerifier.verify(
                rawQr = raw,
                expectedDeviceId = "alex-pixel",
                unlockPublicKeySpkiB64 = pubB64,
                nowMs = 1_700_000_005_000L,
                isNonceUsed = { false }
            )
            assertTrue(res is UnlockQrVerifier.VerifyResult.Rejected)
        }
    }

    @Test
    fun rejectsBlankAndCorruptUnlockPublicKey() {
        val kp = generateServerKey()
        val issuedAtMs = 1_700_000_000_000L
        val qr = buildSignedQr(kp, issuedAtMs, "nonce-key-123456", "alex-pixel")

        for (badKey in listOf("", "   ", "not-valid-base64!!!", "AAAA")) {
            val res = UnlockQrVerifier.verify(
                rawQr = qr,
                expectedDeviceId = "alex-pixel",
                unlockPublicKeySpkiB64 = badKey,
                nowMs = issuedAtMs + 1_000L,
                isNonceUsed = { false }
            )
            assertTrue("Expected Rejected for unlockPublicKeySpkiB64='$badKey'", res is UnlockQrVerifier.VerifyResult.Rejected)
        }
    }

    @Test
    fun enforcesNonceLengthBounds() {
        val kp = generateServerKey()
        val pubB64 = RequestSigner.encodeBase64(kp.public.encoded)
        val issuedAtMs = 1_700_000_000_000L

        val tooShort = buildSignedQr(kp, issuedAtMs, "a".repeat(7), "alex-pixel")
        assertNull(UnlockQrVerifier.parse(tooShort))

        val tooLong = buildSignedQr(kp, issuedAtMs, "a".repeat(129), "alex-pixel")
        assertNull(UnlockQrVerifier.parse(tooLong))

        val minLen = buildSignedQr(kp, issuedAtMs, "a".repeat(8), "alex-pixel")
        val minRes = UnlockQrVerifier.verify(minLen, "alex-pixel", pubB64, issuedAtMs + 1_000L) { false }
        assertTrue(minRes is UnlockQrVerifier.VerifyResult.Valid)

        val maxLen = buildSignedQr(kp, issuedAtMs, "b".repeat(128), "alex-pixel")
        val maxRes = UnlockQrVerifier.verify(maxLen, "alex-pixel", pubB64, issuedAtMs + 1_000L) { false }
        assertTrue(maxRes is UnlockQrVerifier.VerifyResult.Valid)
    }

    @Test
    fun acceptsWildcardEmptyDeviceIdForAnyDevice() {
        val kp = generateServerKey()
        val pubB64 = RequestSigner.encodeBase64(kp.public.encoded)
        val issuedAtMs = 1_700_000_000_000L
        val wildcardQr = buildSignedQr(kp, issuedAtMs, "nonce-wild-12345", deviceId = "")

        val res = UnlockQrVerifier.verify(
            rawQr = wildcardQr,
            expectedDeviceId = "any-paired-device",
            unlockPublicKeySpkiB64 = pubB64,
            nowMs = issuedAtMs + 10_000L,
            isNonceUsed = { false }
        )
        assertTrue(res is UnlockQrVerifier.VerifyResult.Valid)
        assertEquals("", (res as UnlockQrVerifier.VerifyResult.Valid).deviceId)
    }

    @Test
    fun enforcesExactThreeMinuteWindowBoundary() {
        val kp = generateServerKey()
        val pubB64 = RequestSigner.encodeBase64(kp.public.encoded)
        val issuedAtMs = 1_700_000_000_000L
        val qr = buildSignedQr(kp, issuedAtMs, "nonce-bnd-123456", "alex-pixel")

        val exactBoundary = UnlockQrVerifier.verify(
            rawQr = qr,
            expectedDeviceId = "alex-pixel",
            unlockPublicKeySpkiB64 = pubB64,
            nowMs = issuedAtMs + 180_000L,
            isNonceUsed = { false }
        )
        assertTrue(exactBoundary is UnlockQrVerifier.VerifyResult.Valid)

        val pastBoundary = UnlockQrVerifier.verify(
            rawQr = qr,
            expectedDeviceId = "alex-pixel",
            unlockPublicKeySpkiB64 = pubB64,
            nowMs = issuedAtMs + 180_001L,
            isNonceUsed = { false }
        )
        assertTrue(pastBoundary is UnlockQrVerifier.VerifyResult.Rejected)
    }
}
