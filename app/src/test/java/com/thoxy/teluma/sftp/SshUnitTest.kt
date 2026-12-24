package com.thoxy.teluma.sftp

import com.thoxy.teluma.util.sftp.DhGroup14
import com.thoxy.teluma.util.sftp.Ed25519
import com.thoxy.teluma.util.sftp.HostKeys
import com.thoxy.teluma.util.sftp.PacketCrypto
import com.thoxy.teluma.util.sftp.PacketReader
import com.thoxy.teluma.util.sftp.PacketWriter
import com.thoxy.teluma.util.sftp.Rd
import com.thoxy.teluma.util.sftp.SftpFramer
import com.thoxy.teluma.util.sftp.SftpSession
import com.thoxy.teluma.util.sftp.SshKeys
import com.thoxy.teluma.util.sftp.SshProtocolException
import com.thoxy.teluma.util.sftp.Wr
import com.thoxy.teluma.util.sftp.X25519
import com.thoxy.teluma.util.sftp.hex
import com.thoxy.teluma.util.sftp.unhex
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.math.BigInteger
import java.security.SecureRandom

class SshUnitTest {
    // ---- X25519, RFC 7748

    @Test fun x25519Section52() {
        assertEquals("c3da55379de9c6908e94ea4df28d084f32eccf03491c71f754b4075577a28552",
            X25519.scalarMult("a546e36bf0527c9d3b16154b82465edd62144c0ac1fc5a18506a2244ba449ac4".unhex(),
                "e6db6867583030db3594c1a424b15f7c726624ec26b3353b10a903a6d0ab1c4c".unhex()).hex())
        assertEquals("95cbde9476e8907d7aade45cb4b873f88b595a68799fa152e6f8f7647aac7957",
            X25519.scalarMult("4b66e9d4d1b4673c5ad22691957d6af5c11b6421e0ea01d42ca4169e7918ba0d".unhex(),
                "e5210f12786811d3f4b7959d0538ae2c31dbe7106fc03c3efc4cd549c715a493".unhex()).hex())
    }

    @Test fun x25519Iterated() {
        var k = ByteArray(32).also { it[0] = 9 }
        var u = k.copyOf()
        for (i in 1..1000) {
            val r = X25519.scalarMult(k, u)
            u = k; k = r
            if (i == 1) assertEquals("422c8e7a6227d7bca1350b3e2bb7279f7897b87bb6854b783c60e80311ae3079", k.hex())
        }
        assertEquals("684cf59ba83309552800ef566f2f4d3c1c3887c49360e3875f2eb94d99532c51", k.hex())
    }

    @Test fun x25519Section61() {
        val a = "77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a".unhex()
        val b = "5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb".unhex()
        val pa = X25519.publicKey(a); val pb = X25519.publicKey(b)
        assertEquals("8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a", pa.hex())
        assertEquals("de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f", pb.hex())
        val shared = "4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742"
        assertEquals(shared, X25519.scalarMult(a, pb).hex())
        assertEquals(shared, X25519.scalarMult(b, pa).hex())
    }

    // ---- Ed25519, RFC 8032 section 7.1

    private val ed = listOf(
        arrayOf("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60", "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a", "",
            "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b"),
        arrayOf("4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb", "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c", "72",
            "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00"),
        arrayOf("c5aa8df43f9f837bedb7442f31dcb7b166d38535076f094b85ce3a2e0b4458f7", "fc51cd8e6218a1a38da47ed00230f0580816ed13ba3303ac5deb911548908025", "af82",
            "6291d657deec24024827e69c3abe01a30ce548a284743a445e3680d7db5ac3ac18ff9b538d16f290ae67f760984dc6594a7c15e9716ed28dc027beceea1ec40a"),
    )

