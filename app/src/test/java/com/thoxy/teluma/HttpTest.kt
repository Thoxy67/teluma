package com.thoxy.teluma

import com.sun.net.httpserver.HttpServer
import com.thoxy.teluma.util.Http
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

/** Http.open against a local server: retries of sync downloads, the synced playlist's user agent, odd encodings. */
class HttpTest {
    private lateinit var server: HttpServer
    private val hits = AtomicInteger()
    private val agents = ArrayList<String>()
    private val waits = ArrayList<Long>()
    private var base = ""

    @Before fun up() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        // fails with [code] the first [fails] times, then answers "ok"
        fun route(path: String, code: Int, fails: Int, enc: String? = null) = server.createContext(path) { ex ->
            synchronized(agents) { agents += ex.requestHeaders.getFirst("User-Agent") ?: "" }
            val n = hits.incrementAndGet()
            val body = "ok".toByteArray()
            if (n <= fails) { ex.sendResponseHeaders(code, -1); ex.close(); return@createContext }
            enc?.let { ex.responseHeaders.add("Content-Encoding", it) }
            ex.sendResponseHeaders(200, body.size.toLong()); ex.responseBody.use { it.write(body) }
        }
        server.createContext("/guide") { ex ->
            hits.incrementAndGet()
            if (ex.requestHeaders.getFirst("If-None-Match") == "\"v1\"") { ex.sendResponseHeaders(304, -1); ex.close(); return@createContext }
            val body = "<tv></tv>".toByteArray()
            ex.responseHeaders.add("ETag", "\"v1\""); ex.responseHeaders.add("Last-Modified", "Tue, 01 Dec 2026 10:00:00 GMT")
            ex.sendResponseHeaders(200, body.size.toLong()); ex.responseBody.use { it.write(body) }
        }
        route("/busy", 503, 2); route("/gone", 404, 5); route("/always", 502, 99); route("/odd", 200, 0, "none")
        server.start()
        base = "http://127.0.0.1:${server.address.port}"
        Http.sleeper = { waits += it }
    }

    @After fun down() { server.stop(0); Http.sleeper = { Thread.sleep(it) } }

    @Test fun syncDownloadsAreRetriedWithBackoff() {
        val text = Http.syncing("PlaylistB-UA") { Http.text("$base/busy") }
        assertEquals("ok", text)
        assertEquals(3, hits.get())
        assertEquals(listOf(1_000L, 3_000L), waits)
        // every attempt with the user agent of the playlist being updated
        assertEquals(listOf("PlaylistB-UA", "PlaylistB-UA", "PlaylistB-UA"), agents)
    }

    @Test fun retriesAreBounded() {
        try { Http.syncing("ua") { Http.text("$base/always") }; fail() } catch (e: Http.Status) { assertEquals(502, e.code) }
        assertEquals(3, hits.get())
    }

    @Test fun refusalsAreNotRetried() {
        try { Http.syncing("ua") { Http.text("$base/gone") }; fail() } catch (e: Http.Status) { assertEquals(404, e.code) }
        assertEquals(1, hits.get())
        assertEquals(emptyList<Long>(), waits)
    }

    @Test fun noRetryOutsideAnUpdate() {
        try { Http.syncing("ua", retries = 0) { Http.text("$base/busy") }; fail() } catch (e: Http.Status) { assertEquals(503, e.code) }
        assertEquals(1, hits.get())
    }

    @Test fun connectionRefusedIsRetried() {
        val port = server.address.port
        server.stop(0)
        try { Http.syncing("ua") { Http.text("http://127.0.0.1:$port/busy") }; fail() } catch (e: java.io.IOException) { /* refused */ }
        assertEquals(listOf(1_000L, 3_000L), waits)
    }

    @Test fun unknownContentEncodingDoesNotFail() {
        assertEquals("ok", Http.syncing("ua") { Http.text("$base/odd") })
    }

    @Test fun conditionalDownload() {
        val first = Http.syncing("ua") { Http.ifChanged("$base/guide", null, null) }
        assertEquals("<tv></tv>", first.body!!.use { it.readBytes().toString(Charsets.UTF_8) })
        assertEquals("\"v1\"", first.etag)
        assertEquals("Tue, 01 Dec 2026 10:00:00 GMT", first.lastModified)
        // the same version: 304, nothing to read
        val again = Http.syncing("ua") { Http.ifChanged("$base/guide", first.etag, first.lastModified) }
        assertEquals(null, again.body)
        // another version: the whole body
        val other = Http.syncing("ua") { Http.ifChanged("$base/guide", "\"v0\"", null) }
        assertEquals("<tv></tv>", other.body!!.use { it.readBytes().toString(Charsets.UTF_8) })
        assertEquals(3, hits.get())
    }
}
