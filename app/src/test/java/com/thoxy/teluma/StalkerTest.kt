package com.thoxy.teluma

import com.thoxy.teluma.data.Catchup
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Json
import com.thoxy.teluma.data.Program
import com.thoxy.teluma.data.Stalker
import com.thoxy.teluma.data.Vod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.io.Reader
import java.io.StringReader
import java.net.URLDecoder

class StalkerTest {

    /** A portal in memory: answers by "type.action", counts requests, can refuse a token. */
    private class Portal(val api: String = "http://p/stalker_portal/server/load.php") : Stalker.Transport {
        val log = ArrayList<String>()
        val bearers = ArrayList<String?>()
        var cookie = ""
        var agent = ""
        var handshakes = 0
        /** tokens the portal no longer accepts */
        val dead = HashSet<String>()
        var profile = """{"js":{"id":1,"status":0,"blocked":"0"}}"""
        val answers = HashMap<String, (Map<String, String>) -> String>()

        override fun get(url: String, headers: Map<String, String>): Reader {
            if (url.substringBefore('?') != api) throw IOException("HTTP 404")
            val q = url.substringAfter('?').split('&').associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8") }
            val key = q["type"] + "." + q["action"]
            log += key
            cookie = headers["Cookie"] ?: ""; agent = headers["User-Agent"] ?: ""
            val bearer = headers["Authorization"]?.removePrefix("Bearer ")
            bearers += bearer
            if (key == "stb.handshake") { handshakes++; return StringReader("""{"js":{"token":"T$handshakes","random":"r"}}""") }
            if (bearer == null || bearer in dead) return StringReader("Authorization failed.")
            if (key == "stb.get_profile") return StringReader(profile)
            return StringReader(answers[key]?.invoke(q) ?: """{"js":{}}""")
        }
    }

    private fun stalker(p: Portal, url: String = "http://p/stalker_portal/c/", opt: Stalker.Options = Stalker.Options()) =
        Stalker(url, "00:1a:79:aa:bb:cc", opt, p, "Europe/Paris")

    @Test fun aClubTooBigForOneUpdateGoesOnWhereItStopped() {
        val p = Portal()
        p.answers["vod.get_categories"] = { """{"js":[{"id":"*","title":"All"},{"id":"1","title":"Action"},{"id":"2","title":"Drama"}]}""" }
        p.answers["series.get_categories"] = { """{"js":[{"id":"5","title":"Action"}]}""" }
        for (t in listOf("vod", "series")) p.answers["$t.get_ordered_list"] = { q -> """{"js":{"total_items":1,"data":[{"id":"${q["category"]}","name":"$t${q["category"]}","cmd":"c"}]}}""" }
        val s = stalker(p)
        val got = ArrayList<String>()
        fun lists() = p.log.count { it.endsWith("get_ordered_list") }
        // time runs out while the second category is read
        val part = com.thoxy.teluma.data.StalkerSync.vod(s, "", { if (lists() < 2) 0L else com.thoxy.teluma.data.StalkerSync.VOD_MS }) { _, name, _, _, _, _, _, _, _, _ -> got += name }!!
        assertEquals(listOf("vod1", "vod2"), got)
        assertEquals("vod:2", part.next)
        assertEquals(mapOf(Vod.MOVIE to setOf("Action", "Drama"), Vod.SERIES to setOf("Action", "Drama")), part.cats)
        // the series of "Action" were not read: a category of that name keeps its series
        assertEquals(mapOf(Vod.MOVIE to setOf("Action"), Vod.SERIES to emptySet<String>()), part.read)
        // the next update starts there, and reads the rest
        got.clear()
        assertNull(com.thoxy.teluma.data.StalkerSync.vod(s, part.next, { 0L }) { _, name, _, _, _, _, _, _, _, _ -> got += name })
        assertEquals(listOf("vod2", "series5", "vod1"), got)
    }

    @Test fun archiveInHoursOrDays() {
        fun days(d: Int) = stalker(Portal()).channelOf(mapOf("id" to "1", "cmd" to "c", "enable_tv_archive" to "1", "tv_archive_duration" to "$d"))!!.archiveDays
        assertEquals(listOf(3, 7, 7, 1, 2), listOf(72, 168, 7, 12, 48).map { days(it) })
    }

