package com.thoxy.teluma.smb

import com.thoxy.teluma.util.smb.Ntlm
import com.thoxy.teluma.util.smb.Smb2
import com.thoxy.teluma.util.smb.SmbCrypto
import com.thoxy.teluma.util.smb.Spnego
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class SmbUnitTest {
    private fun hex(s: String) = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    @Test fun md4Rfc1320() {
        assertEquals("31d6cfe0d16ae931b73c59d7e0c089c0", SmbCrypto.md4(ByteArray(0)).hex())
        assertEquals("a448017aaf21d8525fc10ae87aa6729d", SmbCrypto.md4("abc".toByteArray()).hex())
        assertEquals("d9130a8164549fe818874806e1c7014b", SmbCrypto.md4("message digest".toByteArray()).hex())
        assertEquals("e33b4ddc9c38f2199c3e7b164fcc0536",
            SmbCrypto.md4("12345678901234567890123456789012345678901234567890123456789012345678901234567890".toByteArray()).hex())
    }

    @Test fun rc4() {
        assertEquals("bbf316e8d940af0ad3", SmbCrypto.rc4("Key".toByteArray(), "Plaintext".toByteArray()).hex())
        assertEquals("1021bf0420", SmbCrypto.rc4("Wiki".toByteArray(), "pedia".toByteArray()).hex())
    }

    @Test fun cmacRfc4493() {
        val k = hex("2b7e151628aed2a6abf7158809cf4f3c")
        assertEquals("bb1d6929e95937287fa37d129b756746", SmbCrypto.cmac(k, ByteArray(0)).hex())
        assertEquals("070a16b46b4d4144f79bdd9dd04a287c", SmbCrypto.cmac(k, hex("6bc1bee22e409f96e93d7e117393172a")).hex())
        // 100 bytes, against Python's cryptography
        val pt = ByteArray(100) { (it * 7).toByte() }
        assertEquals("a35472179ca9ffd9e5030d773097991a", SmbCrypto.cmac(ByteArray(16) { it.toByte() }, pt).hex())
    }

    @Test fun ccmRfc3610Vector1() {
        val key = hex("c0c1c2c3c4c5c6c7c8c9cacbcccdcecf")
        val nonce = hex("00000003020100a0a1a2a3a4a5")
        val aad = hex("0001020304050607")
        val pt = hex("08090a0b0c0d0e0f101112131415161718191a1b1c1d1e")
        val ct = SmbCrypto.ccm(key, nonce, aad, pt, 8, false)
        assertEquals("588c979a61c663d2f066d0c2c0f989806d5f6b61dac38417e8d12cfdf926e0", ct.hex())
        assertArrayEquals(pt, SmbCrypto.ccm(key, nonce, aad, ct, 8, true))
    }

    @Test fun ccmAsSmb() {
        // SMB's shape (11-byte nonce, 32-byte AAD, 16-byte tag), against Python's cryptography
        val key = ByteArray(16) { it.toByte() }
        val nonce = ByteArray(11) { (0x20 + it).toByte() }
        val aad = ByteArray(32) { (0x40 + it).toByte() }
        val pt = ByteArray(100) { (it * 7).toByte() }
        val ct = SmbCrypto.ccm(key, nonce, aad, pt, 16, false)
        assertEquals("d8f421f51425f6b73f896791544bd9d0c5b158386e6df9270a49b65f03eecb04d5677a69de389129c76680da178e9e7895c2f23eba16df15d213f202" +
            "b22c8bb3d060bc32b5ea49e9e5453d88cdf307ce9030466d3e5bbe37cdf0a6b3334b5574643f1612a1b71deceeb76411946317c4cb625f59", ct.hex())
        assertArrayEquals(pt, SmbCrypto.ccm(key, nonce, aad, ct, 16, true))
        ct[3] = (ct[3].toInt() xor 1).toByte()
        assertTrue(runCatching { SmbCrypto.ccm(key, nonce, aad, ct, 16, true) }.isFailure)
    }

    @Test fun kdfSmb30Signing() {
        // SP 800-108 counter mode, against Python's cryptography (KBKDFHMAC)
        val k = SmbCrypto.kdf(ByteArray(16) { it.toByte() }, "SMB2AESCMAC\u0000".toByteArray(), "SmbSign\u0000".toByteArray())
        assertEquals("6234814cbb8ea9227440ebfeb5eacbe1", k.hex())
    }

    @Test fun signing() {
        val key = hex("8de40ccadbc14a82f15cb0ad0de95ca3")
        val msg = ByteArray(104)
        msg[0] = 0xfe.toByte(); msg[1] = 'S'.code.toByte(); msg[2] = 'M'.code.toByte(); msg[3] = 'B'.code.toByte(); msg[4] = 64; msg[16] = 8
        for (i in 0 until 40) msg[64 + i] = i.toByte()
        // against Python's hmac and cryptography
        assertEquals("29201141b8df9970d3928511d9dd8635", Smb2.signature(Smb2.D210, key, msg).hex())
        assertEquals("995ac2a8b9d28bb2b1b041b412ed73ab", Smb2.signature(Smb2.D311, key, msg).hex())
    }

    /** MS-NLMP 4.2.4 (NTLMv2 authentication) */
    @Test fun ntlmv2MsNlmp() {
        val key = Ntlm.ntowfv2("Password", "User", "Domain")
        assertEquals("0c868a403bfd7a93a3001ef22ef02e3f", key.hex())
        val serverChallenge = hex("0123456789abcdef")
        val clientChallenge = hex("aaaaaaaaaaaaaaaa")
        assertEquals("86c35097ac9cec102554764a57cccc19aaaaaaaaaaaaaaaa", Ntlm.lmv2(key, serverChallenge, clientChallenge).hex())
        val av = ByteBuffer.allocate(4 + 12 + 4 + 12 + 4).order(ByteOrder.LITTLE_ENDIAN)
        av.putShort(2).putShort(12).put("Domain".toByteArray(Charsets.UTF_16LE))
        av.putShort(1).putShort(12).put("Server".toByteArray(Charsets.UTF_16LE))
        av.putInt(0)
        val temp = Ntlm.temp(ByteArray(8), clientChallenge, av.array())
        val (nt, baseKey) = Ntlm.ntlmv2(key, serverChallenge, temp)
        assertEquals("68cd0ab851e51c96aabc927bebef6a1c", nt.copyOf(16).hex())
        assertEquals("8de40ccadbc14a82f15cb0ad0de95ca3", baseKey.hex())
        assertEquals("c5dad2544fc9799094ce1ce90bc9d03e", SmbCrypto.rc4(baseKey, ByteArray(16) { 0x55 }).hex())
    }

    @Test fun ntlmMessages() {
        val n = Ntlm("User", "Password", "Domain")
        val neg = n.negotiate()
        assertEquals("NTLMSSP", String(neg, 0, 7))
        // a challenge with a timestamp: the MIC is set and the LM response is zeros
        val ti = ByteBuffer.allocate(4 + 12 + 12 + 4).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(2).putShort(12).put("Domain".toByteArray(Charsets.UTF_16LE)).putShort(7).putShort(8).putLong(1L).putInt(0).array()
        val ch = ByteBuffer.allocate(48 + ti.size).order(ByteOrder.LITTLE_ENDIAN)
        ch.put("NTLMSSP\u0000".toByteArray()).putInt(2).putShort(0).putShort(0).putInt(48)
            .putInt(Ntlm.UNICODE or Ntlm.KEY_EXCH or Ntlm.TARGET_INFO or Ntlm.EXTENDED_SESSIONSECURITY)
            .put(hex("0123456789abcdef")).putLong(0).putShort(ti.size.toShort()).putShort(ti.size.toShort()).putInt(48).put(ti)
        val auth = n.authenticate(ch.array())
        assertEquals(3, auth[8].toInt())
        assertTrue(auth.copyOfRange(72, 88).any { it != 0.toByte() })
        val lmLen = (auth[12].toInt() and 0xff); val lmOff = (auth[16].toInt() and 0xff)
        assertEquals(24, lmLen)
        assertTrue(auth.copyOfRange(lmOff, lmOff + 24).all { it == 0.toByte() })
        assertEquals(16, n.sessionKey!!.size)
        // SPNEGO wrapping finds the token back
        assertArrayEquals(neg, Spnego.ntlmOf(Spnego.init(neg)))
        assertArrayEquals(auth, Spnego.ntlmOf(Spnego.resp(auth)))
        // anonymous: empty NT response, no key
        val a = Ntlm("", "", "")
        a.negotiate()
        a.authenticate(ch.array())
        assertEquals(null, a.sessionKey)
    }

    @Test fun header() {
        val h = Smb2.header(Smb2.READ, 0x1122334455L, 0x77L, 9, 2, 256).toByteArray()
        assertEquals(64, h.size)
        assertEquals(0xfe.toByte(), h[0])
        val m = Smb2.Msg(h + ByteArray(8))
        assertEquals(Smb2.READ, m.cmd)
        assertEquals(0x1122334455L, m.mid)
        assertEquals(9, m.treeId)
        assertEquals(0x77L, m.sessionId)
        assertEquals(256, m.credits)
    }

    @Test fun directoryListing() {
        fun entry(name: String, dir: Boolean, size: Long, last: Boolean): ByteArray {
            val n = name.toByteArray(Charsets.UTF_16LE)
            val len = (64 + n.size + 7) and 7.inv()
            val b = ByteBuffer.allocate(len).order(ByteOrder.LITTLE_ENDIAN)
            b.putInt(if (last) 0 else len).putInt(0).putLong(0).putLong(0)
            b.putLong((1_700_000_000_000L + 11644473600000L) * 10000).putLong(0).putLong(size).putLong(0)
            b.putInt(if (dir) 0x10 else 0x80).putInt(n.size).put(n)
            return b.array()
        }
        val buf = entry(".", true, 0, false) + entry("..", true, 0, false) + entry("Recordings", true, 0, false) + entry("été.ts", false, 123456789L, true)
        val l = Smb2.parseDirectory(buf, 0, buf.size)
        assertEquals(2, l.size)
        assertEquals("Recordings", l[0].name); assertTrue(l[0].dir)
        assertEquals("été.ts", l[1].name); assertEquals(123456789L, l[1].size); assertEquals(1_700_000_000_000L, l[1].mtime)
    }

    /** the numbers of a listing are the server's: none leads out of the answer or in circles (SEC-13) */
    @Test fun aListingThatLies() {
        fun entry(next: Int, nameLen: Int) = ByteBuffer.allocate(66).order(ByteOrder.LITTLE_ENDIAN).putInt(0, next).putInt(60, nameLen).put(64, 'a'.code.toByte()).array()
        assertEquals(listOf("a"), Smb2.parseDirectory(entry(0, 2), 0, 66).map { it.name })
        assertEquals(1, Smb2.parseDirectory(entry(-66, 2), 0, 66).size)
        assertEquals(1, Smb2.parseDirectory(entry(Int.MAX_VALUE, 2), 0, 66).size)
        assertEquals(0, Smb2.parseDirectory(entry(0, -1), 0, 66).size)
        assertEquals(0, Smb2.parseDirectory(entry(0, Int.MAX_VALUE), 0, 66).size)
        assertEquals(1, Smb2.parseDirectory(entry(0, 2), 0, Int.MAX_VALUE).size)
    }
}
