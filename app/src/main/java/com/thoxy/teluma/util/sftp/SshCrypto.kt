package com.thoxy.teluma.util.sftp

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** The cipher and MAC of one direction once keys are in use: AES-CTR with an HMAC (encrypt-and-MAC or EtM), or AES-GCM. */
internal class PacketCrypto(val cipherName: String, macName: String?, key: ByteArray, private val iv: ByteArray, macKey: ByteArray?, val encrypt: Boolean) {
    val aead = cipherName.endsWith("-gcm@openssh.com")
    val etm = !aead && macName!!.endsWith("-etm@openssh.com")
    private val keySpec = SecretKeySpec(key, "AES")
    private val cipher: Cipher = if (aead) Cipher.getInstance("AES/GCM/NoPadding") else
        Cipher.getInstance("AES/CTR/NoPadding").apply {
            init(if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE, keySpec, IvParameterSpec(this@PacketCrypto.iv))
        }
    private val mac: Mac? = if (aead) null else Mac.getInstance(macAlgo(macName!!)).apply { init(SecretKeySpec(macKey, algorithm)) }
    /** bytes after the packet: the MAC or the GCM tag */
    val tagLen = if (aead) 16 else mac!!.macLength

    /** AES-CTR in place */
    fun ctr(b: ByteArray, off: Int, len: Int) {
        if (len > 0) cipher.update(b, off, len, b, off)
    }

    fun mac(seq: Int, b: ByteArray, off: Int, len: Int, out: ByteArray, outOff: Int) {
        val m = mac!!
        m.update((seq ushr 24).toByte()); m.update((seq ushr 16).toByte()); m.update((seq ushr 8).toByte()); m.update(seq.toByte())
        m.update(b, off, len)
        m.doFinal(out, outOff)
    }

    /** AES-GCM of [b] from 4 on ([len] bytes, the 4-byte length as associated data); the invocation counter steps per packet */
    fun gcm(b: ByteArray, len: Int, out: ByteArray): Int {
        cipher.init(if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(128, iv))
        cipher.updateAAD(b, 0, 4)
        val n = try { cipher.doFinal(b, 4, len, out, 4) } catch (e: javax.crypto.AEADBadTagException) {
            throw SshProtocolException("bad packet authentication tag")
        }
        // the 64-bit invocation counter in the last 8 bytes of the nonce
        var i = 11
        while (i >= 4) { iv[i] = (iv[i] + 1).toByte(); if (iv[i].toInt() != 0) break; i-- }
        return n
    }

    companion object {
        fun keyLen(cipher: String) = if (cipher.startsWith("aes256")) 32 else 16
        fun ivLen(cipher: String) = if (cipher.endsWith("-gcm@openssh.com")) 12 else 16
        fun macKeyLen(mac: String?) = when { mac == null -> 0; mac.startsWith("hmac-sha2-512") -> 64; else -> 32 }
        fun macAlgo(mac: String) = if (mac.startsWith("hmac-sha2-512")) "HmacSHA512" else "HmacSHA256"
    }
}

/** Writes binary packets (RFC 4253 section 6); [crypto] null before the first NEWKEYS. Not thread-safe. */
internal class PacketWriter(private val out: OutputStream) {
    var crypto: PacketCrypto? = null
    var seq = 0
    private val rnd = java.util.Random(SecureRandom().nextLong())
    private var tmp = ByteArray(0)

    fun write(payload: ByteArray, off: Int = 0, len: Int = payload.size - off) {
        val c = crypto
        val bs = if (c == null) 8 else 16
        val lenOutside = c != null && (c.aead || c.etm)
        var pad = bs - ((if (lenOutside) 1 else 5) + len) % bs
        if (pad < 4) pad += bs
        val plen = 1 + len + pad
        val total = 4 + plen + (c?.tagLen ?: 0)
        val b = ByteArray(total)
        b[0] = (plen ushr 24).toByte(); b[1] = (plen ushr 16).toByte(); b[2] = (plen ushr 8).toByte(); b[3] = plen.toByte()
        b[4] = pad.toByte()
        System.arraycopy(payload, off, b, 5, len)
        for (i in 5 + len until 4 + plen) b[i] = rnd.nextInt().toByte()
        when {
            c == null -> {}
            c.aead -> {
                if (tmp.size < total) tmp = ByteArray(total)
                c.gcm(b, plen, tmp)
                System.arraycopy(tmp, 4, b, 4, plen + 16)
            }
            c.etm -> { c.ctr(b, 4, plen); c.mac(seq, b, 0, 4 + plen, b, 4 + plen) }
            else -> { c.mac(seq, b, 0, 4 + plen, b, 4 + plen); c.ctr(b, 0, 4 + plen) }
        }
        out.write(b, 0, total)
        out.flush()
        seq++
    }
}

