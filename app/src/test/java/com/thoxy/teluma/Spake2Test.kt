package com.thoxy.teluma

import com.thoxy.teluma.util.AdbPairing
import com.thoxy.teluma.util.Ed25519
import com.thoxy.teluma.util.Spake2
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import java.math.BigInteger
import java.security.MessageDigest

class Spake2Test {
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    /** BoringSSL's M and N: the first SHA-256 chain value of their seed that decodes to a point */
    @Test fun pointsComeFromTheirSeeds() {
        for ((seed, point) in listOf("M" to Ed25519.M, "N" to Ed25519.N)) {
            var v = MessageDigest.getInstance("SHA-256").digest("edwards25519 point generation seed ($seed)".toByteArray())
            while (Ed25519.decode(v) == null) v = MessageDigest.getInstance("SHA-256").digest(v)
            assertEquals(hex(v), hex(Ed25519.encode(point)))
        }
        assertEquals("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e", hex(Ed25519.encode(Ed25519.M)))
        assertEquals("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778", hex(Ed25519.encode(Ed25519.N)))
    }

    /** RFC 8032 test 1: the public key of a secret key (scalar multiplication of the base point, encoding) */
    @Test fun ed25519PublicKey() {
        val h = MessageDigest.getInstance("SHA-512").digest(hex("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60"))
        var a = Spake2.le(h.copyOf(32))
        a = a.andNot(BigInteger.valueOf(7)).clearBit(255).setBit(254)
        assertEquals("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a", hex(Ed25519.encode(Ed25519.mul(Ed25519.B, a))))
    }

    @Test fun groupOrder() {
        assertEquals(hex(Ed25519.encode(Ed25519.ZERO)), hex(Ed25519.encode(Ed25519.mul(Ed25519.B, Ed25519.L))))
        // M and N have a small-order part (that is why BoringSSL makes the password scalar a multiple of 8)
        assertFalse(hex(Ed25519.encode(Ed25519.ZERO)) == hex(Ed25519.encode(Ed25519.mul(Ed25519.M, Ed25519.L))) &&
            hex(Ed25519.encode(Ed25519.ZERO)) == hex(Ed25519.encode(Ed25519.mul(Ed25519.N, Ed25519.L))))
        assertArrayEquals(Ed25519.encode(Ed25519.B), Ed25519.encode(Ed25519.decode(Ed25519.encode(Ed25519.B))!!))
    }

    private fun pair(a: String, b: String, ka: BigInteger? = null, kb: BigInteger? = null): Pair<ByteArray, ByteArray> {
        val alice = Spake2(true, AdbPairing.CLIENT_NAME, AdbPairing.SERVER_NAME, a.toByteArray(), ka)
        val bob = Spake2(false, AdbPairing.SERVER_NAME, AdbPairing.CLIENT_NAME, b.toByteArray(), kb)
        return alice.finish(bob.message) to bob.finish(alice.message)
    }

    @Test fun bothSidesDeriveTheSameKey() {
        repeat(4) {
            val (a, b) = pair("123456", "123456")
            assertEquals(64, a.size)
            assertArrayEquals(a, b)
        }
        // fixed private keys: deterministic
        val k1 = pair("000000", "000000", BigInteger.valueOf(12345), BigInteger.valueOf(67890))
        val k2 = pair("000000", "000000", BigInteger.valueOf(12345), BigInteger.valueOf(67890))
        assertArrayEquals(k1.first, k2.first)
    }

    @Test fun differentPasswordsDifferentKeys() {
        val (a, b) = pair("123456", "123457")
        assertFalse(a.contentEquals(b))
    }

    @Test fun refusesWhatIsNoPoint() {
        // y = 2 has no x on the curve
        assertNull(Ed25519.decode(ByteArray(32).also { it[0] = 2 }))
        val alice = Spake2(true, AdbPairing.CLIENT_NAME, AdbPairing.SERVER_NAME, "1".toByteArray())
        assertEquals(true, runCatching { alice.finish(ByteArray(32).also { it[0] = 2 }) }.isFailure)
        assertEquals(true, runCatching { alice.finish(ByteArray(31)) }.isFailure)
    }
}