    @Test fun portalAddresses() {
        val load = "http://h:8080/stalker_portal/server/load.php"
        assertEquals(listOf(load, "http://h:8080/stalker_portal/portal.php"), Stalker.endpoints("http://h:8080/stalker_portal/c/"))
        assertEquals(load, Stalker.endpoints("h:8080/stalker_portal/c/index.html").first())
        assertEquals(load, Stalker.endpoints(" http://h:8080/stalker_portal ").first())
        assertEquals(listOf("http://h/portal.php", "http://h/server/load.php", "http://h/stalker_portal/server/load.php", "http://h/stalker_portal/portal.php"),
            Stalker.endpoints("http://h/c/"))
        assertEquals("https://h/portal.php", Stalker.endpoints("https://h").first())
        // the API itself is taken as given
        assertEquals(listOf("http://h/portal.php"), Stalker.endpoints("http://h/portal.php?x=1"))
        assertEquals(listOf(load), Stalker.endpoints(load))
        assertEquals("http://h:8080/stalker_portal/c/", Stalker.referer(load))
        assertEquals("http://h/c/", Stalker.referer("http://h/portal.php"))
        assertEquals("http://h/c/", Stalker.referer("h"))
    }

    @Test fun macAddress() {
        assertEquals("00:1A:79:AA:BB:CC", Stalker.normalizeMac(" 00:1a:79:aa:bb:cc "))
        assertEquals("00:1A:79:AA:BB:CC", Stalker.normalizeMac("001a79aabbcc"))
        assertEquals("00:1A:79:AA:BB:CC", Stalker.normalizeMac("00-1A-79-AA-BB-CC"))
        assertTrue(Regex("00:1a:79(:[0-9a-f]{2}){3}").matches(Stalker.randomMac()))
    }

    @Test fun commandToAddress() {
        assertEquals("http://h/live/u/p/1.ts", Stalker.cmdUrl("ffmpeg http://h/live/u/p/1.ts"))
        assertEquals("http://h/1.m3u8?t=a b".substringBefore(' '), Stalker.cmdUrl("auto http://h/1.m3u8?t=a"))
        assertEquals("rtmp://h/x", Stalker.cmdUrl("rtmp://h/x"))
        assertNull(Stalker.cmdUrl("/media/file_12.mpg"))
        assertTrue(Stalker.isLocal("http://localhost/ch/12_"))
        assertTrue(Stalker.isLocal("http://127.0.0.1/ch/12_"))
        assertFalse(Stalker.isLocal("http://127.0.0.1:8767/live/1.ts"))
        assertFalse(Stalker.isLocal("http://h/ch/12_"))
    }

    @Test fun jsonWrapperAndStreaming() {
        val o = Json.parse("""{"js":{"total_items":"3","data":[{"id":1,"name":"Géné \"A\"\/B","x":[1,2]},{"id":2.0,"ok":true,"n":null}]},"text":"x"}""") as Map<*, *>
        val data = ((o["js"] as Map<*, *>)["data"] as List<*>)
        assertEquals("Géné \"A\"/B", (data[0] as Map<*, *>)["name"])
        assertEquals("2", Json.text((data[1] as Map<*, *>)["id"]))
        val seen = ArrayList<String>()
        val rest = Json.parse(StringReader("""{"js":{"data":[{"id":"a","cmds":[{"url":"u"}]},{"id":"b"}],"total_items":2}}""")) { path, item ->
            if (path == listOf("js", "data")) { seen += (item as Map<*, *>)["id"].toString(); true } else false
        } as Map<*, *>
        assertEquals(listOf("a", "b"), seen)
        assertEquals(emptyList<Any>(), (rest["js"] as Map<*, *>)["data"])
        assertEquals("""{"a":"x\"y","b":[1,2],"c":null}""", Json.write(mapOf("a" to "x\"y", "b" to listOf(1, 2), "c" to null)).toString())
        try { Json.parse("Authorization failed."); fail() } catch (_: IllegalArgumentException) {}
    }

