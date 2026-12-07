package com.thoxy.teluma

import com.sun.net.httpserver.HttpServer
import com.thoxy.teluma.feature.link.FileRelay
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

/** The relay of a film: ranges served out of blocks fetched once, by one connection at a time. */
class FileRelayTest {
    private lateinit var server: HttpServer
    private var base = ""
    /** 5.5 blocks of a known pattern */
    private val film = ByteArray(FileRelay.BLOCK * 5 + FileRelay.BLOCK / 2) { (it * 31 + it / 7).toByte() }
    private val open = AtomicInteger()
    private val maxOpen = AtomicInteger()
    private val requests = AtomicInteger()

    @Before fun up() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = java.util.concurrent.Executors.newCachedThreadPool()
        server.createContext("/film.mp4") { ex ->
            requests.incrementAndGet()
            val n = open.incrementAndGet(); maxOpen.accumulateAndGet(n, ::maxOf)
            try {
                val r = ex.requestHeaders.getFirst("Range")?.removePrefix("bytes=")?.split('-')
                val start = r?.get(0)?.toLongOrNull() ?: 0L
                ex.responseHeaders.add("Content-Type", "video/mp4")
                ex.responseHeaders.add("Accept-Ranges", "bytes")
                if (r != null) ex.responseHeaders.add("Content-Range", "bytes $start-${film.size - 1}/${film.size}")
                ex.sendResponseHeaders(if (r != null) 206 else 200, film.size - start)
                ex.responseBody.use { o -> try { o.write(film, start.toInt(), film.size - start.toInt()) } catch (_: Throwable) {} }
            } finally { open.decrementAndGet() }
        }
        server.start()
        base = "http://127.0.0.1:${server.address.port}"
    }

    @After fun down() = server.stop(0)

    private fun get(r: FileRelay, range: String?): Pair<String, ByteArray> {
        val out = ByteArrayOutputStream()
        r.serve("media.mp4", out, false, range)
        val all = out.toByteArray()
        val split = String(all, Charsets.ISO_8859_1).indexOf("\r\n\r\n") + 4
        return String(all, 0, split, Charsets.ISO_8859_1) to all.copyOfRange(split, all.size)
    }

    @Test fun rangesComeOutOfTheBlocks() {
        val dir = Files.createTempDirectory("relay").toFile()
        val r = FileRelay("tok", "$base/film.mp4", mapOf("User-Agent" to "test"), dir)
        assertTrue(r.open())
        assertEquals("/r/tok/media.mp4", r.path)
        // the whole file
        val (h0, all) = get(r, null)
        assertTrue(h0, h0.startsWith("HTTP/1.1 200"))
        assertArrayEquals(film, all)
        // a range across a block boundary, then one near the end (a seek: the moov box of an mp4)
        val from = FileRelay.BLOCK - 1000L
        val (h1, part) = get(r, "bytes=$from-${from + 5000}")
        assertTrue(h1, h1.startsWith("HTTP/1.1 206") && h1.contains("Content-Range: bytes $from-${from + 5000}/${film.size}"))
        assertArrayEquals(film.copyOfRange(from.toInt(), from.toInt() + 5001), part)
        val (_, tail) = get(r, "bytes=${film.size - 300}-")
        assertArrayEquals(film.copyOfRange(film.size - 300, film.size), tail)
        // one connection to the provider for it all: the ranges after came out of the blocks
        assertEquals(1, requests.get())
        r.close()
        // the blocks go with the relay (deleted off the thread that closes it)
        val gone = java.io.File(dir, "relay/tok")
        for (i in 0 until 40) if (gone.exists()) Thread.sleep(50)
        assertTrue(!gone.exists())
    }

    @Test fun ranges() {
        assertEquals(0L to 99L, FileRelay.span(null, 100))
        assertEquals(10L to 99L, FileRelay.span("bytes=10-", 100))
        assertEquals(10L to 19L, FileRelay.span("bytes=10-19", 100))
        // past the end: cut; the last bytes; from past the end: refused (416)
        assertEquals(10L to 99L, FileRelay.span("bytes=10-500", 100))
        assertEquals(90L to 99L, FileRelay.span("bytes=-10", 100))
        assertEquals(null, FileRelay.span("bytes=100-", 100))
        assertEquals(0L to 99L, FileRelay.span("items=1-2", 100))
    }
}
