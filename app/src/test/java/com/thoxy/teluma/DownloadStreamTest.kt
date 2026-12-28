package com.thoxy.teluma

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.thoxy.teluma.feature.DownloadFile
import com.thoxy.teluma.feature.DownloadStream
import com.thoxy.teluma.feature.DownloadStream.End
import com.thoxy.teluma.feature.Downloads
import com.thoxy.teluma.feature.RecordFile
import com.thoxy.teluma.feature.Resume
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.util.Collections
import java.util.concurrent.Executors
import kotlin.random.Random

/** A film copied from a server of this machine: cut, resumed, changed on the way (VOD-1). */
class DownloadStreamTest {
    private val pool = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
    private val asked = Collections.synchronizedList(ArrayList<String>())
    private var film = Random(1).nextBytes(700_000).also { "ftyp".toByteArray().copyInto(it, 4) }
    private var tag: String? = "\"one\""
    private var ranges = true
    /** bytes given before the connection is cut, for each request in turn (none left: all of them) */
    private val cuts = ArrayDeque<Int>()
    private var special: ((HttpExchange) -> Boolean)? = null

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = pool
        createContext("/") { x ->
            val range = x.requestHeaders.getFirst("Range")
            asked += range ?: "-"
            if (special?.invoke(x) != true) {
                val same = x.requestHeaders.getFirst("If-Range").let { it == null || it == tag }
                val from = if (ranges && same) range?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: -1 else -1
                tag?.let { x.responseHeaders.add("ETag", it) }
                x.responseHeaders.add("Content-Type", "video/mp4")
                val b = if (from >= 0) film.copyOfRange(minOf(from, film.size), film.size) else film
                if (from >= film.size) x.sendResponseHeaders(416, -1) else {
                    if (from >= 0) x.responseHeaders.add("Content-Range", "bytes $from-${film.size - 1}/${film.size}")
                    x.sendResponseHeaders(if (from >= 0) 206 else 200, b.size.toLong())
                    val n = cuts.removeFirstOrNull()
                    x.responseBody.write(b, 0, minOf(n ?: b.size, b.size)); x.responseBody.flush()
                }
            }
            x.close()
        }
        start()
    }
    private val url = "http://127.0.0.1:${server.address.port}/film.mp4"
    @After fun stop() { server.stop(0); pool.shutdownNow() }

    /** the files of a storage in memory */
    private class Mem(val room: Long = 0, val append: Boolean = true) : RecordFile.Store {
        val files = LinkedHashMap<String, ByteArrayOutputStream>()
        var places = emptyList<String>()
        var away = false
        override fun place(n: Int, ext: String, device: Boolean) = "film$n.$ext"
        override fun isNet(place: String) = !append || away
        override fun open(place: String, append: Boolean): OutputStream {
            if (away) throw IOException("away")
            if (append && !this.append) throw com.thoxy.teluma.util.remote.NoAppend(place)
            return if (append) files.getValue(place) else ByteArrayOutputStream().also { files[place] = it }
        }
        override fun size(place: String): Long = if (away) -1 else files[place]?.size()?.toLong() ?: 0
        override fun free(place: String) = room
        override fun changed(places: List<String>) { this.places = places }
        override fun delete(place: String) { files.remove(place) }
        val whole get() = places.map { files.getValue(it).toByteArray() }.fold(ByteArray(0)) { a, b -> a + b }
    }

    private var total = 0L
    private var version: String? = null
    private fun stream(m: Mem) = DownloadStream({ url }, mapOf("User-Agent" to "test"), DownloadFile(m.places, m), total, version, source = { t, v -> total = t; version = v })
    /** goes on until something else than another try is said */
    private fun run(s: DownloadStream): DownloadStream.Step { repeat(60) { s.once().let { if (it.end != End.AGAIN) return it } }; throw AssertionError("never ends") }

    @Test fun aCutFilmGoesOnWhereItStopped() {
        val m = Mem(); cuts += listOf(200_000, 100_000)
        assertEquals(End.DONE, run(stream(m)).end)
        assertArrayEquals(film, m.whole)
        assertEquals(3, asked.size)
        assertEquals("-", asked[0]); assertTrue(asked[1].startsWith("bytes="))
        assertEquals(listOf("film0.mp4"), m.places)
    }

    /** the app is started again: what the storage has is what counts */
    @Test fun anotherStartGoesOnToo() {
        val m = Mem(); cuts += 300_000
        assertEquals(End.AGAIN, stream(m).once().end)
        val had = m.whole.size
        assertEquals(End.DONE, stream(m).once().end)
        assertEquals("bytes=$had-", asked.last())
        assertArrayEquals(film, m.whole)
        // and once more: it is all there, nothing is asked
        val n = asked.size
        assertEquals(End.DONE, stream(m).once().end); assertEquals(n, asked.size)
    }

    @Test fun aServerWithoutRangesStartsOver() {
        val m = Mem(); ranges = false; cuts += 300_000
        assertEquals(End.DONE, run(stream(m)).end)
        assertArrayEquals(film, m.whole)
    }

    @Test fun aFileThatChangedStartsOver() {
        val m = Mem(); cuts += 300_000
        val s = stream(m)
        assertEquals(End.AGAIN, s.once().end)
        film = Random(2).nextBytes(700_000); tag = "\"two\""
        assertEquals(End.DONE, run(s).end)
        assertArrayEquals(film, m.whole)
    }

    /** the same length, no version said by the server, but another size at the end of the range */
    @Test fun aFileThatGrewStartsOver() {
        val m = Mem(); tag = null; cuts += 300_000
        val s = stream(m)
        s.once()
        film = Random(3).nextBytes(800_000)
        assertEquals(End.DONE, run(s).end)
        assertArrayEquals(film, m.whole)
    }

    /** a storage that cannot go on in a file: the rest is a part of its own, and nothing is missing between them */
    @Test fun aStorageThatCannotAppend() {
        val m = Mem(append = false); cuts += listOf(200_000, 100_000)
        assertEquals(End.DONE, run(stream(m)).end)
        assertEquals(3, m.places.size)
        assertArrayEquals(film, m.whole)
    }

    @Test fun aStorageThatIsAwayIsWaitedFor() {
        val m = Mem(); cuts += 300_000
        val s = stream(m)
        s.once(); m.away = true
        assertEquals(End.AWAY, s.once().end)
        m.away = false
        assertEquals(End.DONE, run(s).end)
        assertArrayEquals(film, m.whole)
    }

    /** said before the first byte is written */
    @Test fun noRoomForAllOfIt() {
        val m = Mem(room = RecordFile.MIN_FREE + 100_000)
        val r = stream(m).once()
        assertEquals(End.WRITE, r.end)
        assertEquals(true, (r.error as com.thoxy.teluma.feature.WriteFailed).full)
        assertTrue(m.files.isEmpty())
    }

    @Test fun aPlaylistOrAPageIsNoFile() {
        for ((type, body) in listOf("application/vnd.apple.mpegurl" to "#EXTM3U\n", "video/mp4" to "#EXTM3U\n#EXT-X", "text/html" to "<html>expired</html>")) {
            special = { x -> x.responseHeaders.add("Content-Type", type); x.sendResponseHeaders(200, body.length.toLong()); x.responseBody.write(body.toByteArray()); true }
            val m = Mem()
            assertEquals(type, End.NO_FILE, stream(m).once().end)
            assertTrue(m.files.isEmpty())
        }
    }

    /** a page in the middle of it does not cost what is there, nor does the clip of a panel at its limit */
    @Test fun whatIsThereIsKept() {
        val m = Mem(); cuts += 300_000
        val s = stream(m)
        s.once()
        val had = m.whole.size
        special = { x -> x.sendResponseHeaders(200, 5_000); x.responseBody.write(ByteArray(5_000) { 0x47 }); true }
        assertEquals(End.AGAIN, s.once().end); assertEquals(had, m.whole.size)
        special = null
        assertEquals(End.DONE, run(s).end)
        assertArrayEquals(film, m.whole)
    }

    /** the clip again and again: what is there stays, and it is never taken for the film */
    @Test fun aClipNeverReplacesTheFilm() {
        val m = Mem(); cuts += 300_000
        val s = stream(m); s.once()
        val had = m.whole
        special = { x -> x.sendResponseHeaders(200, 5_000); x.responseBody.write(ByteArray(5_000) { 0x47 }); true }
        assertEquals(End.REFUSED, run(s).end); assertArrayEquals(had, m.whole)
        // at the first try too, its length said or not
        for (length in listOf(5_000L, 0L)) {
            special = { x -> x.sendResponseHeaders(200, length); x.responseBody.write(ByteArray(5_000) { 0x47 }); true }
            val m2 = Mem()
            assertEquals(End.REFUSED, run(DownloadStream({ url }, mapOf("User-Agent" to "test"), DownloadFile(emptyList(), m2), least = 600_000)).end); assertEquals(0, m2.whole.size)
        }
        special = null
        run(DownloadStream({ url }, mapOf("User-Agent" to "test"), DownloadFile(emptyList(), Mem()), least = 600_000)).let { assertEquals(it.error?.toString(), End.DONE, it.end) }
        assertEquals(0, Resume.least(0)); assertEquals(0, Resume.least(300)); assertEquals(43_200_000, Resume.least(5_400)); assertEquals(Resume.least(7_200), Resume.least(90_000))
    }

    @Test fun refusedForGood() {
        special = { x -> x.sendResponseHeaders(404, -1); true }
        assertEquals(End.REFUSED, run(stream(Mem())).end)
    }

    /** cut while nothing comes: at once, and the provider's connection is closed (its place is wanted) */
    @Test fun cutFromAnotherThread() {
        val closed = java.util.concurrent.CountDownLatch(1)
        java.net.ServerSocket(0, 5, java.net.InetAddress.getByName("127.0.0.1")).use { srv ->
            pool.execute {
                try {
                    srv.accept().use { c ->
                        val i = c.getInputStream().bufferedReader()
                        while (!i.readLine().isNullOrEmpty()) {}
                        // (no length: the desktop's HTTP client waits for the read under way when there is one, a device's does not)
                        c.getOutputStream().apply { write("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n".toByteArray()); write(film, 0, 50_000); flush() }
                        try { while (i.read() >= 0) {} } catch (_: IOException) {}
                        closed.countDown()
                    }
                } catch (_: IOException) {}
            }
            val m = Mem()
            val s = DownloadStream({ "http://127.0.0.1:${srv.localPort}/a.mp4" }, mapOf("User-Agent" to "test"), DownloadFile(emptyList(), m))
            val f = pool.submit(java.util.concurrent.Callable { s.once() })
            Thread.sleep(500)
            if (f.isDone) f.get().let { throw AssertionError("over at once: ${it.end}", it.error) }
            s.cut()
            assertEquals(End.CUT, f.get(5, java.util.concurrent.TimeUnit.SECONDS).end)
            assertTrue(closed.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(End.CUT, s.once().end)
            // what came before the cut is kept
            assertArrayEquals(film.copyOf(m.whole.size), m.whole); assertTrue(m.whole.isNotEmpty())
        }
    }

    // ---- the rules alone

    @Test fun theVersionOfAFile() {
        assertEquals("\"a\"", Resume.tagOf("\"a\"", "Mon"))
        assertEquals("Mon", Resume.tagOf("W/\"a\"", "Mon"))
        assertNull(Resume.tagOf(null, null))
        assertEquals(100L to 1000L, Resume.range("bytes 100-199/1000")); assertEquals(5L to -1L, Resume.range("bytes 5-9/*")); assertNull(Resume.range("x"))
    }

    @Test fun theKindOfFile() {
        assertEquals("mkv", Resume.ext("http://h/movie/u/p/1.mkv?t=1", null, "video/mp4"))
        assertEquals("avi", Resume.ext("http://h/get", "attachment; filename=\"A film.avi\"", null))
        assertEquals("ts", Resume.ext("http://h/play.php", null, "video/mp2t; x=y"))
        assertEquals("mp4", Resume.ext("http://h/play.php", null, null))
        assertTrue(Downloads.hopeless("http://h/a.M3U8?x=1|User-Agent=b")); assertTrue(!Downloads.hopeless("http://h/a.mkv?u=.m3u8"))
    }

    @Test fun theNameOfAFile() {
        assertEquals("The Show S01E02 Who_ [7]", Downloads.fileName("Who?", "The Show", 1, 2, null, 7))
        assertEquals("Film (2021) [8]", Downloads.fileName("Film", null, 0, 0, "2021-05-01", 8))
        assertEquals("Film (2021) [8]", Downloads.fileName("Film (2021)", null, 0, 0, "2021", 8))
        assertTrue('/' !in Downloads.fileName("a/../b", null, 0, 0, null, 9))
    }
}