/** Reads binary packets; returns the payload. Not thread-safe. */
internal class PacketReader(private val inp: InputStream) {
    var crypto: PacketCrypto? = null
    var seq = 0

    private fun readFully(b: ByteArray, off: Int, len: Int) {
        var n = 0
        while (n < len) {
            val r = inp.read(b, off + n, len - n)
            if (r < 0) throw EOFException("connection closed by the server")
            n += r
        }
    }

    private fun checkLen(plen: Int, bs: Int, lenOutside: Boolean) {
        if (plen < 5 || plen > MAX_PACKET || (plen + if (lenOutside) 0 else 4) % bs != 0) throw SshProtocolException("bad packet length $plen")
    }

    fun read(): ByteArray {
        val c = crypto
        val head = ByteArray(16)
        val b: ByteArray
        val plen: Int
        when {
            c == null -> {
                readFully(head, 0, 4)
                plen = be32(head, 0)
                checkLen(plen, 8, false)
                b = ByteArray(4 + plen)
                System.arraycopy(head, 0, b, 0, 4)
                readFully(b, 4, plen)
            }
            c.aead -> {
                readFully(head, 0, 4)
                plen = be32(head, 0)
                checkLen(plen, 16, true)
                val enc = ByteArray(4 + plen + 16)
                System.arraycopy(head, 0, enc, 0, 4)
                readFully(enc, 4, plen + 16)
                b = ByteArray(4 + plen + 16)
                c.gcm(enc, plen + 16, b)
            }
            c.etm -> {
                readFully(head, 0, 4)
                plen = be32(head, 0)
                checkLen(plen, 16, true)
                b = ByteArray(4 + plen + c.tagLen)
                System.arraycopy(head, 0, b, 0, 4)
                readFully(b, 4, plen + c.tagLen)
                checkMac(c, b, 4 + plen)
                c.ctr(b, 4, plen)
            }
            else -> {
                readFully(head, 0, 16)
                c.ctr(head, 0, 16)
                plen = be32(head, 0)
                checkLen(plen, 16, false)
                b = ByteArray(4 + plen + c.tagLen)
                System.arraycopy(head, 0, b, 0, 16)
                readFully(b, 16, plen + 4 - 16 + c.tagLen)
                c.ctr(b, 16, plen + 4 - 16)
                checkMac(c, b, 4 + plen)
            }
        }
        val pad = b[4].toInt() and 0xff
        val len = plen - 1 - pad
        if (pad < 4 || len < 1) throw SshProtocolException("bad padding")
        seq++
        return b.copyOfRange(5, 5 + len)
    }

    private fun checkMac(c: PacketCrypto, b: ByteArray, macAt: Int) {
        val m = ByteArray(c.tagLen)
        c.mac(seq, b, 0, macAt, m, 0)
        if (!MessageDigest.isEqual(m, b.copyOfRange(macAt, macAt + c.tagLen))) throw SshProtocolException("bad packet MAC")
    }

    companion object { const val MAX_PACKET = 512 * 1024 }
}

internal object HostKeys {
    /** the OpenSSH fingerprint of a public key blob: "SHA256:" and the unpadded base64 of its SHA-256 */
    fun fingerprint(blob: ByteArray): String =
        "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(blob))

    /** the key type named in a public key blob ("ssh-ed25519", "ssh-rsa", "ecdsa-sha2-nistp256") */
    fun type(blob: ByteArray): String = Rd(blob).str()

