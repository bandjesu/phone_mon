package com.phonemon.app.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec

class RequestSignerTest {
    private fun generateP256KeyPair() = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()

    @Test
    fun canonicalPayloadsMatchServerWireFormat() {
        val bodyHash = RequestSigner.sha256Hex("""{"batch_id":"b1"}""".toByteArray(Charsets.UTF_8))
        val reqPayload = String(
            RequestSigner.canonicalRequestPayload("post", "/ingest/v1/report", "kid-pixel", 1700000000000L, 7L, bodyHash),
            Charsets.UTF_8
        )
        assertEquals(
            "req-v1\nPOST\n/ingest/v1/report\nkid-pixel\n1700000000000\n7\n$bodyHash",
            reqPayload
        )

        val tokHash = RequestSigner.hashToken("  secret-token  ")
        val pairPayload = String(
            RequestSigner.canonicalPairPayload("kid-pixel", tokHash, 1700000000000L, bodyHash),
            Charsets.UTF_8
        )
        assertEquals(
            "pair-v1\nkid-pixel\n$tokHash\n1700000000000\n$bodyHash",
            pairPayload
        )
    }

    @Test
    fun signsAndVerifiesAndRejectsTamperedOrWrongKeyPayloads() {
        val realPair = generateP256KeyPair()
        val fakePair = generateP256KeyPair()

        val body = """{"batch_id":"b1","device_id":"kid-pixel"}""".toByteArray(Charsets.UTF_8)
        val payload = RequestSigner.canonicalRequestPayload(
            method = "POST",
            path = "/ingest/v1/report",
            deviceId = "kid-pixel",
            timestampMs = 1700000000000L,
            seq = 1L,
            bodySha256Hex = RequestSigner.sha256Hex(body)
        )

        val sig = RequestSigner.signEcdsaSha256(realPair.private, payload)
        assertTrue(RequestSigner.verifyEcdsaSha256(realPair.public, payload, sig))
        assertFalse(RequestSigner.verifyEcdsaSha256(fakePair.public, payload, sig))

        val tampered = RequestSigner.canonicalRequestPayload(
            method = "POST",
            path = "/ingest/v1/report",
            deviceId = "kid-pixel",
            timestampMs = 1700000000000L,
            seq = 2L,
            bodySha256Hex = RequestSigner.sha256Hex(body)
        )
        assertFalse(RequestSigner.verifyEcdsaSha256(realPair.public, tampered, sig))
        assertEquals(16, RequestSigner.keyFingerprint(realPair.public.encoded).length)
    }
}
