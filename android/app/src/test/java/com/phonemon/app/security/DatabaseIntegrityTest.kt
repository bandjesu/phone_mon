package com.phonemon.app.security

import com.phonemon.app.core.AppSessionRecord
import com.phonemon.app.core.HeartbeatRecord
import com.phonemon.app.core.MediaSessionRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec

class DatabaseIntegrityTest {
    private fun generateKeyPair() = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()

    @Test
    fun verifiesValidSealAndDetectsRowTamperingAndRollback() {
        val kp = generateKeyPair()
        val apps = listOf(
            AppSessionRecord("a1", "com.whatsapp", "WhatsApp", 1000L, 61_000L, "foreground")
        )
        val heartbeats = listOf(
            HeartbeatRecord(
                timestampMs = 62_000L,
                usageAccessGranted = true,
                notificationAccessGranted = true,
                accessibilityEnabled = true,
                batteryOptIgnored = true,
                appVersion = "1.0.0",
                androidSdk = 35,
                deviceModel = "Pixel"
            )
        )

        val seq = 5L
        val digest = DatabaseIntegrity.computeStateDigest(seq, apps, emptyList(), emptyList(), emptyList(), heartbeats)
        val sig = RequestSigner.signEcdsaSha256(kp.private, DatabaseIntegrity.canonicalSealPayload(seq, digest))

        val valid = DatabaseIntegrity.verifySeal(
            sealedSeq = seq,
            expectedMinSeq = 5L,
            sealedDigestHex = digest,
            actualDigestHex = digest,
            signatureDer = sig,
            publicKey = kp.public
        )
        assertTrue(valid is DatabaseIntegrity.IntegrityResult.Valid)

        // Modified row changes actual digest -> Tampered.
        val tamperedApps = listOf(
            AppSessionRecord("a1", "com.whatsapp", "WhatsApp", 1000L, 2_000L, "foreground")
        )
        val tamperedDigest = DatabaseIntegrity.computeStateDigest(seq, tamperedApps, emptyList(), emptyList(), emptyList(), heartbeats)
        val modified = DatabaseIntegrity.verifySeal(
            sealedSeq = seq,
            expectedMinSeq = 5L,
            sealedDigestHex = digest,
            actualDigestHex = tamperedDigest,
            signatureDer = sig,
            publicKey = kp.public
        )
        assertTrue(modified is DatabaseIntegrity.IntegrityResult.Tampered)

        // Rollback to an older sealed sequence -> Tampered.
        val rollback = DatabaseIntegrity.verifySeal(
            sealedSeq = seq,
            expectedMinSeq = 6L,
            sealedDigestHex = digest,
            actualDigestHex = digest,
            signatureDer = sig,
            publicKey = kp.public
        )
        assertTrue(rollback is DatabaseIntegrity.IntegrityResult.Tampered)

        // Wrong public key / forged signature -> Tampered.
        val otherKp = generateKeyPair()
        val wrongKey = DatabaseIntegrity.verifySeal(
            sealedSeq = seq,
            expectedMinSeq = 5L,
            sealedDigestHex = digest,
            actualDigestHex = digest,
            signatureDer = sig,
            publicKey = otherKp.public
        )
        assertTrue(wrongKey is DatabaseIntegrity.IntegrityResult.Tampered)
    }

    @Test
    fun computeStateDigestSupportsLegacyV5ModeWithoutMediaMetadata() {
        val mediaWithMeta = listOf(
            MediaSessionRecord(
                id = "m1",
                packageName = "com.spotify.music",
                appLabel = "Spotify",
                startMs = 1_000L,
                endMs = 61_000L,
                screenState = "locked",
                audioOutput = "earphones_bt",
                mediaTitle = "Track One",
                mediaArtist = "Artist A"
            )
        )
        val mediaWithoutMeta = listOf(
            mediaWithMeta[0].copy(mediaTitle = "", mediaArtist = "")
        )

        val v5DigestA = DatabaseIntegrity.computeStateDigest(
            seq = 1L,
            apps = emptyList(),
            pips = emptyList(),
            media = mediaWithMeta,
            hotspots = emptyList(),
            heartbeats = emptyList(),
            includeMediaMetadata = false
        )
        val v5DigestB = DatabaseIntegrity.computeStateDigest(
            seq = 1L,
            apps = emptyList(),
            pips = emptyList(),
            media = mediaWithoutMeta,
            hotspots = emptyList(),
            heartbeats = emptyList(),
            includeMediaMetadata = false
        )
        assertEquals(v5DigestA, v5DigestB)

        val v6DigestWithMeta = DatabaseIntegrity.computeStateDigest(
            seq = 1L,
            apps = emptyList(),
            pips = emptyList(),
            media = mediaWithMeta,
            hotspots = emptyList(),
            heartbeats = emptyList()
        )
        val v6DigestWithoutMeta = DatabaseIntegrity.computeStateDigest(
            seq = 1L,
            apps = emptyList(),
            pips = emptyList(),
            media = mediaWithoutMeta,
            hotspots = emptyList(),
            heartbeats = emptyList()
        )
        assertNotEquals(v6DigestWithMeta, v6DigestWithoutMeta)
        assertNotEquals(v5DigestA, v6DigestWithoutMeta)
    }
}
