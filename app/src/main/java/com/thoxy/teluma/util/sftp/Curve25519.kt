package com.thoxy.teluma.util.sftp

import java.math.BigInteger
import java.security.MessageDigest

/*
 * X25519 (RFC 7748) and Ed25519 (RFC 8032) in plain BigInteger arithmetic: Android 8 has neither in its JCA.
 * Not constant time; a handful of operations per connection, so speed is no concern.
 */

private val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
private val TWO: BigInteger = BigInteger.valueOf(2)

/** little-endian bytes to an unsigned integer */
private fun leInt(b: ByteArray, off: Int = 0, len: Int = b.size - off): BigInteger {
    val be = ByteArray(len) { b[off + len - 1 - it] }
    return BigInteger(1, be)
}

/** an unsigned integer to [n] little-endian bytes */
private fun leBytes(v: BigInteger, n: Int = 32): ByteArray {
    val be = v.toByteArray()
    val out = ByteArray(n)
    for (i in 0 until minOf(n, be.size)) out[i] = be[be.size - 1 - i]
    return out
}

internal object X25519 {
    private val A24 = BigInteger.valueOf(121665)
    private val BASE = ByteArray(32).also { it[0] = 9 }

    /** the X25519 function of RFC 7748 section 5: scalar [k] times the point of u-coordinate [u], both 32 bytes */
    fun scalarMult(k: ByteArray, u: ByteArray): ByteArray {
        require(k.size == 32 && u.size == 32)
        val ks = k.copyOf()
        ks[0] = (ks[0].toInt() and 248).toByte()
        ks[31] = ((ks[31].toInt() and 127) or 64).toByte()
        val us = u.copyOf()
        us[31] = (us[31].toInt() and 127).toByte()
        val scalar = leInt(ks)
        val x1 = leInt(us).mod(P)
        var x2 = BigInteger.ONE; var z2 = BigInteger.ZERO
        var x3 = x1; var z3 = BigInteger.ONE
        var swap = false
        for (t in 254 downTo 0) {
            val kt = scalar.testBit(t)
            if (swap != kt) { var tmp = x2; x2 = x3; x3 = tmp; tmp = z2; z2 = z3; z3 = tmp }
            swap = kt
            val a = x2.add(z2); val aa = a.multiply(a).mod(P)
            val b = x2.subtract(z2); val bb = b.multiply(b).mod(P)
            val e = aa.subtract(bb)
            val c = x3.add(z3); val d = x3.subtract(z3)
            val da = d.multiply(a).mod(P); val cb = c.multiply(b).mod(P)
            val s = da.add(cb); x3 = s.multiply(s).mod(P)
            val df = da.subtract(cb); z3 = x1.multiply(df.multiply(df).mod(P)).mod(P)
            x2 = aa.multiply(bb).mod(P)
            z2 = e.multiply(aa.add(A24.multiply(e))).mod(P)
        }
        if (swap) { x2 = x3; z2 = z3 }
        return leBytes(x2.multiply(z2.modPow(P.subtract(TWO), P)).mod(P))
    }

    fun publicKey(priv: ByteArray): ByteArray = scalarMult(priv, BASE)
}

