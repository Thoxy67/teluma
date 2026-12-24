package com.thoxy.teluma

import com.thoxy.teluma.data.Json
import com.thoxy.teluma.data.Playlist
import com.thoxy.teluma.data.Stalker
import com.thoxy.teluma.feature.HttpError
import com.thoxy.teluma.feature.HttpRequest
import com.thoxy.teluma.feature.PhoneApi
import com.thoxy.teluma.feature.PhoneHttp
import com.thoxy.teluma.feature.PhoneKey
import com.thoxy.teluma.feature.PhoneLan
import com.thoxy.teluma.feature.PhoneRouter
import com.thoxy.teluma.feature.PhoneServer
import com.thoxy.teluma.feature.PhoneSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.Socket
import java.util.Base64

class PhoneSetupTest {
    // ---- key

    @Test fun keysAre128RandomBitsInBase64Url() {
        val keys = (1..500).map { PhoneKey.generate() }
        assertEquals(500, keys.toSet().size)
        for (k in keys) {
            assertEquals(22, k.length)
            assertTrue(k, k.all { it.isLetterOrDigit() || it == '-' || it == '_' })
            assertEquals(16, Base64.getUrlDecoder().decode(k).size)
        }
    }

    @Test fun keyComparison() {
        val k = PhoneKey.generate()
        assertTrue(PhoneKey.same(k, k))
        assertTrue(PhoneKey.same(String(k.toCharArray()), k))
        assertFalse(PhoneKey.same(null, k))
        assertFalse(PhoneKey.same("", k))
        assertFalse(PhoneKey.same(k.dropLast(1), k))
        assertFalse(PhoneKey.same(k + "x", k))
        assertFalse(PhoneKey.same(k.uppercase().takeIf { it != k } ?: (k + "A"), k))
    }

    // ---- network

    @Test fun onlyLanClients() {
        for (a in listOf("192.168.1.5", "10.0.2.2", "172.16.0.1", "172.31.255.254", "127.0.0.1", "169.254.1.1", "fe80::1", "fd12:3456::1", "::1", "::ffff:192.168.0.9"))
            assertTrue(a, PhoneLan.isLan(InetAddress.getByName(a)))
        for (a in listOf("8.8.8.8", "172.32.0.1", "100.64.0.1", "2001:4860:4860::8888", "::ffff:8.8.8.8", "1.1.1.1"))
            assertFalse(a, PhoneLan.isLan(InetAddress.getByName(a)))
        assertFalse(PhoneLan.isLan(null))
    }

    // ---- HTTP reading

    private fun req(s: String) = PhoneHttp.read(ByteArrayInputStream(s.toByteArray(Charsets.ISO_8859_1)))
    private fun code(s: String): Int = try { req(s); 0 } catch (e: HttpError) { e.code }

    @Test fun readsRequests() {
        val r = req("GET /k/api/sources HTTP/1.1\r\nHost: x\r\nAccept: */*\r\n\r\n")!!
        assertEquals("GET", r.method); assertEquals("/k/api/sources", r.path); assertEquals("x", r.headers["host"])
        val p = req("POST /k/api/apply HTTP/1.1\r\nContent-Type: application/json\r\nContent-Length: 2\r\n\r\n{}")!!
        assertEquals("{}", String(p.body))
        assertNull(req(""))
    }

    @Test fun refusesBadOrBigRequests() {
        assertEquals(400, code("GARBAGE\r\n\r\n"))
        assertEquals(400, code("GET relative HTTP/1.1\r\n\r\n"))
        assertEquals(405, code("BREW /k/ HTTP/1.1\r\n\r\n"))
        assertEquals(431, code("GET /" + "a".repeat(PhoneHttp.MAX_LINE + 10) + " HTTP/1.1\r\n\r\n"))
        assertEquals(431, code("GET / HTTP/1.1\r\n" + (1..PhoneHttp.MAX_HEADERS + 1).joinToString("") { "X-$it: y\r\n" } + "\r\n"))
        assertEquals(413, code("POST /k/api/apply HTTP/1.1\r\nContent-Length: ${PhoneHttp.MAX_BODY + 1}\r\n\r\n"))
        assertEquals(411, code("POST /k/api/apply HTTP/1.1\r\n\r\n"))
        assertEquals(501, code("POST /k/api/apply HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n"))
        assertEquals(400, code("POST /k/api/apply HTTP/1.1\r\nContent-Length: 10\r\n\r\nshort"))
        assertEquals(400, code("POST /k/api/apply HTTP/1.1\r\nContent-Length: -1\r\n\r\n"))
        assertEquals(400, code("GET / HTTP/1.1\r\nno colon\r\n\r\n"))
    }

