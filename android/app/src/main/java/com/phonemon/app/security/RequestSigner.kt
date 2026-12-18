package com.phonemon.app.security

import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.util.Base64

/**
 * Builds canonical signing payloads, signs them with ECDSA-SHA256, and verifies signatures.
 */
object RequestSigner {
    const val HEADER_DEVICE_ID = "X-PhoneMon-Device-Id"
    const val HEADER_TIMESTAMP = "X-PhoneMon-Timestamp"
    const val HEADER_SEQ = "X-PhoneMon-Seq"
    const val HEADER_SIGNATURE = "X-PhoneMon-Signature"

    fun sha256Hex(data: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(data)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(String.format("%02x", b))
        }
        return sb.toString()
    }

    fun hashToken(token: String): String = sha256Hex(token.trim().toByteArray(Charsets.UTF_8))

    fun keyFingerprint(spkiDer: ByteArray): String = sha256Hex(spkiDer).take(16)

    fun canonicalPairPayload(
        deviceId: String,
        tokenSha256Hex: String,
        timestampMs: Long,
        spkiSha256Hex: String
    ): ByteArray {
        val text = "pair-v1\n$deviceId\n${tokenSha256Hex.lowercase()}\n$timestampMs\n${spkiSha256Hex.lowercase()}"
        return text.toByteArray(Charsets.UTF_8)
    }

    fun canonicalRequestPayload(
        method: String,
        path: String,
        deviceId: String,
        timestampMs: Long,
        seq: Long,
        bodySha256Hex: String
    ): ByteArray {
        val text = "req-v1\n${method.uppercase()}\n$path\n$deviceId\n$timestampMs\n$seq\n${bodySha256Hex.lowercase()}"
        return text.toByteArray(Charsets.UTF_8)
    }

    fun signEcdsaSha256(privateKey: PrivateKey, payload: ByteArray): ByteArray {
        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initSign(privateKey)
        sig.update(payload)
        return sig.sign()
    }

    fun verifyEcdsaSha256(publicKey: PublicKey, payload: ByteArray, sigDer: ByteArray): Boolean {
        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initVerify(publicKey)
        sig.update(payload)
        return sig.verify(sigDer)
    }

    fun encodeBase64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    fun decodeBase64(encoded: String): ByteArray = Base64.getDecoder().decode(encoded.trim())

    fun decodeBase64Url(encoded: String): ByteArray = Base64.getUrlDecoder().decode(encoded.trim())

    fun parseEcPublicKeySpki(spkiDer: ByteArray): PublicKey {
        val spec = java.security.spec.X509EncodedKeySpec(spkiDer)
        return java.security.KeyFactory.getInstance("EC").generatePublic(spec)
    }
}
