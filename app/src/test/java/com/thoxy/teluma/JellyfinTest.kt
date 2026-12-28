package com.thoxy.teluma

import com.thoxy.teluma.data.Db
import com.thoxy.teluma.data.Jellyfin
import com.thoxy.teluma.data.JellyfinSync
import com.thoxy.teluma.data.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class JellyfinTest {

    /** A server in memory: answers by "METHOD path", records the requests. */
    private class Server : Jellyfin.Transport {
        class Req(val method: String, val url: String, val headers: Map<String, String>, val body: String?)
        val log = ArrayList<Req>()
        val routes = LinkedHashMap<String, (Req) -> Jellyfin.Reply>()
        /** tokens the server no longer accepts */
        val dead = HashSet<String>()

        override fun send(method: String, url: String, headers: Map<String, String>, body: String?): Jellyfin.Reply {
            val r = Req(method, url, headers, body)
            log += r
            val path = url.removePrefix("http://jf:8096").substringBefore('?')
            val token = Regex("Token=\"([^\"]+)\"").find(headers["Authorization"].orEmpty())?.groupValues?.get(1)
            if (token != null && token in dead) return Jellyfin.Reply(401, "")
            val h = routes["$method $path"] ?: return Jellyfin.Reply(404, "")
            return h(r)
        }

        fun on(key: String, code: Int = 200, body: String = "") { routes[key] = { Jellyfin.Reply(code, body) } }
        fun body(i: Int) = Json.parse(log[i].body!!) as Map<*, *>
    }

    private val auth = """{"AccessToken":"tok1","ServerId":"srv","User":{"Id":"u1","Name":"alice"}}"""

    private fun client(s: Server, acc: Jellyfin.Account = Jellyfin.Account("u1", "tok1", "alice", "dev1")) = Jellyfin("http://jf:8096/", acc, "Box \"X\"", s)

    @Test fun accountPacksAndUnpacks() {
        val a = Jellyfin.Account("u1", "t", "alice", "dev", true, "p\"w", "sid", "Home", setOf("l1", "l2"), true)
        assertEquals(a, Jellyfin.Account.unpack(a.pack()))
        // a broken row is a signed-out account, not a crash
        assertFalse(Jellyfin.Account.unpack("garbage").signedIn)
    }

    @Test fun addressesToTry() {
        assertEquals(listOf("http://192.168.1.10:8096", "http://192.168.1.10", "https://192.168.1.10"), Jellyfin.candidates(" 192.168.1.10/ "))
        assertEquals(listOf("http://h:8920", "https://h:8920"), Jellyfin.candidates("h:8920"))
        assertEquals(listOf("https://jf.example.org"), Jellyfin.candidates("https://jf.example.org"))
        assertEquals(listOf("http://[fe80::1]:8096", "http://[fe80::1]", "https://[fe80::1]"), Jellyfin.candidates("[fe80::1]"))
        // a scheme typed is taken as typed
        assertEquals(listOf("http://h:8096", "http://h"), Jellyfin.candidates("http://h"))
        assertEquals(emptyList<String>(), Jellyfin.candidates("  "))
    }

    @Test fun itemUrls() {
        val u = Jellyfin.url(12, "abc")
        assertEquals("jf://12/abc", u)
        assertEquals(12L to "abc", Jellyfin.parseUrl(u))
        assertTrue(Jellyfin.isUrl(u))
        assertNull(Jellyfin.parseUrl("jf://x/abc"))
        assertNull(Jellyfin.parseUrl("jf://12/"))
        assertNull(Jellyfin.parseUrl("http://h/abc"))
        assertFalse(Jellyfin.isUrl(null))
    }

    @Test fun authorizationHeader() {
        val s = Server()
        s.on("GET /System/Info/Public", body = """{"ServerName":"Home","Id":"srv"}""")
        assertEquals("Home" to "srv", client(s, Jellyfin.Account(deviceId = "dev9")).info())
        val a = s.log[0].headers["Authorization"]!!
        assertEquals("MediaBrowser Client=\"Teluma\", Device=\"Box X\", DeviceId=\"dev9\", Version=\"1.0\"", a)
        assertEquals(a, s.log[0].headers["X-Emby-Authorization"])
        assertEquals("http://jf:8096/System/Info/Public", s.log[0].url)
    }

    @Test fun notJellyfin() {
        val s = Server()
        s.on("GET /System/Info/Public", body = "<html>router</html>")
        try { client(s).info(); fail() } catch (f: Jellyfin.Failure) { assertEquals(Jellyfin.Failure.RESPONSE, f.code) }
    }

    @Test fun passwordSignIn() {
        val s = Server()
        s.on("POST /Users/AuthenticateByName", body = auth)
        val a = client(s, Jellyfin.Account(deviceId = "dev1")).signIn("alice", "pw")
        assertEquals("u1", a.userId); assertEquals("tok1", a.token); assertEquals("alice", a.userName); assertEquals("srv", a.serverId)
        assertTrue(a.withPassword); assertEquals("pw", a.password); assertEquals("dev1", a.deviceId)
        assertEquals(mapOf("Username" to "alice", "Pw" to "pw"), s.body(0))
        // refused
        s.on("POST /Users/AuthenticateByName", 401)
        try { client(s).signIn("alice", "bad"); fail() } catch (f: Jellyfin.Failure) { assertEquals(Jellyfin.Failure.AUTH, f.code) }
    }

    @Test fun quickConnect() {
        val s = Server()
        s.on("GET /QuickConnect/Enabled", body = "true")
        s.on("POST /QuickConnect/Initiate", body = """{"Authenticated":false,"Secret":"SEC","Code":"299025"}""")
        var allowed = false
        s.routes["GET /QuickConnect/Connect"] = { r ->
            assertTrue(r.url.endsWith("?secret=SEC"))
            Jellyfin.Reply(200, """{"Authenticated":$allowed,"Secret":"SEC","Code":"299025"}""")
        }
        s.on("POST /Users/AuthenticateWithQuickConnect", body = auth)
        val c = client(s, Jellyfin.Account(deviceId = "dev1"))
        val q = c.quickStart()
        assertEquals("299025", q.code); assertEquals("SEC", q.secret)
        assertNull(c.quickPoll(q.secret))
        allowed = true
        val a = c.quickPoll(q.secret)!!
        assertEquals("tok1", a.token); assertFalse(a.withPassword); assertEquals("", a.password)
        assertEquals(mapOf("Secret" to "SEC"), s.body(s.log.size - 1))
        // switched off on the server
        s.on("GET /QuickConnect/Enabled", body = "false")
        try { c.quickStart(); fail() } catch (f: Jellyfin.Failure) { assertEquals(Jellyfin.Failure.QUICK_OFF, f.code) }
    }

    @Test fun signsInAgainOn401() {
        val s = Server()
        s.dead += "old"
        s.on("POST /Users/AuthenticateByName", body = auth)
        s.on("GET /Users/u1/Views", body = """{"Items":[{"Id":"l1","Name":"Films","CollectionType":"movies"},{"Id":"l2","Name":"Music","CollectionType":"music"},
            {"Id":"l3","Name":"Séries","CollectionType":"tvshows"}]}""")
        val c = client(s, Jellyfin.Account("u1", "old", "alice", "dev1", true, "pw", skip = setOf("l3")))
        var saved: Jellyfin.Account? = null
        c.onAccount = { saved = it }
        val libs = c.libraries()
        assertEquals(listOf("Films", "Séries"), libs.map { it.name })
        assertTrue(libs[0].movies); assertFalse(libs[1].movies)
        assertEquals("tok1", c.account.token)
        // what the user chose stays
        assertEquals(setOf("l3"), saved!!.skip)
        assertEquals(listOf("GET", "POST", "GET"), s.log.map { it.method })
        // a Quick Connect account cannot: the error says to sign in again
        val q = client(s, Jellyfin.Account("u1", "old", "alice", "dev1", false))
        try { q.libraries(); fail() } catch (f: Jellyfin.Failure) { assertEquals(Jellyfin.Failure.AUTH, f.code) }
    }

    @Test fun pagesThroughALibrary() {
        val s = Server()
        val all = (1..7).map { """{"Id":"m$it","Name":"Movie $it","Type":"Movie","ProductionYear":2020,"CommunityRating":7.25,"RunTimeTicks":42000000000,
            "ImageTags":{"Primary":"p$it"},"UserData":{"Played":${it == 2},"PlaybackPositionTicks":${if (it == 3) 1200000000 else 0},"IsFavorite":${it == 4},
            "LastPlayedDate":"2026-12-02T21:55:04.8726925Z"}}""" }
        s.routes["GET /Users/u1/Items"] = { r ->
            val q = r.url.substringAfter('?').split('&').associate { it.substringBefore('=') to it.substringAfter('=') }
            assertEquals("lib1", q["ParentId"]); assertEquals("Movie", q["IncludeItemTypes"]); assertEquals("true", q["Recursive"])
            val start = q["StartIndex"]!!.toInt(); val limit = q["Limit"]!!.toInt()
            Jellyfin.Reply(200, """{"Items":[${all.drop(start).take(limit).joinToString(",")}],"TotalRecordCount":7,"StartIndex":$start}""")
        }
        val got = ArrayList<Jellyfin.Item>()
        val c = client(s)
        c.all("lib1", "Movie", pageSize = 3) { got += it }
        assertEquals(7, got.size)
        assertEquals(3, s.log.size)
        val m = got[2]
        assertEquals("m3", m.id); assertEquals(2020, m.year); assertEquals(7.25, m.rating, 0.001); assertEquals(4_200_000L, m.runtimeMs)
        assertEquals(120_000L, m.positionMs); assertFalse(m.played)
        assertTrue(got[1].played); assertTrue(got[3].favorite)
        assertEquals(1796248504872L, m.lastPlayed)
        assertEquals("http://jf:8096/Items/m3/Images/Primary?maxWidth=320&quality=90&tag=p3", c.poster(m))
    }

    @Test fun episodesAndDetails() {
        val s = Server()
        s.on("GET /Shows/ser/Episodes", body = """{"Items":[{"Id":"e1","Name":"Pilot","Type":"Episode","IndexNumber":1,"ParentIndexNumber":1,"SeriesId":"ser",
            "ImageTags":{"Primary":"t1"},"ParentBackdropItemId":"ser","ParentBackdropImageTags":["bd"],"RunTimeTicks":3600000000}],"TotalRecordCount":1}""")
        s.on("GET /Users/u1/Items/ser", body = """{"Id":"ser","Name":"Show","Type":"Series","Overview":"About","Genres":["Drama","Test"],
            "People":[{"Name":"Ann","Type":"Actor"},{"Name":"Dan","Type":"Director"}],"RemoteTrailers":[{"Url":"https://youtu.be/x"}],"BackdropImageTags":["b1"]}""")
        val c = client(s)
        val e = c.episodes("ser").single()
        assertEquals(1, e.season); assertEquals(1, e.episode); assertEquals(360_000L, e.runtimeMs)
        assertEquals("http://jf:8096/Items/ser/Images/Backdrop?maxWidth=1280&quality=90&tag=bd", c.backdrop(e))
        val d = c.item("ser")
        assertEquals("About", d.overview); assertEquals(listOf("Drama", "Test"), d.genres)
        assertEquals(listOf("Ann" to "Actor", "Dan" to "Director"), d.people)
        assertEquals("https://youtu.be/x", d.trailer)
        assertEquals("http://jf:8096/Items/ser/Images/Backdrop?maxWidth=1280&quality=90&tag=b1", c.backdrop(d))
    }

    @Test fun directPlayOrTranscode() {
        val s = Server()
        s.on("POST /Items/m1/PlaybackInfo", body = """{"PlaySessionId":"ps1","MediaSources":[{"Id":"src1","SupportsDirectPlay":true,"SupportsDirectStream":true}]}""")
        val c = client(s)
        val d = c.stream("m1", 90_000)
        assertFalse(d.transcoded); assertEquals("DirectPlay", d.method)
        assertEquals("http://jf:8096/Videos/m1/stream?static=true&MediaSourceId=src1&PlaySessionId=ps1&DeviceId=dev1&ApiKey=tok1", d.url)
        val b = s.body(0)
        assertEquals(900_000_000L, b["StartTimeTicks"]); assertEquals(true, b["EnableDirectPlay"]); assertEquals(-1L, b["SubtitleStreamIndex"])
        assertTrue(s.log[0].url.endsWith("?UserId=u1"))
        // the server cannot send the file as it is (or the account asks for it): its HLS transcoding
        s.on("POST /Items/m1/PlaybackInfo", body = """{"PlaySessionId":"ps2","MediaSources":[{"Id":"src1","SupportsDirectPlay":false,"SupportsDirectStream":false,
            "TranscodingUrl":"/videos/m1/master.m3u8?MediaSourceId=src1&ApiKey=k"}]}""")
        val t = c.stream("m1")
        assertTrue(t.transcoded); assertEquals("Transcode", t.method)
        assertEquals("http://jf:8096/videos/m1/master.m3u8?MediaSourceId=src1&ApiKey=k", t.url)
        val tc = client(s, Jellyfin.Account("u1", "tok1", "alice", "dev1", transcode = true))
        assertTrue(tc.stream("m1").transcoded)
        assertEquals(false, s.body(s.log.size - 1)["EnableDirectPlay"])
    }

    @Test fun progressReports() {
        val s = Server()
        for (k in listOf("POST /Sessions/Playing", "POST /Sessions/Playing/Progress", "POST /Sessions/Playing/Stopped", "POST /Users/u1/PlayedItems/m1",
                "DELETE /Users/u1/FavoriteItems/m1")) s.on(k, 204)
        val c = client(s)
        val st = Jellyfin.Stream("u", "m1", "src1", "ps1", false)
        c.started(st, 0)
        c.progress(st, 61_500, true)
        c.stopped(st, 125_000)
        c.setPlayed("m1", true)
        c.setFavourite("m1", false)
        assertEquals(listOf("/Sessions/Playing", "/Sessions/Playing/Progress", "/Sessions/Playing/Stopped", "/Users/u1/PlayedItems/m1", "/Users/u1/FavoriteItems/m1"),
            s.log.map { it.url.removePrefix("http://jf:8096") })
        assertEquals(mapOf("ItemId" to "m1", "MediaSourceId" to "src1", "PlaySessionId" to "ps1", "PositionTicks" to 0L, "IsPaused" to false,
            "CanSeek" to true, "PlayMethod" to "DirectPlay"), s.body(0))
        assertEquals(615_000_000L, s.body(1)["PositionTicks"]); assertEquals(true, s.body(1)["IsPaused"]); assertEquals("timeupdate", s.body(1)["EventName"])
        assertEquals(1_250_000_000L, s.body(2)["PositionTicks"])
        assertEquals("DELETE", s.log[4].method)
        // an empty 204 answer is fine, an error is not
        s.on("POST /Sessions/Playing/Stopped", 500)
        try { c.stopped(st, 0); fail() } catch (f: Jellyfin.Failure) { assertEquals(500, f.status) }
    }

    @Test fun discoveryAnswer() {
        val f = Jellyfin.parseDiscovery("""{"Address":"http://10.88.0.5:8096/","Id":"abc","Name":"Home","EndpointAddress":null}""", "192.168.1.103")!!
        assertEquals("abc", f.id); assertEquals("Home", f.name); assertEquals("http://10.88.0.5:8096", f.address)
        // a server in a container advertises its own address: the one the answer came from is the fallback
        assertEquals("http://192.168.1.103:8096", f.fallback)
        val same = Jellyfin.parseDiscovery("""{"Address":"https://192.168.1.103:8920","Id":"abc","Name":"Home"}""", "192.168.1.103")!!
        assertNull(same.fallback)
        val noAddr = Jellyfin.parseDiscovery("""{"Id":"x","Name":""}""", "10.0.0.2")!!
        assertEquals("http://10.0.0.2:8096", noAddr.address); assertEquals("Jellyfin", noAddr.name)
        assertNull(Jellyfin.parseDiscovery("who is JellyfinServer?", "10.0.0.2"))
        assertNull(Jellyfin.parseDiscovery("{}", "10.0.0.2"))
        assertEquals("who is JellyfinServer?", Jellyfin.DISCOVERY_MESSAGE)
        assertEquals(7359, Jellyfin.DISCOVERY_PORT)
    }

    /** The real discovery round trip on the loopback: a fake server answers the broadcast message. */
    @Test fun discoveryOverUdp() {
        java.net.DatagramSocket(0, java.net.InetAddress.getLoopbackAddress()).use { srv ->
            srv.soTimeout = 3000
            val t = Thread {
                runCatching {
                    while (true) {
                        val buf = ByteArray(256); val p = java.net.DatagramPacket(buf, buf.size); srv.receive(p)
                        if (String(p.data, 0, p.length) != Jellyfin.DISCOVERY_MESSAGE) continue
                        val a = """{"Address":"http://127.0.0.1:8096","Id":"loop","Name":"Loop"}""".toByteArray()
                        srv.send(java.net.DatagramPacket(a, a.size, p.address, p.port))
                    }
                }
            }
            t.isDaemon = true; t.start()
            val found = ArrayList<Jellyfin.Companion.Found>()
            Jellyfin.discover(1500, port = srv.localPort, extra = listOf("127.0.0.1")) { found += it }
            assertNotNull(found.firstOrNull { it.id == "loop" && it.address == "http://127.0.0.1:8096" })
        }
    }

    @Test fun dates() {
        assertEquals(0L, Jellyfin.date(""))
        assertEquals(1796248504000L, Jellyfin.date("2026-12-02T21:55:04Z"))
        assertEquals(1796248504870L, Jellyfin.date("2026-12-02T21:55:04.87Z"))
        assertEquals(0L, Jellyfin.date("yesterday"))
    }

    @Test fun externalSubtitles() {
        @Suppress("UNCHECKED_CAST")
        val src = obj(Json.parse("""{"Id":"src1","MediaStreams":[
            {"Type":"Video","Index":0,"Codec":"h264"},
            {"Type":"Subtitle","Index":2,"Codec":"subrip","Language":"fre","DisplayTitle":"Français","IsExternal":true,"DeliveryMethod":"External",
             "DeliveryUrl":"/Videos/it1/src1/Subtitles/2/0/Stream.srt?api_key=tok"},
            {"Type":"Subtitle","Index":3,"Codec":"ass","Language":"eng","IsExternal":true,"DeliveryMethod":"External"},
            {"Type":"Subtitle","Index":4,"Codec":"subrip","Language":"ger","DeliveryMethod":"Embed"},
            {"Type":"Subtitle","Index":5,"Codec":"pgssub","IsExternal":true,"DeliveryMethod":"External"}]}"""))
        val l = Jellyfin.externalSubtitles(src, "http://jf:8096", "it1", "src1", "tok")
        assertEquals(listOf("http://jf:8096/Videos/it1/src1/Subtitles/2/0/Stream.srt?api_key=tok",
            "http://jf:8096/Videos/it1/src1/Subtitles/3/0/Stream.ass?ApiKey=tok"), l.map { it.url })
        assertEquals(listOf("srt", "ass"), l.map { it.format })
        assertEquals("fre", l[0].lang); assertEquals("Français", l[0].title)
        // the profile offers the external method, so the server lists them as such
        val profile = (Jellyfin.playbackBody("u", 0, false)["DeviceProfile"] as Map<*, *>)["SubtitleProfiles"] as List<*>
        assertTrue(profile.contains(mapOf("Format" to "srt", "Method" to "External")))
    }

    @Test fun bitrateLimitAndBoxCodecs() {
        // I2: the account's limit in Mbit/s, kept with the account
        val a = Jellyfin.Account("u1", "t", "alice", "dev", maxMbps = 8)
        assertEquals(8, Jellyfin.Account.unpack(a.pack()).maxMbps)
        assertEquals(0, Jellyfin.Account.unpack(Jellyfin.Account("u1", "t").pack().replace(",\"mbr\":0", "")).maxMbps)
        val s = Server()
        s.on("POST /Items/m1/PlaybackInfo", body = """{"PlaySessionId":"ps1","MediaSources":[{"Id":"src1","SupportsDirectPlay":true}]}""")
        client(s, a.copy(token = "tok1")).stream("m1", 90_000, setOf("h264", "mpeg2video"))
        val b = s.body(0)
        assertEquals(8_000_000L, b["MaxStreamingBitrate"])
        // I5: where the film resumes
        assertEquals(900_000_000L, b["StartTimeTicks"])
        val profile = b["DeviceProfile"] as Map<*, *>
        assertEquals(8_000_000L, profile["MaxStaticBitrate"])
        // I3: the codecs the box plays, the server converts the others
        assertEquals("h264,mpeg2video", ((profile["DirectPlayProfiles"] as List<*>)[0] as Map<*, *>)["VideoCodec"])
        // no limit and unknown decoders: as before
        val open = Jellyfin.playbackBody("u", 0, false)
        assertEquals(200_000_000L, open["MaxStreamingBitrate"])
        assertNull((((open["DeviceProfile"] as Map<*, *>)["DirectPlayProfiles"] as List<*>)[0] as Map<*, *>)["VideoCodec"])
        val hw = Jellyfin.videoCodecs(listOf("video/avc", "video/hevc", "audio/mp4a-latm"))
        assertTrue("hevc" in hw && "h264" in hw && "vp9" !in hw && "av1" !in hw)
        assertTrue("av1" in Jellyfin.videoCodecs(listOf("video/av01", "video/x-vnd.on2.vp9")))
    }

    @Test fun transcodeAddressStaysFullLength() {
        assertEquals("http://jf/videos/m1/master.m3u8?MediaSourceId=s&api_key=k", Jellyfin.fullLength("http://jf/videos/m1/master.m3u8?MediaSourceId=s&StartTimeTicks=900&api_key=k"))
        assertEquals("http://jf/a.m3u8", Jellyfin.fullLength("http://jf/a.m3u8?StartTimeTicks=1"))
        assertEquals("http://jf/a.m3u8", Jellyfin.fullLength("http://jf/a.m3u8"))
    }

    @Test fun transcodingJobEnds() {
        // I4: a transcoded session that ends stops its ffmpeg job; a file played as it is has none to stop
        val s = Server()
        s.on("POST /Items/m1/PlaybackInfo", body = """{"PlaySessionId":"ps9","MediaSources":[{"Id":"src1","SupportsDirectPlay":false,"TranscodingUrl":"/videos/m1/master.m3u8?StartTimeTicks=5&x=1"}]}""")
        s.on("DELETE /Videos/ActiveEncodings", 204)
        val c = client(s)
        val st = c.stream("m1", 1000)
        assertEquals("http://jf:8096/videos/m1/master.m3u8?x=1", st.url)
        c.stopEncoding(st)
        val del = s.log.last()
        assertEquals("DELETE", del.method)
        assertTrue("PlaySessionId=ps9" in del.url && "DeviceId=dev1" in del.url)
        val n = s.log.size
        c.stopEncoding(Jellyfin.Stream("u", "m1", "src1", "ps1", transcoded = false))
        assertEquals(n, s.log.size)
    }

    @Test fun trackLanguagesAreNamedOnceInTheFileOrder() {
        java.util.Locale.setDefault(java.util.Locale.ENGLISH)
        val streams = listOf<Any?>(
            mapOf("Type" to "Video", "Language" to "eng"),
            mapOf("Type" to "Audio", "Language" to "fre"), mapOf("Type" to "Audio", "Language" to "eng"), mapOf("Type" to "Audio", "Language" to "fre"),
            mapOf("Type" to "Subtitle", "Language" to "und", "Title" to "Forced"), mapOf("Type" to "Subtitle", "Language" to "ger"),
        )
        assertEquals(listOf("French", "English"), Jellyfin.languages(streams, "Audio"))
        assertEquals(listOf("Forced", "German"), Jellyfin.languages(streams, "Subtitle"))
    }

    @Test fun candidatesOfferHttps() {
        assertEquals("https://jf.example.com", Jellyfin.candidates("jf.example.com").last())
    }

    @Test fun aProxyRedirectToHttpsIsFollowed() {
        val log = ArrayList<Pair<String, Map<String, String>>>()
        val t = Jellyfin.Transport { method, url, headers, _ ->
            log += url to headers
            when {
                url == "http://jf.example.com/System/Info/Public" -> Jellyfin.Reply(301, "", "https://jf.example.com/System/Info/Public")
                url == "https://jf.example.com/System/Info/Public" && method == "GET" -> Jellyfin.Reply(200, """{"ServerName":"Home","Id":"S1"}""")
                else -> Jellyfin.Reply(404, "")
            }
        }
        val jf = Jellyfin("http://jf.example.com", Jellyfin.Account(deviceId = "d"), "Box", t)
        assertEquals(Triple("https://jf.example.com", "Home", "S1"), jf.serverInfo())
        assertEquals(2, log.size)
        // to another server, the sign-in headers stay behind
        val other = Jellyfin.Transport { _, url, headers, _ ->
            log += url to headers
            if (url.startsWith("http://a/")) Jellyfin.Reply(302, "", "http://b/System/Info/Public") else Jellyfin.Reply(200, """{"ServerName":"B","Id":"S2"}""")
        }
        log.clear()
        Jellyfin("http://a", Jellyfin.Account("u", "tok", "n", "d"), "Box", other).info()
        assertTrue(log[0].second.containsKey("Authorization"))
        assertFalse(log[1].second.keys.any { it.equals("Authorization", true) || it.equals("X-Emby-Authorization", true) })
    }

    @Suppress("UNCHECKED_CAST") private fun obj(v: Any?) = v as Map<String, Any?>

    @Test fun subtitleAddressKeepsItsOwnToken() {
        // servers of 12 write "ApiKey": no second token after it
        val src = obj(Json.parse("""{"MediaStreams":[{"Type":"Subtitle","Codec":"subrip","Index":2,"DeliveryMethod":"External","DeliveryUrl":"/s/2.srt?ApiKey=tok"}]}"""))
        assertEquals(listOf("http://jf:8096/s/2.srt?ApiKey=tok"), Jellyfin.externalSubtitles(src, "http://jf:8096", "i", "s", "tok").map { it.url })
    }

    @Test fun mixedLibrariesHoldBoth() {
        val s = Server()
        s.on("GET /Users/u1/Views", body = """{"Items":[{"Id":"a","Name":"Films","CollectionType":"movies"},{"Id":"b","Name":"Mix"},
            {"Id":"c","Name":"Music","CollectionType":"music"},{"Id":"d","Name":"Sets","CollectionType":"boxsets"},{"Id":"e","Name":"Shows","CollectionType":"tvshows"}]}""")
        assertEquals(listOf("Films" to listOf("Movie"), "Mix" to listOf("Movie", "Series"), "Shows" to listOf("Series")), client(s).libraries().map { it.name to it.kinds })
    }

    @Test fun seekPictures() {
        val m = obj(Json.parse("""{"Trickplay":{"AB-CD":{"160":{"Width":160,"Height":90,"TileWidth":10,"TileHeight":10,"ThumbnailCount":250,"Interval":10000},
            "320":{"Width":320,"Height":180,"TileWidth":10,"TileHeight":10,"ThumbnailCount":250,"Interval":10000}}}}"""))
        val t = Jellyfin.parseTrickplay(m, "http://jf/T", "abcd", "k=1")!!
        fun at(ms: Long) = t.at(ms).let { listOf(it.url, it.x, it.y, it.w, it.h) }
        assertEquals(listOf("http://jf/T/320/0.jpg?k=1", 0, 0, 320, 180), at(0))
        assertEquals(listOf("http://jf/T/320/0.jpg?k=1", 640, 180, 320, 180), at(125_000))
        assertEquals(listOf("http://jf/T/320/1.jpg?k=1", 0, 0, 320, 180), at(1_000_000))
        // past the last picture: the last one
        assertEquals(listOf("http://jf/T/320/2.jpg?k=1", 9 * 320, 4 * 180, 320, 180), at(99_000_000))
        assertNull(Jellyfin.parseTrickplay(obj(Json.parse("{}")), "b", "s", ""))
        assertNull(Jellyfin.parseTrickplay(obj(Json.parse("""{"Trickplay":{"s":{"320":{"Width":320,"Height":180,"TileWidth":0,"TileHeight":10,"ThumbnailCount":5,"Interval":10}}}}""")), "b", "s", ""))
    }

    @Test fun statesAskedByTheHundred() {
        val s = Server()
        s.on("GET /Users/u1/Items", body = """{"Items":[],"TotalRecordCount":0}""")
        assertTrue(client(s).states(emptyList()).isEmpty())
        assertEquals(0, s.log.size)
        client(s).states((1..150).map { "i$it" } + "i1")
        assertEquals(2, s.log.size)
    }

    @Test fun convertAsksForATranscodedStream() {
        val s = Server()
        s.on("POST /Items/m1/PlaybackInfo", body = """{"PlaySessionId":"p","MediaSources":[{"Id":"m1","SupportsDirectPlay":true,"TranscodingUrl":"/v/master.m3u8?a=1"}]}""")
        assertFalse(client(s).stream("m1").transcoded)
        assertTrue(client(s).stream("m1", convert = true).transcoded)
        assertEquals(false, s.body(1)["EnableDirectPlay"])
    }

    @Test fun lateWordsAreKept() {
        val l = JellyfinSync.Late("m1", 61_000, 5)
        assertEquals("m1,61000,5", l.encode())
        assertEquals(l.encode(), JellyfinSync.Late.decode(l.encode())!!.encode())
        assertNull(JellyfinSync.Late.decode("garbage"))
    }

    /** Against a real server (tools/jellyfin_test_server.sh): JF_LIVE=http://127.0.0.1:8096; skipped without it. */
    @Test fun live() {
        val url = System.getenv("JF_LIVE").orEmpty()
        org.junit.Assume.assumeTrue(url.isNotEmpty())
        val c = Jellyfin(url, Jellyfin.Account())
        c.account = c.signIn("alice", "alice-pw")
        val libs = c.libraries()
        println("libraries " + libs.map { it.name to it.kinds })
        val films = ArrayList<Jellyfin.Item>().also { l -> c.all(libs.first { it.movies }.id, "Movie") { i -> l += i } }
        assertTrue(films.isNotEmpty() && films.all { it.genres.isNotEmpty() })
        val f = films.first()
        c.setPlayed(f.id, false); c.setPosition(f.id, 90_000)
        assertEquals(90_000L, c.resume().first { it.id == f.id }.positionMs)
        assertEquals(90_000L, c.states(listOf(f.id)).single().positionMs)
        assertTrue(c.states(listOf(f.id)).single().lastPlayed > 0)
        c.setPlayed(f.id, true); assertTrue(c.item(f.id).played); assertTrue(c.resume().none { it.id == f.id })
        c.setPlayed(f.id, false)
        val show = c.latest("Series").first(); val eps = c.episodes(show.id)
        eps.forEach { c.setPlayed(it.id, false) }
        c.setPlayed(eps[0].id, true)
        assertEquals(eps[1].id, c.nextUp().first { it.seriesId == show.id }.id)
        assertEquals(films.map { it.id }.toSet(), c.latest("Movie").map { it.id }.toSet())
        fun code(u: String) = (java.net.URL(u).openConnection() as java.net.HttpURLConnection).run { setRequestProperty("Range", "bytes=0-9"); responseCode.also { disconnect() } }
        val direct = c.stream(f.id); assertTrue(code(direct.url) in 200..206)
        val made = c.stream(f.id, convert = true); assertTrue(made.transcoded); assertEquals(200, code(made.url)); c.stopEncoding(made)
        assertTrue(code(c.seekBar(f.id, direct.mediaSourceId)!!.first!!.at(60_000).url) in 200..206)
        // Intro Skipper installed there: what it found comes to an ordinary user too, by the server's MediaSegments
        val b = Jellyfin(url, Jellyfin.Account()); b.account = b.signIn("bob", "bob-pw")
        b.latest("Series").firstOrNull { it.name == "Skip Show" }?.let { skip ->
            val (src, segs) = b.segments(b.episodes(skip.id).first().id)
            println("segments $src $segs")
            assertEquals(Jellyfin.SEG_MEDIA, src)
            val intro = segs.first { it.type == com.thoxy.teluma.data.MediaSegment.INTRO }; val end = segs.first { it.type == com.thoxy.teluma.data.MediaSegment.CREDITS }
            assertTrue(intro.offers(25_000) && !intro.offers(60_000) && end.offers(310_000))
            // 30 s of story follow the ending of this episode
            assertFalse(com.thoxy.teluma.feature.Skips.last(end, 360_000))
        }
    }

    // ---- versions, collections, live TV

    @Test fun theVersionChosenIsAsked() {
        val s = Server()
        s.on("POST /Items/i1/PlaybackInfo", body = """{"PlaySessionId":"ps","MediaSources":[{"Id":"hd","SupportsDirectPlay":true},{"Id":"uhd","SupportsDirectPlay":true}]}""")
        assertEquals("uhd", client(s).stream("i1", source = "uhd").mediaSourceId)
        assertEquals("uhd", s.body(0)["MediaSourceId"])
        // without a choice, or for a version that is gone, the server's first
        assertEquals("hd", client(s).stream("i1").mediaSourceId)
        assertFalse("MediaSourceId" in s.body(1).keys)
        assertEquals("hd", client(s).stream("i1", source = "gone").mediaSourceId)
        s.routes["POST /Items/i1/PlaybackInfo"] = { r -> Jellyfin.Reply(200, if ("gone" in r.body!!) """{"MediaSources":[]}""" else """{"PlaySessionId":"ps","MediaSources":[{"Id":"hd","SupportsDirectPlay":true}]}""") }
        assertEquals("hd", client(s).stream("i1", source = "gone").mediaSourceId)
    }

    @Test fun versionsAreNamedByWhatDiffers() {
        fun v(id: String, name: String, w: Int, h: Int, range: String = "SDR", vararg audio: String) = Jellyfin.Source(id, name, w, h, range, audio.toList())
        assertEquals(listOf("4K  ·  HDR", "1080p"), Jellyfin.versionLabels("Dune", listOf(v("a", "Dune - 4K", 3840, 1600, "HDR10", "Français"), v("b", "Dune - HD", 1920, 800, "SDR", "Français"))))
        assertEquals(listOf("Français", "English"), Jellyfin.versionLabels("Dune", listOf(v("a", "x", 1920, 1080, "SDR", "Français"), v("b", "y", 1920, 1080, "SDR", "English"))))
        // alike: the server's names, without the title they start with
        assertEquals(listOf("Director's cut", "Theatrical"), Jellyfin.versionLabels("Dune", listOf(v("a", "Dune - Director's cut", 1920, 1080), v("b", "Dune - Theatrical", 1920, 1080))))
        assertEquals(listOf("Dune  (1)", "Dune  (2)"), Jellyfin.versionLabels("Dune", listOf(v("a", "Dune", 1920, 1080), v("b", "Dune", 1920, 1080))))
    }

    @Test fun sourcesOfAnItem() {
        val i = Jellyfin.parseItem(Json.parse("""{"Id":"i","Name":"Dune","MediaSources":[{"Id":"a","Name":"Dune - 4K","MediaStreams":[{"Type":"Video","Width":3840,"Height":1600,"VideoRangeType":"HDR10"},{"Type":"Audio","Title":"Main"}]},{"Name":"no id"}]}""") as Map<String, Any?>)
        assertEquals(1, i.sources.size)
        i.sources[0].let { assertEquals("a", it.id); assertEquals(3840, it.width); assertEquals("HDR10", it.range); assertEquals(listOf("Main"), it.audio) }
    }

    @Test fun viewsAndCollections() {
        val s = Server()
        s.on("GET /Users/u1/Views", body = """{"Items":[{"Id":"m","Name":"Films","CollectionType":"movies"},{"Id":"t","Name":"TV en direct","CollectionType":"livetv"},{"Id":"b","Name":"Music","CollectionType":"music"}]}""")
        s.on("GET /Users/u1/Items", body = """{"Items":[{"Id":"set","Name":"Alien"}],"TotalRecordCount":1}""")
        assertEquals(listOf("m"), client(s).libraries().map { it.id })
        assertEquals("t", client(s).views().single { it.live }.id)
        assertEquals(listOf("set" to "Alien"), client(s).collections())
        assertTrue("IncludeItemTypes=BoxSet" in s.log.last().url)
        assertEquals(listOf("set"), client(s).members("set"))
        assertTrue("ParentId=set" in s.log.last().url)
    }

    @Test fun liveAddresses() {
        val u = Jellyfin.liveUrl(3, "ch1")
        assertTrue(Jellyfin.isUrl(u)); assertTrue(Jellyfin.isLive(u)); assertFalse(Jellyfin.isLive(Jellyfin.url(3, "ch1")))
        assertEquals(3L to "ch1", Jellyfin.parseUrl(u))
    }

    @Test fun liveChannelsPageByPage() {
        val s = Server()
        s.routes["GET /LiveTv/Channels"] = { r ->
            val from = Regex("StartIndex=(\\d+)").find(r.url)!!.groupValues[1].toInt()
            Jellyfin.Reply(200, """{"TotalRecordCount":3,"Items":[${(from until minOf(3, from + 2)).joinToString(",") { """{"Id":"c$it","Name":"Ch $it","ChannelNumber":"${it + 1}","ImageTags":{"Primary":"t$it"}}""" }}]}""")
        }
        val l = client(s).channels(2)
        assertEquals(listOf("c0", "c1", "c2"), l.map { it.id }); assertEquals("3", l[2].number); assertEquals(2, s.log.size)
        assertTrue(client(s).logo(l[0])!!.startsWith("http://jf:8096/Items/c0/Images/Primary?"))
    }

    @Test fun liveGuide() {
        val s = Server()
        s.on("GET /LiveTv/Programs", body = """{"Items":[{"ChannelId":"c0","Name":"News ","StartDate":"2026-12-02T20:00:00.0000000Z","EndDate":"2026-12-02T20:30:00Z","Overview":"The day","EpisodeTitle":"Evening","ParentIndexNumber":2,"IndexNumber":5,"Genres":["News"]},{"ChannelId":"c0","Name":"No end","StartDate":"2026-12-02T21:00:00Z"}]}""")
        val got = ArrayList<Jellyfin.Airing>()
        client(s).guide((0 until 25).map { "c$it" }, Jellyfin.date("2026-12-02T00:00:00Z"), Jellyfin.date("2026-12-03T00:00:00Z")) { got += it }
        // 25 channels: two requests, the programme without an end left out
        assertEquals(2, s.log.size); assertEquals(2, got.size)
        assertTrue("MinEndDate=2026-12-02T00%3A00%3A00Z" in s.log[0].url)
        got[0].let { assertEquals("News", it.title); assertEquals("Evening\nThe day", it.desc); assertEquals(1_800_000L, it.stop - it.start); assertEquals(200_005, it.ep) }
    }

    @Test fun aChannelIsOpenedAndClosed() {
        val s = Server()
        s.on("POST /Items/c1/PlaybackInfo", body = """{"PlaySessionId":"ps","MediaSources":[{"Id":"src","LiveStreamId":"ls/1","SupportsDirectPlay":true}]}""")
        s.on("POST /LiveStreams/Close", 204)
        val st = client(s).tune("c1")
        assertEquals(true, s.body(0)["AutoOpenLiveStream"])
        assertFalse(st.transcoded); assertEquals("ls/1", st.live)
        assertTrue(st.url.startsWith("http://jf:8096/Videos/c1/stream?static=true")); assertTrue(st.url.endsWith("&LiveStreamId=ls%2F1"))
        client(s).closeLive(st.live)
        assertEquals("http://jf:8096/LiveStreams/Close?liveStreamId=ls%2F1", s.log[1].url)
        // the reports do not name it: some servers would close it a second time, under another viewer
        assertFalse(Jellyfin.report(st, 0, false).containsKey("LiveStreamId"))
    }

    @Test fun aPlaylistChannelComesRemuxed() {
        val s = Server()
        s.on("POST /Items/c1/PlaybackInfo", body = """{"PlaySessionId":"ps","MediaSources":[{"Id":"src","LiveStreamId":"l","SupportsDirectPlay":false,"SupportsDirectStream":true,"TranscodingUrl":"/videos/c1/live.m3u8?x=1"}]}""")
        val st = client(s).tune("c1")
        assertTrue(st.transcoded); assertEquals("http://jf:8096/videos/c1/live.m3u8?x=1", st.url)
        val direct = ((s.body(0)["DeviceProfile"] as Map<*, *>)["DirectPlayProfiles"] as List<*>)[0] as Map<*, *>
        assertFalse("hls" in direct["Container"].toString())
    }

    @Test fun aServerThatDoesNotOpenByItselfIsAsked() {
        val s = Server()
        s.on("POST /Items/c1/PlaybackInfo", body = """{"PlaySessionId":"ps","MediaSources":[{"Id":"src","RequiresOpening":true,"OpenToken":"tok"}]}""")
        s.on("POST /LiveStreams/Open", body = """{"MediaSource":{"Id":"src2","LiveStreamId":"l2","SupportsDirectPlay":true}}""")
        assertEquals("l2", client(s).tune("c1").live)
        assertEquals("tok", s.body(1)["OpenToken"])
    }

    @Test fun datesByHand() {
        fun ref(t: String) = java.time.OffsetDateTime.parse(t).toInstant().toEpochMilli()
        for (t in listOf("1970-01-01T00:00:00Z", "2000-02-29T23:59:59Z", "2026-12-31T12:00:00.5Z", "2027-03-01T00:00:00.1234567Z", "2026-07-01T10:00:00+02:00", "2024-02-29T01:02:03-05:30"))
            assertEquals(t, ref(t), Jellyfin.date(t))
        assertEquals(0L, Jellyfin.date("yesterday")); assertEquals(0L, Jellyfin.date("2026-13-01T00:00:00Z"))
        assertEquals("2026-12-02T21:55:04Z", Jellyfin.iso(Jellyfin.date("2026-12-02T21:55:04.87Z")))
    }

    // ---- "not seen" set on another device (JF-7)

    private fun state(played: Boolean, pos: Long = 0, last: String? = null) = Jellyfin.parseItem(Json.parse(
        """{"Id":"i","Name":"Film","RunTimeTicks":60000000000,"UserData":{"Played":$played,"PlaybackPositionTicks":${pos * 10_000}${if (last == null) "" else ",\"LastPlayedDate\":\"$last\""}}}""") as Map<String, Any?>)
    private fun row(pos: Long, at: Long, said: Boolean) = Db.ProgressRow(1, pos, 6_000_000, at, "Film", null, "jf://1/i", said)
    private fun merged(r: Db.ProgressRow?, i: Jellyfin.Item): JellyfinSync.Changes =
        JellyfinSync.Changes().also { JellyfinSync.mergeInto(if (r == null) HashMap() else hashMapOf("v:x" to r), it, 1, "v:x", i, null, "jf://1/i") }

    @Test fun notSeenThereTakesTheMarkOff() {
        val at = Jellyfin.date("2026-12-02T20:00:00Z")
        // seen there and here: remembered once, the point not written again
        val both = merged(row(6_000_000, at, false), state(true, last = "2026-12-02T19:00:00Z")).all()
        assertTrue(both.single().mark && both.single().said)
        assertTrue(merged(row(6_000_000, at, true), state(true, last = "2026-12-02T19:00:00Z")).all().isEmpty())
        // the server no longer has it seen (and gives no date)
        merged(row(6_000_000, at, true), state(false)).all().single().let { assertNull(it.p); assertFalse(it.mark); assertEquals(at, it.was) }
    }

    @Test fun aMarkTheServerNeverHadStays() {
        // seen here while the server was away, or never told; seen again here since (any write clears "said")
        assertTrue(merged(row(6_000_000, 5, false), state(false)).all().isEmpty())
        assertTrue(merged(row(1_000_000, 5, false), state(false)).all().isEmpty())
        // begun again there: the position, not a delete
        assertEquals(700_000L, merged(row(6_000_000, 5, true), state(false, 700_000, "2026-12-02T20:00:00Z")).all().single().p!!.pos)
    }

    @Test fun seenThereComesWithItsMemory() {
        merged(null, state(true, last = "2026-12-02T20:00:00Z")).all().single().let { assertTrue(it.said); assertFalse(it.mark); assertEquals(6_000_000L, it.p!!.pos) }
        assertFalse(merged(null, state(false, 700_000, "2026-12-02T20:00:00Z")).all().single().said)
    }

    @Test fun aServerThatLostEverythingTakesNothingOff() {
        val c = JellyfinSync.Changes()
        val rows = HashMap<String, Db.ProgressRow>(); for (n in 0 until 12) rows["v:$n"] = row(6_000_000, 5, true)
        for (n in 0 until 12) JellyfinSync.mergeInto(rows, c, 1, "v:$n", state(false), null, "jf://1/$n")
        assertTrue(c.all().isEmpty())
        // all but one: somebody's doing
        rows["v:12"] = row(6_000_000, 5, true)
        JellyfinSync.mergeInto(rows, c, 1, "v:12", state(true), null, "jf://1/12")
        assertEquals(12, c.all().count { it.p == null && !it.mark })
    }
}