    // ---- routing and the key

    private class FakeApi : PhoneApi {
        var applied: Map<String, Any?>? = null
        override fun page() = "<html>page</html>".toByteArray()
        override fun sources() = mapOf("sources" to emptyList<Any>(), "rev" to "r")
        override fun apply(body: Map<String, Any?>): Pair<Int, Map<String, Any?>> { applied = body; return 200 to mapOf("ok" to true) }
    }

    private fun get(path: String, method: String = "GET") = HttpRequest(method, path, emptyMap(), ByteArray(0))
    private fun post(path: String, body: String, type: String? = "application/json") =
        HttpRequest("POST", path, if (type != null) mapOf("content-type" to type) else emptyMap(), body.toByteArray())

    @Test fun routesWithTheKeyOnly() {
        var key = PhoneKey.generate()
        val api = FakeApi()
        val r = PhoneRouter({ key }, api)
        assertEquals(200, r.route(get("/$key/")).code)
        assertEquals("<html>page</html>", String(r.route(get("/$key/")).body))
        assertTrue(r.route(get("/$key/")).type.startsWith("text/html"))
        assertEquals(200, r.route(get("/$key/?x=1")).code)
        assertEquals(302, r.route(get("/$key")).code)
        assertEquals("/$key/", r.route(get("/$key")).headers["Location"])
        val s = r.route(get("/$key/api/sources"))
        assertEquals(200, s.code); assertEquals("r", (Json.parse(String(s.body)) as Map<*, *>)["rev"])
        // wrong, partial, longer or missing key: an empty 404, whatever the path
        val other = PhoneKey.generate()
        for (p in listOf("/", "/$other/", "/$other/api/sources", "/${key.dropLast(1)}/", "/${key}x/", "/api/sources", "//", "/favicon.ico",
                "/$other/api/apply", "/../$key/", "/%2e%2e/$key/"))
            r.route(get(p)).let { assertEquals(p, 404, it.code); assertEquals(0, it.body.size) }
        // unknown paths under the right key: no listing, no files
        for (p in listOf("/$key/api", "/$key/api/", "/$key/phone_setup.html", "/$key/../", "/$key//", "/$key/api/sources/1"))
            assertEquals(p, 404, r.route(get(p)).code)
        assertEquals(405, r.route(get("/$key/api/apply")).code)
        assertEquals(405, r.route(post("/$key/api/sources", "{}")).code)
        // the key changed (after a validation): the old address is gone
        val old = key
        key = PhoneKey.generate()
        assertEquals(404, r.route(get("/$old/")).code)
        assertEquals(404, r.route(post("/$old/api/apply", "{\"sources\":[]}")).code)
        assertNull(api.applied)
        assertEquals(200, r.route(get("/$key/")).code)
    }

    @Test fun applyNeedsJson() {
        val key = PhoneKey.generate()
        val api = FakeApi()
        val r = PhoneRouter({ key }, api)
        assertEquals(400, r.route(post("/$key/api/apply", "{}", type = "text/plain")).code)
        assertEquals(400, r.route(post("/$key/api/apply", "{}", type = null)).code)
        assertEquals(400, r.route(post("/$key/api/apply", "not json")).code)
        assertEquals(400, r.route(post("/$key/api/apply", "[1,2]")).code)
        assertNull(api.applied)
        val ok = r.route(post("/$key/api/apply", "{\"rev\":\"r\",\"sources\":[]}", type = "application/json; charset=utf-8"))
        assertEquals(200, ok.code)
        assertEquals("r", api.applied!!["rev"])
    }

