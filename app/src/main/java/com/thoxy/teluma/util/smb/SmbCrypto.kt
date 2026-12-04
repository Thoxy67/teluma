package com.thoxy.teluma.util.smb

import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The primitives SMB needs that Android's JCA lacks (MD4, RC4, AES-CMAC, AES-CCM), written out here, and the ones it
 * has (HMAC-MD5, HMAC-SHA256, AES-GCM) behind one name each.
 */
object SmbCrypto {
    /** MD4 (RFC 1320), for the NT hash of the password */
    fun md4(msg: ByteArray): ByteArray {
        val bitLen = msg.size.toLong() * 8
        val padLen = ((56 - (msg.size + 1) % 64) + 64) % 64
        val m = ByteArray(msg.size + 1 + padLen + 8)
        System.arraycopy(msg, 0, m, 0, msg.size)
        m[msg.size] = 0x80.toByte()
        for (i in 0 until 8) m[m.size - 8 + i] = (bitLen ushr (8 * i)).toByte()
        var a = 0x67452301; var b = 0xefcdab89.toInt(); var c = 0x98badcfe.toInt(); var d = 0x10325476
        val x = IntArray(16)
        for (blk in m.indices step 64) {
            for (i in 0 until 16) x[i] = le32(m, blk + 4 * i)
            val aa = a; val bb = b; val cc = c; val dd = d
            fun f(x: Int, y: Int, z: Int) = (x and y) or (x.inv() and z)
            fun g(x: Int, y: Int, z: Int) = (x and y) or (x and z) or (y and z)
            fun h(x: Int, y: Int, z: Int) = x xor y xor z
            val s1 = intArrayOf(3, 7, 11, 19)
            for (i in 0 until 16) {
                val t = Integer.rotateLeft(a + f(b, c, d) + x[i], s1[i % 4]); a = d; d = c; c = b; b = t
            }
            val s2 = intArrayOf(3, 5, 9, 13)
            for (i in 0 until 16) {
                val k = (i % 4) * 4 + i / 4
                val t = Integer.rotateLeft(a + g(b, c, d) + x[k] + 0x5a827999, s2[i % 4]); a = d; d = c; c = b; b = t
            }
            val s3 = intArrayOf(3, 9, 11, 15)
            val order = intArrayOf(0, 8, 4, 12, 2, 10, 6, 14, 1, 9, 5, 13, 3, 11, 7, 15)
            for (i in 0 until 16) {
                val t = Integer.rotateLeft(a + h(b, c, d) + x[order[i]] + 0x6ed9eba1, s3[i % 4]); a = d; d = c; c = b; b = t
            }
            a += aa; b += bb; c += cc; d += dd
        }
        val out = ByteArray(16)
        for ((i, v) in intArrayOf(a, b, c, d).withIndex()) for (j in 0 until 4) out[4 * i + j] = (v ushr (8 * j)).toByte()
        return out
    }

    private fun le32(b: ByteArray, o: Int) =
        (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8) or ((b[o + 2].toInt() and 0xff) shl 16) or ((b[o + 3].toInt() and 0xff) shl 24)

    /** RC4, for the NTLM key exchange (encrypting the random session key) */
    fun rc4(key: ByteArray, data: ByteArray): ByteArray {
        val s = IntArray(256) { it }
        var j = 0
        for (i in 0 until 256) {
            j = (j + s[i] + (key[i % key.size].toInt() and 0xff)) and 0xff
            val t = s[i]; s[i] = s[j]; s[j] = t
        }
        val out = ByteArray(data.size)
        var i = 0; j = 0
        for (k in data.indices) {
            i = (i + 1) and 0xff; j = (j + s[i]) and 0xff
            val t = s[i]; s[i] = s[j]; s[j] = t
            out[k] = (data[k].toInt() xor s[(s[i] + s[j]) and 0xff]).toByte()
        }
        return out
    }

    fun hmac(alg: String, key: ByteArray, vararg parts: ByteArray): ByteArray {
        val m = Mac.getInstance(alg)
        m.init(SecretKeySpec(key, alg))
        for (p in parts) m.update(p)
        return m.doFinal()
    }
    fun hmacMd5(key: ByteArray, vararg parts: ByteArray) = hmac("HmacMD5", key, *parts)
    fun hmacSha256(key: ByteArray, vararg parts: ByteArray) = hmac("HmacSHA256", key, *parts)

    // one AES block at a time, as AES-CMAC and AES-CCM are built (RFC 4493, RFC 3610): ECB is the bare block cipher here
    @android.annotation.SuppressLint("GetInstance")
    private fun aesBlock(key: ByteArray): Cipher = Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES")) }

