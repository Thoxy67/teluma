package com.thoxy.teluma.util

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * SPAKE2 the way BoringSSL does it (crypto/curve25519/spake25519.c): the only variant `adb pair` speaks. Ed25519
 * points, BoringSSL's M and N, the cofactor folded into the private scalar, its "password scalar hack" (the password
 * scalar made a multiple of 8 by adding multiples of the group order) and its transcript: SHA-512 over
 * length-prefixed names, messages, shared point and password hash. The key is 64 bytes.
 *
 * Plain [BigInteger] arithmetic, not constant time: it runs once, for a pairing over this device's own loopback.
 *
 * [alice] is the pairing client (adb's names: "adb pair client\0" for it, "adb pair server\0" for the device).
 * [privateKey] is for tests only (a scalar before the cofactor); normally random.
 */
class Spake2(private val alice: Boolean, private val myName: ByteArray, private val theirName: ByteArray, password: ByteArray,
             privateKey: BigInteger? = null) {
    private val passwordHash: ByteArray = sha512(password)
    private val passwordScalar: BigInteger
    private val privateScalar: BigInteger

    /** the 32 bytes to send the peer */
    val message: ByteArray

    init {
        // random 64 bytes reduced mod l, times the cofactor 8 (so the peer's point loses any small-order part)
        privateScalar = (privateKey ?: le(ByteArray(64).also { SecureRandom().nextBytes(it) })).mod(Ed25519.L).shiftLeft(3)
        var w = le(passwordHash).mod(Ed25519.L)
        // BoringSSL's fix of a missing left shift: l, 2l, 4l added in turn (each test on the value so far) until w % 8 == 0
        if (w.testBit(0)) w += Ed25519.L
        if (w.testBit(1)) w += Ed25519.L.shiftLeft(1)
        if (w.testBit(2)) w += Ed25519.L.shiftLeft(2)
        passwordScalar = w
        val mask = Ed25519.mul(if (alice) Ed25519.M else Ed25519.N, passwordScalar)
        message = Ed25519.encode(Ed25519.add(Ed25519.mul(Ed25519.B, privateScalar), mask))
    }

    /** The shared 64-byte key from the peer's message; throws when it is no point of the curve. */
    fun finish(their: ByteArray): ByteArray {
        require(their.size == 32) { "SPAKE2 message of ${their.size} bytes" }
        val q = Ed25519.decode(their) ?: throw IllegalArgumentException("SPAKE2 message is not a point")
        val peersMask = Ed25519.mul(if (alice) Ed25519.N else Ed25519.M, passwordScalar)
        val shared = Ed25519.encode(Ed25519.mul(Ed25519.add(q, Ed25519.neg(peersMask)), privateScalar))
        val sha = MessageDigest.getInstance("SHA-512")
        fun put(b: ByteArray) {
            var n = b.size.toLong()
            for (i in 0 until 8) { sha.update((n and 0xff).toByte()); n = n ushr 8 }
            sha.update(b)
        }
        if (alice) { put(myName); put(theirName); put(message); put(their) }
        else { put(theirName); put(myName); put(their); put(message) }
        put(shared)
        put(passwordHash)
        return sha.digest()
    }

    companion object {
        fun sha512(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-512").digest(b)
        /** little-endian unsigned */
        fun le(b: ByteArray): BigInteger = BigInteger(1, b.reversedArray())
    }
}

/** Twisted Edwards curve -x² + y² = 1 + d·x²·y² over 2^255 - 19, extended coordinates (X, Y, Z, T), x = X/Z, y = Y/Z, xy = T/Z. */
object Ed25519 {
    val P: BigInteger = BigInteger.ONE.shiftLeft(255) - BigInteger.valueOf(19)
    /** order of the prime-order subgroup */
    val L: BigInteger = BigInteger.ONE.shiftLeft(252) + BigInteger("27742317777372353535851937790883648493")
    private val D: BigInteger = BigInteger.valueOf(-121665).mod(P) * BigInteger.valueOf(121666).modInverse(P) % P
    private val D2 = D.shiftLeft(1) % P
    private val SQRT_M1: BigInteger = BigInteger.valueOf(2).modPow((P - BigInteger.ONE).shiftRight(2), P)

    class Point(val x: BigInteger, val y: BigInteger, val z: BigInteger, val t: BigInteger)

    val ZERO = Point(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
    val B: Point = decode(hex("5866666666666666666666666666666666666666666666666666666666666666"))!!
    /** BoringSSL's points: SHA-256 of "edwards25519 point generation seed (M)" / "(N)", decoded (see Spake2Test) */
    val M: Point = decode(hex("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e"))!!
    val N: Point = decode(hex("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778"))!!

    /** complete addition (add-2008-hwcd-3, a = -1): also right for doubling and the neutral point */
    fun add(p: Point, q: Point): Point {
        val a = (p.y - p.x) * (q.y - q.x) % P
        val b = (p.y + p.x) * (q.y + q.x) % P
        val c = p.t * D2 % P * q.t % P
        val d = p.z.shiftLeft(1) * q.z % P
        val e = b - a; val f = d - c; val g = d + c; val h = b + a
        return Point((e * f).mod(P), (g * h).mod(P), (f * g).mod(P), (e * h).mod(P))
    }

    fun neg(p: Point) = Point((P - p.x).mod(P), p.y, p.z, (P - p.t).mod(P))

    /** [k]·[p] for any k >= 0 (not reduced: the cofactor matters) */
    fun mul(p: Point, k: BigInteger): Point {
        var r = ZERO
        for (i in k.bitLength() - 1 downTo 0) {
            r = add(r, r)
            if (k.testBit(i)) r = add(r, p)
        }
        return r
    }

    /** 32 bytes: y little-endian, the parity of x in the top bit */
    fun encode(p: Point): ByteArray {
        val zi = p.z.modInverse(P)
        val x = p.x * zi % P
        val y = p.y * zi % P
        val out = ByteArray(32)
        val yb = y.toByteArray().reversedArray() // little-endian, maybe with a sign byte at the end
        for (i in 0 until minOf(32, yb.size)) out[i] = yb[i]
        if (x.testBit(0)) out[31] = (out[31].toInt() or 0x80).toByte()
        return out
    }

    /** The point of [s], or null when there is none (as BoringSSL's x25519_ge_frombytes_vartime). */
    fun decode(s: ByteArray): Point? {
        if (s.size != 32) return null
        val sign = (s[31].toInt() ushr 7) and 1
        val y = Spake2.le(s.copyOf().also { it[31] = (it[31].toInt() and 0x7f).toByte() }).mod(P)
        val yy = y * y % P
        val u = (yy - BigInteger.ONE).mod(P)
        val v = (D * yy + BigInteger.ONE) % P
        val xx = u * v.modInverse(P) % P
        var x = xx.modPow((P + BigInteger.valueOf(3)).shiftRight(3), P)
        if (x * x % P != xx) x = x * SQRT_M1 % P
        if (x * x % P != xx) return null
        if ((if (x.testBit(0)) 1 else 0) != sign) x = (P - x).mod(P)
        return Point(x, y, BigInteger.ONE, x * y % P)
    }
}
