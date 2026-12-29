package com.thoxy.teluma.feature.link

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The device link's crypto (taken from Akari's watch party): scrypt, AES-GCM and SHA-256.
 */
internal object LinkCrypto {
    val random = SecureRandom()

    fun sha256(vararg parts: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").run {
        parts.forEach(::update)
        digest()
    }

    /** SHA-256 of [label]'s UTF-8 followed by [data]. */
    fun labelled(label: String, data: ByteArray) = sha256(label.toByteArray(Charsets.UTF_8), data)

    fun hex(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            out.append(DIGITS[(b.toInt() shr 4) and 15]).append(DIGITS[b.toInt() and 15])
        }
        return out.toString()
    }

    fun unhex(s: String): ByteArray {
        require(s.length % 2 == 0)
        return ByteArray(s.length / 2) { ((Character.digit(s[2 * it], 16) shl 4) or Character.digit(s[2 * it + 1], 16)).toByte() }
    }

    private const val DIGITS = "0123456789abcdef"

    fun randomBytes(n: Int) = ByteArray(n).also(random::nextBytes)

    // ───── AES-256-GCM: a 12-byte nonce, then the ciphertext and its 16-byte tag ─────

    fun seal(key: ByteArray, text: String, nonce: ByteArray = randomBytes(12)): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        return nonce + cipher.doFinal(text.toByteArray(Charsets.UTF_8))
    }

    /** Opens [seal]'s output; throws when it was made with another key or tampered with. */
    fun unseal(key: ByteArray, sealed: ByteArray): String {
        require(sealed.size >= 12 + 16) { "Too short" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, sealed, 0, 12))
        val plain = cipher.doFinal(sealed, 12, sealed.size - 12)
        // Strict: malformed text is as bad as a wrong key.
        return Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(plain)).toString()
    }

    // ───── scrypt (RFC 7914) ─────

    fun scrypt(password: ByteArray, salt: ByteArray, n: Int, r: Int, p: Int, length: Int): ByteArray {
        require(n > 1 && n and (n - 1) == 0) { "N must be a power of 2" }
        val blockBytes = 128 * r
        val b = pbkdf2(password, salt, p * blockBytes)
        val x = IntArray(32 * r)
        val v = IntArray(32 * r * n)
        val scratch = IntArray(32 * r)
        for (block in 0 until p) {
            val off = block * blockBytes
            for (k in 0 until 32 * r) x[k] = le32(b, off + 4 * k)
            for (iter in 0 until n) {
                System.arraycopy(x, 0, v, iter * 32 * r, 32 * r)
                blockMix(x, scratch, r)
            }
            for (iter in 0 until n) {
                val j = x[(2 * r - 1) * 16] and (n - 1)
                val vo = j * 32 * r
                for (k in 0 until 32 * r) x[k] = x[k] xor v[vo + k]
                blockMix(x, scratch, r)
            }
            for (k in 0 until 32 * r) {
                val w = x[k]
                b[off + 4 * k] = w.toByte()
                b[off + 4 * k + 1] = (w ushr 8).toByte()
                b[off + 4 * k + 2] = (w ushr 16).toByte()
                b[off + 4 * k + 3] = (w ushr 24).toByte()
            }
        }
        return pbkdf2(password, b, length)
    }

    private fun le32(b: ByteArray, o: Int) =
        (b[o].toInt() and 255) or ((b[o + 1].toInt() and 255) shl 8) or ((b[o + 2].toInt() and 255) shl 16) or ((b[o + 3].toInt() and 255) shl 24)

    /** PBKDF2-HMAC-SHA256 with one iteration, all scrypt needs. */
    private fun pbkdf2(password: ByteArray, salt: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        // An empty key isn't allowed by SecretKeySpec; scrypt's passwords here never are.
        mac.init(SecretKeySpec(password, "HmacSHA256"))
        val out = ByteArray(length)
        var i = 1
        var at = 0
        while (at < length) {
            mac.update(salt)
            mac.update(byteArrayOf((i ushr 24).toByte(), (i ushr 16).toByte(), (i ushr 8).toByte(), i.toByte()))
            val t = mac.doFinal()
            System.arraycopy(t, 0, out, at, minOf(t.size, length - at))
            at += t.size
            i++
        }
        return out
    }

    private fun blockMix(b: IntArray, y: IntArray, r: Int) {
        val x = IntArray(16)
        System.arraycopy(b, (2 * r - 1) * 16, x, 0, 16)
        for (i in 0 until 2 * r) {
            for (k in 0 until 16) x[k] = x[k] xor b[i * 16 + k]
            salsa8(x)
            // Even blocks to the first half, odd to the second.
            val to = (i / 2 + (i % 2) * r) * 16
            System.arraycopy(x, 0, y, to, 16)
        }
        System.arraycopy(y, 0, b, 0, 32 * r)
    }

    private fun salsa8(b: IntArray) {
        val x = b.copyOf()
        fun r(a: Int, n: Int) = (a shl n) or (a ushr (32 - n))
        repeat(4) {
            x[4] = x[4] xor r(x[0] + x[12], 7); x[8] = x[8] xor r(x[4] + x[0], 9)
            x[12] = x[12] xor r(x[8] + x[4], 13); x[0] = x[0] xor r(x[12] + x[8], 18)
            x[9] = x[9] xor r(x[5] + x[1], 7); x[13] = x[13] xor r(x[9] + x[5], 9)
            x[1] = x[1] xor r(x[13] + x[9], 13); x[5] = x[5] xor r(x[1] + x[13], 18)
            x[14] = x[14] xor r(x[10] + x[6], 7); x[2] = x[2] xor r(x[14] + x[10], 9)
            x[6] = x[6] xor r(x[2] + x[14], 13); x[10] = x[10] xor r(x[6] + x[2], 18)
            x[3] = x[3] xor r(x[15] + x[11], 7); x[7] = x[7] xor r(x[3] + x[15], 9)
            x[11] = x[11] xor r(x[7] + x[3], 13); x[15] = x[15] xor r(x[11] + x[7], 18)
            x[1] = x[1] xor r(x[0] + x[3], 7); x[2] = x[2] xor r(x[1] + x[0], 9)
            x[3] = x[3] xor r(x[2] + x[1], 13); x[0] = x[0] xor r(x[3] + x[2], 18)
            x[6] = x[6] xor r(x[5] + x[4], 7); x[7] = x[7] xor r(x[6] + x[5], 9)
            x[4] = x[4] xor r(x[7] + x[6], 13); x[5] = x[5] xor r(x[4] + x[7], 18)
            x[11] = x[11] xor r(x[10] + x[9], 7); x[8] = x[8] xor r(x[11] + x[10], 9)
            x[9] = x[9] xor r(x[8] + x[11], 13); x[10] = x[10] xor r(x[9] + x[8], 18)
            x[12] = x[12] xor r(x[15] + x[14], 7); x[13] = x[13] xor r(x[12] + x[15], 9)
            x[14] = x[14] xor r(x[13] + x[12], 13); x[15] = x[15] xor r(x[14] + x[13], 18)
        }
        for (i in 0 until 16) b[i] += x[i]
    }
}

