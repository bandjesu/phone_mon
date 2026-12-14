package com.phonemon.app.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Stores the PKCS#12 client certificate and optional custom CA in private app storage.
 * Encrypts the PKCS#12 password with an Android Keystore AES-GCM key.
 */
class ClientCertStore(private val context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val p12File: File get() = File(context.filesDir, "client_cert.p12")
    private val caFile: File get() = File(context.filesDir, "custom_ca.pem")

    fun saveClientCertificate(p12Bytes: ByteArray, password: String) {
        synchronized(lock) {
            val passwordChars = password.toCharArray()
            try {
                // Validate the certificate bundle and password before writing to disk.
                MtlsSslContextBuilder.buildTlsMaterial(p12Bytes, passwordChars, loadCustomCaBytesLocked())
            } finally {
                passwordChars.fill('\u0000')
            }
            val encryptedPass = encryptPassword(password)
            writeAtomically(p12File, p12Bytes)
            if (!prefs.edit().putString(KEY_ENC_PASS, encryptedPass).commit()) {
                throw IOException("Cannot save encrypted certificate password.")
            }
        }
    }

    fun clearClientCertificate() {
        synchronized(lock) {
            if (p12File.exists() && !p12File.delete()) {
                throw IOException("Cannot delete client certificate file.")
            }
            if (!prefs.edit().remove(KEY_ENC_PASS).commit()) {
                throw IOException("Cannot remove encrypted certificate password.")
            }
        }
    }

    fun hasClientCertificate(): Boolean = synchronized(lock) {
        p12File.exists() && p12File.length() > 0L
    }

    fun loadClientCertBytes(): ByteArray? = synchronized(lock) {
        if (p12File.exists() && p12File.length() > 0L) p12File.readBytes() else null
    }

    fun loadClientCertPassword(): CharArray = synchronized(lock) {
        val enc = prefs.getString(KEY_ENC_PASS, null) ?: return@synchronized CharArray(0)
        decryptPassword(enc).toCharArray()
    }

    fun saveCustomCa(pemBytes: ByteArray) {
        synchronized(lock) {
            MtlsSslContextBuilder.buildTlsMaterial(null, null, pemBytes)
            writeAtomically(caFile, pemBytes)
        }
    }

    fun clearCustomCa() {
        synchronized(lock) {
            if (caFile.exists() && !caFile.delete()) {
                throw IOException("Cannot delete custom CA file.")
            }
        }
    }

    fun hasCustomCa(): Boolean = synchronized(lock) {
        caFile.exists() && caFile.length() > 0L
    }

    fun loadCustomCaBytes(): ByteArray? = synchronized(lock) {
        loadCustomCaBytesLocked()
    }

    private fun loadCustomCaBytesLocked(): ByteArray? {
        return if (caFile.exists() && caFile.length() > 0L) caFile.readBytes() else null
    }

    private fun writeAtomically(target: File, bytes: ByteArray) {
        val tempFile = File(target.parentFile, "${target.name}.tmp")
        try {
            FileOutputStream(tempFile).use { fos ->
                fos.write(bytes)
                fos.fd.sync()
            }
            if (!tempFile.renameTo(target)) {
                throw IOException("Cannot replace ${target.name}.")
            }
        } catch (e: IOException) {
            if (tempFile.exists()) {
                // Best-effort removal of the temporary file after an I/O failure.
                tempFile.delete()
            }
            throw e
        }
    }

    private fun getOrCreateAesKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGen.init(spec)
        return keyGen.generateKey()
    }

    private fun encryptPassword(plain: String): String {
        val cipher = Cipher.getInstance(AES_GCM)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateAesKey())
        val iv = cipher.iv
        if (iv == null || iv.isEmpty() || iv.size > 255) {
            throw GeneralSecurityException("AES-GCM IV length is invalid.")
        }
        val ciphertext = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(1 + iv.size + ciphertext.size)
        combined[0] = iv.size.toByte()
        System.arraycopy(iv, 0, combined, 1, iv.size)
        System.arraycopy(ciphertext, 0, combined, 1 + iv.size, ciphertext.size)
        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    private fun decryptPassword(encoded: String): String {
        val combined = try {
            Base64.decode(encoded, Base64.NO_WRAP)
        } catch (e: IllegalArgumentException) {
            throw GeneralSecurityException("Stored password encoding is invalid.", e)
        }
        if (combined.size <= 1) {
            throw GeneralSecurityException("Stored password payload is too short.")
        }
        val ivLen = combined[0].toInt() and 0xFF
        if (ivLen <= 0 || 1 + ivLen >= combined.size) {
            throw GeneralSecurityException("Stored password IV length is invalid.")
        }
        val iv = combined.copyOfRange(1, 1 + ivLen)
        val ciphertext = combined.copyOfRange(1 + ivLen, combined.size)
        val cipher = Cipher.getInstance(AES_GCM)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateAesKey(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(ciphertext), Charsets.UTF_8)
    }

    companion object {
        private val lock = Any()
        private const val PREFS_NAME = "phonemon_cert_prefs"
        private const val KEY_ENC_PASS = "p12_pass_enc"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "phonemon_p12_pass_key"
        private const val AES_GCM = "AES/GCM/NoPadding"
    }
}