    /**
     * Whether [sigBlob] (an SSH signature: name, then the signature) is the signature of [data] by the public key
     * [keyBlob] with the negotiated host key algorithm [alg].
     */
    fun verify(alg: String, keyBlob: ByteArray, sigBlob: ByteArray, data: ByteArray): Boolean {
        val k = Rd(keyBlob)
        val s = Rd(sigBlob)
        val sigName = s.str()
        val sig = s.bytes()
        if (sigName != alg) return false
        return when (alg) {
            "ssh-ed25519" -> {
                if (k.str() != "ssh-ed25519") return false
                Ed25519.verify(k.bytes(), data, sig)
            }
            "rsa-sha2-256", "rsa-sha2-512" -> {
                if (k.str() != "ssh-rsa") return false
                val e = k.mpint(); val n = k.mpint()
                val pub = KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(n, e))
                Signature.getInstance(if (alg == "rsa-sha2-256") "SHA256withRSA" else "SHA512withRSA").run {
                    initVerify(pub); update(data); verify(sig)
                }
            }
            "ecdsa-sha2-nistp256" -> {
                if (k.str() != alg || k.str() != "nistp256") return false
                val point = EcP256.decode(k.bytes())
                val pub = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, p256()))
                val rs = Rd(sig)
                val der = derSig(rs.mpint(), rs.mpint())
                Signature.getInstance("SHA256withECDSA").run { initVerify(pub); update(data); verify(der) }
            }
            else -> false
        }
    }

    private fun p256(): ECParameterSpec = try {
        AlgorithmParameters.getInstance("EC").run { init(ECGenParameterSpec("secp256r1")); getParameterSpec(ECParameterSpec::class.java) }
    } catch (e: Exception) {
        (KeyPairGenerator.getInstance("EC").run { initialize(ECGenParameterSpec("secp256r1")); generateKeyPair() }.public as ECPublicKey).params
    }

    /** an ECDSA signature (r, s) as a DER SEQUENCE of two INTEGERs */
    private fun derSig(r: BigInteger, s: BigInteger): ByteArray {
        val rb = r.toByteArray(); val sb = s.toByteArray()
        val body = byteArrayOf(2, rb.size.toByte()) + rb + byteArrayOf(2, sb.size.toByte()) + sb
        return byteArrayOf(0x30, body.size.toByte()) + body
    }
}

/** NIST P-256 points as SSH sends them: 0x04, then x and y on 32 bytes each (SEC1 uncompressed) */
internal object EcP256 {
    private fun b32(v: BigInteger): ByteArray {
        val b = v.toByteArray()
        return if (b.size >= 32) b.copyOfRange(b.size - 32, b.size) else ByteArray(32 - b.size) + b
    }
    fun encode(p: ECPoint): ByteArray = byteArrayOf(4) + b32(p.affineX) + b32(p.affineY)
    fun decode(q: ByteArray): ECPoint {
        if (q.size != 65 || q[0].toInt() != 4) throw SshProtocolException("bad P-256 point")
        return ECPoint(BigInteger(1, q.copyOfRange(1, 33)), BigInteger(1, q.copyOfRange(33, 65)))
    }
}

/** diffie-hellman-group14-sha256 (RFC 8268): the 2048-bit MODP group of RFC 3526, generator 2 */
internal object DhGroup14 {
    val P = BigInteger(
        "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74020BBEA63B139B22514A08798E3404DD" +
            "EF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED" +
            "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3DC2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F" +
            "83655D23DCA3AD961C62F356208552BB9ED529077096966D670C354E4ABC9804F1746C08CA18217C32905E462E36CE3B" +
            "E39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF6955817183995497CEA956AE515D2261898FA0510" +
            "15728E5A8AACAA68FFFFFFFFFFFFFFFF", 16)
    val G: BigInteger = BigInteger.valueOf(2)

    /** a private exponent: 512 random bits, twice the 256-bit security of the exchange hash */
    fun newPrivate(rnd: SecureRandom): BigInteger = BigInteger(512, rnd).setBit(511)
    fun public(x: BigInteger): BigInteger = G.modPow(x, P)
    /** the shared secret from the peer's public value [f]; rejects values outside 1 < f < p - 1 */
    fun shared(x: BigInteger, f: BigInteger): BigInteger {
        if (f <= BigInteger.ONE || f >= P.subtract(BigInteger.ONE)) throw SshProtocolException("bad DH value")
        return f.modPow(x, P)
    }
}

/** An SSH-level failure reported by the peer (DISCONNECT). */
class SshDisconnectException(val reason: Int, msg: String) : IOException(msg)