    /** The whole server on the loopback address (a LAN client for [PhoneLan]): real sockets, strict replies. */
    @Test fun serverOverSockets() {
        val key = PhoneKey.generate()
        val srv = PhoneServer(InetAddress.getByName("127.0.0.1"), PhoneRouter({ key }, FakeApi()))
        assertTrue(srv.start(listOf(0)))
        try {
            fun send(raw: String): String = Socket("127.0.0.1", srv.port).use { s ->
                s.getOutputStream().write(raw.toByteArray()); s.getOutputStream().flush()
                val b = ByteArrayOutputStream(); s.getInputStream().copyTo(b); b.toString("UTF-8")
            }
            val ok = send("GET /$key/ HTTP/1.1\r\nHost: x\r\n\r\n")
            assertTrue(ok, ok.startsWith("HTTP/1.1 200 "))
            assertTrue(ok.contains("Cache-Control: no-store")); assertTrue(ok.contains("Referrer-Policy: no-referrer"))
            assertTrue(ok.contains("Content-Security-Policy:")); assertTrue(ok.endsWith("<html>page</html>"))
            assertTrue(send("GET /wrong/ HTTP/1.1\r\n\r\n").startsWith("HTTP/1.1 404 "))
            assertTrue(send("HEAD /$key/ HTTP/1.1\r\n\r\n").let { it.startsWith("HTTP/1.1 200 ") && it.endsWith("\r\n\r\n") })
            assertTrue(send("POST /$key/api/apply HTTP/1.1\r\nContent-Length: 999999\r\n\r\n").startsWith("HTTP/1.1 413 "))
        } finally { srv.stop() }
    }

    // ---- what the page sends

    private val t: (Int) -> String = { "s$it" }
    private fun pl(id: Long, type: Int, url: String, user: String = "", pass: String = "", name: String = "P$id", opts: Int = 3) =
        Playlist(id, name, type, url, user, pass, "", "", 0, 0, "", opts)
    private fun parse(json: String, existing: List<Playlist> = emptyList()) =
        @Suppress("UNCHECKED_CAST") PhoneSources.parse(Json.parse(json) as Map<String, Any?>, existing, t)
    private fun err(json: String, existing: List<Playlist> = emptyList()) = parse(json, existing).errors.single().second

    @Test fun parsesEachType() {
        val r = parse("""{"rev":"x","reordered":true,"sources":[
            {"ref":"new:1","type":"m3u","name":" My list ","url":" http://h/p.m3u ","epg":"http://e/1.xml  http://e/2.xml"},
            {"ref":"new:2","type":"xtream","url":"host.tv:8080","user":"u","pass":"p","live":true,"vod":false},
            {"ref":"new:3","type":"stalker","url":"http://portal/c/","mac":"001a79aabbcc","login":"l","password":"pw","serial":"SN","enabled":false}]}""")
        assertTrue(r.errors.toString(), r.errors.isEmpty())
        assertEquals("x", r.rev); assertTrue(r.reordered)
        val (m, x, s) = r.sources
        assertEquals(Playlist.TYPE_M3U, m.type); assertEquals("My list", m.name); assertEquals("http://h/p.m3u", m.url)
        assertEquals("http://e/1.xml http://e/2.xml", m.epg); assertEquals(3, m.opts); assertTrue(m.enabled); assertNull(m.id)
        assertEquals("http://host.tv:8080", x.url); assertEquals("u", x.user); assertEquals("p", x.pass); assertEquals(Playlist.OPT_LIVE, x.opts)
        assertEquals("", x.epg) // the assistant asks for a guide address for M3U lists only
        assertEquals("00:1A:79:AA:BB:CC", s.user); assertFalse(s.enabled)
        val o = Stalker.Options.unpack(s.pass)
        assertEquals("l", o.login); assertEquals("pw", o.password); assertEquals("SN", o.serial)
    }