    @Test fun handshakeProfileAndHeaders() {
        val p = Portal()
        p.answers["account_info.get_main_info"] = { """{"js":{"mac":"00:1A:79:AA:BB:CC","phone":"March 1, 2027, 12:00 am","fio":"Jean"}}""" }
        val s = stalker(p)
        assertEquals("Jean · ⏱ 2027-03-01", s.login())
        assertEquals(listOf("stb.handshake", "stb.get_profile", "account_info.get_main_info"), p.log)
        assertEquals(listOf(null, "T1", "T1"), p.bearers)
        assertEquals("mac=00%3A1A%3A79%3AAA%3ABB%3ACC; stb_lang=en; timezone=Europe%2FParis", p.cookie)
        assertTrue(p.agent.contains("MAG200 stbapp"))
    }

    @Test fun apiIsFoundBehindABareHost() {
        val p = Portal("http://h/stalker_portal/server/load.php")
        val s = stalker(p, "http://h")
        s.login()
        // portal.php and server/load.php answered 404, the third candidate is the portal; found once, kept
        assertEquals(1, p.handshakes)
        s.call("itv", "get_genres")
        assertEquals(1, p.handshakes)
    }

    @Test fun refusedTokenIsRenewedAndTheRequestSentAgain() {
        val p = Portal()
        p.answers["itv.get_genres"] = { """{"js":[{"id":"*","title":"All"},{"id":"3","title":"Sports"}]}""" }
        val s = stalker(p)
        assertEquals(mapOf("3" to "Sports"), s.genres())
        p.dead += "T1"                                  // the portal dropped the session
        assertEquals(mapOf("3" to "Sports"), s.genres())
        assertEquals(2, p.handshakes)
        assertEquals(listOf("stb.handshake", "stb.get_profile", "itv.get_genres", "itv.get_genres", "stb.handshake", "stb.get_profile", "itv.get_genres"), p.log)
        assertEquals("T2", p.bearers.last())
        // a portal that refuses every token ends in an error, not in a loop
        p.dead += listOf("T2", "T3", "T4")
        try { s.genres(); fail() } catch (f: Stalker.Failure) { assertEquals(Stalker.Failure.BLOCKED, f.code) }
    }

    @Test fun refusedBoxes() {
        val blocked = Portal().apply { profile = """{"js":{"id":1,"status":1,"blocked":"1","block_msg":"Expired"}}""" }
        try { stalker(blocked).login(); fail() } catch (f: Stalker.Failure) { assertEquals(Stalker.Failure.BLOCKED, f.code); assertEquals("Expired", f.detail) }
        val unknown = Portal().apply { profile = """{"js":[]}""" }
        try { stalker(unknown).login(); fail() } catch (f: Stalker.Failure) { assertEquals(Stalker.Failure.BLOCKED, f.code) }
        val needsLogin = Portal().apply { profile = """{"js":{"status":2,"msg":"auth"}}""" }
        try { stalker(needsLogin).login(); fail() } catch (f: Stalker.Failure) { assertEquals(Stalker.Failure.AUTH, f.code) }
        val notAPortal = object : Stalker.Transport { override fun get(url: String, headers: Map<String, String>): Reader = StringReader("<html>hello</html>") }
        try { Stalker("http://h", "00:1A:79:00:00:01", http = notAPortal).login(); fail() } catch (f: Stalker.Failure) { assertEquals(Stalker.Failure.RESPONSE, f.code) }
    }

    @Test fun loginOnTopOfTheMac() {
        val p = Portal()
        p.profile = """{"js":{"status":2}}"""
        p.answers["stb.do_auth"] = { q -> if (q["login"] == "user" && q["password"] == "pa ss") { p.profile = """{"js":{"status":0}}"""; """{"js":true}""" } else """{"js":false}""" }
        stalker(p, opt = Stalker.Options("user", "pa ss")).login()
        assertEquals(listOf("stb.handshake", "stb.get_profile", "stb.do_auth", "stb.get_profile", "account_info.get_main_info"), p.log)
        val wrong = Portal().apply { profile = """{"js":{"status":2}}"""; answers["stb.do_auth"] = { """{"js":false}""" } }
        try { stalker(wrong, opt = Stalker.Options("user", "bad")).login(); fail() } catch (f: Stalker.Failure) { assertEquals(Stalker.Failure.AUTH, f.code) }
    }

