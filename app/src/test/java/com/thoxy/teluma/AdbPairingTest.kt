package com.thoxy.teluma

import com.thoxy.teluma.util.Adb
import com.thoxy.teluma.util.AdbPairing
import com.thoxy.teluma.util.AdbTls
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

class AdbPairingTest {
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    /** RFC 5869 test cases 1 and 3 */
    @Test fun hkdf() {
        assertEquals("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
            hex(AdbPairing.hkdf(ByteArray(22) { 0x0b }, ByteArray(13) { it.toByte() }, ByteArray(10) { (0xf0 + it).toByte() }, 42)))
        assertEquals("8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8",
            hex(AdbPairing.hkdf(ByteArray(22) { 0x0b }, ByteArray(0), ByteArray(0), 42)))
    }

    /** adb's AES-128-GCM: HKDF key, nonce = message number little-endian, then zeros; each side counts its own */
    @Test fun aead() {
        val km = ByteArray(64) { it.toByte() }
        val a = AdbPairing.Aead(km)
        val b = AdbPairing.Aead(km)
        val first = a.encrypt("one".toByteArray())
        val second = a.encrypt("two".toByteArray())
        assertEquals(3 + 16, first.size)
        // the same as GCM with the expected key and nonces
        val key = SecretKeySpec(AdbPairing.hkdf(km, ByteArray(0), "adb pairing_auth aes-128-gcm key".toByteArray(), 16), "AES")
        val n1 = ByteArray(12).also { it[0] = 1 }
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, n1)) }
        assertArrayEquals(c.doFinal("two".toByteArray()), second)
        assertArrayEquals("one".toByteArray(), b.decrypt(first))
        assertArrayEquals("two".toByteArray(), b.decrypt(second))
        // another key: refused
        assertNull(AdbPairing.Aead(ByteArray(64)).decrypt(first))
    }

    @Test fun framing() {
        assertArrayEquals(byteArrayOf(1, 0, 0, 0, 0, 32), AdbPairing.header(AdbPairing.SPAKE2_MSG, 32))
        assertArrayEquals(byteArrayOf(1, 1, 0, 0, 0x20, 0x10), AdbPairing.header(AdbPairing.PEER_INFO, 8192 + 16))
        val out = ByteArrayOutputStream()
        AdbPairing.writePacket(out, AdbPairing.PEER_INFO, byteArrayOf(7, 8, 9))
        assertArrayEquals(byteArrayOf(7, 8, 9), AdbPairing.readPacket(ByteArrayInputStream(out.toByteArray()), AdbPairing.PEER_INFO))
        assertTrue(runCatching { AdbPairing.readPacket(ByteArrayInputStream(out.toByteArray()), AdbPairing.SPAKE2_MSG) }.isFailure)
        // another version, a size over the limit
        assertTrue(runCatching { AdbPairing.readPacket(ByteArrayInputStream(byteArrayOf(2, 1, 0, 0, 0, 1, 0)), AdbPairing.PEER_INFO) }.isFailure)
        assertTrue(runCatching { AdbPairing.readPacket(ByteArrayInputStream(byteArrayOf(1, 1, 0, 1, 0, 0)), AdbPairing.PEER_INFO) }.isFailure)
    }

    @Test fun peerInfo() {
        val p = AdbPairing.peerInfo("QUJD teluma@tv\u0000".toByteArray())
        assertEquals(8192, p.size)
        assertEquals(0, p[0].toInt())
        assertEquals("QUJD teluma@tv", String(p, 1, 14))
        assertEquals(0, p[15].toInt())
    }

    /** a whole exchange against the server role, over pipes: the same code gives each side the other's PeerInfo */
    private fun exchange(clientCode: String, serverCode: String): Pair<Result<ByteArray>, Result<ByteArray>> {
        val c2s = PipedOutputStream(); val sIn = PipedInputStream(c2s, 65536)
        val s2c = PipedOutputStream(); val cIn = PipedInputStream(s2c, 65536)
        val ekm = ByteArray(64) { (it * 3).toByte() }
        var server: Result<ByteArray>? = null
        val t = thread {
            server = runCatching {
                AdbPairing.exchange(sIn, s2c, serverCode.toByteArray() + ekm, AdbPairing.peerInfo("server".toByteArray()), client = false)
            }
            // adbd closes the connection when the client's PeerInfo does not decrypt
            s2c.close()
        }
        val client = runCatching { AdbPairing.exchange(cIn, c2s, clientCode.toByteArray() + ekm, AdbPairing.peerInfo("client".toByteArray())) }
        c2s.close()
        t.join(10_000)
        return client to server!!
    }

    @Test fun pairingExchange() {
        val (c, s) = exchange("482913", "482913")
        assertEquals("server", String(c.getOrThrow(), 1, 6))
        assertEquals("client", String(s.getOrThrow(), 1, 6))
    }

    @Test fun wrongCode() {
        val (c, s) = exchange("482913", "482914")
        assertTrue(c.exceptionOrNull() is AdbPairing.WrongCode)
        assertTrue(s.exceptionOrNull() is IOException)
    }

    /** the client certificate: self-signed by the ADB key, carrying its public key */
    @Test fun certificate() {
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val cert = AdbTls.certificate(kp.private, kp.public as RSAPublicKey)
        cert.verify(kp.public)
        cert.checkValidity()
        assertEquals(kp.public, cert.publicKey)
        assertEquals(3, cert.version)
        assertEquals("CN=teluma", cert.subjectX500Principal.name)
    }

    /** the public key as adb writes it: base64 of Android's 524-byte RSA structure, then a name */
    @Test fun adbPublicKey() {
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val s = String(Adb.publicKey(kp.public as RSAPublicKey))
        assertTrue(s.endsWith(" teluma@tv\u0000"))
        val raw = java.util.Base64.getDecoder().decode(s.substringBefore(' '))
        assertEquals(524, raw.size)
        assertEquals(64, raw[0].toInt())
    }
}
