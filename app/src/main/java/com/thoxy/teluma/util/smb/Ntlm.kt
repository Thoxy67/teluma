package com.thoxy.teluma.util.smb

import java.io.ByteArrayOutputStream
import java.security.SecureRandom

/**
 * NTLMv2 (MS-NLMP) as SMB's session setup carries it: NEGOTIATE, the server's CHALLENGE, then AUTHENTICATE with the
 * NTLMv2 response, the key exchange (RC4) and the MIC. An empty user name signs in anonymously (no session key).
 */
class Ntlm(private val user: String, private val password: String, private val domain: String, private val workstation: String = "TELUMA") {
    companion object {
        const val UNICODE = 0x00000001; const val REQUEST_TARGET = 0x00000004; const val SIGN = 0x00000010; const val SEAL = 0x00000020
        const val NTLM = 0x00000200; const val ANONYMOUS = 0x00000800; const val ALWAYS_SIGN = 0x00008000
        const val EXTENDED_SESSIONSECURITY = 0x00080000; const val TARGET_INFO = 0x00800000; const val VERSION = 0x02000000
        const val N128 = 0x20000000; const val KEY_EXCH = 0x40000000; const val N56 = 0x80000000.toInt()
        private val SIGNATURE = "NTLMSSP\u0000".toByteArray(Charsets.US_ASCII)
        private const val AV_EOL = 0; const val AV_FLAGS = 6; const val AV_TIMESTAMP = 7

        fun ntowfv2(password: String, user: String, domain: String): ByteArray =
            SmbCrypto.hmacMd5(SmbCrypto.md4(password.toByteArray(Charsets.UTF_16LE)), (user.uppercase() + domain).toByteArray(Charsets.UTF_16LE))

        /** NTProofStr, the NT response (NTProofStr + temp) and the session base key for [temp] (MS-NLMP 3.3.2) */
        fun ntlmv2(responseKey: ByteArray, serverChallenge: ByteArray, temp: ByteArray): Pair<ByteArray, ByteArray> {
            val proof = SmbCrypto.hmacMd5(responseKey, serverChallenge, temp)
            return (proof + temp) to SmbCrypto.hmacMd5(responseKey, proof)
        }

        fun lmv2(responseKey: ByteArray, serverChallenge: ByteArray, clientChallenge: ByteArray) =
            SmbCrypto.hmacMd5(responseKey, serverChallenge, clientChallenge) + clientChallenge

        /** temp of the NTLMv2 response: header, time (100 ns since 1601), client challenge and the AV pairs */
        fun temp(time: ByteArray, clientChallenge: ByteArray, avPairs: ByteArray): ByteArray =
            byteArrayOf(1, 1, 0, 0, 0, 0, 0, 0) + time + clientChallenge + ByteArray(4) + avPairs + ByteArray(4)

        fun fileTime(ms: Long): ByteArray { val t = (ms + 11644473600000L) * 10000; return ByteArray(8) { (t ushr (8 * it)).toByte() } }
    }

    val anonymous get() = user.isEmpty()
    private var negotiateMsg = ByteArray(0)
    /** the key that signs (16 bytes); null for an anonymous session */
    var sessionKey: ByteArray? = null; private set
    var random: SecureRandom = SecureRandom()
    /** tests: fixed time instead of the clock or the server's timestamp */
    var fixedTime: ByteArray? = null

    fun negotiate(): ByteArray {
        val flags = UNICODE or REQUEST_TARGET or SIGN or SEAL or NTLM or ALWAYS_SIGN or EXTENDED_SESSIONSECURITY or TARGET_INFO or
            VERSION or N128 or KEY_EXCH or N56 or (if (anonymous) ANONYMOUS else 0)
        val b = Le()
        b.bytes(SIGNATURE); b.i32(1); b.i32(flags)
        b.i16(0); b.i16(0); b.i32(40) // domain
        b.i16(0); b.i16(0); b.i32(40) // workstation
        b.bytes(byteArrayOf(10, 0, 0x4a, 0x61, 0, 0, 0, 15)) // version 10.0.24906, NTLM revision 15
        negotiateMsg = b.toByteArray()
        return negotiateMsg
    }

