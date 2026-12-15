package com.phonemon.app.security

import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import java.io.ByteArrayInputStream
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManager
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Builds an OkHttpClient with an optional PKCS#12 client certificate and custom CA bundle.
 */
object MtlsSslContextBuilder {
    data class TlsMaterial(
        val sslContext: SSLContext,
        val trustManager: X509TrustManager
    )

    fun buildTlsMaterial(
        clientP12Bytes: ByteArray?,
        clientP12Password: CharArray?,
        customCaPemBytes: ByteArray? = null
    ): TlsMaterial {
        val keyManagers: Array<KeyManager>? = if (clientP12Bytes != null && clientP12Bytes.isNotEmpty()) {
            val p12Store = KeyStore.getInstance("PKCS12")
            val pass = clientP12Password ?: CharArray(0)
            p12Store.load(ByteArrayInputStream(clientP12Bytes), pass)
            var hasKeyEntry = false
            val aliases = p12Store.aliases()
            while (aliases.hasMoreElements()) {
                val alias = aliases.nextElement()
                if (p12Store.isKeyEntry(alias)) {
                    hasKeyEntry = true
                    break
                }
            }
            require(hasKeyEntry) { "PKCS#12 bundle contains no private key entry." }
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            kmf.init(p12Store, pass)
            kmf.keyManagers
        } else {
            null
        }

        val trustManager = buildTrustManager(customCaPemBytes)
        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(keyManagers, arrayOf(trustManager), SecureRandom())
        return TlsMaterial(sslContext = sslContext, trustManager = trustManager)
    }

    fun buildClient(
        clientP12Bytes: ByteArray?,
        clientP12Password: CharArray?,
        customCaPemBytes: ByteArray? = null,
        connectTimeoutSec: Long = 15,
        readTimeoutSec: Long = 30,
        callTimeoutSec: Long = 60
    ): OkHttpClient {
        val tls = buildTlsMaterial(clientP12Bytes, clientP12Password, customCaPemBytes)
        return OkHttpClient.Builder()
            .sslSocketFactory(tls.sslContext.socketFactory, tls.trustManager)
            .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(connectTimeoutSec, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSec, TimeUnit.SECONDS)
            .writeTimeout(readTimeoutSec, TimeUnit.SECONDS)
            .callTimeout(callTimeoutSec, TimeUnit.SECONDS)
            .build()
    }

    private fun buildTrustManager(customCaPemBytes: ByteArray?): X509TrustManager {
        if (customCaPemBytes == null || customCaPemBytes.isEmpty()) {
            val defaultTmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            defaultTmf.init(null as KeyStore?)
            return defaultTmf.trustManagers.filterIsInstance<X509TrustManager>().first()
        }

        val ks = KeyStore.getInstance(KeyStore.getDefaultType())
        ks.load(null, null)

        // Trust system root CAs alongside custom CA certificates.
        // This keeps public server certificates valid when an operator also loads a custom CA.
        val systemTmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        systemTmf.init(null as KeyStore?)
        val systemTm = systemTmf.trustManagers.filterIsInstance<X509TrustManager>().first()
        systemTm.acceptedIssuers.forEachIndexed { idx, cert ->
            ks.setCertificateEntry("sys-$idx", cert)
        }

        val cf = CertificateFactory.getInstance("X.509")
        val customCerts = cf.generateCertificates(ByteArrayInputStream(customCaPemBytes))
        require(customCerts.isNotEmpty()) { "Custom CA file contains no X.509 certificates." }
        customCerts.forEachIndexed { idx, cert ->
            ks.setCertificateEntry("custom-ca-$idx", cert as X509Certificate)
        }

        val combinedTmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        combinedTmf.init(ks)
        return combinedTmf.trustManagers.filterIsInstance<X509TrustManager>().first()
    }
}