    @Test fun ed25519Rfc8032() {
        for ((sk, pk, msg, sig) in ed) {
            assertEquals(pk, Ed25519.publicKey(sk.unhex()).hex())
            assertEquals(sig, Ed25519.sign(sk.unhex(), msg.unhex()).hex())
            assertTrue(Ed25519.verify(pk.unhex(), msg.unhex(), sig.unhex()))
            val bad = sig.unhex().also { it[5] = (it[5] + 1).toByte() }
            assertFalse(Ed25519.verify(pk.unhex(), msg.unhex(), bad))
            assertFalse(Ed25519.verify(pk.unhex(), msg.unhex() + 1, sig.unhex()))
        }
    }

    @Test fun ed25519RandomRoundTrip() {
        repeat(5) {
            val seed = SshKeys.generate()
            val msg = ByteArray(100).also { SecureRandom().nextBytes(it) }
            assertTrue(Ed25519.verify(SshKeys.publicKey(seed), msg, Ed25519.sign(seed, msg)))
        }
    }

    // ---- keys and fingerprints

    @Test fun openSshFormat() {
        val seed = ed[0][0].unhex()
        // ssh-keygen -lf on this line prints SHA256:bbXpuKG6zhzdmnxq256TlqzFBzRl2f6OOg722cYNbU8
        assertEquals("ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAINdamAGCsQq31Uv+08lkBzoO4XLz2qYjJa8CGmj3B1Ea test", SshKeys.publicKeyOpenSsh(seed, "test"))
        assertEquals("SHA256:bbXpuKG6zhzdmnxq256TlqzFBzRl2f6OOg722cYNbU8", SshKeys.fingerprint(seed))
        val blob = java.util.Base64.getDecoder().decode("AAAAC3NzaC1lZDI1NTE5AAAAINdamAGCsQq31Uv+08lkBzoO4XLz2qYjJa8CGmj3B1Ea")
        assertEquals("SHA256:bbXpuKG6zhzdmnxq256TlqzFBzRl2f6OOg722cYNbU8", HostKeys.fingerprint(blob))
        assertEquals("ssh-ed25519", HostKeys.type(blob))
    }

    @Test fun hostKeySignatureEd25519() {
        val seed = ed[1][0].unhex()
        val blob = SshKeys.publicKeyOpenSsh(seed, "").removePrefix("ssh-ed25519 ").let { java.util.Base64.getDecoder().decode(it) }
        val h = "exchange hash".toByteArray()
        val sig = Wr().str("ssh-ed25519").bytes(Ed25519.sign(seed, h)).toBytes()
        assertTrue(HostKeys.verify("ssh-ed25519", blob, sig, h))
        assertFalse(HostKeys.verify("ssh-ed25519", blob, sig, "other".toByteArray()))
        assertFalse(HostKeys.verify("rsa-sha2-256", blob, sig, h))
    }