    @Test fun channels() {
        val p = Portal()
        p.answers["itv.get_all_channels"] = { """{"js":{"total_items":3,"data":[
            {"id":"7","name":"TF1","number":"101","cmd":"ffmpeg http://h/live/7.ts","use_http_tmp_link":"0","tv_genre_id":"1","logo":"tf1.png","xmltv_id":"tf1.fr","enable_tv_archive":1,"tv_archive_duration":72},
            {"id":8,"name":"M6","number":102,"cmd":"ffmpeg http://localhost/ch/8_","use_http_tmp_link":"1","logo":"http://x/m6.png","xmltv_id":""},
            {"id":"9","name":"Arte","cmd":"ffmpeg http://h/live/9.ts","use_http_tmp_link":"1","logo":""},
            {"name":"no id"}]}}""" }
        val l = ArrayList<Stalker.Ch>()
        assertEquals(3, stalker(p).channels { l += it })
        assertEquals("http://h/live/7.ts", l[0].direct)
        assertEquals(3, l[0].archiveDays)
        assertEquals(101, l[0].num)
        assertEquals("http://p/stalker_portal/misc/logos/320/tf1.png", l[0].logo)
        assertEquals("tf1.fr", l[0].xmltv)
        assertNull(l[1].direct); assertEquals("ffmpeg http://localhost/ch/8_", l[1].cmd); assertEquals("http://x/m6.png", l[1].logo); assertNull(l[1].xmltv)
        assertNull(l[2].direct)   // temporary links wanted: the address of the list is not the one to play
        assertEquals(0, l[2].archiveDays); assertNull(l[2].logo)
    }

    @Test fun channelsPageByPageWhenThereIsNoFullList() {
        val p = Portal()
        p.answers["itv.get_all_channels"] = { """{"js":[]}""" }
        p.answers["itv.get_ordered_list"] = { q ->
            val page = q["p"]!!.toInt()
            val items = (1..5).filter { (it - 1) / 2 + 1 == page }.joinToString(",") { """{"id":"$it","name":"C$it","cmd":"ffmpeg http://h/$it.ts"}""" }
            """{"js":{"total_items":"5","max_page_items":2,"data":[$items]}}"""
        }
        val ids = ArrayList<String>()
        assertEquals(5, stalker(p).channels { ids += it.id })
        assertEquals(listOf("1", "2", "3", "4", "5"), ids)
        assertEquals(3, p.log.count { it == "itv.get_ordered_list" })
    }

    @Test fun pagingStopsOnAPortalThatIgnoresThePage() {
        val p = Portal()
        p.answers["vod.get_ordered_list"] = { """{"js":{"data":[{"id":"1","name":"A","cmd":"c"}]}}""" }
        var n = 0
        stalker(p).items("vod", "*") { n++ }
        assertEquals(1, n)
    }

    @Test fun guide() {
        val p = Portal()
        p.answers["itv.get_epg_info"] = { """{"js":{"data":{"7":[{"id":"55","ch_id":"7","start_timestamp":1796151600,"stop_timestamp":"1796155200","name":"News","descr":"d"},
            {"id":"56","time":"2026-12-01 21:00:00","time_to":"2026-12-01 22:00:00","name":"Film"}],"8":[]}}}""" }
        val got = ArrayList<Pair<String, Stalker.Prog>>()
        stalker(p).epgAll(24) { ch, pr -> got += ch to pr }
        assertEquals(2, got.size)
        assertEquals("7", got[0].first)
        assertEquals(1_796_151_600_000L, got[0].second.start); assertEquals(1_796_155_200_000L, got[0].second.stop)
        assertEquals("News", got[0].second.title); assertEquals("d", got[0].second.desc)
        // no timestamps: the portal's clock is the time zone of the cookie (21:00 in Paris = 20:00 UTC)
        assertEquals(1_796_155_200_000L, got[1].second.start)
        // same list without the "data" level
        p.answers["itv.get_epg_info"] = { """{"js":{"7":[{"id":"55","start_timestamp":1796151600,"stop_timestamp":1796155200,"name":"News"}]}}""" }
        got.clear(); stalker(p).epgAll(24) { ch, pr -> got += ch to pr }
        assertEquals(1, got.size)
    }