    @Test fun refusesWhatTheAssistantRefuses() {
        assertEquals("s${R.string.ps_err_required}", err("""{"sources":[{"ref":"a","type":"m3u","url":""}]}"""))
        assertEquals("s${R.string.ps_err_url}", err("""{"sources":[{"ref":"a","type":"m3u","url":"file:///sdcard/x.m3u"}]}"""))
        assertEquals("s${R.string.ps_err_url}", err("""{"sources":[{"ref":"a","type":"m3u","url":"ftp://h/x"}]}"""))
        assertEquals("s${R.string.ps_err_url}", err("""{"sources":[{"ref":"a","type":"m3u","url":"content://x/y"}]}"""))
        assertEquals("s${R.string.ps_err_required}", err("""{"sources":[{"ref":"a","type":"xtream","url":"http://h","user":"u"}]}"""))
        assertEquals("s${R.string.ps_err_live_vod}", err("""{"sources":[{"ref":"a","type":"xtream","url":"http://h","user":"u","pass":"p","live":false,"vod":false}]}"""))
        assertEquals("s${R.string.ps_err_mac}", err("""{"sources":[{"ref":"a","type":"stalker","url":"http://h","mac":"00:1a:79"}]}"""))
        assertEquals("s${R.string.ps_err_required}", err("""{"sources":[{"ref":"a","type":"jellyfin","url":"http://jf:8096"}]}"""))
        assertEquals("s${R.string.ps_err_url}", err("""{"sources":[{"ref":"a","type":"jellyfin","url":"smb://nas","user":"u"}]}"""))
        assertEquals("s${R.string.ps_err_type}", err("""{"sources":[{"ref":"a","type":"rtsp"}]}"""))
        assertEquals("s${R.string.ps_err_too_long}", err("""{"sources":[{"ref":"a","type":"m3u","url":"http://h/${"a".repeat(3000)}"}]}"""))
        assertEquals("s${R.string.ps_err_too_many}", err("""{"sources":[${(1..101).joinToString(",") { "{}" }}]}"""))
        assertEquals("s${R.string.wz_failed_sub}", err("""{"nothing":1}"""))
        // several problems of one source come together, under its reference
        val e = parse("""{"sources":[{"ref":"ok","type":"m3u","url":"http://h"},{"ref":"bad","type":"xtream","url":"","user":"","pass":""}]}""")
        assertEquals(1, e.sources.size); assertEquals("bad", e.errors.single().first); assertEquals(3, e.errors.single().second.lines().size)
    }

    @Test fun existingPlaylists() {
        val all = listOf(pl(1, Playlist.TYPE_XTREAM, "http://h", "u", "secret"), pl(2, Playlist.TYPE_M3U, "content://doc/x.m3u"),
            pl(3, Playlist.TYPE_STALKER, "http://p/c/", "00:1A:79:00:00:01", Stalker.Options("l", "pw").pack()))
        // passwords left empty on the page are kept
        val r = parse("""{"sources":[{"ref":"id:1","id":1,"type":"xtream","url":"http://h","user":"u","pass":""},
            {"ref":"id:2","id":2,"type":"m3u","url":"","name":"Local"},
            {"ref":"id:3","id":3,"type":"stalker","url":"http://p/c/","mac":"00:1a:79:00:00:01","login":"l"}]}""", all)
        assertTrue(r.errors.toString(), r.errors.isEmpty())
        assertEquals("secret", r.sources[0].pass)
        assertFalse(PhoneSources.loginChanged(all[0], r.sources[0]))
        assertEquals("content://doc/x.m3u", r.sources[1].url) // a file of the TV stays what it is
        assertFalse(PhoneSources.loginChanged(all[1], r.sources[1]))
        assertEquals("pw", Stalker.Options.unpack(r.sources[2].pass).password)
        assertFalse(PhoneSources.loginChanged(all[2], r.sources[2]))
        val c = parse("""{"sources":[{"ref":"id:1","id":1,"type":"xtream","url":"http://h","user":"u2","pass":""}]}""", all)
        assertTrue(PhoneSources.loginChanged(all[0], c.sources[0]))
        // the password kept on the TV is never sent to another server than its own
        for (s in listOf("""{"sources":[{"ref":"id:1","id":1,"type":"xtream","url":"http://other","user":"u","pass":""}]}"""))
            assertTrue(parse(s, all).errors.isNotEmpty())
        val moved = parse("""{"sources":[{"ref":"id:3","id":3,"type":"stalker","url":"http://other/c/","mac":"00:1a:79:00:00:01","login":"l"}]}""", all)
        assertEquals("", Stalker.Options.unpack(moved.sources[0].pass).password)
        // unknown id (deleted on the TV meanwhile), the same id twice, another type
        assertEquals("s${R.string.ps_err_stale}", err("""{"sources":[{"ref":"x","id":99,"type":"m3u","url":"http://h"}]}""", all))
        assertEquals("s${R.string.ps_err_stale}", parse("""{"sources":[{"ref":"a","id":1,"type":"xtream","url":"http://h","user":"u"},
            {"ref":"b","id":1,"type":"xtream","url":"http://h","user":"u"}]}""", all).errors.single().second)
        assertEquals("s${R.string.ps_err_type}", err("""{"sources":[{"ref":"x","id":1,"type":"m3u","url":"http://h"}]}""", all))
    }