    /** the AUTHENTICATE message answering [challenge] */
    fun authenticate(challenge: ByteArray): ByteArray {
        require(challenge.size >= 32 && challenge.copyOf(8).contentEquals(SIGNATURE) && le32(challenge, 8) == 2) { "not an NTLM challenge" }
        val flags = le32(challenge, 20)
        val serverChallenge = challenge.copyOfRange(24, 32)
        val ti = if (challenge.size >= 48) {
            val len = le16(challenge, 40); val off = le32(challenge, 44)
            if (len > 0 && off + len <= challenge.size) challenge.copyOfRange(off, off + len) else ByteArray(0)
        } else ByteArray(0)
        val domainB = domain.toByteArray(Charsets.UTF_16LE)
        val userB = user.toByteArray(Charsets.UTF_16LE)
        val wsB = workstation.toByteArray(Charsets.UTF_16LE)
        val lm: ByteArray; val nt: ByteArray
        var encKey = ByteArray(0)
        var useMic = false
        if (anonymous) {
            lm = ByteArray(1); nt = ByteArray(0)
            sessionKey = null
        } else {
            val key = ntowfv2(password, user, domain)
            val clientChallenge = ByteArray(8).also { random.nextBytes(it) }
            val serverTime = avValue(ti, AV_TIMESTAMP)
            val time = fixedTime ?: serverTime ?: fileTime(System.currentTimeMillis())
            useMic = serverTime != null
            val pairs = if (useMic) withMicFlag(ti) else ti
            val (ntResp, baseKey) = ntlmv2(key, serverChallenge, temp(time, clientChallenge, pairs))
            nt = ntResp
            // with a server timestamp the LMv2 response is left empty (zeros), as Windows does
            lm = if (serverTime != null) ByteArray(24) else lmv2(key, serverChallenge, clientChallenge)
            var exported = baseKey
            if (flags and KEY_EXCH != 0) {
                exported = ByteArray(16).also { random.nextBytes(it) }
                encKey = SmbCrypto.rc4(baseKey, exported)
            }
            sessionKey = exported
        }
        val outFlags = if (anonymous) (flags and (UNICODE or NTLM or EXTENDED_SESSIONSECURITY or TARGET_INFO or VERSION)) or ANONYMOUS
            else flags and (UNICODE or SIGN or SEAL or NTLM or ALWAYS_SIGN or EXTENDED_SESSIONSECURITY or TARGET_INFO or VERSION or N128 or KEY_EXCH or N56)
        // fixed part: 88 bytes (with the version and the MIC), then the payload
        var off = 88
        val b = Le()
        b.bytes(SIGNATURE); b.i32(3)
        fun field(len: Int) { b.i16(len); b.i16(len); b.i32(off); off += len }
        field(lm.size); field(nt.size); field(domainB.size); field(userB.size); field(wsB.size); field(encKey.size)
        b.i32(outFlags)
        b.bytes(byteArrayOf(10, 0, 0x4a, 0x61, 0, 0, 0, 15))
        b.bytes(ByteArray(16)) // MIC
        b.bytes(lm); b.bytes(nt); b.bytes(domainB); b.bytes(userB); b.bytes(wsB); b.bytes(encKey)
        val msg = b.toByteArray()
        if (useMic) sessionKey?.let { k -> System.arraycopy(SmbCrypto.hmacMd5(k, negotiateMsg, challenge, msg), 0, msg, 72, 16) }
        return msg
    }

    /**
     * The NTLM signature (MS-NLMP 3.4.4.2, extended session security, key exchange) of [msg] with sequence number 0:
     * SPNEGO's mechListMIC, which Samba asks for once the session has a key.
     */
    fun mic(msg: ByteArray): ByteArray? {
        val k = sessionKey ?: return null
        fun md5(vararg p: ByteArray) = java.security.MessageDigest.getInstance("MD5").run { p.forEach { update(it) }; digest() }
        val signKey = md5(k, "session key to client-to-server signing key magic constant\u0000".toByteArray(Charsets.US_ASCII))
        val sealKey = md5(k, "session key to client-to-server sealing key magic constant\u0000".toByteArray(Charsets.US_ASCII))
        val seq = ByteArray(4)
        val checksum = SmbCrypto.rc4(sealKey, SmbCrypto.hmacMd5(signKey, seq, msg).copyOf(8))
        return byteArrayOf(1, 0, 0, 0) + checksum + seq
    }

    private fun avPairs(ti: ByteArray): List<Pair<Int, ByteArray>> {
        val out = ArrayList<Pair<Int, ByteArray>>()
        var p = 0
        while (p + 4 <= ti.size) {
            val id = le16(ti, p); val len = le16(ti, p + 2)
            if (id == AV_EOL || p + 4 + len > ti.size) break
            out += id to ti.copyOfRange(p + 4, p + 4 + len)
            p += 4 + len
        }
        return out
    }

    private fun avValue(ti: ByteArray, id: Int) = avPairs(ti).firstOrNull { it.first == id }?.second