    @Test fun addressesAreAskedWhenPlaying() {
        val p = Portal()
        var asked = ""
        p.answers["itv.create_link"] = { q -> asked = q["cmd"]!!; """{"js":{"id":"8","cmd":"ffmpeg http://h/play/8.ts?play_token=abc","error":""}}""" }
        val s = stalker(p)
        val link = Stalker.link("itv", "cmd" to "ffmpeg http://localhost/ch/8_")
        assertTrue(Stalker.isLink(link)); assertFalse(Stalker.isLink("http://h/1.ts"))
        assertEquals("http://h/play/8.ts?play_token=abc", s.resolve(link))
        assertEquals("ffmpeg http://localhost/ch/8_", asked)
        // nothing usable in the answer: the address of the list when it has one, an error otherwise
        p.answers["itv.create_link"] = { """{"js":{"cmd":"","error":"nothing_to_play"}}""" }
        assertEquals("http://h/live/9.ts", s.resolve(Stalker.link("itv", "cmd" to "ffmpeg http://h/live/9.ts")))
        try { s.resolve(link); fail() } catch (f: Stalker.Failure) { assertEquals(Stalker.Failure.LINK, f.code); assertEquals("nothing_to_play", f.detail) }
        // films: the episode number goes with the command
        p.answers["vod.create_link"] = { q -> """{"js":{"cmd":"ffmpeg http://h/vod/${q["cmd"]!!.substringAfterLast('_')}-${q["series"]}.mp4"}}""" }
        assertEquals("http://h/vod/12.mpg-3.mp4", s.resolve(Stalker.link("vod", "cmd" to "/media/file_12.mpg", "series" to "3")))
    }

    @Test fun archiveGoesByProgrammeId() {
        val p = Portal()
        p.answers["epg.get_simple_data_table"] = { q ->
            assertEquals("2026-12-01", q["date"]); assertEquals("7", q["ch_id"])
            val first = q["p"] == "1"
            val items = if (first) """{"id":"54","start_timestamp":1796148000,"stop_timestamp":1796151600,"name":"Before"}"""
                else """{"id":"55","start_timestamp":1796151600,"stop_timestamp":1796155200,"name":"News"}"""
            """{"js":{"total_items":2,"max_page_items":1,"data":[$items]}}"""
        }
        var cmd = ""
        p.answers["tv_archive.create_link"] = { q -> cmd = q["cmd"]!!; """{"js":{"cmd":"ffmpeg http://h/archive/55.ts?t=1"}}""" }
        val c = Channel(1, 1, "TF1", null, "G", "stalker://itv?cmd=x", "", "stalker", 3, null, "7", "s:7", null)
        val prog = Program(1_796_151_600_000L, 1_796_155_200_000L, "News")
        val link = Catchup.url(c, prog, prog.stop + 3_600_000L, 0, null)!!
        assertEquals("stalker://archive?ch=7&start=1796151600", link)
        assertEquals("http://h/archive/55.ts?t=1", stalker(p).resolve(link))
        assertEquals("auto /media/55.mpg", cmd)
    }