    /** AES-CMAC (RFC 4493), the signature of SMB 3.x */
    fun cmac(key: ByteArray, msg: ByteArray, off: Int = 0, len: Int = msg.size): ByteArray {
        val aes = aesBlock(key)
        val l = aes.doFinal(ByteArray(16))
        val k1 = dbl(l); val k2 = dbl(k1)
        val n = if (len == 0) 1 else (len + 15) / 16
        val complete = len > 0 && len % 16 == 0
        var x = ByteArray(16)
        val blk = ByteArray(16)
        for (i in 0 until n) {
            val start = off + i * 16
            if (i < n - 1) {
                for (j in 0 until 16) blk[j] = (x[j].toInt() xor msg[start + j].toInt()).toByte()
            } else {
                val last = ByteArray(16)
                val rem = len - i * 16
                System.arraycopy(msg, start, last, 0, rem)
                if (complete) for (j in 0 until 16) last[j] = (last[j].toInt() xor k1[j].toInt()).toByte()
                else { last[rem] = 0x80.toByte(); for (j in 0 until 16) last[j] = (last[j].toInt() xor k2[j].toInt()).toByte() }
                for (j in 0 until 16) blk[j] = (x[j].toInt() xor last[j].toInt()).toByte()
            }
            x = aes.doFinal(blk)
        }
        return x
    }

    private fun dbl(b: ByteArray): ByteArray {
        val o = ByteArray(16)
        var carry = 0
        for (i in 15 downTo 0) { val v = (b[i].toInt() and 0xff); o[i] = ((v shl 1) or carry).toByte(); carry = v ushr 7 }
        if (b[0].toInt() and 0x80 != 0) o[15] = (o[15].toInt() xor 0x87).toByte()
        return o
    }

    /**
     * AES-CCM (RFC 3610 / SP 800-38C): [nonce] of 7..13 bytes, [tagLen] bytes of tag. Encrypts [data] and returns the
     * ciphertext followed by the tag; with [decrypt] [data] is ciphertext + tag and the plaintext comes back (or an
     * exception when the tag is wrong).
     */
    fun ccm(key: ByteArray, nonce: ByteArray, aad: ByteArray, data: ByteArray, tagLen: Int, decrypt: Boolean): ByteArray {
        val aes = aesBlock(key)
        val q = 15 - nonce.size
        val pLen = if (decrypt) data.size - tagLen else data.size
        require(pLen >= 0)
        fun ctr(i: Long): ByteArray {
            val a = ByteArray(16)
            a[0] = (q - 1).toByte()
            System.arraycopy(nonce, 0, a, 1, nonce.size)
            for (j in 0 until q) a[15 - j] = (i ushr (8 * j)).toByte()
            return aes.doFinal(a)
        }
        val out = ByteArray(pLen)
        var i = 0
        var block = 1L
        while (i < pLen) {
            val s = ctr(block++)
            val n = minOf(16, pLen - i)
            for (j in 0 until n) out[i + j] = (data[i + j].toInt() xor s[j].toInt()).toByte()
            i += n
        }
        val plain = if (decrypt) out else data
        // CBC-MAC over B0, the associated data and the plaintext
        val b0 = ByteArray(16)
        b0[0] = ((if (aad.isNotEmpty()) 0x40 else 0) or (((tagLen - 2) / 2) shl 3) or (q - 1)).toByte()
        System.arraycopy(nonce, 0, b0, 1, nonce.size)
        for (j in 0 until q) b0[15 - j] = (pLen.toLong() ushr (8 * j)).toByte()
        var x = aes.doFinal(b0)
        fun absorb(buf: ByteArray) {
            var p = 0
            while (p < buf.size) {
                val blk = ByteArray(16)
                System.arraycopy(buf, p, blk, 0, minOf(16, buf.size - p))
                for (j in 0 until 16) blk[j] = (blk[j].toInt() xor x[j].toInt()).toByte()
                x = aes.doFinal(blk); p += 16
            }
        }
        if (aad.isNotEmpty()) {
            val hdr = if (aad.size < 0xff00) byteArrayOf((aad.size ushr 8).toByte(), aad.size.toByte())
                else byteArrayOf(0xff.toByte(), 0xfe.toByte(), (aad.size ushr 24).toByte(), (aad.size ushr 16).toByte(), (aad.size ushr 8).toByte(), aad.size.toByte())
            absorb(hdr + aad)
        }
        if (plain.size == pLen) absorb(plain) else absorb(plain.copyOf(pLen))
        val s0 = ctr(0)
        val tag = ByteArray(tagLen) { (x[it].toInt() xor s0[it].toInt()).toByte() }
        if (!decrypt) return out + tag
        var diff = 0
        for (j in 0 until tagLen) diff = diff or (tag[j].toInt() xor data[pLen + j].toInt())
        if (diff != 0) throw java.security.GeneralSecurityException("CCM tag mismatch")
        return out
    }

    /** AES-GCM with a 12-byte nonce and a 16-byte tag (ciphertext + tag, as [ccm]) */
    fun gcm(key: ByteArray, nonce: ByteArray, aad: ByteArray, data: ByteArray, decrypt: Boolean): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(if (decrypt) Cipher.DECRYPT_MODE else Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        c.updateAAD(aad)
        return c.doFinal(data)
    }

    /** SP 800-108 KDF in counter mode with HMAC-SHA256, L = 128 bits: the SMB 3.x signing and encryption keys */
    fun kdf(key: ByteArray, label: ByteArray, context: ByteArray): ByteArray =
        hmacSha256(key, byteArrayOf(0, 0, 0, 1), label, byteArrayOf(0), context, byteArrayOf(0, 0, 0, 128.toByte())).copyOf(16)
}
