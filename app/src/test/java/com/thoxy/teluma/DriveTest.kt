package com.thoxy.teluma

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.thoxy.teluma.data.Json
import com.thoxy.teluma.data.obj
import com.thoxy.teluma.data.s
import com.thoxy.teluma.feature.GoogleDrive
import com.thoxy.teluma.feature.RecordFile
import com.thoxy.teluma.util.drive.DriveClient
import com.thoxy.teluma.util.drive.DriveFull
import com.thoxy.teluma.util.drive.DriveSpool
import com.thoxy.teluma.util.drive.GoogleAuth
import com.thoxy.teluma.util.drive.SignedOut
import com.thoxy.teluma.util.remote.NoAppend
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.Collections
import java.util.concurrent.Executors
import kotlin.random.Random

/** Google Drive (REF-21) against a server of this machine that answers as Drive's documentation says. */
class DriveTest {
    @get:Rule val tmp = TemporaryFolder()
    private val pool = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }

    private class F(val id: String, val name: String, val parent: String, val dir: Boolean, var data: ByteArray, val at: Int)
    private class Up(val name: String, val parent: String, val got: ByteArrayOutputStream = ByteArrayOutputStream())

    /** what Drive has, and how it misbehaves */
    private val files = Collections.synchronizedList(ArrayList<F>())
    private val ups = Collections.synchronizedMap(HashMap<String, Up>())
    private var n = 0
    private var good = "t1"
    private var refresh: String? = "r1"
    private var full = false
    private var down = false
    /** for the next chunks: bytes kept before the connection is cut */
    private val cuts = Collections.synchronizedList(ArrayList<Int>())
    private val media = Collections.synchronizedList(ArrayList<Int>())
    private val log = Collections.synchronizedList(ArrayList<String>())
    private val typed = ArrayDeque<String>()

    private fun HttpExchange.say(code: Int, m: Any? = null) {
        val b = if (m == null) ByteArray(0) else Json.write(m).toString().toByteArray()
        sendResponseHeaders(code, if (b.isEmpty()) -1 else b.size.toLong())
        if (b.isNotEmpty()) responseBody.write(b)
        close()
    }
    private fun HttpExchange.no(code: Int, reason: String) = say(code, mapOf("error" to mapOf("code" to code, "message" to reason, "errors" to listOf(mapOf("reason" to reason)))))
    private fun said(f: F) = mapOf("id" to f.id, "name" to f.name, "mimeType" to if (f.dir) "application/vnd.google-apps.folder" else "video/mp2t", "size" to if (f.dir) null else "${f.data.size}",
        "modifiedTime" to "2026-01-01T00:00:%02d.000Z".format(f.at % 60))
    private fun params(s: String?) = s.orEmpty().split('&').filter { '=' in it }.associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") }

    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = pool
        createContext("/") { x -> try { answer(x) } catch (e: Throwable) { x.close() } }
        start()
    }
    private val base = "http://127.0.0.1:${server.address.port}"

    private fun answer(x: HttpExchange) {
        val path = x.requestURI.path; val q = params(x.requestURI.rawQuery)
        val range = x.requestHeaders.getFirst("Content-Range")
        log += x.requestMethod + " " + path + (range?.let { " $it" } ?: "")
        if (down) { x.close(); return }
        if (path == "/device/code") return x.say(200, mapOf("device_code" to "dev", "user_code" to "ABCD-EFGH", "verification_url" to "https://www.google.com/device", "expires_in" to 1800, "interval" to 5))
        if (path == "/revoke") { x.requestBody.readBytes(); refresh = null; return x.say(200) }
        if (path == "/token") {
            val f = params(x.requestBody.readBytes().toString(Charsets.UTF_8))
            if (f["client_id"] != "id" || f["client_secret"] != "secret") return x.say(401, mapOf("error" to "invalid_client"))
            if (f["grant_type"] == "refresh_token") {
                if (f["refresh_token"] != refresh) return x.say(400, mapOf("error" to "invalid_grant"))
                good = "t" + (good.drop(1).toInt() + 1)
                return x.say(200, mapOf("access_token" to good, "expires_in" to 3599))
            }
            typed.removeFirstOrNull()?.let { return x.say(if (it == "slow_down") 403 else 428, mapOf("error" to it)) }
            refresh = "r1"
            return x.say(200, mapOf("access_token" to good, "expires_in" to 3599, "refresh_token" to "r1"))
        }
        if (x.requestHeaders.getFirst("Authorization") != "Bearer $good") { x.requestBody.readBytes(); return x.no(401, "authError") }
        when {
            path == "/drive/v3/about" -> x.say(200, mapOf("storageQuota" to mapOf("limit" to "1000", "usage" to "400")))
            path == "/drive/v3/files" && x.requestMethod == "GET" -> {
                val w = q.getValue("q")
                val name = Regex("^name = '((?:[^'\\\\]|\\\\.)*)'").find(w)?.groupValues?.get(1)?.replace("\\'", "'")?.replace("\\\\", "\\")
                val parent = Regex("'([^']*)' in parents").find(w)!!.groupValues[1]
                x.say(200, mapOf("files" to files.toList().filter { it.parent == parent && (name == null || it.name == name) && ("mimeType" !in w || it.dir) }.map { said(it) }))
            }
            path == "/drive/v3/files" -> {
                val m = Json.parse(x.requestBody.readBytes().toString(Charsets.UTF_8)).obj()!!
                x.say(200, said(F("d${++n}", m.s("name")!!, (m["parents"] as List<*>)[0].toString(), true, ByteArray(0), n).also { files += it }))
            }
            path == "/upload/drive/v3/files" -> {
                val m = Json.parse(x.requestBody.readBytes().toString(Charsets.UTF_8)).obj()!!
                if (full) return x.no(403, "storageQuotaExceeded")
                val id = "u${++n}"
                ups[id] = Up(m.s("name")!!, (m["parents"] as List<*>)[0].toString())
                x.responseHeaders.add("Location", "$base/session/$id"); x.say(200)
            }
            path.startsWith("/session/") -> session(x, path.substringAfterLast('/'), range!!)
            x.requestMethod == "DELETE" -> { files.removeAll { it.id == path.substringAfterLast('/') }; x.sendResponseHeaders(204, -1); x.close() }
            q["alt"] == "media" -> {
                val f = files.first { it.id == path.substringAfterLast('/') }
                val from = x.requestHeaders.getFirst("Range")?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0
                x.sendResponseHeaders(if (from > 0) 206 else 200, (f.data.size - from).toLong())
                x.responseBody.write(f.data, from, minOf(f.data.size - from, media.removeFirstOrNull() ?: Int.MAX_VALUE)); x.close()
            }
            else -> x.no(404, "notFound")
        }
    }

    private fun session(x: HttpExchange, id: String, range: String) {
        val u = ups[id] ?: run { x.requestBody.readBytes(); return x.no(404, "notFound") }
        val (what, total) = range.removePrefix("bytes ").split('/')
        if (what != "*") {
            val (a, b) = what.split('-').map { it.toInt() }
            // as Drive does: only from where it is, only whole units unless it is the end
            if (a != u.got.size() || total == "*" && (b - a + 1) % DriveClient.UNIT != 0) { x.requestBody.readBytes(); return x.no(400, "badRequest") }
            val cut = cuts.removeFirstOrNull()
            val body = x.requestBody.readNBytes(cut ?: Int.MAX_VALUE)
            u.got.write(body, 0, if (cut == null) body.size else body.size / DriveClient.UNIT * DriveClient.UNIT)
            if (cut != null) { x.close(); return }
        }
        if (total != "*" && u.got.size() == total.toInt()) {
            val f = F("f${++n}", u.name, u.parent, false, u.got.toByteArray(), n)
            files += f; ups.remove(id)
            return x.say(200, said(f))
        }
        if (u.got.size() > 0) x.responseHeaders.add("Range", "bytes=0-${u.got.size() - 1}")
        x.sendResponseHeaders(308, -1); x.close()
    }

    @After fun stop() { server.stop(0); pool.shutdownNow() }

    // ---- the app's side

    private var kept: String? = "t1\nr1\n${Long.MAX_VALUE}"
    private fun auth(now: () -> Long = System::currentTimeMillis) = GoogleAuth({ base }, { "id" }, { "secret" }, "test", { kept }, { kept = it }, now)
    private val auth = auth()
    private val client = DriveClient({ base }, "test", { auth.token(it) }, { "no room" }, pause = { Thread.sleep(minOf(it, 5)) })
    private val stuck = Collections.synchronizedList(ArrayList<IOException>())
    private fun spool(dir: java.io.File = tmp.root.resolve("spool"), linger: Long = 0) =
        DriveSpool(dir, client, stuck = { stuck += it }, lingerMs = linger, waits = { 20 }, chunk = 2L * DriveClient.UNIT)
    private fun until(what: String, ok: () -> Boolean) { repeat(1_500) { if (ok()) return; Thread.sleep(10) }; fail("$what never came; asked:\n" + log.takeLast(12).joinToString("\n")) }
    private fun there(name: String) = files.toList().firstOrNull { it.name == name }?.data
    private val film = Random(7).nextBytes(5 * DriveClient.UNIT + 1234)

    // ---- the account

    @Test fun theCodeIsWaitedFor() {
        kept = null; typed += listOf("authorization_pending", "slow_down")
        val c = auth.askCode()
        assertEquals("ABCD-EFGH", c.code)
        assertEquals(GoogleAuth.Typed.NOT_YET, auth.poll(c)); assertFalse(auth.signedIn)
        assertEquals(GoogleAuth.Typed.SLOWER, auth.poll(c))
        assertEquals(GoogleAuth.Typed.YES, auth.poll(c)); assertTrue(auth.signedIn)
        assertEquals("t1", auth.token())
        typed += "access_denied"
        try { auth.poll(c); fail() } catch (_: IOException) {}
        auth.signOut()()
        assertNull(kept); assertNull(refresh)
    }

    @Test fun anOldTokenIsMadeNew() {
        // its time is over
        val later = auth { System.currentTimeMillis() + 7_200_000 }
        kept = "t1\nr1\n${System.currentTimeMillis() + 3_600_000}"
        assertEquals("t2", later.token())
        assertEquals("r1", kept!!.split('\n')[1])
        // refused before its time: asked again once with a new one, the question goes on
        good = "t9"
        assertEquals(600L, client.free())
        assertEquals("t10", auth.token())
    }

    @Test fun anAccountThatNoLongerTrustsTheApp() {
        good = "x1"; refresh = "other"
        try { client.free(); fail() } catch (_: SignedOut) {}
        assertNull(kept)
    }

    // ---- the storage

    @Test fun foldersAndNames() {
        client.mkdirs("a/b")
        client.openWrite("a/b/it's \\ here.bak").use { it.write("hello".toByteArray()) }
        assertEquals(listOf("Teluma", "a", "b"), files.filter { it.dir }.map { it.name })
        assertEquals(listOf("it's \\ here.bak"), client.list("a/b").map { it.name })
        assertEquals(5L, client.stat("a/b/it's \\ here.bak")!!.size)
        assertTrue(client.stat("a/b")!!.dir); assertNull(client.stat("a/c")); assertNull(client.stat("x/y"))
        // written again: the one before leaves
        client.openWrite("a/b/it's \\ here.bak").use { it.write("again!".toByteArray()) }
        assertEquals("again!", client.openRead("a/b/it's \\ here.bak").use { it.readBytes().toString(Charsets.UTF_8) })
        assertEquals(1, files.count { !it.dir })
        try { client.openWrite("a/b/it's \\ here.bak", append = true); fail() } catch (_: NoAppend) {}
        client.delete("a/b/it's \\ here.bak")
        assertTrue(client.list("a/b").isEmpty())
    }

    @Test fun aBackupIsWholeOrFails() {
        cuts += listOf(DriveClient.UNIT + 7, 0)
        client.openWrite("b.bak").use { it.write(film) }
        assertArrayEquals(film, there("b.bak"))
        client.openWrite("empty").close()
        assertEquals(0, there("empty")!!.size)
        full = true
        try { client.openWrite("c.bak").use { it.write(1) }; fail() } catch (e: DriveFull) { assertEquals("no room", e.message) }
        assertNull(there("c.bak"))
    }

    @Test fun readingFromAnywhereAndAfterACut() {
        client.openWrite("f.ts").use { it.write(film) }
        media += listOf(1000, 5000)
        assertArrayEquals(film, client.openRead("f.ts").use { it.readBytes() })
        assertArrayEquals(film.copyOfRange(70_000, film.size), client.openRead("f.ts", 70_000).use { it.readBytes() })
        val b = ByteArray(1000)
        client.Random().use { r ->
            for (at in listOf(0, 1000, 5000, 900_000, 100)) { assertEquals(1000, r.read("f.ts", at.toLong(), b, 0, 1000)); assertArrayEquals(film.copyOfRange(at, at + 1000), b) }
            assertEquals(-1, r.read("f.ts", film.size.toLong(), b, 0, 10))
        }
    }

    // ---- recordings

    /** sent while it is written, the connection cut twice, the token refused once; the device keeps nothing at the end */
    @Test fun aRecordingIsSentWhileItIsWritten() {
        cuts += listOf(DriveClient.UNIT + 100, 10)
        val s = spool()
        s.write("rec/a.ts", false).use { o ->
            o.write(film, 0, 3 * DriveClient.UNIT)
            until("the first part") { ups.values.any { it.got.size() >= DriveClient.UNIT } }
            good = "t5"
            // read from the device meanwhile
            s.view().use { v ->
                assertEquals(3L * DriveClient.UNIT, v.stat("rec/a.ts")!!.size)
                val b = ByteArray(100); assertEquals(100, v.read("rec/a.ts", 500, b, 0, 100)); assertArrayEquals(film.copyOfRange(500, 600), b)
                assertEquals(listOf("a.ts"), v.list("rec").map { it.name })
            }
            o.write(film, 3 * DriveClient.UNIT, film.size - 3 * DriveClient.UNIT)
        }
        until("the end") { s.size("rec/a.ts") == null }
        assertArrayEquals(film, there("a.ts"))
        assertTrue(tmp.root.resolve("spool").list()!!.isEmpty())
        s.view().use { v -> assertEquals(film.size.toLong(), v.stat("rec/a.ts")!!.size); assertArrayEquals(film, v.openRead("rec/a.ts").use { it.readBytes() }) }
        try { s.write("rec/a.ts", true); fail() } catch (_: NoAppend) {}
        assertTrue(log.any { it.endsWith("bytes */*") })
    }

    /** Drive is away, the app is closed: nothing is lost, the next start sends it, on the same upload */
    @Test fun whatIsLeftIsSentAtTheNextStart() {
        val first = spool(linger = 3_600_000)
        first.write("a.ts", false).use { it.write(film) }
        until("a chunk") { ups.values.any { it.got.size() >= 2 * DriveClient.UNIT } }
        down = true
        assertEquals(film.size.toLong(), first.size("a.ts"))
        val before = ups.keys.toSet()
        // (the process of the first one is gone: a copy of what it left)
        val dir = tmp.root.resolve("after"); tmp.root.resolve("spool").copyRecursively(dir)
        first.delete("a.ts")
        val second = spool(dir)
        assertEquals(film.size.toLong(), second.size("a.ts"))
        second.start(); Thread.sleep(200)
        assertEquals(film.size.toLong(), second.size("a.ts"))
        down = false
        until("the end") { second.size("a.ts") == null }
        assertArrayEquals(film, there("a.ts"))
        assertTrue(ups.keys.none { it !in before })
        assertEquals(1, files.count { !it.dir })
    }

    /** an upload Drive forgot starts again from what is on the device */
    @Test fun aForgottenUploadStartsOver() {
        val s = spool()
        s.write("a.ts", false).use { o ->
            o.write(film, 0, 3 * DriveClient.UNIT)
            until("a chunk") { ups.values.any { it.got.size() >= 2 * DriveClient.UNIT } }
            ups.clear()
            o.write(film, 3 * DriveClient.UNIT, film.size - 3 * DriveClient.UNIT)
        }
        until("the end") { s.size("a.ts") == null }
        assertArrayEquals(film, there("a.ts"))
    }

    @Test fun aFullDriveKeepsItOnTheDevice() {
        full = true
        val s = spool()
        s.write("a.ts", false).use { it.write(film) }
        until("the reason") { stuck.isNotEmpty() }
        Thread.sleep(200)
        assertTrue(stuck.single() is DriveFull); assertTrue(s.fullAt > 0)
        assertEquals(film.size.toLong(), s.size("a.ts")); assertEquals(film.size.toLong(), s.pending)
        full = false
        until("the end") { s.size("a.ts") == null }
        assertArrayEquals(film, there("a.ts"))
    }

    @Test fun aDeletedRecordingIsNotSent() {
        down = true
        val s = spool()
        s.write("a.ts", false).use { it.write(film) }
        assertTrue(s.delete("a.ts")); down = false
        Thread.sleep(300)
        assertNull(there("a.ts")); assertTrue(tmp.root.resolve("spool").list()!!.isEmpty())
    }

    /** goes on in the same file while it is still here, else in a part of its own on Drive, not on the device */
    @Test fun aRecordingGoesOn() {
        val s = spool(linger = 200)
        val lost = ArrayList<String>()
        val store = object : RecordFile.Store {
            var limit = Long.MAX_VALUE
            override fun place(n: Int, ext: String, device: Boolean) = (if (device) "DEVICE" else "a") + "$n.$ext"
            override fun isNet(place: String) = true
            override fun open(place: String, append: Boolean) = s.write(place, append)
            override fun size(place: String) = s.view().use { it.stat(place)?.size ?: -1 }
            override fun free(place: String) = 0L
            override fun lost(place: String) { lost += place }
            override fun limit(place: String) = limit
        }
        val one = RecordFile(emptyList(), store); one.write(film, 0, 1000); one.close()
        val two = RecordFile(one.places, store); two.write(film, 1000, 1000); two.close()
        assertEquals(listOf("a0.ts"), two.places)
        until("the end") { s.size("a0.ts") == null }
        val three = RecordFile(two.places, store)
        store.limit = 500
        for (i in 0 until 3) three.write(film, 2000 + i * 500, 500)
        three.close()
        assertEquals(listOf("a0.ts", "a1.ts", "a2.ts", "a3.ts"), three.places)
        assertTrue(lost.isEmpty())
        until("the parts") { s.pending == 0L && s.size("a3.ts") == null }
        assertArrayEquals(film.copyOf(3500), three.places.map { there(it)!! }.reduce { a, b -> a + b })
    }

    @Test fun theSizeOfAPart() {
        assertEquals(64L shl 20, GoogleDrive.limit(100L shl 20)); assertEquals(1L shl 30, GoogleDrive.limit(4L shl 30)); assertEquals(2L shl 30, GoogleDrive.limit(100L shl 30))
    }
}
