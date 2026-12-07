package com.thoxy.teluma

import com.sun.net.httpserver.HttpServer
import com.thoxy.teluma.feature.link.JoinKeys
import com.thoxy.teluma.feature.link.Link
import com.thoxy.teluma.feature.link.LinkCrypto
import com.thoxy.teluma.feature.link.Nostr
import com.thoxy.teluma.feature.link.RelaySession
import com.thoxy.teluma.feature.link.Schnorr
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetSocketAddress

/** Linked devices: the crypto, the group codes, the Nostr events and the relay of a channel (HLS and MPEG-TS). */
class LinkTest {
    private lateinit var server: HttpServer
    private var base = ""

    @Before fun up() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/hls/master.m3u8") { ex ->
            val b = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000\nlow/index.m3u8\n".toByteArray()
            ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
        }
        server.createContext("/hls/low/index.m3u8") { ex ->
            val b = "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\"\n#EXTINF:4,\nseg1.ts\n#EXTINF:4,\n/abs/seg2.ts\n".toByteArray()
            ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
        }
        server.createContext("/hls/low/seg1.ts") { ex ->
            synchronized(this) { segHits++ }
            val b = ByteArray(1000) { 7 }
            ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
        }
        // an endless MPEG-TS stream: 188-byte packets starting with 0x47
        server.createContext("/live.ts") { ex ->
            ex.sendResponseHeaders(200, 0)
            try {
                ex.responseBody.use { o ->
                    val pkt = ByteArray(188) { if (it == 0) 0x47 else 1 }
                    repeat(4000) { o.write(pkt); if (it % 200 == 0) o.flush() }
                }
            } catch (_: Throwable) {}
        }
        server.createContext("/moved") { ex ->
            ex.responseHeaders.add("Location", "/hls/low/index.m3u8")
            ex.sendResponseHeaders(302, -1); ex.close()
        }
        server.start()
        base = "http://127.0.0.1:${server.address.port}"
    }

    @After fun down() = server.stop(0)

    private var segHits = 0

    private val ua = mapOf("User-Agent" to "test")

    @Test fun bip340Vector() {
        // BIP-340 test vector 0
        val sk = LinkCrypto.unhex("0000000000000000000000000000000000000000000000000000000000000003")
        assertEquals("f9308a019258c31049344f85f89d5229b531c845836f99b08601f113bce036f9", LinkCrypto.hex(Schnorr.publicKey(sk)))
        val sig = Schnorr.sign(sk, ByteArray(32), ByteArray(32))
        assertEquals("e907831f80848d1069a5371b402410364bdf1c5f8307b0084c55f1ce2dca821525f66a4a85ea8b71e482a74f382d2ce5ebeee8fdb2172f477df4900d310536c0", LinkCrypto.hex(sig))
        assertTrue(Schnorr.verify(Schnorr.publicKey(sk), ByteArray(32), sig))
        sig[5] = (sig[5] + 1).toByte()
        assertTrue(!Schnorr.verify(Schnorr.publicKey(sk), ByteArray(32), sig))
    }

    @Test fun sealAndJoinKeys() {
        val k = LinkCrypto.randomBytes(32)
        assertEquals("salut", LinkCrypto.unseal(k, LinkCrypto.seal(k, "salut")))
        val a = JoinKeys(); val b = JoinKeys()
        val (da, ka) = a.agree(b.publicKey)
        val (db, kb) = b.agree(a.publicKey)
        assertEquals(da, db)
        assertTrue(Regex("\\d{3} \\d{3}").matches(da))
        assertArrayEquals(ka, kb)
    }

    @Test fun codes() {
        val c = Link.newCode()
        assertEquals(12, c.length)
        assertEquals(c, Link.parse(Link.display(c).lowercase()))
        assertEquals(c, Link.parse(" " + Link.display(c).replace("-", " ") + " "))
        assertNull(Link.parse("K7QM-2XVD-9RT"))
        assertNull(Link.parse("K7QM-2XVD-9RT0"))   // 0 is not in the alphabet
    }

    @Test fun groupKeysDependOnTheCode() {
        val a = Link.derive("ABCDEFGHJKMN"); val b = Link.derive("ABCDEFGHJKMP")
        assertEquals(64, a.tag.length)
        assertEquals(16, a.lanHint.length)
        assertNotEquals(a.tag, b.tag)
        assertTrue(!a.key.contentEquals(b.key))
        assertEquals(a.tag, Link.derive("ABCDEFGHJKMN").tag)
    }

    @Test fun nostrEventId() {
        // NIP-01: sha256 of [0, pubkey, created_at, kind, tags, content]
        val id = Nostr.eventId("aa".repeat(32), 1700000000, 21000, listOf(listOf("d", "bb".repeat(32))), "Y29udGVudA==")
        val expect = LinkCrypto.hex(LinkCrypto.sha256("[0,\"${"aa".repeat(32)}\",1700000000,21000,[[\"d\",\"${"bb".repeat(32)}\"]],\"Y29udGVudA==\"]".toByteArray()))
        assertEquals(expect, id)
    }

    private fun get(s: RelaySession, rest: String): String {
        val out = ByteArrayOutputStream()
        s.serve(rest, out, false, null)
        return out.toString("ISO-8859-1")
    }

    @Test fun hlsIsRewrittenAndSegmentsFetchedOnce() {
        val s = RelaySession("tok", "ch", "$base/hls/master.m3u8", ua)
        assertTrue(s.open())
        assertTrue(s.hls)
        assertEquals("/r/tok/index.m3u8", s.path)
        val master = get(s, "index.m3u8")
        assertTrue(master, master.contains("\n/r/tok/u/0.m3u8\n"))
        val low = get(s, "u/0.m3u8")
        // every address (the key's too) goes through the relay, relative or absolute
        assertTrue(low, low.contains("URI=\"/r/tok/u/1.ts\""))
        assertTrue(low, low.contains("\n/r/tok/u/2.ts\n"))
        assertTrue(low, low.contains("\n/r/tok/u/3.ts\n"))
        val seg = get(s, "u/2.ts")
        assertTrue(seg.startsWith("HTTP/1.1 200"))
        get(s, "u/2.ts"); get(s, "u/2.ts")
        assertEquals(1, segHits)
        assertTrue(get(s, "u/99.ts").startsWith("HTTP/1.1 404"))
        s.close()
    }

    @Test fun addressesAreReadAgainstWhereTheRedirectLanded() {
        val s = RelaySession("tok", "ch", "$base/moved", ua)
        assertTrue(s.open())
        assertTrue(s.hls)
        val low = get(s, "index.m3u8")
        assertTrue(low, low.contains("\n/r/tok/u/1.ts\n"))
        // seg1.ts is beside the playlist the redirect led to, not beside /moved
        assertTrue(get(s, "u/1.ts").startsWith("HTTP/1.1 200"))
        assertEquals(1, segHits)
        s.close()
    }

    /** Takes what a viewer of a TS relay gets, up to [n] bytes, then hangs up. */
    private class Capped(val n: Int) : OutputStream() {
        val data = ByteArrayOutputStream()
        override fun write(b: Int) { write(byteArrayOf(b.toByte()), 0, 1) }
        override fun write(b: ByteArray, off: Int, len: Int) {
            if (data.size() >= n) throw java.io.IOException("viewer gone")
            data.write(b, off, len)
        }
    }

    @Test fun tsViewersStartOnAPacket() {
        val s = RelaySession("tok", "ch", "$base/live.ts", ua)
        assertTrue(s.open())
        assertTrue(!s.hls)
        assertEquals("/r/tok/live.ts", s.path)
        Thread.sleep(300)
        repeat(2) {
            val o = Capped(188 * 50)
            s.serve("live.ts", o, false, null)
            val bytes = o.data.toByteArray()
            val body = String(bytes, Charsets.ISO_8859_1).indexOf("\r\n\r\n") + 4
            assertTrue(bytes.size - body >= 188 * 3)
            for (k in 0 until 3) assertEquals(0x47.toByte(), bytes[body + 188 * k])
        }
        assertEquals(0, s.viewers)
        s.close()
    }
}
