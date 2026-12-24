package com.thoxy.teluma

import com.sun.net.httpserver.HttpServer
import com.thoxy.teluma.feature.link.FileRelay
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.OutputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

/** A relayed film: one provider connection, not one per block; first bytes before a whole block came (LINK-06, RELAY-PERF-02). */
class FileRelayFlowTest {
    private lateinit var server: HttpServer
    private var base = ""
    private val opens = AtomicInteger()
    private val blocks = 40
    private val size = FileRelay.BLOCK.toLong() * blocks
    @Volatile private var dripMs = 0L

    private fun byteAt(i: Long) = (i * 31 + i / 7).toByte()

    @Before fun up() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = java.util.concurrent.Executors.newCachedThreadPool()
        server.createContext("/film.mp4") { ex ->
            opens.incrementAndGet()
            val r = ex.requestHeaders.getFirst("Range")?.removePrefix("bytes=")?.split('-')
            val start = r?.get(0)?.toLongOrNull() ?: 0L
            ex.responseHeaders.add("Accept-Ranges", "bytes")
            ex.responseHeaders.add("Content-Range", "bytes $start-${size - 1}/$size")
            ex.sendResponseHeaders(206, size - start)
            try {
                ex.responseBody.use { o: OutputStream ->
                    val buf = ByteArray(64 * 1024)
                    var at = start
                    while (at < size) {
                        val n = minOf(buf.size.toLong(), size - at).toInt()
                        for (k in 0 until n) buf[k] = byteAt(at + k)
                        o.write(buf, 0, n); at += n
                        if (dripMs > 0) { o.flush(); Thread.sleep(dripMs) }
                    }
                }
            } catch (_: Throwable) {}
        }
        server.start()
        base = "http://127.0.0.1:${server.address.port}"
    }

    /** the blocks' folders, deleted after each test (a /tmp left full makes every later run fail on ENOSPC) */
    private val caches = ArrayList<java.io.File>()
    private fun cache() = Files.createTempDirectory("relay").toFile().also { caches += it }

    @After fun down() { server.stop(0); caches.forEach { it.deleteRecursively() } }

    /** reads [n] blocks from the start at a pace slower than the provider */
    private class Slow(val pauseEvery: Long, val pauseMs: Long) : OutputStream() {
        var count = 0L
        override fun write(b: Int) { count++ }
        override fun write(b: ByteArray, off: Int, len: Int) {
            val before = count / pauseEvery
            count += len
            if (count / pauseEvery != before) Thread.sleep(pauseMs)
        }
    }

    @Test fun aFastUpstreamIsNotReopenedForEveryBlock() {
        val r = FileRelay("tok", "$base/film.mp4", mapOf("User-Agent" to "t"), cache())
        assertTrue(r.open())
        val out = Slow(FileRelay.BLOCK.toLong(), 150)
        r.serve("media.mp4", out, false, null)
        assertTrue("whole film", out.count >= size)
        r.close()
        assertTrue("opens ${opens.get()}", opens.get() <= 3)
    }

    @Test fun aViewerFollowsTheBlockBeingDownloaded() {
        dripMs = 100
        val r = FileRelay("tok2", "$base/film.mp4", mapOf("User-Agent" to "t"), cache())
        assertTrue(r.open())
        val first = java.util.concurrent.CountDownLatch(1)
        val t0 = System.currentTimeMillis()
        val out = object : OutputStream() {
            var body = false; var got = 0
            override fun write(b: Int) {}
            override fun write(b: ByteArray, off: Int, len: Int) {
                // the headers, then the first bytes of the film
                if (body) { got += len; first.countDown(); throw java.io.IOException("enough") } else body = true
            }
        }
        Thread { try { r.serve("media.mp4", out, false, null) } catch (_: Throwable) {} }.apply { isDaemon = true }.start()
        assertTrue(first.await(2, java.util.concurrent.TimeUnit.SECONDS))
        // a whole 2 MiB block at 64 KiB / 100 ms would take 3.2 s
        assertTrue("${System.currentTimeMillis() - t0} ms", System.currentTimeMillis() - t0 < 1_500)
        r.close()
    }
}