internal object Ed25519 {
    private val D: BigInteger = BigInteger.valueOf(-121665).multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P)
    private val D2: BigInteger = D.shiftLeft(1).mod(P)
    private val SQRT_M1: BigInteger = TWO.modPow(P.subtract(BigInteger.ONE).shiftRight(2), P)
    /** the group order */
    val L: BigInteger = BigInteger.ONE.shiftLeft(252).add(BigInteger("27742317777372353535851937790883648493"))

    /** a point in extended coordinates (X:Y:Z:T), x = X/Z, y = Y/Z, xy = T/Z */
    private class Pt(val x: BigInteger, val y: BigInteger, val z: BigInteger, val t: BigInteger)

    private val ZERO_PT = Pt(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)
    private val B: Pt = run {
        val y = BigInteger.valueOf(4).multiply(BigInteger.valueOf(5).modInverse(P)).mod(P)
        val x = recoverX(y, 0)!!
        Pt(x, y, BigInteger.ONE, x.multiply(y).mod(P))
    }

    private fun add(p: Pt, q: Pt): Pt {
        val a = p.y.subtract(p.x).multiply(q.y.subtract(q.x)).mod(P)
        val b = p.y.add(p.x).multiply(q.y.add(q.x)).mod(P)
        val c = p.t.multiply(D2).mod(P).multiply(q.t).mod(P)
        val d = p.z.shiftLeft(1).multiply(q.z).mod(P)
        val e = b.subtract(a); val f = d.subtract(c); val g = d.add(c); val h = b.add(a)
        return Pt(e.multiply(f).mod(P), g.multiply(h).mod(P), f.multiply(g).mod(P), e.multiply(h).mod(P))
    }

    private fun mul(s: BigInteger, p: Pt): Pt {
        var q = ZERO_PT
        for (i in s.bitLength() - 1 downTo 0) {
            q = add(q, q)
            if (s.testBit(i)) q = add(q, p)
        }
        return q
    }

    private fun same(p: Pt, q: Pt): Boolean =
        p.x.multiply(q.z).subtract(q.x.multiply(p.z)).mod(P).signum() == 0 &&
            p.y.multiply(q.z).subtract(q.y.multiply(p.z)).mod(P).signum() == 0

    private fun recoverX(y: BigInteger, sign: Int): BigInteger? {
        if (y >= P) return null
        val y2 = y.multiply(y).mod(P)
        val x2 = y2.subtract(BigInteger.ONE).multiply(D.multiply(y2).add(BigInteger.ONE).modInverse(P)).mod(P)
        if (x2.signum() == 0) return if (sign == 1) null else BigInteger.ZERO
        var x = x2.modPow(P.add(BigInteger.valueOf(3)).shiftRight(3), P)
        if (x.multiply(x).subtract(x2).mod(P).signum() != 0) x = x.multiply(SQRT_M1).mod(P)
        if (x.multiply(x).subtract(x2).mod(P).signum() != 0) return null
        if (x.testBit(0) != (sign == 1)) x = P.subtract(x)
        return x
    }

    private fun encode(p: Pt): ByteArray {
        val zi = p.z.modInverse(P)
        val x = p.x.multiply(zi).mod(P); val y = p.y.multiply(zi).mod(P)
        val out = leBytes(y)
        if (x.testBit(0)) out[31] = (out[31].toInt() or 0x80).toByte()
        return out
    }

    private fun decode(b: ByteArray, off: Int = 0): Pt? {
        val c = b.copyOfRange(off, off + 32)
        val sign = (c[31].toInt() ushr 7) and 1
        c[31] = (c[31].toInt() and 0x7f).toByte()
        val y = leInt(c)
        val x = recoverX(y, sign) ?: return null
        return Pt(x, y, BigInteger.ONE, x.multiply(y).mod(P))
    }

    private fun sha512(vararg parts: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-512")
        for (p in parts) md.update(p)
        return md.digest()
    }

    private fun secretScalar(h: ByteArray): BigInteger {
        val a = h.copyOf(32)
        a[0] = (a[0].toInt() and 248).toByte()
        a[31] = ((a[31].toInt() and 127) or 64).toByte()
        return leInt(a)
    }

    /** the 32-byte public key of the 32-byte private key [seed] */
    fun publicKey(seed: ByteArray): ByteArray {
        require(seed.size == 32) { "an Ed25519 seed has 32 bytes" }
        return encode(mul(secretScalar(sha512(seed)), B))
    }

    /** the 64-byte signature of [msg] by the private key [seed] */
    fun sign(seed: ByteArray, msg: ByteArray): ByteArray {
        require(seed.size == 32) { "an Ed25519 seed has 32 bytes" }
        val h = sha512(seed)
        val s = secretScalar(h)
        val pub = encode(mul(s, B))
        val r = leInt(sha512(h.copyOfRange(32, 64), msg)).mod(L)
        val rEnc = encode(mul(r, B))
        val k = leInt(sha512(rEnc, pub, msg)).mod(L)
        val sv = r.add(k.multiply(s)).mod(L)
        return rEnc + leBytes(sv)
    }

    /** whether [sig] is a valid signature of [msg] by the public key [pub] */
    fun verify(pub: ByteArray, msg: ByteArray, sig: ByteArray): Boolean {
        if (pub.size != 32 || sig.size != 64) return false
        val a = decode(pub) ?: return false
        val r = decode(sig, 0) ?: return false
        val s = leInt(sig, 32, 32)
        if (s >= L) return false
        val k = leInt(sha512(sig.copyOfRange(0, 32), pub, msg)).mod(L)
        return same(mul(s, B), add(r, mul(k, a)))
    }
}
