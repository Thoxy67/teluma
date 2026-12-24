package com.thoxy.teluma

import com.thoxy.teluma.feature.Mp4Mux
import com.thoxy.teluma.feature.RecordFile
import com.thoxy.teluma.feature.RecordTail
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream

/** Watching a recording while it is written (IMP-14): where a player starts, what it follows, where it stops. */
class RecordTailTest {
    private var now = 1_000_000L
    private val files = java.util.concurrent.ConcurrentHashMap<String, ByteArrayOutputStream>()
    private val tail = RecordTail(0) { now }

    private fun source(place: String) = object : RecordTail.Source {
        override fun read(at: Long, b: ByteArray, len: Int): Int {
            val f = (files[place] ?: throw IOException("no file")).toByteArray()
            val n = minOf(len.toLong(), f.size - at).toInt()
            if (n <= 0) return -1
            f.copyInto(b, 0, at.toInt(), at.toInt() + n)
            return n
        }
        override fun close() {}
    }

    private fun packet(pid: Int, start: Boolean, key: Boolean, fill: Int) = ByteArray(188) { fill.toByte() }.also {
        it[0] = 0x47; it[1] = (if (start) 0x40 else 0).toByte(); it[2] = pid.toByte(); it[3] = if (key) 0x30 else 0x10
        if (key) { it[4] = 1; it[5] = 0x40 }
    }
    /** a second of a channel: its table, a keyframe, pictures */
    private fun second(n: Int, table: Boolean = true, key: Boolean = true) =
        (if (table) packet(0, true, false, n) else ByteArray(0)) + packet(65, true, key, n) + packet(65, false, false, n) + packet(65, false, false, n)

    private fun write(b: ByteArray, mp4: Boolean = false, place: String = "a") {
        files.getOrPut(place) { ByteArrayOutputStream() }.write(b)
        tail.wrote(b, 0, b.size, mp4)
    }

    private fun follow(t: Int, out: OutputStream) = Thread { tail.follow(t, ::source, out, pollMs = 2) }.apply { isDaemon = true; start() }
    private fun until(what: String, f: () -> Boolean) {
        val end = System.nanoTime() + 5_000_000_000
        while (!f()) { assertTrue(what, System.nanoTime() < end); Thread.sleep(2) }
    }
    private fun over(t: Thread) { t.join(5_000); assertFalse("still reading", t.isAlive) }
    private fun sum(l: List<ByteArray>) = l.fold(ByteArray(0)) { a, b -> a + b }

    @Test fun itStartsAFewSecondsBackOnAKeyframe() {
        tail.part("a", 0)
        val t = tail.open()
        val all = (0..20).map { second(it) }
        for (s in all) { write(s); now += 1_000 }
        tail.close(t)
        val out = ByteArrayOutputStream()
        tail.follow(t, ::source, out)
        // one write a second: six seconds and that one behind what was written last
        assertArrayEquals(sum(all.drop(14)), out.toByteArray())
    }

    @Test fun aSegmentAtATimeItStaysFurtherBehind() {
        tail.part("a", 0)
        val t = tail.open()
        val all = (0..5).map { second(it) + second(it + 100) }
        for (s in all) { write(s); now += 10_000 }
        tail.close(t)
        val out = ByteArrayOutputStream()
        tail.follow(t, ::source, out)
        assertArrayEquals(sum(all.drop(4)), out.toByteArray())
    }

    @Test fun itFollowsWhatIsWritten() {
        tail.part("a", 0)
        val t = tail.open()
        val out = ByteArrayOutputStream()
        val reader = follow(t, out)
        until("not watched") { tail.watched }
        val all = (0..30).map { second(it) }
        // (it has started before the rest is there, and time goes on)
        write(all[0])
        until("not started") { out.size() > 0 }
        // the pieces come as the network gives them, not packet by packet
        for (b in sum(all.drop(1)).toList().chunked(101)) { write(b.toByteArray()); now += 200 }
        until("not all read") { out.size() == all.sumOf { it.size } }
        tail.close(t)
        over(reader)
        assertArrayEquals(sum(all), out.toByteArray())
        assertFalse(tail.watched)
    }

