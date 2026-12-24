package com.thoxy.teluma

import com.thoxy.teluma.data.Json
import com.thoxy.teluma.feature.link.LinkCrypto
import com.thoxy.teluma.feature.link.Nostr
import com.thoxy.teluma.feature.link.Schnorr
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** The Internet way counts only relays that work, and a majority of them (GATE-07, W2). */
class LinkReachTest {
    /** A tiny Nostr relay: [mute] takes the socket and never answers (as relay.primal.net did). */
    private class Relay(val mute: Boolean) {
        /** false: it refuses the statuses to keep (kind 30078), as many relays do; how many it was given */
        @Volatile var keeps = true
        val asked = java.util.concurrent.atomic.AtomicInteger()
        val server = ServerSocket(0)
        val subs = CopyOnWriteArrayList<Pair<OutputStream, String>>()
        val url get() = "ws://127.0.0.1:${server.localPort}"
        init {
            val t = Thread {
                while (!server.isClosed) {
                    val s = try { server.accept() } catch (_: Throwable) { break }
                    Thread { serve(s) }.apply { isDaemon = true }.start()
                }
            }
            t.isDaemon = true; t.start()
        }

        private fun serve(s: Socket) = try {
            val inp = BufferedInputStream(s.getInputStream()); val out = s.getOutputStream()
            var key = ""
            while (true) { val l = line(inp); if (l.isEmpty()) break; if (l.startsWith("Sec-WebSocket-Key:", true)) key = l.substringAfter(':').trim() }
            val accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()))
            out.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n".toByteArray()); out.flush()
            while (true) {
                val text = frame(inp) ?: continue
                if (mute) continue
                val a = Json.parse(text) as List<*>
                when (a[0]) {
                    "REQ" -> subs += out to (a[1] as String)
                    "EVENT" -> {
                        val e = a[1] as Map<*, *>
                        if ((e["kind"] as Number).toInt() == Nostr.KEPT && !keeps) {
                            asked.incrementAndGet()
                            synchronized(this) { send(out, Json.write(listOf("OK", e["id"], false, "blocked: kind")).toString()) }
                            continue
                        }
                        synchronized(this) { send(out, Json.write(listOf("OK", e["id"], true, "")).toString()) }
                        for ((o, sub) in subs) synchronized(this) { send(o, Json.write(listOf("EVENT", sub, e)).toString()) }
                    }
                }
            }
        } catch (_: Throwable) {}

        private fun line(i: InputStream): String { val sb = StringBuilder(); while (true) { val c = i.read(); if (c < 0 || c == '\n'.code) return sb.toString().trimEnd('\r'); sb.append(c.toChar()) } }
        private fun frame(i: InputStream): String? {
            val h0 = i.read(); val h1 = i.read(); if (h0 < 0 || h1 < 0) throw java.io.EOFException()
            var len = (h1 and 0x7F).toLong()
            if (len == 126L) len = ((i.read() shl 8) or i.read()).toLong() else if (len == 127L) { len = 0; repeat(8) { len = (len shl 8) or i.read().toLong() } }
            val mask = ByteArray(4).also { readFully(i, it) }
            val p = ByteArray(len.toInt()).also { readFully(i, it) }
            for (k in p.indices) p[k] = (p[k].toInt() xor mask[k % 4].toInt()).toByte()
            return if (h0 and 0x0F == 1) String(p, Charsets.UTF_8) else null
        }
        private fun readFully(i: InputStream, b: ByteArray) { var at = 0; while (at < b.size) { val n = i.read(b, at, b.size - at); if (n < 0) throw java.io.EOFException(); at += n } }
        private fun send(o: OutputStream, text: String) {
            val d = text.toByteArray(Charsets.UTF_8)
            o.write(0x81)
            if (d.size < 126) o.write(d.size) else if (d.size < 65536) { o.write(126); o.write(d.size shr 8); o.write(d.size and 0xFF) } else { o.write(127); for (k in 7 downTo 0) o.write((d.size.toLong() shr (8 * k)).toInt() and 0xFF) }
            o.write(d); o.flush()
        }
        fun close() = server.close()
    }

    private val relays = ArrayList<Relay>()
    private val opened = ArrayList<Nostr>()
    private val keepMono = com.thoxy.teluma.feature.link.LinkClock.mono
    @org.junit.Before fun clock() { com.thoxy.teluma.feature.link.LinkClock.mono = { System.nanoTime() / 1_000_000 } }
    @After fun down() { opened.forEach { it.close() }; relays.forEach { it.close() }; com.thoxy.teluma.feature.link.LinkClock.mono = keepMono }

    private fun nostr(vararg mute: Boolean, got: (String) -> Unit = {}): Nostr {
        val rs = mute.map { Relay(it).also { r -> relays += r } }
        var secret: ByteArray
        do { secret = LinkCrypto.randomBytes(32) } while (!Schnorr.validSecret(secret))
        return Nostr(rs.map { it.url }, "tag", ByteArray(32) { 1 }, secret, { t, _, _ -> got(t) }).also { opened += it; it.start() }
    }

    private fun sendAndWait(n: Nostr): Boolean? {
        val r = AtomicReference<Boolean?>(null); val l = CountDownLatch(1)
        n.send(LinkCrypto.seal(ByteArray(32) { 1 }, "{}")) { ok -> r.set(ok); l.countDown() }
        l.await(Nostr.ECHO_MS + 2_000, TimeUnit.MILLISECONDS)
        return r.get()
    }

    private fun waitOpen(n: Nostr, count: Int) { val end = System.currentTimeMillis() + 5_000; while (n.connected < count && System.currentTimeMillis() < end) Thread.sleep(20) }

    @Test fun oneRelayOfThreeIsNotReachable() {
        val n = nostr(false, true, true)
        waitOpen(n, 3)
        assertEquals(3, n.connected)
        // sockets are open, yet only one relay works: not delivered, not up
        assertEquals(false, sendAndWait(n))
        assertEquals(1, n.healthy)
        assertFalse(n.up)
    }

    @Test fun aMajorityOfWorkingRelaysIsReachable() {
        val n = nostr(false, false, true)
        waitOpen(n, 3)
        assertEquals(true, sendAndWait(n))
        assertEquals(2, n.healthy)
        assertTrue(n.up)
        assertTrue(n.quorumAt != 0L)
    }

    /** LINK-11: a relay that keeps nothing still carries the live messages: it stays a working one. */
    @Test fun aRelayThatRefusesToKeepStillCounts() {
        val n = nostr(false)
        relays[0].keeps = false
        waitOpen(n, 1)
        assertEquals(true, sendAndWait(n))
        n.keep("dev", LinkCrypto.seal(ByteArray(32) { 1 }, "{}"), 120)
        val end = System.currentTimeMillis() + 5_000
        while (relays[0].asked.get() == 0 && System.currentTimeMillis() < end) Thread.sleep(20)
        assertEquals(1, relays[0].asked.get())
        Thread.sleep(200)
        assertTrue(n.up)
        assertEquals(true, sendAndWait(n))
        // and it is not asked again at each status
        n.keep("dev", LinkCrypto.seal(ByteArray(32) { 1 }, "{}"), 120)
        assertEquals(true, sendAndWait(n))
        assertEquals(1, relays[0].asked.get())
    }

    @Test fun anotherDeviceHearsWhatASharedRelayCarries() {
        val heard = CountDownLatch(1)
        val a = nostr(false)
        val url = relays[0].url
        var secret: ByteArray
        do { secret = LinkCrypto.randomBytes(32) } while (!Schnorr.validSecret(secret))
        val b = Nostr(listOf(url), "tag", ByteArray(32) { 1 }, secret, { t, _, _ -> if (t == "hello") heard.countDown() }).also { opened += it; it.start() }
        waitOpen(a, 1); waitOpen(b, 1)
        Thread.sleep(200)
        a.send(LinkCrypto.seal(ByteArray(32) { 1 }, "hello"))
        assertTrue(heard.await(5, TimeUnit.SECONDS))
    }
}
