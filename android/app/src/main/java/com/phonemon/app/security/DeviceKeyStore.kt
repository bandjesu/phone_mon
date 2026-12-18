package com.phonemon.app.security

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import java.security.spec.ECGenParameterSpec

/**
 * Manages non-extractable ECDSA P-256 signing keys inside Android Keystore hardware (StrongBox or TEE).
 */
class DeviceKeyStore {
    data class DeviceKeyMaterial(
        val publicKeySpkiDer: ByteArray,
        val fingerprintHex: String,
        val hardwareBacked: Boolean,
        val attestationChainDer: List<ByteArray>
    )

    fun hasKey(alias: String = DEFAULT_KEY_ALIAS): Boolean {
        synchronized(keyLock) {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            return ks.containsAlias(alias)
        }
    }

    /**
     * Generates a non-extractable ECDSA P-256 key pair in Android Keystore for pairing.
     */
    fun generatePairingKey(
        attestationChallenge: ByteArray?,
        alias: String = DEFAULT_KEY_ALIAS
    ): DeviceKeyMaterial {
        synchronized(keyLock) {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (ks.containsAlias(alias)) {
                ks.deleteEntry(alias)
            }
            generateKeyInternal(alias, attestationChallenge)
            return readKeyMaterialLocked(ks, alias)
        }
    }

    fun getOrCreateKey(alias: String = DEFAULT_KEY_ALIAS): DeviceKeyMaterial {
        synchronized(keyLock) {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (!ks.containsAlias(alias)) {
                generateKeyInternal(alias, null)
            }
            return readKeyMaterialLocked(ks, alias)
        }
    }

    /**
     * Returns the public key for the alias, or null when the alias does not exist in Android Keystore.
     * Throws GeneralSecurityException or IOException on Keystore access failures.
     */
    @Throws(GeneralSecurityException::class, IOException::class)
    fun getPublicKeyOrThrow(alias: String = DEFAULT_KEY_ALIAS): PublicKey? {
        synchronized(keyLock) {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (!ks.containsAlias(alias)) {
                return null
            }
            return ks.getCertificate(alias)?.publicKey
        }
    }

    fun getPublicKey(alias: String = DEFAULT_KEY_ALIAS): PublicKey? {
        return try {
            getPublicKeyOrThrow(alias)
        } catch (_: Exception) {
            // Return null for callers that treat transient Keystore errors as an unavailable key.
            null
        }
    }

    fun getOrCreateIntegrityKey(): DeviceKeyMaterial {
        return getOrCreateKey(DB_INTEGRITY_KEY_ALIAS)
    }

    fun sign(payload: ByteArray, alias: String = DEFAULT_KEY_ALIAS): ByteArray {
        synchronized(keyLock) {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val privateKey = ks.getKey(alias, null) as? PrivateKey
                ?: throw IllegalStateException("Device signing key does not exist. Pair this device first.")
            return RequestSigner.signEcdsaSha256(privateKey, payload)
        }
    }

    fun deleteKey(alias: String = DEFAULT_KEY_ALIAS) {
        synchronized(keyLock) {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (ks.containsAlias(alias)) {
                ks.deleteEntry(alias)
            }
        }
    }

    private fun generateKeyInternal(alias: String, attestationChallenge: ByteArray?) {
        val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                kpg.initialize(buildSpec(alias, useStrongBox = true, attestationChallenge = attestationChallenge))
                kpg.generateKeyPair()
                return
            } catch (_: StrongBoxUnavailableException) {
                // Use TEE hardware Keystore on devices without a dedicated StrongBox chip.
            } catch (_: Exception) {
                // Retry without StrongBox or an attestation challenge if the OEM Keymaster rejects the request.
            }
        }
        try {
            kpg.initialize(buildSpec(alias, useStrongBox = false, attestationChallenge = attestationChallenge))
            kpg.generateKeyPair()
        } catch (_: Exception) {
            // Generate a standard TEE key when this device does not support key attestation.
            kpg.initialize(buildSpec(alias, useStrongBox = false, attestationChallenge = null))
            kpg.generateKeyPair()
        }
    }

    private fun buildSpec(
        alias: String,
        useStrongBox: Boolean,
        attestationChallenge: ByteArray?
    ): KeyGenParameterSpec {
        val builder = KeyGenParameterSpec.Builder(
            alias,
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

    private fun readKeyMaterialLocked(ks: KeyStore, alias: String): DeviceKeyMaterial {
        val chain = ks.getCertificateChain(alias)?.map { it.encoded } ?: emptyList()
        val pub = ks.getCertificate(alias)?.publicKey
            ?: throw IllegalStateException("Device signing certificate is missing.")
        val privateKey = ks.getKey(alias, null) as? PrivateKey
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
            // Return false when the Keystore provider cannot report KeyInfo hardware status.
            false
        }
    }

    companion object {
        const val DEFAULT_KEY_ALIAS = "phonemon_device_signing_key"
        const val DB_INTEGRITY_KEY_ALIAS = "phonemon_db_integrity_key"
        private val keyLock = Any()
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    }
}
