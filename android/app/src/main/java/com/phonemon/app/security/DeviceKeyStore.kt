package com.phonemon.app.security

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.spec.ECGenParameterSpec

/**
 * Manages a non-extractable ECDSA P-256 signing key inside Android Keystore hardware (StrongBox or TEE).
 */
class DeviceKeyStore {
    data class DeviceKeyMaterial(
        val publicKeySpkiDer: ByteArray,
        val fingerprintHex: String,
        val hardwareBacked: Boolean,
        val attestationChainDer: List<ByteArray>
    )

    fun hasKey(): Boolean {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        return ks.containsAlias(KEY_ALIAS)
    }

    /**
     * Generates a fresh non-extractable hardware-backed ECDSA P-256 key pair for pairing.
     */
    fun generatePairingKey(attestationChallenge: ByteArray?): DeviceKeyMaterial {
        synchronized(keyLock) {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (ks.containsAlias(KEY_ALIAS)) {
                ks.deleteEntry(KEY_ALIAS)
            }
            generateKeyInternal(attestationChallenge)
            return readKeyMaterialLocked(ks)
        }
    }

    fun getOrCreateKey(): DeviceKeyMaterial {
        synchronized(keyLock) {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (!ks.containsAlias(KEY_ALIAS)) {
                generateKeyInternal(null)
            }
            return readKeyMaterialLocked(ks)
        }
    }

    fun sign(payload: ByteArray): ByteArray {
        synchronized(keyLock) {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val privateKey = ks.getKey(KEY_ALIAS, null) as? PrivateKey
                ?: throw IllegalStateException("Device signing key does not exist. Pair this device first.")
            return RequestSigner.signEcdsaSha256(privateKey, payload)
        }
    }

    private fun generateKeyInternal(attestationChallenge: ByteArray?) {
        val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                kpg.initialize(buildSpec(useStrongBox = true, attestationChallenge = attestationChallenge))
                kpg.generateKeyPair()
                return
            } catch (_: StrongBoxUnavailableException) {
                // Fall back to TEE hardware Keystore on devices without a dedicated StrongBox chip.
            } catch (_: Exception) {
                // Retry without StrongBox or attestation challenge if the OEM Keymaster rejects it.
            }
        }
        try {
            kpg.initialize(buildSpec(useStrongBox = false, attestationChallenge = attestationChallenge))
            kpg.generateKeyPair()
        } catch (_: Exception) {
            // Fall back to standard TEE key generation when key attestation is unsupported on this device.
            kpg.initialize(buildSpec(useStrongBox = false, attestationChallenge = null))
            kpg.generateKeyPair()
        }
    }

    private fun buildSpec(useStrongBox: Boolean, attestationChallenge: ByteArray?): KeyGenParameterSpec {
        val builder = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_SIGN
        )
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)

        if (useStrongBox && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            builder.setIsStrongBoxBacked(true)
        }
        if (attestationChallenge != null && attestationChallenge.isNotEmpty()) {
            builder.setAttestationChallenge(attestationChallenge)
        }
        return builder.build()
    }

    private fun readKeyMaterialLocked(ks: KeyStore): DeviceKeyMaterial {
        val chain = ks.getCertificateChain(KEY_ALIAS)?.map { it.encoded } ?: emptyList()
        val pub = ks.getCertificate(KEY_ALIAS)?.publicKey
            ?: throw IllegalStateException("Device signing certificate is missing.")
        val privateKey = ks.getKey(KEY_ALIAS, null) as? PrivateKey
            ?: throw IllegalStateException("Device signing private key is missing.")
        val spki = pub.encoded
        val hardwareBacked = isHardwareBacked(privateKey)
        return DeviceKeyMaterial(
            publicKeySpkiDer = spki,
            fingerprintHex = RequestSigner.keyFingerprint(spki),
            hardwareBacked = hardwareBacked,
            attestationChainDer = chain
        )
    }

    private fun isHardwareBacked(privateKey: PrivateKey): Boolean {
        return try {
            val factory = KeyFactory.getInstance(privateKey.algorithm, ANDROID_KEYSTORE)
            val info = factory.getKeySpec(privateKey, KeyInfo::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val level = info.securityLevel
                level == KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT ||
                    level == KeyProperties.SECURITY_LEVEL_STRONGBOX
            } else {
                @Suppress("DEPRECATION")
                info.isInsideSecureHardware
            }
        } catch (_: Exception) {
            // Return false when the device Keystore provider cannot report KeyInfo hardware status.
            false
        }
    }

    companion object {
        private val keyLock = Any()
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "phonemon_device_signing_key"
    }
}