    @Test fun hostKeySignatureRsaAndEcdsa() {
        val h = "exchange hash".toByteArray()
        val rsa = java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val rpub = rsa.public as java.security.interfaces.RSAPublicKey
        val rblob = Wr().str("ssh-rsa").mpint(rpub.publicExponent).mpint(rpub.modulus).toBytes()
        for ((alg, jca) in listOf("rsa-sha2-256" to "SHA256withRSA", "rsa-sha2-512" to "SHA512withRSA")) {
            val s = java.security.Signature.getInstance(jca).run { initSign(rsa.private); update(h); sign() }
            assertTrue(alg, HostKeys.verify(alg, rblob, Wr().str(alg).bytes(s).toBytes(), h))
        }
        val ec = java.security.KeyPairGenerator.getInstance("EC").apply { initialize(java.security.spec.ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val w = (ec.public as java.security.interfaces.ECPublicKey).w
        fun b32(v: BigInteger) = v.toByteArray().let { if (it.size > 32) it.copyOfRange(it.size - 32, it.size) else ByteArray(32 - it.size) + it }
        val q = byteArrayOf(4) + b32(w.affineX) + b32(w.affineY)
        val eblob = Wr().str("ecdsa-sha2-nistp256").str("nistp256").bytes(q).toBytes()
        val der = java.security.Signature.getInstance("SHA256withECDSA").run { initSign(ec.private); update(h); sign() }
        // DER SEQUENCE { INTEGER r, INTEGER s } to the SSH form (mpint r, mpint s)
        val d = Rd(der, 2)
        fun derInt(): BigInteger { d.byte(); val n = d.byte(); return BigInteger(d.raw(n)) }
        val r = derInt(); val s = derInt()
        val sig = Wr().str("ecdsa-sha2-nistp256").bytes(Wr().mpint(r).mpint(s).toBytes()).toBytes()
        assertTrue(HostKeys.verify("ecdsa-sha2-nistp256", eblob, sig, h))
        assertFalse(HostKeys.verify("ecdsa-sha2-nistp256", eblob, sig, "x".toByteArray()))
    }

    // ---- binary packets

    private fun roundTrip(cipher: String, mac: String?) {
        val rnd = SecureRandom()
        fun r(n: Int) = ByteArray(n).also { rnd.nextBytes(it) }
        val key = r(PacketCrypto.keyLen(cipher)); val iv = r(PacketCrypto.ivLen(cipher)); val mk = r(PacketCrypto.macKeyLen(mac))
        val out = ByteArrayOutputStream()
        val w = PacketWriter(out)
        w.seq = 7
        w.crypto = PacketCrypto(cipher, mac, key, iv.copyOf(), mk, true)
        val payloads = listOf(byteArrayOf(94), r(1), r(15), r(16), r(17), r(33000), "hello".toByteArray())
        for (p in payloads) w.write(p)
        val wire = out.toByteArray()
        val rd = PacketReader(ByteArrayInputStream(wire))
        rd.seq = 7
        rd.crypto = PacketCrypto(cipher, mac, key, iv.copyOf(), mk, false)
        for (p in payloads) assertArrayEquals("$cipher $mac", p, rd.read())
        assertEquals(7 + payloads.size, rd.seq)
        // one flipped bit anywhere in the first packet fails its authentication
        for (pos in listOf(2, 6, 12)) {
            val bad = wire.copyOf().also { it[pos] = (it[pos].toInt() xor 0x10).toByte() }
            val rb = PacketReader(ByteArrayInputStream(bad))
            rb.seq = 7
            rb.crypto = PacketCrypto(cipher, mac, key, iv.copyOf(), mk, false)
            try { rb.read(); fail("tampered $cipher $mac at $pos accepted") } catch (e: IOException) {}
        }
    }

    @Test fun packetsCtrHmac() {
        for (c in listOf("aes128-ctr", "aes256-ctr")) for (m in listOf("hmac-sha2-256", "hmac-sha2-256-etm@openssh.com", "hmac-sha2-512", "hmac-sha2-512-etm@openssh.com")) roundTrip(c, m)
    }

    @Test fun packetsGcm() {
        roundTrip("aes128-gcm@openssh.com", null)
        roundTrip("aes256-gcm@openssh.com", null)
    }

    @Test fun packetsPlain() {
        val out = ByteArrayOutputStream()
        val w = PacketWriter(out)
        w.write(byteArrayOf(20, 1, 2, 3))
        val wire = out.toByteArray()
        assertEquals(0, wire.size % 8)
        assertArrayEquals(byteArrayOf(20, 1, 2, 3), PacketReader(ByteArrayInputStream(wire)).read())
    }

    // ---- DH group 14

    @Test fun dhGroup14() {
        assertEquals(2048, DhGroup14.P.bitLength())
        assertTrue(DhGroup14.P.isProbablePrime(40))
        // a safe prime: (p - 1) / 2 is prime too (a typo in the constant would break both)
        assertTrue(DhGroup14.P.shiftRight(1).isProbablePrime(20))
        val rnd = SecureRandom()
        val x = DhGroup14.newPrivate(rnd); val y = DhGroup14.newPrivate(rnd)
        val e = DhGroup14.public(x); val f = DhGroup14.public(y)
        assertEquals(DhGroup14.shared(x, f), DhGroup14.shared(y, e))
        try { DhGroup14.shared(x, BigInteger.ONE); fail() } catch (e: SshProtocolException) {}
        try { DhGroup14.shared(x, DhGroup14.P.subtract(BigInteger.ONE)); fail() } catch (e: SshProtocolException) {}
    }

    // ---- SFTP messages

    @Test fun sftpNameAndFraming() {
        // NAME answer to request 42: a folder with all attributes and a file with size only, then an extended attribute
        val body = Wr().byte(SftpSession.FXP_NAME).int(42).int(2)
            .str("music").str("drwxr-xr-x 2 u g 4096 Jan 1 00:00 music")
            .int(1 or 2 or 4 or 8).long(4096).int(1000).int(1000).int(0x41ed).int(1_700_000_000).int(1_700_000_123)
            .str("rec.ts").str("-rw-r--r-- 1 u g 5000000000 rec.ts")
            .int(1 or Int.MIN_VALUE).long(5_000_000_000L).int(1).str("x@y").str("z")
            .toBytes()
        val status = Wr().byte(SftpSession.FXP_STATUS).int(43).int(1).str("End of file").str("").toBytes()
        val stream = Wr().bytes(body).bytes(status).toBytes()
        val got = ArrayList<ByteArray>()
        val fr = SftpFramer { got += it }
        // fed in awkward pieces, as channel data arrives
        var i = 0
        for (n in listOf(1, 2, 3, 50, 7, 1000)) { val k = minOf(n, stream.size - i); if (k > 0) fr.feed(stream, i, k); i += k }
        assertEquals(2, got.size)
        val r = Rd(got[0], 1)
        assertEquals(SftpSession.FXP_NAME, got[0][0].toInt())
        assertEquals(42, r.int())
        val names = SftpSession.parseNames(r)
        assertEquals(2, names.size)
        assertEquals("music", names[0].name)
        assertTrue(names[0].attrs.isDir)
        assertEquals(1_700_000_123L, names[0].attrs.mtime)
        assertEquals("rec.ts", names[1].name)
        assertFalse(names[1].attrs.isDir)
        assertEquals(5_000_000_000L, names[1].attrs.size)
        assertEquals(0, r.left)
        assertEquals(SftpSession.FXP_STATUS, got[1][0].toInt())
        val e = SftpSession.statusError(2, "No such file", "/a/b")
        assertTrue(e is java.io.FileNotFoundException)
    }

    @Test fun wireTypes() {
        val b = Wr().byte(7).bool(true).int(-2).long(1L shl 40).str("é").mpint(BigInteger.valueOf(0x80)).mpint(BigInteger.ZERO).mpint(BigInteger.valueOf(-1)).toBytes()
        // mpint 0x80 needs a leading zero byte (RFC 4251 section 5)
        assertEquals("0701fffffffe000001000000000000000002c3a9000000020080" + "00000000" + "00000001ff", b.hex())
        val r = Rd(b)
        assertEquals(7, r.byte()); assertTrue(r.bool()); assertEquals(-2, r.int()); assertEquals(1L shl 40, r.long())
        assertEquals("é", r.str()); assertEquals(BigInteger.valueOf(0x80), r.mpint()); assertEquals(BigInteger.ZERO, r.mpint())
        assertEquals(BigInteger.valueOf(-1), r.mpint())
        try { r.int(); fail() } catch (e: SshProtocolException) {}
    }

    /** a count of names larger than the message can hold is refused before anything is made for it (SEC-13) */
    @Test fun aListingThatLies() {
        for (n in listOf(Int.MAX_VALUE, -1, 2)) try {
            SftpSession.parseNames(Rd(Wr().int(n).str("a").str("a").int(0).toBytes()))
            fail("$n names")
        } catch (_: SshProtocolException) {}
        assertEquals(listOf("a"), SftpSession.parseNames(Rd(Wr().int(1).str("a").str("a").int(0).toBytes())).map { it.name })
    }
}