    @Test fun filmsAndSeries() {
        val p = Portal()
        p.answers["vod.get_categories"] = { """{"js":[{"id":"*","title":"All"},{"id":"10","title":"Action"}]}""" }
        p.answers["vod.get_ordered_list"] = { q -> if (q["p"] != "1") """{"js":{"total_items":2,"data":[]}}""" else """{"js":{"total_items":2,"max_page_items":14,"data":[
            {"id":"1005","name":"Film","cmd":"/media/file_1005.mpg","screenshot_uri":"/shots/1.jpg","year":"2005-01-02","rating_imdb":"7.4","description":"Plot","director":"D","actors":"A, B","genres_str":"Action","time":"95"},
            {"id":"1901","name":"Old","cmd":"/media/file_1901.mpg","rating_imdb":"0","is_series":1,"series":[1,2,3]}]}}""" }
        val s = stalker(p)
        assertEquals(listOf("10" to "Action"), s.categories("vod"))
        val items = ArrayList<Stalker.Item>()
        s.items("vod", "10") { items += it }
        assertEquals(2, items.size)
        val f = items[0]
        assertEquals("http://p/shots/1.jpg", f.img); assertEquals("2005", f.year); assertEquals("7.4", f.rating)
        assertEquals(mapOf("plot" to "Plot", "genre" to "Action", "director" to "D", "cast" to "A, B", "duration" to "95 min"), f.info)
        assertEquals(listOf(1, 2, 3), items[1].episodes); assertNull(items[1].rating)
        val info = s.vodInfo(Vod(1, Vod.MOVIE, "Film", null, "Action", "x", "1005", Json.write(f.info).toString(), "7.4", "2005", null, 0, 0))!!
        assertEquals("Plot", info.plot); assertEquals("95 min", info.duration); assertEquals("A, B", info.cast)

        // a series kept as one film: one season from its episode numbers
        val old = s.seriesInfo(Vod(2, Vod.SERIES, "Old", null, "Action", null, "v:1901", """{"cmd":"/media/file_1901.mpg","eps":[1,2,3]}""", null, null, null, 0, 0))
        assertEquals(listOf(1, 2, 3), old.seasons[1]!!.map { it.num })
        assertEquals("stalker://vod?cmd=%2Fmedia%2Ffile_1901.mpg&series=2", old.seasons[1]!![1].url)

        // the series section: seasons with episode numbers, and a season with its own list
        p.answers["series.get_ordered_list"] = { q ->
            when {
                q["p"] != "1" -> """{"js":{"data":[]}}"""
                q["season_id"] == "0" -> """{"js":{"data":[{"id":"502:1","name":"Season 1","cmd":"c1","series":[2,1]},{"id":"502:2","name":"Saison 2","cmd":"c2","series":[]}]}}"""
                else -> """{"js":{"data":[{"id":"502:2:1","name":"Pilot","series_number":1,"cmd":"e1","description":"p"},{"id":"502:2:2","name":"Two","series_number":2,"cmd":"e2"}]}}"""
            }
        }
        val si = s.seriesInfo(Vod(3, Vod.SERIES, "Show", null, "Drama", null, "s:502", null, null, null, null, 0, 0))
        assertEquals(setOf(1, 2), si.seasons.keys)
        assertEquals(listOf(1, 2), si.seasons[1]!!.map { it.num })
        assertEquals("stalker://vod?cmd=c1&series=1", si.seasons[1]!![0].url)
        assertEquals(listOf("Pilot", "Two"), si.seasons[2]!!.map { it.title })
        assertEquals("stalker://vod?cmd=e2&series=2", si.seasons[2]!![1].url)
        assertEquals("p", si.seasons[2]!![0].plot)
    }

    @Test fun smallThings() {
        assertEquals("2027-03-01", Stalker.day("2027-03-01 00:00:00"))
        assertEquals("2027-03-01", Stalker.day("March 1, 2027, 12:00 am"))
        assertEquals("2027-03-01", Stalker.day("01.03.2027"))
        assertNull(Stalker.day("0000-00-00 00:00:00")); assertNull(Stalker.day("+33 6 00 00 00 00"))
        val o = Stalker.Options("us er", "p&ss=1", "", "D2", "SN")
        val back = Stalker.Options.unpack(o.pack())
        assertEquals(listOf("us er", "p&ss=1", "", "D2", "SN"), listOf(back.login, back.password, back.deviceId, back.deviceId2, back.serial))
        assertEquals("", Stalker.Options().pack())
    }

    @Test fun tokenLinksAreAskedWhenPlayed() {
        val portal = "http://portal.tv/stalker_portal/server/load.php"
        assertTrue(Stalker.playsAsIs("http://cdn.example/live/7.ts", portal))
        assertFalse(Stalker.playsAsIs("http://cdn.example/play/live.php?mac=00:1A:79:00:00:01&stream=7&play_token=XYZ", portal))
        assertFalse(Stalker.playsAsIs("http://cdn.example/7.m3u8?token=abc", portal))
        assertFalse(Stalker.playsAsIs("http://cdn.example/7.ts?TMP=1", portal))
        // served by the portal itself
        assertFalse(Stalker.playsAsIs("http://portal.tv/ch/7.ts", portal))
        assertTrue(Stalker.playsAsIs("http://cdn.example/7.ts?quality=hd", portal))
    }