    /** the server's AV pairs with MsvAvFlags saying a MIC is present */
    private fun withMicFlag(ti: ByteArray): ByteArray {
        val b = Le()
        var had = false
        for ((id, v) in avPairs(ti)) {
            if (id == AV_FLAGS && v.size == 4) { had = true; b.i16(id); b.i16(4); b.i32(le32(v, 0) or 2) }
            else { b.i16(id); b.i16(v.size); b.bytes(v) }
        }
        if (!had) { b.i16(AV_FLAGS); b.i16(4); b.i32(2) }
        b.i16(AV_EOL); b.i16(0)
        return b.toByteArray()
    }
}

/** little-endian writer */
internal class Le : ByteArrayOutputStream() {
    fun i8(v: Int) = apply { write(v) }
    fun i16(v: Int) = apply { write(v); write(v ushr 8) }
    fun i32(v: Int) = apply { i16(v); i16(v ushr 16) }
    fun i64(v: Long) = apply { i32(v.toInt()); i32((v ushr 32).toInt()) }
    fun bytes(b: ByteArray) = apply { write(b, 0, b.size) }
    fun zeros(n: Int) = apply { repeat(n) { write(0) } }
    fun pad8() = apply { while (size() % 8 != 0) write(0) }
    fun set16(at: Int, v: Int) { buf[at] = v.toByte(); buf[at + 1] = (v ushr 8).toByte() }
    fun set32(at: Int, v: Int) { set16(at, v); set16(at + 2, v ushr 16) }
}

internal fun le16(b: ByteArray, o: Int) = (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8)
internal fun le32(b: ByteArray, o: Int) = le16(b, o) or (le16(b, o + 2) shl 16)
internal fun le64(b: ByteArray, o: Int) = (le32(b, o).toLong() and 0xffffffffL) or (le32(b, o + 4).toLong() shl 32)

/**
 * The SPNEGO wrapping (RFC 4178) of the NTLM tokens: NegTokenInit offering NTLMSSP, then NegTokenResp. Only the DER
 * this exchange needs.
 */
object Spnego {
    private val NTLMSSP_OID = byteArrayOf(0x2b, 0x06, 0x01, 0x04, 0x01, 0x82.toByte(), 0x37, 0x02, 0x02, 0x0a)
    private val SPNEGO_OID = byteArrayOf(0x2b, 0x06, 0x01, 0x05, 0x05, 0x02)

    private fun len(n: Int): ByteArray = when {
        n < 0x80 -> byteArrayOf(n.toByte())
        n < 0x100 -> byteArrayOf(0x81.toByte(), n.toByte())
        n < 0x10000 -> byteArrayOf(0x82.toByte(), (n ushr 8).toByte(), n.toByte())
        else -> byteArrayOf(0x83.toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte())
    }
    private fun tlv(tag: Int, v: ByteArray) = byteArrayOf(tag.toByte()) + len(v.size) + v

    /** GSS-API InitialContextToken: SPNEGO OID + NegTokenInit { mechTypes [NTLMSSP], mechToken } */
    fun init(ntlm: ByteArray): ByteArray {
        val mechTypes = tlv(0xa0, this.mechTypes)
        val mechToken = tlv(0xa2, tlv(0x04, ntlm))
        return tlv(0x60, tlv(0x06, SPNEGO_OID) + tlv(0xa0, tlv(0x30, mechTypes + mechToken)))
    }

    /** the mechTypes list of [init], which the mechListMIC signs */
    val mechTypes: ByteArray get() = tlv(0x30, tlv(0x06, NTLMSSP_OID))

    /** NegTokenResp { responseToken, mechListMIC } */
    fun resp(ntlm: ByteArray, mic: ByteArray? = null): ByteArray =
        tlv(0xa1, tlv(0x30, tlv(0xa2, tlv(0x04, ntlm)) + (mic?.let { tlv(0xa3, tlv(0x04, it)) } ?: ByteArray(0))))

    /** the NTLMSSP message inside a server token: found by its signature, whatever the DER around it */
    fun ntlmOf(token: ByteArray): ByteArray? {
        val sig = "NTLMSSP\u0000".toByteArray(Charsets.US_ASCII)
        // the OCTET STRING holding it: its length comes just before the signature
        outer@ for (i in 0..token.size - sig.size) {
            for (j in sig.indices) if (token[i + j] != sig[j]) continue@outer
            // walk back over the length octets to the 0x04 tag
            for (h in 1..4) {
                val t = i - h - 1
                if (t < 0) break
                if (token[t].toInt() != 0x04) continue
                val first = token[t + 1].toInt() and 0xff
                val l = if (first < 0x80 && h == 1) first else if (first == 0x80 + h - 1) (1 until h).fold(0) { a, k -> (a shl 8) or (token[t + 1 + k].toInt() and 0xff) } else -1
                if (l > 0 && i + l <= token.size) return token.copyOfRange(i, i + l)
            }
            return token.copyOfRange(i, token.size)
        }
        return null
    }
}
