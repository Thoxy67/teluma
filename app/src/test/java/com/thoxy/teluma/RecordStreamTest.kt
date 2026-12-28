package com.thoxy.teluma

import com.sun.net.httpserver.HttpServer
import com.thoxy.teluma.data.Db
import com.thoxy.teluma.feature.Cache
import com.thoxy.teluma.feature.Hls
import com.thoxy.teluma.feature.Mp4Mux
import com.thoxy.teluma.feature.RecordFile
import com.thoxy.teluma.feature.RecordStream
import com.thoxy.teluma.feature.Recorder
import com.thoxy.teluma.feature.TsMux
import com.thoxy.teluma.feature.WriteFailed
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.util.Collections
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** The loops of the recorder against a server of this machine (REC-6, REC-13, REC-18). */
class RecordStreamTest {
    private val pool = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
    private val asked = Collections.synchronizedList(ArrayList<String>())
    private var answer: (String) -> Any = { 404 }
    /** [answer] gives the body of a path (text or bytes), or an error code */
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = pool
        createContext("/") { x ->
            val p = x.requestURI.path
            asked += p
            val a = answer(p)
            if (a is String && a.startsWith("->")) { x.responseHeaders.add("Location", a.drop(2)); x.sendResponseHeaders(302, -1) }
            else if (a is Int) x.sendResponseHeaders(a, -1)
            else {
                val b = if (a is ByteArray) a else a.toString().toByteArray()
                val range = x.requestHeaders.getFirst("Range")?.removePrefix("bytes=")?.split('-')?.map { it.toInt() }
                val part = if (range != null) b.copyOfRange(range[0], range[1] + 1) else b
                x.sendResponseHeaders(if (range != null) 206 else 200, part.size.toLong())
                x.responseBody.write(part)
            }
            x.close()
        }
        start()
    }
    private val base = "http://127.0.0.1:${server.address.port}"
    private val out = ByteArrayOutputStream()

    @After fun stop() { server.stop(0); pool.shutdownNow() }

    private fun record(path: String, ms: Long = 20_000, to: OutputStream = out) =
        RecordStream({ base + path }, mapOf("User-Agent" to "test"), to, System.currentTimeMillis() + ms, waits = { minOf(it, 20) }).run()

    @Test fun aStreamThatIsCutGoesOnInTheSameFile() {
        val ts = ByteArray(188 * 4) { if (it % 188 == 0) 0x47 else 1 }
        answer = { ts }
        val r = record("/live.ts", ms = 1_500)
        assertEquals(RecordStream.End.TIME, r.end)
        assertTrue(asked.size > 1)
        assertEquals(0, out.size() % ts.size)
        assertEquals(out.size().toLong(), r.bytes)
    }

    private fun minutes(from: Int, to: Int) = (from * 60..to * 60).map { ReferenceSixTest.pcr(it * 1000L) }.reduce { a, b -> a + b }

    /** a programme of the archive: its end is the end, long before the time given; cut short, the rest is asked for */
    @Test fun anArchiveEndsWithItsProgramme() {
        val parts = mapOf("/0" to minutes(0, 4), "/4" to minutes(4, 10))
        answer = { parts[it] ?: 404 }
        fun of(whole: Long): Pair<RecordStream.Result, Long> {
            var s: RecordStream? = null
            val one = RecordStream({ "$base/${(s?.receivedMs ?: 0) / 60_000}" }, mapOf("User-Agent" to "test"), out, System.currentTimeMillis() + 60_000, waits = { minOf(it, 20) }, wholeMs = whole)
            s = one
            return one.run() to one.receivedMs
        }
        val (r, ms) = of(10 * 60_000L)
        assertEquals(RecordStream.End.OVER, r.end)
        assertEquals(listOf("/0", "/4"), asked.toList())
        assertEquals(600_000L, ms)
        assertEquals(0L, r.missedMs)
    }

    /** a server that goes on into the next programmes is left a minute after the end */
    @Test fun anArchiveWithoutAnEnd() {
        answer = { minutes(0, 90) }
        val one = RecordStream({ "$base/a.ts" }, mapOf("User-Agent" to "test"), out, System.currentTimeMillis() + 60_000, wholeMs = 10 * 60_000L)
        assertEquals(0L, one.run().missedMs)
        assertTrue("${one.receivedMs}", one.receivedMs in 11 * 60_000L..20 * 60_000L)
    }

    @Test fun anArchiveThatIsNotThere() {
        val r = RecordStream({ "$base/gone.ts" }, mapOf("User-Agent" to "test"), out, System.currentTimeMillis() + 60_000, waits = { minOf(it, 20) }, wholeMs = 60_000).run()
        assertEquals(RecordStream.End.REFUSED, r.end); assertEquals(0L, r.bytes)
    }

    @Test fun aRefusalEndsIt() {
        answer = { 403 }
        val r = record("/live.ts")
        assertEquals(RecordStream.End.REFUSED, r.end)
        assertEquals(0L, r.bytes)
    }

    @Test fun aFileThatCannotBeWrittenIsNotTheProvidersFault() {
        answer = { ByteArray(1000) { 0x47 } }
        val r = record("/live.ts", to = object : OutputStream() { override fun write(b: Int) = throw WriteFailed("full", full = true) })
        assertEquals(RecordStream.End.WRITE, r.end)
        assertEquals(1, asked.size)
    }

    private fun took(what: () -> Unit): Long = System.nanoTime().let { t -> what(); (System.nanoTime() - t) / 1_000_000 }

    /** a provider that says nothing any more: stopping does not wait for the read to time out (IMP-7) */
    @Test fun aReadThatWaitsIsCut() {
        java.net.ServerSocket(0, 5, java.net.InetAddress.getByName("127.0.0.1")).use { s ->
            val closed = java.util.concurrent.CountDownLatch(1)
            pool.execute {
                try {
                    s.accept().use { c ->
                        val i = c.getInputStream().bufferedReader()
                        while (!i.readLine().isNullOrEmpty()) {}
                        c.getOutputStream().apply { write("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n".toByteArray()); write(ByteArray(188) { 0x47 }); flush() }
                        // nothing more: the end of the connection is what comes next
                        try { while (i.read() >= 0) {} } catch (_: IOException) {}
                        closed.countDown()
                    }
                } catch (_: IOException) {}
            }
            val r = RecordStream({ "http://127.0.0.1:${s.localPort}/live.ts" }, mapOf("User-Agent" to "test"), out, System.currentTimeMillis() + 60_000)
            val f = pool.submit(java.util.concurrent.Callable { r.run() })
            Thread.sleep(500)
            assertFalse(f.isDone)
            assertTrue(took {
                r.cut()
                assertEquals(RecordStream.End.CUT, f.get(10, java.util.concurrent.TimeUnit.SECONDS).end)
            } < 5_000)
            // and the provider's connection is closed, not left to end by itself
            assertTrue(closed.await(5, java.util.concurrent.TimeUnit.SECONDS))
        }
    }

    /** the wait before another try is ended too */
    @Test fun aWaitIsCut() {
        answer = { 503 }
        val r = RecordStream({ "$base/live.ts" }, mapOf("User-Agent" to "test"), out, System.currentTimeMillis() + 60_000, waits = { 30_000 })
        val f = pool.submit(java.util.concurrent.Callable { r.run() })
        while (asked.isEmpty() && !f.isDone) Thread.sleep(10)
        if (f.isDone) f.get().let { throw AssertionError("over at once: ${it.end}", it.error) }
        Thread.sleep(200)
        assertTrue(took { r.cut(); assertEquals(RecordStream.End.CUT, f.get(10, java.util.concurrent.TimeUnit.SECONDS).end) } < 5_000)
        assertEquals(1, asked.size)
    }

    /** a playlist behind a plain address, a redirect, relative names, AES-128 with and without a vector of its own */
    @Test fun anEncryptedPlaylistBehindAPlainAddress() {
        val key = ByteArray(16) { it.toByte() }
        fun seal(s: String, iv: ByteArray) = Cipher.getInstance("AES/CBC/PKCS5Padding").run { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv)); doFinal(s.toByteArray()) }
        answer = { p ->
            when (p) {
                "/live" -> "->/cdn/x/index"
                "/cdn/x/index" -> "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:7\n#EXT-X-KEY:METHOD=AES-128,URI=\"../k\"\n#EXTINF:2,\na.ts\n" +
                    "#EXT-X-KEY:METHOD=AES-128,URI=\"../k\",IV=0x00000000000000000000000000000001\n#EXTINF:2,\nb.ts\n#EXT-X-KEY:METHOD=NONE\n#EXTINF:2,\nc.ts\n#EXT-X-ENDLIST\n"
                "/cdn/k" -> key
                "/cdn/x/a.ts" -> seal("first ", ByteArray(16).also { it[15] = 7 })
                "/cdn/x/b.ts" -> seal("second ", ByteArray(16).also { it[15] = 1 })
                "/cdn/x/c.ts" -> "third"
                else -> 404
            }
        }
        val r = record("/live")
        assertEquals(RecordStream.End.OVER, r.end)
        assertEquals("first second third", out.toString())
        assertEquals(0L, r.missedMs)
        assertEquals(1, asked.count { it == "/cdn/k" })
    }

    @Test fun aProtectionThisAppDoesNotUndoIsSaid() {
        answer = { "#EXTM3U\n#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"k\"\n#EXTINF:2,\na.ts\n#EXT-X-ENDLIST\n" }
        assertEquals(RecordStream.End.UNSUPPORTED, record("/a.m3u8").end)
    }

    /** the best variant, joined near its end and followed; what went by between two readings is counted as missed */
    @Test fun aLivePlaylistIsFollowed() {
        var n = 0
        answer = { p ->
            when {
                p == "/m.m3u8" -> "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nlow.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=9\nhigh.m3u8\n"
                p == "/high.m3u8" -> {
                    val first = listOf(10, 12, 20)[minOf(n++, 2)]
                    "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:$first\n" + (first until first + 6).joinToString("") { "#EXTINF:1,\n$it.ts\n" } + if (n >= 3) "#EXT-X-ENDLIST\n" else ""
                }
                p.endsWith(".ts") -> p.drop(1).dropLast(3) + " "
                else -> 404
            }
        }
        val r = record("/m.m3u8")
        assertEquals(RecordStream.End.OVER, r.end)
        assertEquals("13 14 15 16 17 20 21 22 23 24 25 ", out.toString())
        assertEquals(2_000L, r.missedMs)
        assertFalse(asked.contains("/low.m3u8"))
    }

    @Test fun aSegmentIsAskedAgainThenLeftOut() {
        var b = 0
        answer = { p ->
            when (p) {
                "/a.m3u8" -> "#EXTM3U\n" + "abc".map { "#EXTINF:4,\n$it.ts\n" }.joinToString("") + "#EXT-X-ENDLIST\n"
                "/b.ts" -> if (b++ == 0) 500 else "b"
                "/c.ts" -> 404
                else -> "a"
            }
        }
        val r = record("/a.m3u8")
        assertEquals("ab", out.toString())
        assertEquals(4_000L, r.missedMs)
        assertEquals(2, asked.count { it == "/c.ts" })
    }

    @Test fun partsOfOneFile() {
        answer = { p -> if (p == "/a.m3u8") "#EXTM3U\n#EXTINF:1,\n#EXT-X-BYTERANGE:3@2\nall.ts\n#EXTINF:1,\n#EXT-X-BYTERANGE:2\nall.ts\n#EXT-X-ENDLIST\n" else "0123456789" }
        record("/a.m3u8")
        assertEquals("23456", out.toString())
    }

    @Test fun soundOfItsOwn() {
        val p = Hls.pick("#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"x, y\",URI=\"en.m3u8\"\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",DEFAULT=YES,URI=\"fr.m3u8\"\n" +
            "#EXT-X-STREAM-INF:BANDWIDTH=5,CODECS=\"a,b\",AUDIO=\"a\"\nv.m3u8\n", "http://h/x/m.m3u8")!!
        assertEquals("http://h/x/v.m3u8", p.video)
        assertEquals("http://h/x/fr.m3u8", p.audio)
        // the sound inside the variant
        assertNull(Hls.pick("#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",DEFAULT=YES\n#EXT-X-STREAM-INF:BANDWIDTH=5,AUDIO=\"a\"\nv.m3u8\n", "http://h/")!!.audio)
    }
}

/** The files of a recording: a stick that takes 4 GB a file, a network storage that goes away (REC-19). */
class RecordFileTest {
    private class Disk(val net: Boolean = false, var free: Long = 0) : RecordFile.Store {
        val files = LinkedHashMap<String, ByteArrayOutputStream>()
        val sizes = HashMap<String, Long>()
        val broken = HashSet<String>()
        val lost = ArrayList<String>()
        override fun place(n: Int, ext: String, device: Boolean) = (if (net && !device) "net:" else "") + "part$n.$ext"
        override fun isNet(place: String) = place.startsWith("net:")
        override fun open(place: String, append: Boolean): OutputStream {
            val f = files.getOrPut(place) { ByteArrayOutputStream() }
            return object : OutputStream() { override fun write(b: Int) { if (place in broken) throw IOException("broken"); f.write(b) } }
        }
        override fun size(place: String) = sizes[place] ?: files[place]?.size()?.toLong() ?: -1
        override fun free(place: String) = free
        override fun lost(place: String) { lost += place }
        fun text(p: String) = files[p].toString()
    }

    @Test fun nothingIsMadeBeforeTheFirstByte() {
        val d = Disk()
        val f = RecordFile(emptyList(), d)
        f.close()
        assertTrue(d.files.isEmpty() && f.places.isEmpty())
    }

    @Test fun aFullFileIsFollowedByAnother() {
        val d = Disk().apply { sizes["part0.ts"] = RecordFile.FILE_LIMIT; broken += "part0.ts" }
        val f = RecordFile(listOf("part0.ts"), d)
        f.write("abc".toByteArray())
        assertEquals(listOf("part0.ts", "part1.ts"), f.places)
        assertEquals("abc", d.text("part1.ts"))
        assertEquals(RecordFile.FILE_LIMIT + 3, f.size)
    }

    @Test fun aStorageThatGoesAwayGoesOnOnTheDevice() {
        val d = Disk(net = true)
        val f = RecordFile(emptyList(), d)
        f.write("abc".toByteArray())
        d.broken += "net:part0.ts"
        f.write("def".toByteArray())
        assertEquals(listOf("net:part0.ts", "part1.ts"), f.places)
        assertEquals("def", d.text("part1.ts"))
        assertEquals(listOf("net:part0.ts"), d.lost)
    }

    @Test fun aDeviceThatIsFullIsSaid() {
        val f = RecordFile(emptyList(), Disk(free = 1000))
        val e = try { f.write(1); null } catch (e: WriteFailed) { e }
        assertTrue(e!!.full)
    }
}

class RecordMuxTest {
    private fun packet(pid: Int, start: Boolean, payload: ByteArray) = ByteArray(188) { -1 }.also {
        it[0] = 0x47; it[1] = ((if (start) 0x40 else 0) or (pid shr 8)).toByte(); it[2] = pid.toByte(); it[3] = 0x10
        payload.copyInto(it, 4)
    }
    private fun section(b: ByteArray): ByteArray {
        val n = b.size + 4 - 3
        b[1] = (0xB0 or (n shr 8)).toByte(); b[2] = n.toByte()
        val c = TsMux.crc(b)
        return byteArrayOf(0) + b + byteArrayOf((c ushr 24).toByte(), (c ushr 16).toByte(), (c ushr 8).toByte(), c.toByte())
    }
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    private fun pat(pmt: Int) = packet(0, true, section(bytes(0, 0, 0, 0, 1, 0xC1, 0, 0, 0, 1, 0xE0 or (pmt shr 8), pmt)))
    private fun pmt(pid: Int, type: Int, es: Int) = packet(pid, true, section(bytes(2, 0, 0, 0, 1, 0xC1, 0, 0, 0xE0 or (es shr 8), es, 0xF0, 0, type, 0xE0 or (es shr 8), es, 0xF0, 0)))

    /** the sound has the PID of the picture in its own stream: it gets another one, declared by the programme's table */
    @Test fun soundJoinsThePictureInOneStream() {
        val out = ByteArrayOutputStream()
        val m = TsMux(out)
        m.begin(true, 0)
        (pat(0x20) + pmt(0x20, 0x0F, 0x100) + packet(0x100, true, bytes(9, 9))).let { m.write(true, it, 0, it.size) }
        assertEquals(0, out.size())
        m.begin(false, 0)
        (pat(0x10) + pmt(0x10, 0x1B, 0x100) + packet(0x100, true, bytes(7, 7))).let { v -> for (i in v.indices step 100) m.write(false, v, i, minOf(100, v.size - i)) }
        val p = out.toByteArray().toList().chunked(188).map { it.toByteArray() }
        fun pid(b: ByteArray) = ((b[1].toInt() and 0x1F) shl 8) or (b[2].toInt() and 0xFF)
        assertEquals(listOf(0, 0x10, 0x1E00, 0x100), p.map { pid(it) })
        val t = p[1]
        val len = 3 + (((t[6].toInt() and 0x0F) shl 8) or (t[7].toInt() and 0xFF))
        assertEquals(0, TsMux.crc(t.copyOfRange(5, 5 + len)))
        // both streams are declared
        assertArrayEquals(bytes(0x1B, 0xE1, 0x00, 0xF0, 0, 0x0F, 0xFE, 0x00, 0xF0, 0), t.copyOfRange(17, 27))
        assertArrayEquals(bytes(9, 9), p[2].copyOfRange(4, 6))
    }

    private fun box(type: String, vararg body: ByteArray) = ByteArrayOutputStream().also { o -> Mp4Mux.box(o, type, body.fold(ByteArray(0)) { a, b -> a + b }) }.toByteArray()
    private fun int(v: Long) = ByteArray(4).also { Mp4Mux.put32(it, 0, v) }
    private fun init(id: Long, scale: Long) = box("ftyp", int(0)) + box("moov", box("mvhd", int(0)),
        box("trak", box("tkhd", int(0), int(0), int(0), int(id)), box("mdia", box("mdhd", int(0), int(0), int(0), int(scale)))),
        box("mvex", box("mehd", int(0)), box("trex", int(0), int(id), int(1), int(0), int(0), int(0))))
    private fun fragment(id: Long, t: Long, data: Int) = box("styp", int(0)) + box("moof", box("mfhd", int(0), int(1)),
        box("traf", box("tfhd", int(0), int(id)), box("tfdt", int(0), int(t)))) + box("mdat", bytes(data))

    /** two tracks of the same id in one file, whose times start at 0 */
    @Test fun fragmentsOfTwoPlaylistsMakeOneFile() {
        val out = ByteArrayOutputStream()
        val m = Mp4Mux(out)
        m.init(true, init(1, 1000)); m.begin(true, 0)
        fragment(1, 50_500, 5).let { m.write(true, it, 0, it.size) }; m.end(true, 1000)
        m.init(false, init(1, 90_000)); m.begin(false, 0)
        fragment(1, 50 * 90_000L, 6).let { b -> for (i in b.indices) m.write(false, b, i, 1) }; m.end(false, 1000)
        val b = out.toByteArray()
        val top = Mp4Mux.boxes(b, 0, b.size)
        assertEquals(listOf("ftyp", "moov", "moof", "mdat", "moof", "mdat"), top.map { it.type })
        assertEquals(listOf("mvhd", "trak", "trak", "mvex"), Mp4Mux.boxes(b, top[1].body, top[1].end).map { it.type })
        fun times(x: Mp4Mux.Box): Pair<Long, Long> {
            val traf = Mp4Mux.boxes(b, x.body, x.end).first { it.type == "traf" }
            val l = Mp4Mux.boxes(b, traf.body, traf.end)
            return Mp4Mux.u32(b, l[0].body + 4) to Mp4Mux.u32(b, l[1].body + 4)
        }
        assertEquals(setOf(1L to 0L, 2L to 500L), setOf(times(top[2]), times(top[4])))
    }
}

/** What a recording that ended has become, and how many run at once (REC-5, REC-10); what the cache keeps (DATA-7). */
class RecorderStateTest {
    @Test fun whatIsMissingIsSaid() {
        val time = RecordStream.End.TIME
        assertEquals(Db.Recording.DONE, Recorder.outcome(1, 5_000, false, time))
        assertEquals(Db.Recording.PARTIAL, Recorder.outcome(1, Recorder.MISSED_OK_MS + 1, false, time))
        assertEquals(Db.Recording.PARTIAL, Recorder.outcome(1, 0, false, RecordStream.End.WRITE))
        assertEquals(Db.Recording.PARTIAL, Recorder.outcome(1, 0, true, time))
        assertEquals(Db.Recording.FAILED, Recorder.outcome(0, 0, false, time))
    }

    @Test fun recordingsAtOnce() {
        assertEquals(1, Recorder.atOnce(emptyList(), 10, 20))
        // one after the other
        assertEquals(1, Recorder.atOnce(listOf(0L to 10L, 20L to 30L), 10, 20))
        // two that do not meet each other
        assertEquals(2, Recorder.atOnce(listOf(5L to 12L, 15L to 30L), 10, 20))
        assertEquals(3, Recorder.atOnce(listOf(5L to 16L, 15L to 30L), 10, 20))
    }

    @Test fun filmDetailsAndSubtitlesAreKept() {
        val day = 86_400_000L
        assertFalse(Cache.expired("meta", 6 * day))
        assertTrue(Cache.expired("meta", 8 * day))
        assertFalse(Cache.expired("subs", 20 * day))
        assertTrue(Cache.expired("cache", 2 * 3_600_000L))
    }
}