    @Test fun itStopsWhereTheStreamWasJoinedAgain() {
        tail.part("a", 0)
        val t = tail.open()
        val out = ByteArrayOutputStream()
        val reader = follow(t, out)
        val first = second(1); val next = second(2)
        write(first)
        until("not read") { out.size() == first.size }
        tail.broken()
        write(next)
        over(reader)
        assertArrayEquals(first, out.toByteArray())
        // opened again, it starts on the new stream
        out.reset()
        val again = follow(t, out)
        until("not read") { out.size() == next.size }
        tail.close(t); over(again)
        assertArrayEquals(next, out.toByteArray())
    }

    @Test fun nothingToStartFrom() {
        tail.part("a", 0)
        val t = tail.open()
        write(second(1, table = false))
        val out = ByteArrayOutputStream()
        val reader = follow(t, out)
        tail.close(t)
        over(reader)
        assertEquals(0, out.size())
    }

    @Test fun aRadioStartsAtAnyTable() {
        tail.part("a", 0)
        val t = tail.open()
        val all = (0..20).map { second(it, key = false) }
        for (s in all) { write(s); now += 1_000 }
        tail.close(t)
        val out = ByteArrayOutputStream()
        tail.follow(t, ::source, out)
        assertArrayEquals(sum(all.drop(14)), out.toByteArray())
    }

    @Test fun anMp4StartsWithItsHeader() {
        fun box(type: String, n: Int, size: Int = 40) = ByteArrayOutputStream().also { Mp4Mux.box(it, type, ByteArray(size) { n.toByte() }) }.toByteArray()
        tail.part("a", 0)
        val t = tail.open()
        val head = box("ftyp", 1) + box("moov", 2, 300)
        val fragments = (0..20).map { box("moof", it) + box("mdat", it, 500) }
        write(head.copyOf(70), mp4 = true); write(head.copyOfRange(70, head.size), mp4 = true)
        for (f in fragments) { write(f.copyOf(5), mp4 = true); write(f.copyOfRange(5, f.size), mp4 = true); now += 1_000 }
        tail.close(t)
        val out = ByteArrayOutputStream()
        tail.follow(t, ::source, out)
        assertArrayEquals(head + sum(fragments.drop(14)), out.toByteArray())
    }

    @Test fun aRecordingInSeveralFilesIsReadAsOne() {
        val store = object : RecordFile.Store {
            var away = false
            override fun place(n: Int, ext: String, device: Boolean) = (if (device) "" else "net:") + "$n.$ext"
            override fun isNet(place: String) = place.startsWith("net:")
            override fun open(place: String, append: Boolean): OutputStream {
                val f = files.getOrPut(place) { ByteArrayOutputStream() }
                return object : OutputStream() {
                    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
                    override fun write(b: ByteArray, off: Int, len: Int) { if (away && isNet(place)) throw IOException("gone"); f.write(b, off, len) }
                }
            }
            override fun size(place: String) = files[place]?.size()?.toLong() ?: -1
            override fun free(place: String) = 0L
        }
        val f = RecordFile(emptyList(), store)
        val t = f.tail.open()
        val out = ByteArrayOutputStream()
        val reader = Thread { f.tail.follow(t, ::source, out, pollMs = 2) }.apply { isDaemon = true; start() }
        f.write(second(1))
        store.away = true
        f.write(second(2)); f.write(second(3))
        assertEquals(listOf("net:0.ts", "1.ts"), f.places)
        f.close(); f.tail.close(t)
        over(reader)
        assertArrayEquals(sum(listOf(second(1), second(2), second(3))), out.toByteArray())
    }
}