/**
 * A key agreement for joining a group from the local network without typing its code (taken from Akari's TV link):
 * both sides make a P-256 key pair and swap the public points; the ECDH secret gives the 6 digits both screens show
 * (someone compares them and accepts) and the AES key the group's code then travels under.
 */
/**
 * Joining from the network without a key chosen to match (LINK-02): the joining device first sends a commitment to its
 * public key (SHA-256 of key and nonce), receives the member's key, then reveals its own; the member shows the 6
 * digits only once the reveal matches. A device in the middle can no longer answer with a key ground to give the
 * same digits on both screens: it must commit before it sees the member's key.
 */
internal object Join {
    fun commit(pub: ByteArray, nonce: ByteArray): String = LinkCrypto.hex(LinkCrypto.sha256(pub + nonce))
    fun verify(commit: String, pub: ByteArray, nonce: ByteArray): Boolean = commit.length == 64 && commit.equals(commit(pub, nonce), true)
    /** what the digits are worked out over besides the shared secret: both public keys, the joining device's first */
    fun transcript(joiner: ByteArray, member: ByteArray): ByteArray = joiner + member
}

internal class JoinKeys {
    private val pair = java.security.KeyPairGenerator.getInstance("EC").apply {
        initialize(java.security.spec.ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()

    /** The public point, uncompressed (0x04, x, y: 65 bytes). */
    val publicKey: ByteArray = encode((pair.public as java.security.interfaces.ECPublicKey).w)

    /** The digits to compare ("123 456") and the AES key, from the other side's public key; throws on a bad key. */
    fun agree(otherPublic: ByteArray, transcript: ByteArray? = null): Pair<String, ByteArray> {
        val ka = javax.crypto.KeyAgreement.getInstance("ECDH")
        ka.init(pair.private)
        ka.doPhase(decode(otherPublic), true)
        val shared = BigInteger(1, ka.generateSecret()).toString(16).padStart(64, '0').toByteArray(Charsets.UTF_8)
        // with the joining device's commitment ([Join]): the digits cover both public keys, and neither could be chosen
        // after seeing the other
        val d = if (transcript == null) LinkCrypto.labelled("code", shared) else LinkCrypto.labelled("code2", shared + transcript)
        val digits = (((d[0].toLong() and 0xff) shl 24) or ((d[1].toLong() and 0xff) shl 16) or ((d[2].toLong() and 0xff) shl 8) or (d[3].toLong() and 0xff)) % 1_000_000
        val code = digits.toString().padStart(6, '0')
        return "${code.substring(0, 3)} ${code.substring(3)}" to LinkCrypto.labelled("key", shared)
    }

    companion object {
        private fun bytes32(n: BigInteger): ByteArray {
            val raw = n.toByteArray()
            return when {
                raw.size == 32 -> raw
                raw.size > 32 -> raw.copyOfRange(raw.size - 32, raw.size)
                else -> ByteArray(32 - raw.size) + raw
            }
        }

        fun encode(w: java.security.spec.ECPoint): ByteArray = byteArrayOf(4) + bytes32(w.affineX) + bytes32(w.affineY)

        private val params by lazy {
            (java.security.KeyPairGenerator.getInstance("EC").apply { initialize(java.security.spec.ECGenParameterSpec("secp256r1")) }
                .generateKeyPair().public as java.security.interfaces.ECPublicKey).params
        }

        /** Reads an uncompressed P-256 point, refusing anything not on the curve. */
        fun decode(bytes: ByteArray): java.security.PublicKey {
            require(bytes.size == 65 && bytes[0] == 4.toByte()) { "Bad key" }
            val x = BigInteger(1, bytes.copyOfRange(1, 33))
            val y = BigInteger(1, bytes.copyOfRange(33, 65))
            val curve = params.curve
            val p = (curve.field as java.security.spec.ECFieldFp).p
            require(x < p && y < p) { "Bad key" }
            require(y.modPow(BigInteger.valueOf(2), p) == x.modPow(BigInteger.valueOf(3), p).add(curve.a.multiply(x)).add(curve.b).mod(p)) { "Bad key" }
            return java.security.KeyFactory.getInstance("EC").generatePublic(java.security.spec.ECPublicKeySpec(java.security.spec.ECPoint(x, y), params))
        }
    }
}
