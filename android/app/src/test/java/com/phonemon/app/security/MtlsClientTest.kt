package com.phonemon.app.security

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.SocketException
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException

class MtlsClientTest {
    @Test
    fun presentsClientCertificateToMtlsServerAndRejectsUnauthenticatedClient() {
        val ca = createCa("PhoneMon Test CA")
        val serverCert = createServerCert(ca)
        val clientCert = HeldCertificate.Builder()
            .signedBy(ca)
            .commonName("kid-pixel-7a")
            .build()

        val server = startMtlsServer(serverCert, ca, requireClientAuth = true)
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"status":"ok"}"""))

        var mtlsClient: OkHttpClient? = null
        var noCertClient: OkHttpClient? = null
        try {
            val password = "test-p12-password"
            val p12Bytes = exportPkcs12(clientCert, ca, password.toCharArray())
            val caPemBytes = ca.certificatePem().toByteArray(Charsets.UTF_8)

            // 1. Authenticated mTLS client succeeds and presents CN=kid-pixel-7a.
            mtlsClient = MtlsSslContextBuilder.buildClient(
                clientP12Bytes = p12Bytes,
                clientP12Password = password.toCharArray(),
                customCaPemBytes = caPemBytes
            )
            val url = server.url("/ingest/v1/ping")
            mtlsClient.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                assertEquals(200, resp.code)
                assertTrue(resp.body!!.string().contains("ok"))
            }

            val recorded = server.takeRequest()
            val peerCert = recorded.handshake!!.peerPrincipal!!.name
            assertTrue("Expected CN=kid-pixel-7a in $peerCert", peerCert.contains("CN=kid-pixel-7a"))

            // 2. Client without a client certificate fails mTLS handshake.
            noCertClient = MtlsSslContextBuilder.buildClient(
                clientP12Bytes = null,
                clientP12Password = null,
                customCaPemBytes = caPemBytes
            )
            try {
                noCertClient.newCall(Request.Builder().url(url).get().build()).execute().use {
                    fail("Expected TLS handshake failure without client certificate.")
                }
            } catch (_: SSLException) {
                // Expected TLS alert for missing client certificate.
            } catch (_: SocketException) {
                // Some JDK versions close the socket with SocketException on TLS alert_bad_certificate.
            }

            // 3. Wrong PKCS#12 password fails immediately when building the client.
            try {
                MtlsSslContextBuilder.buildClient(
                    clientP12Bytes = p12Bytes,
                    clientP12Password = "wrong-password".toCharArray(),
                    customCaPemBytes = caPemBytes
                )
                fail("Expected IOException or UnrecoverableKeyException for wrong PKCS#12 password.")
            } catch (_: IOException) {
                // Expected when KeyStore.load rejects the PKCS#12 MAC or password.
            } catch (_: UnrecoverableKeyException) {
                // Expected when KeyManagerFactory rejects the private key password.
            }
        } finally {
            shutdownClient(mtlsClient)
            shutdownClient(noCertClient)
            server.shutdown()
        }
    }

    @Test
    fun rejectsUntrustedServerCa() {
        val serverCa = createCa("Untrusted Server CA")
        val otherCa = createCa("Other Trusted CA")
        val serverCert = createServerCert(serverCa)
        val server = startMtlsServer(serverCert, serverCa, requireClientAuth = false)
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"status":"ok"}"""))

        var client: OkHttpClient? = null
        try {
            client = MtlsSslContextBuilder.buildClient(
                clientP12Bytes = null,
                clientP12Password = null,
                customCaPemBytes = otherCa.certificatePem().toByteArray(Charsets.UTF_8)
            )
            val url = server.url("/ingest/v1/ping")
            try {
                client.newCall(Request.Builder().url(url).get().build()).execute().use {
                    fail("Expected SSLHandshakeException for untrusted server CA.")
                }
            } catch (_: SSLHandshakeException) {
                // Expected when server certificate does not chain to any trusted CA.
            }
        } finally {
            shutdownClient(client)
            server.shutdown()
        }
    }

    @Test
    fun rejectsKeylessPkcs12Bundle() {
        val ca = createCa("Keyless Test CA")
        val password = "bundle-password".toCharArray()
        val ks = KeyStore.getInstance("PKCS12")
        ks.load(null, null)
        ks.setCertificateEntry("ca-only", ca.certificate)
        val out = ByteArrayOutputStream()
        ks.store(out, password)

        try {
            MtlsSslContextBuilder.buildTlsMaterial(
                clientP12Bytes = out.toByteArray(),
                clientP12Password = password,
                customCaPemBytes = null
            )
            fail("Expected IllegalArgumentException for PKCS#12 bundle without a private key.")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("private key"))
        }
    }

    @Test
    fun rejectsCorruptCustomCaPem() {
        val corruptPem = "not-a-valid-pem-certificate".toByteArray(Charsets.UTF_8)
        try {
            MtlsSslContextBuilder.buildTlsMaterial(
                clientP12Bytes = null,
                clientP12Password = null,
                customCaPemBytes = corruptPem
            )
            fail("Expected CertificateException or IllegalArgumentException for corrupt CA PEM.")
        } catch (_: CertificateException) {
            // Expected when CertificateFactory rejects invalid PEM syntax.
        } catch (_: IllegalArgumentException) {
            // Expected when CertificateFactory produces zero certificates.
        }
    }

    @Test
    fun refusesHttpRedirects() {
        val ca = createCa("Redirect Test CA")
        val serverCert = createServerCert(ca)
        val server = startMtlsServer(serverCert, ca, requireClientAuth = false)
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .addHeader("Location", "https://example.invalid/steal")
                .setBody("redirected")
        )

        var client: OkHttpClient? = null
        try {
            client = MtlsSslContextBuilder.buildClient(
                clientP12Bytes = null,
                clientP12Password = null,
                customCaPemBytes = ca.certificatePem().toByteArray(Charsets.UTF_8)
            )
            val url = server.url("/ingest/v1/report")
            client.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                assertEquals(302, resp.code)
            }
            assertEquals(1, server.requestCount)
        } finally {
            shutdownClient(client)
            server.shutdown()
        }
    }

    @Test
    fun configuresDefaultTimeoutsAndDisablesRedirects() {
        var defaultClient: OkHttpClient? = null
        var customClient: OkHttpClient? = null
        try {
            defaultClient = MtlsSslContextBuilder.buildClient(
                clientP12Bytes = null,
                clientP12Password = null,
                customCaPemBytes = null
            )
            assertEquals(15_000, defaultClient.connectTimeoutMillis)
            assertEquals(30_000, defaultClient.readTimeoutMillis)
            assertEquals(30_000, defaultClient.writeTimeoutMillis)
            assertEquals(60_000, defaultClient.callTimeoutMillis)
            assertFalse(defaultClient.followRedirects)
            assertFalse(defaultClient.followSslRedirects)

            customClient = MtlsSslContextBuilder.buildClient(
                clientP12Bytes = null,
                clientP12Password = null,
                customCaPemBytes = null,
                connectTimeoutSec = 5,
                readTimeoutSec = 10,
                callTimeoutSec = 25
            )
            assertEquals(5_000, customClient.connectTimeoutMillis)
            assertEquals(10_000, customClient.readTimeoutMillis)
            assertEquals(10_000, customClient.writeTimeoutMillis)
            assertEquals(25_000, customClient.callTimeoutMillis)
        } finally {
            shutdownClient(defaultClient)
            shutdownClient(customClient)
        }
    }

    private fun createCa(commonName: String): HeldCertificate {
        return HeldCertificate.Builder()
            .certificateAuthority(1)
            .commonName(commonName)
            .build()
    }

    private fun createServerCert(ca: HeldCertificate): HeldCertificate {
        val localhost = InetAddress.getByName("127.0.0.1").canonicalHostName
        return HeldCertificate.Builder()
            .signedBy(ca)
            .addSubjectAlternativeName("127.0.0.1")
            .addSubjectAlternativeName("localhost")
            .addSubjectAlternativeName(localhost)
            .commonName("localhost")
            .build()
    }

    private fun startMtlsServer(
        serverCert: HeldCertificate,
        ca: HeldCertificate,
        requireClientAuth: Boolean
    ): MockWebServer {
        val serverHandshake = HandshakeCertificates.Builder()
            .heldCertificate(serverCert, ca.certificate)
            .addTrustedCertificate(ca.certificate)
            .build()
        val server = MockWebServer()
        server.useHttps(serverHandshake.sslSocketFactory(), false)
        if (requireClientAuth) {
            server.requireClientAuth()
        }
        server.start()
        return server
    }

    private fun exportPkcs12(
        held: HeldCertificate,
        ca: HeldCertificate,
        password: CharArray
    ): ByteArray {
        val ks = KeyStore.getInstance("PKCS12")
        ks.load(null, null)
        val chain = arrayOf<X509Certificate>(held.certificate, ca.certificate)
        ks.setKeyEntry("client", held.keyPair.private, password, chain)
        val out = ByteArrayOutputStream()
        ks.store(out, password)
        return out.toByteArray()
    }

    private fun shutdownClient(client: OkHttpClient?) {
        if (client == null) return
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }
}