    @Test fun jellyfinAccounts() {
        val acc = """{"uid":"u1","token":"t"}"""
        val all = listOf(pl(1, Playlist.TYPE_JELLYFIN, "http://jf:8096", "alice", acc))
        // a new account signs in with what was typed (an empty password is a password); VOD only, no guide
        val n = parse("""{"sources":[{"ref":"new:1","type":"jellyfin","url":"jf:8096/","user":"bob","pass":"","epg":"http://e","live":true}]}""")
        assertTrue(n.errors.toString(), n.errors.isEmpty())
        val b = n.sources.single()
        assertEquals("http://jf:8096", b.url); assertEquals("bob", b.user); assertEquals("", b.secret); assertEquals(Playlist.OPT_VOD, b.opts); assertEquals("", b.epg)
        // the stored sign-in is kept: no password typed, same server and user
        val k = parse("""{"sources":[{"ref":"id:1","id":1,"type":"jellyfin","url":"http://jf:8096","user":"alice","pass":"","name":"Home"}]}""", all).sources.single()
        assertNull(k.secret); assertEquals(acc, k.pass); assertFalse(PhoneSources.loginChanged(all[0], k))
        // a password typed, or another user: signed in again
        val p = parse("""{"sources":[{"ref":"id:1","id":1,"type":"jellyfin","url":"http://jf:8096","user":"alice","pass":"new"}]}""", all).sources.single()
        assertEquals("new", p.secret); assertTrue(PhoneSources.loginChanged(all[0], p))
        val o = parse("""{"sources":[{"ref":"id:1","id":1,"type":"jellyfin","url":"http://jf:8096","user":"carol"}]}""", all).sources.single()
        assertEquals("", o.secret); assertTrue(PhoneSources.loginChanged(all[0], o))
    }

    @Test fun revisionFollowsTheStoredState() {
        val a = listOf(pl(1, Playlist.TYPE_M3U, "http://h"), pl(2, Playlist.TYPE_XTREAM, "http://x", "u", "p"))
        val r = PhoneSources.rev(a, setOf(2), 1, listOf(1, 2), 0)
        assertEquals(r, PhoneSources.rev(a.reversed(), setOf(2), 1, listOf(1, 2), 0))
        assertNotEquals(r, PhoneSources.rev(listOf(pl(1, Playlist.TYPE_M3U, "http://h", name = "x"), a[1]), setOf(2), 1, listOf(1, 2), 0))
        assertNotEquals(r, PhoneSources.rev(a, emptySet(), 1, listOf(1, 2), 0))
        assertNotEquals(r, PhoneSources.rev(a, setOf(2), 2, listOf(1, 2), 0))
        assertNotEquals(r, PhoneSources.rev(a, setOf(2), 1, listOf(2, 1), 1))
        assertNotEquals(r, PhoneSources.rev(listOf(a[0], pl(2, Playlist.TYPE_XTREAM, "http://x", "u", "p2")), setOf(2), 1, listOf(1, 2), 0))
    }

    @Test fun helpers() {
        assertEquals("http://h:1/x", PhoneSources.httpUrl("h:1/x"))
        assertEquals("https://h", PhoneSources.httpUrl(" https://h "))
        assertNull(PhoneSources.httpUrl("javascript://x"))
        assertNull(PhoneSources.httpUrl("http://"))
        assertNull(PhoneSources.httpUrl("http://a b/"))
        assertNull(PhoneSources.httpUrl(""))
        assertEquals("a b c", PhoneSources.mergeEpg("a b", "b\nc"))
        assertEquals("xtream", PhoneSources.typeName(Playlist.TYPE_XTREAM))
        assertEquals(Playlist.TYPE_STALKER, PhoneSources.typeOf("stalker"))
        assertEquals(Playlist.TYPE_JELLYFIN, PhoneSources.typeOf("jellyfin"))
        assertEquals("jellyfin", PhoneSources.typeName(Playlist.TYPE_JELLYFIN))
    }
}