    @Test fun watchdogAtThePortalsInterval() {
        val p = Portal()
        val params = ArrayList<Map<String, String>>()
        p.answers["watchdog.get_events"] = { q -> params += q; """{"js":{"data":{"msgs":0}}}""" }
        val st = stalker(p)
        st.login()
        // no watchdog_timeout in the profile: two minutes
        assertEquals(120_000L, st.watchdogMs)
        st.watchdog()
        assertEquals("watchdog.get_events", p.log.last())
        assertEquals("1", params.single()["cur_play_type"]); assertEquals("0", params.single()["init"])
        // the interval the portal asks for
        val q = Portal().apply { profile = """{"js":{"id":1,"status":0,"blocked":"0","watchdog_timeout":"60"}}""" }
        val s2 = stalker(q); s2.login()
        assertEquals(60_000L, s2.watchdogMs)
        // a refused token is renewed by the keep-alive like by any request, and a failure is not thrown
        q.dead += "T1"
        s2.watchdog()
        assertEquals(2, q.handshakes)
        val broken = Portal("http://elsewhere/load.php")
        stalker(broken).watchdog()
        // started and stopped without a network
        Stalker.watch(s2); Stalker.watch(s2); Stalker.watch(null)
    }

    @Test fun watchdogWhileAnythingPlays() {
        val st = stalker(Portal())
        Stalker.watch(st, "tile"); Stalker.watch(st, "rec:1")
        assertTrue(Stalker.watched(st))
        // the tile closes: the recording still plays from the portal
        Stalker.watch(null, "tile")
        assertTrue(Stalker.watched(st))
        Stalker.watch(null, "rec:1")
        assertFalse(Stalker.watched(st))
        // the player alone, then another portal: the first one's keep-alive stops
        val other = stalker(Portal())
        Stalker.watch(st); Stalker.watch(st)
        assertTrue(Stalker.watched(st))
        Stalker.watch(other)
        assertFalse(Stalker.watched(st)); assertTrue(Stalker.watched(other))
        Stalker.watch(null)
        assertFalse(Stalker.watched(other))
    }

    @Test fun aCutAnswerIsNotWrittenTwice() {
        val p = Portal()
        val prog = { id: Int -> """{"id":"$id","start_timestamp":${1796151600 + id * 3600},"stop_timestamp":${1796155200 + id * 3600},"name":"P$id"}""" }
        val whole = """{"js":{"data":{"7":[${(1..3).joinToString(",") { prog(it) }}]}}}"""
        var n = 0
        // the first answer breaks off after two programmes, the next one is whole
        p.answers["itv.get_epg_info"] = { if (n++ == 0) whole.substring(0, whole.indexOf(prog(3)) + 20) else whole }
        val got = ArrayList<String>()
        val sink = object : com.thoxy.teluma.data.Xmltv.Sink {
            override fun channel(ch: String, name: String, src: String) {}
            override fun logo(ch: String, url: String) {}
            override fun add(ch: String, start: Long, stop: Long, title: String, desc: String?, cat: String?, ep: Int) { got += title }
        }
        val ch = Channel(1, 1, "C", null, "G", "stalker://itv?cmd=x", "", null, 0, null, "7", "k1", null)
        val st = stalker(p); st.login()
        val written = com.thoxy.teluma.data.StalkerSync.epg(st, listOf(ch), com.thoxy.teluma.data.Xmltv.State(listOf(ch)), sink, 0, Long.MAX_VALUE / 2, 1_796_151_600_000L, false)
        assertEquals(listOf("P1", "P2"), got)
        assertEquals(2, written)
        // a broken transfer is not a refused token: no new handshake for it
        assertEquals(1, p.handshakes)
        // the cut answer is not asked again within the update
        assertEquals(1, p.log.count { it == "itv.get_epg_info" })
        // a programme given twice (answers that overlap) is written once, archive or not
        p.answers["itv.get_epg_info"] = { """{"js":{"data":{"7":[${prog(1)},${prog(1)},${prog(2)}]}}}""" }
        got.clear()
        com.thoxy.teluma.data.StalkerSync.epg(st, listOf(ch), com.thoxy.teluma.data.Xmltv.State(listOf(ch)), sink, 0, Long.MAX_VALUE / 2, 1_796_151_600_000L, false)
        assertEquals(listOf("P1", "P2"), got)
    }
}
