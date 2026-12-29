package com.thoxy.teluma

import com.thoxy.teluma.feature.link.Direct
import com.thoxy.teluma.feature.link.UdpLink
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** The direct link between two devices ([UdpLink]) through lines that lose, delay, swap and hold back packets. */
class UdpLinkTest {
    private val home = InetAddress.getByName("127.0.0.1")
    private val open = ArrayList<AutoCloseable>()
    @After fun down() = open.forEach { runCatching { it.close() } }

    /**
     * The Internet between two devices: each speaks to its side of it, the other hears from the other side. [loss]: the
     * part of the packets lost, [delay] ms each way (and up to [jitter] more, so they swap), [rate] bytes a second at
     * most, what waits past [queue] bytes being lost, like in a router.
     */
    private inner class Line(val loss: Double, val delay: Long, val jitter: Int = 0, val rate: Long = 0, val queue: Long = 200_000) : AutoCloseable {
        val a = DatagramSocket(0, home); val b = DatagramSocket(0, home)
        @Volatile var toA: InetSocketAddress? = null; @Volatile var toB: InetSocketAddress? = null
        @Volatile var cut = false
        val carried = AtomicLong()
        private val rnd = Random(7)
        private val post = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "line").apply { isDaemon = true } }
        init { for ((from, to) in listOf(a to b, b to a)) Thread { pass(from, to) }.apply { isDaemon = true }.start(); open += this }

        private fun pass(from: DatagramSocket, by: DatagramSocket) {
            var free = System.nanoTime()
            val p = DatagramPacket(ByteArray(2048), 2048)
            while (true) {
                p.length = 2048
                try { from.receive(p) } catch (_: IOException) { return }
                val to = (if (from === a) toB else toA) ?: continue
                if (cut || synchronized(rnd) { rnd.nextDouble() } < loss) continue
                val now = System.nanoTime(); var wait = delay * 1_000_000 + (if (jitter > 0) synchronized(rnd) { rnd.nextInt(jitter * 1000) } * 1000L else 0)
                if (rate > 0) {
                    free = maxOf(free, now)
                    if ((free - now) * rate / 1_000_000_000 > queue) continue
                    free += p.length * 1_000_000_000L / rate; wait += free - now
                }
                carried.addAndGet(p.length.toLong())
                val d = p.data.copyOf(p.length)
                try { post.schedule({ runCatching { by.send(DatagramPacket(d, d.size, to)) } }, wait, TimeUnit.NANOSECONDS) } catch (_: java.util.concurrent.RejectedExecutionException) { return }
            }
        }
        override fun close() { a.close(); b.close(); post.shutdownNow() }
    }

    private val k1 = ByteArray(32) { 1 }; private val k2 = ByteArray(32) { 2 }

    private fun pair(line: Line, silentMs: Long = 20_000, serve: (UdpLink.Stream) -> Unit): Pair<UdpLink, UdpLink> {
        val sa = DatagramSocket(0, home); val sb = DatagramSocket(0, home)
        line.toA = InetSocketAddress(home, sa.localPort); line.toB = InetSocketAddress(home, sb.localPort)
        val dead = InetSocketAddress(home, 9)
        val x = UdpLink(sa, k1, k2, true, listOf(dead, InetSocketAddress(home, line.a.localPort)), silentMs = silentMs)
        val y = UdpLink(sb, k2, k1, false, listOf(dead, InetSocketAddress(home, line.b.localPort)), onStream = serve, silentMs = silentMs)
        open += AutoCloseable { x.close() }; open += AutoCloseable { y.close() }
        x.start(); y.start()
        return x to y
    }

    private fun bytes(n: Int, seed: Long = 3) = ByteArray(n).also { Random(seed).nextBytes(it) }
    private fun ask(l: UdpLink, what: String): ByteArray { val s = l.open(); s.output.write((what + "\n").toByteArray()); s.finish(); return s.input.readBytes().also { s.close() } }
    private fun line(s: UdpLink.Stream): String { val b = StringBuilder(); while (true) { val c = s.input.read(); if (c < 0 || c == 10) return b.toString(); b.append(c.toChar()) } }

    @Test(timeout = 120_000) fun everythingArrivesInOrderOnABadLine() {
        val data = bytes(1_500_000)
        val (x, _) = pair(Line(0.05, 15, jitter = 10)) { s -> line(s); s.output.write(data) }
        assertTrue(x.await(5_000))
        assertArrayEquals(data, ask(x, "file"))
    }

    @Test(timeout = 120_000) fun manyStreamsAtOnceKeepApart() {
        val (x, _) = pair(Line(0.03, 5, jitter = 8)) { s -> val n = line(s).toInt(); s.output.write(bytes(40_000 + n * 1000, n.toLong())) }
        assertTrue(x.await(5_000))
        val pool = Executors.newFixedThreadPool(8)
        val all = (1..40).map { n -> pool.submit<Boolean> { bytes(40_000 + n * 1000, n.toLong()).contentEquals(ask(x, "$n")) } }
        assertTrue(all.all { it.get() }); pool.shutdown()
        Thread.sleep(300)
        assertFalse("streams that ended leave nothing", x.busy)
    }

    /**
     * A home's upload of 12 Mbit/s, 30 ms away, a packet lost in a thousand: an HD channel (8 Mbit/s) passes. In real time,
     * so a machine busy with something else slows it (app/build.gradle.kts runs the tests on their own): the best of five
     * tries counts, a link that is too slow by itself fails them all.
     */
    @Test(timeout = 120_000) fun aChannelPassesThroughAHomeLine() {
        var best = 0.0
        for (i in 1..5) { best = maxOf(best, homeLine()); if (best > 8.5) return }
        throw AssertionError("$best Mbit/s at best")
    }

    /** the rate of 8 MB through that line, Mbit/s; all of it has to arrive, without much sent twice */
    private fun homeLine(): Double {
        val n = 8_000_000
        val l = Line(0.001, 15, rate = 1_500_000)
        val (x, _) = pair(l) { s -> line(s); val b = bytes(64_000); var left = n; while (left > 0) { val k = minOf(left, b.size); s.output.write(b, 0, k); left -= k } }
        assertTrue(x.await(5_000))
        val before = l.carried.get()
        val t = System.nanoTime(); val s = x.open(); s.output.write("go\n".toByteArray())
        val b = ByteArray(65536); var got = 0L
        while (got < n) { val k = s.input.read(b); if (k < 0) break; got += k }
        val rate = got * 8 / ((System.nanoTime() - t) / 1000.0)
        val over = (l.carried.get() - before).toDouble() / got
        println("udp link: %.1f Mbit/s of 12, %.2f bytes carried for one".format(rate, over))
        assertEquals(n.toLong(), got)
        assertTrue("$over", over < 1.15)
        down(); open.clear()
        return rate
    }

    /** the viewer stops watching: the other side stops sending at once */
    @Test(timeout = 20_000) fun closingAStreamStopsItsWriter() {
        val stopped = CountDownLatch(1)
        val (x, _) = pair(Line(0.0, 5)) { s -> line(s); try { val b = ByteArray(65536); while (true) s.output.write(b) } catch (_: IOException) { stopped.countDown() } }
        assertTrue(x.await(5_000))
        val s = x.open(); s.output.write("live\n".toByteArray())
        s.input.read(ByteArray(1000)); s.close()
        assertTrue(stopped.await(3, TimeUnit.SECONDS))
    }

    /** nobody reads (a paused film): the writer waits, it does not fill the memory */
    @Test(timeout = 20_000) fun aReaderThatWaitsHoldsTheWriter() {
        val wrote = AtomicLong()
        val (x, _) = pair(Line(0.0, 2)) { s -> line(s); val b = ByteArray(65536); while (true) { s.output.write(b); wrote.addAndGet(b.size.toLong()) } }
        assertTrue(x.await(5_000))
        val s = x.open(); s.output.write("film\n".toByteArray())
        Thread.sleep(2_500); val w = wrote.get(); Thread.sleep(1_000)
        assertEquals(w, wrote.get()); assertTrue("$w", w in UdpLink.STREAM_WINDOW..UdpLink.STREAM_WINDOW * 2)
        var got = 0L; val b = ByteArray(65536)
        while (got < w * 2) got += s.input.read(b)
    }

    @Test(timeout = 40_000) fun aLineThatDiesEndsTheLinkOnBothSides() {
        val l = Line(0.0, 5); val (x, y) = pair(l, 2_000) { s -> line(s); s.input.read() }
        assertTrue(x.await(5_000))
        val s = x.open(); s.output.write("a\n".toByteArray())
        Thread.sleep(200); l.cut = true
        try { while (s.input.read() >= 0) {}; throw AssertionError("no end") } catch (_: IOException) {}
        Thread.sleep(1_000); assertTrue(x.closed && y.closed)
    }

    /** only the holder of the keys is answered, whatever address it comes from */
    @Test(timeout = 10_000) fun anotherKeyFindsNoPath() {
        val a = DatagramSocket(0, home); val b = DatagramSocket(0, home)
        val x = UdpLink(a, k1, k2, true, listOf(InetSocketAddress(home, b.localPort))); val y = UdpLink(b, k2, ByteArray(32) { 9 }, false, listOf(InetSocketAddress(home, a.localPort)))
        x.start(); y.start()
        assertFalse(x.await(1_500)); assertNull(y.path)
        x.close(); y.close()
    }

    @Test fun whatAStunServerSaysIsRead() {
        val ask = ByteArray(20).also { it[1] = 1; it[4] = 0x21; it[5] = 0x12; it[6] = 0xA4.toByte(); it[7] = 0x42; for (i in 8 until 20) it[i] = i.toByte() }
        // RFC 5769-like: SOFTWARE before the address, 192.0.2.1:32853
        val x = byteArrayOf(0, 0x20, 0, 8, 0, 1, 0xA1.toByte(), 0x47, 0xE1.toByte(), 0x12, 0xA6.toByte(), 0x43)
        val b = ask.copyOf().also { it[0] = 1; it[1] = 1 } + byteArrayOf(0x80.toByte(), 0x22, 0, 3, 65, 66, 67, 0) + x
        assertEquals(InetSocketAddress("192.0.2.1", 32853), Direct.stunAnswer(b, b.size, ask))
        assertNull("another question's", Direct.stunAnswer(b, b.size, ask.copyOf().also { it[9] = 0 }))
        assertNull("cut", Direct.stunAnswer(b, b.size - 5, ask))
    }

    @Test fun addressesGivenByAnotherDeviceAreNumbersOnly() {
        val m = mapOf("ways" to listOf("192.0.2.1 40000", "2001:db8::1 40001", "example.org 40000", "127.0.0.1 40000", "192.0.2.1 53", "0.0.0.0 40000", "224.0.0.1 40000", "255.255.255.255 40000", 3L, "192.0.2.1"))
        assertEquals(listOf(InetSocketAddress("192.0.2.1", 40000), InetSocketAddress("2001:db8::1", 40001)), Direct.addresses(m))
    }

}
