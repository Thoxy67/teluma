package com.thoxy.teluma

import com.thoxy.teluma.player.CaBundle
import com.thoxy.teluma.player.Fault
import com.thoxy.teluma.player.Retry
import com.thoxy.teluma.util.AdbTls
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.security.KeyPairGenerator
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.interfaces.RSAPublicKey
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

class CaBundleTest {
    @Test fun writtenAsPem() {
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val c = AdbTls.certificate(kp.private, kp.public as RSAPublicKey)
        assertTrue(CaBundle.readable(c))
        val pem = CaBundle.mark(listOf("system:a.0")) + "\n" + CaBundle.pem(c.encoded)
        assertTrue(pem.lines().all { it.length <= 80 })
        val back = CertificateFactory.getInstance("X.509").generateCertificate(pem.substringAfter('\n').byteInputStream())
        assertArrayEquals(c.encoded, back.encoded)
    }

    @Test fun markFollowsTheStore() {
        assertEquals(CaBundle.mark(listOf("system:a.0", "user:b.0")), CaBundle.mark(listOf("system:a.0", "user:b.0")))
        assertNotEquals(CaBundle.mark(listOf("system:a.0")), CaBundle.mark(listOf("system:a.0", "user:b.0")))
    }

    @Test fun refusalsInTheLog() {
        assertTrue(CaBundle.refused("tls: Certificate verification failed.\n"))
        assertTrue(CaBundle.refused("mbedtls_ssl_handshake returned -0x2700"))
        assertTrue(CaBundle.refused("mbedtls_ssl_handshake returned -0x7680"))
        assertFalse(CaBundle.refused("mbedtls_ssl_handshake returned -0x7780"))
        assertFalse(CaBundle.refused("HTTP error 403 Forbidden"))
    }

    @Test fun certificateOrTheRestOfTls() {
        assertTrue(Retry.isCertificate(IOException("x", SSLHandshakeException("no").apply { initCause(CertificateException("expired")) })))
        assertTrue(Retry.isCertificate(IOException(SSLPeerUnverifiedException("Hostname not verified"))))
        // cut in the middle, or a version the two do not share: not the certificate
        assertFalse(Retry.isCertificate(IOException(SSLException("Connection reset"))))
        assertFalse(Retry.isCertificate(null))
        assertEquals(Fault.CERTIFICATE, Fault.of(Fault.CERTIFICATE_REFUSED))
    }
}
