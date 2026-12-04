package com.thoxy.teluma

import com.thoxy.teluma.data.Catchup
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Drm
import com.thoxy.teluma.data.M3u
import com.thoxy.teluma.data.Program
import com.thoxy.teluma.data.StreamOpts
import com.thoxy.teluma.data.Vod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class M3uTest {
    private class Collect : M3u.Sink {
        val all = ArrayList<M3u.Entry>()
        override fun add(e: M3u.Entry) { all += e }
    }

    private class Parsed(val res: M3u.Result, val all: List<M3u.Entry>) {
        val live get() = all.filter { it.kind == M3u.Entry.LIVE }
        fun named(n: String) = all.firstOrNull { it.name == n } ?: throw AssertionError("no entry named '$n' in ${all.map { it.name }}")
    }

    private fun fixture(name: String, base: String? = null, plName: String? = null): Parsed {
        val c = Collect()
        val r = javaClass.getResourceAsStream("/m3u/$name")!!.use { M3u.parse(it, c, base, plName) }
        return Parsed(r, c.all)
    }

    private fun text(s: String, base: String? = null): Parsed {
        val c = Collect()
        return Parsed(M3u.parse(ByteArrayInputStream(s.toByteArray()), c, base), c.all)
    }

    // ---- 1. header

    @Test fun headerAttributes() {
        val p = fixture("header.m3u")
        assertEquals("http://epg.one/a.xml.gz,http://epg.two/b.xml,http://epg.three/c.xml,http://epg.four/d.xml", p.res.epgUrl)
        val one = p.named("Inherits everything")
        assertEquals(-90, one.opts?.shiftMin)
        assertEquals("append", one.catchup)
        assertEquals("?archive={utc}", one.catchupSrc)
        assertEquals(4, one.catchupDays)
        val two = p.named("Own values")
        assertEquals(120, two.opts?.shiftMin)
        assertEquals("shift", two.catchup)
        assertEquals(7, two.catchupDays)
        // a second #EXTM3U adds EPG addresses and keeps the defaults
        assertEquals("append", p.named("After a second header").catchup)
        assertEquals(3, p.res.channels)
    }

    @Test fun shiftHours() {
        assertEquals(60, M3u.shiftMinutes("+1"))
        assertEquals(-150, M3u.shiftMinutes("-2.5"))
        assertEquals(90, M3u.shiftMinutes("1,5"))
        assertNull(M3u.shiftMinutes("x"))
    }

    // ---- 2. #EXTINF

    @Test fun extinfVariants() {
        val p = fixture("extinf.m3u")
        val tf1 = p.named("TF1 HD")
        assertEquals("tf1.fr", tf1.tvgId); assertEquals("http://x/a=b.png", tf1.logo); assertEquals("France, HD", tf1.group); assertEquals(5, tf1.num)
        assertEquals(-1.0, tf1.duration, 0.0)
        val sq = p.named("Single quotes")
        assertEquals("single.q", sq.tvgId); assertEquals("Single, quoted", sq.group); assertEquals("http://x/unq.png", sq.logo); assertEquals(0.0, sq.duration, 0.0)
        val sp = p.named("Spaces around equals")
        assertEquals("spaced", sp.tvgId); assertEquals("Spaced", sp.group); assertEquals(3600.0, sp.duration, 0.0)
        val uq = p.named("Unquoted, with, commas")
        assertEquals("unquoted", uq.tvgId); assertEquals(12, uq.num); assertEquals("News", uq.group)
        val dup = p.named("Duplicates")
        assertEquals("http://x/second.png", dup.logo); assertEquals("first", dup.tvgId)
        val empty = p.named("Empty values")
        assertEquals("empty", empty.tvgId); assertNull(empty.tvgName); assertEquals("—", empty.group); assertNull(empty.logo)
        assertEquals("http://h/noname.ts", p.named("Fallback Name").url)
        assertEquals("http://h/noname2.ts", p.named("Fallback Two").url)
        val radio = p.named("Radio One")
        assertEquals(M3u.Entry.LIVE, radio.kind); assertTrue(radio.radio); assertEquals(7, radio.num)
        assertEquals("http://x/logo-attr.png", radio.logo); assertEquals("French", radio.language); assertEquals("FR", radio.country)
        assertTrue(p.named("Locked by code").locked)
        assertTrue(p.named("Censored").locked)
        assertFalse(p.named("Not locked").locked)
        assertEquals(listOf("m:Locked by code", "m:Censored"), p.res.locked)
        val after = p.named("Attributes after the comma")
        assertEquals("after.comma", after.tvgId); assertEquals("Broken writer", after.group)
        // a second channel of the same name gets its own key
        assertEquals(listOf("m:TF1 HD", "m:TF1 HD#2"), p.all.filter { it.name == "TF1 HD" }.map { it.key })
        // an #EXTINF without address is dropped, the next one is complete
        assertTrue(p.all.none { it.tvgId == "orphan" })
        assertEquals("http://h/next.ts", p.named("Next one").url)
        val ua = p.named("Attribute headers").opts!!
        assertEquals("AttrUA/1.0", ua.userAgent); assertEquals("http://ref.attr/", ua.header("Referer"))
        val ua2 = p.named("Attribute headers two").opts!!
        assertEquals("HttpAttrUA", ua2.userAgent); assertEquals("http://ref2/", ua2.header("referer"))
        assertEquals(17, p.res.channels)
        assertEquals(0, p.res.vods)
    }

    @Test fun extinfLine() {
        val x = M3u.extinf("""#EXTINF:-1 tvg-name="A, B" group-title='C',Name, with, commas""")
        assertEquals("Name, with, commas", x.title)
        assertEquals("A, B", x.attrs["tvg-name"])
        assertEquals("C", x.attrs["group-title"])
        assertEquals(125.5, M3u.extinf("#EXTINF:125.5,Film").duration, 0.0)
        assertEquals("", M3u.extinf("#EXTINF:-1 tvg-id=\"x\"").title)
        // unclosed quote: up to the next comma
        assertEquals("x", M3u.extinf("#EXTINF:-1 tvg-id=\"x,Name").attrs["tvg-id"])
        assertEquals("Name", M3u.extinf("#EXTINF:-1 tvg-id=\"x,Name").title)
    }

    // ---- 3. directives

    @Test fun directives() {
        val p = fixture("directives.m3u")
        assertEquals("Ignored when EXTGRP? no: attribute wins", p.named("Group attribute wins").group)
        assertEquals("Directive group", p.named("Group from EXTGRP").group)
        val vlc = p.named("VLC options").opts!!
        assertEquals("VLC/3.0.20 LibVLC/3.0.20", vlc.userAgent)
        assertEquals("http://vlc.ref/", vlc.header("Referer"))
        assertEquals("http://vlc.origin", vlc.header("Origin"))
        assertEquals(3, vlc.headers.size)
        val http = p.named("EXTHTTP headers").opts!!
        assertEquals("sid=abc; lang=fr", http.header("Cookie"))
        assertEquals("HttpUA/2", http.userAgent)
        assertEquals("1, 2", http.header("X-Custom"))
        assertNull(p.named("Nothing carried over").opts)
    }

    @Test fun kodiDrm() {
        val p = fixture("directives.m3u")
        val wv = p.named("Widevine").opts!!
        assertEquals("mpd", wv.manifest)
        assertTrue(wv.isDash("http://h/x"))
        assertEquals(Drm.WIDEVINE, wv.drm!!.scheme)
        assertEquals("https://lic.example/wv?id=1", wv.drm!!.licenseUrl)
        assertEquals("application/octet-stream", wv.drm!!.headers["Content-Type"])
        assertEquals("LicUA/1", wv.drm!!.headers["User-Agent"])
        val keys = mapOf("0123456789abcdef0123456789abcdef" to "fedcba9876543210fedcba9876543210")
        for (n in listOf("ClearKey hex (props before EXTINF)", "ClearKey JSON", "ClearKey simple JSON", "DRM legacy")) {
            val d = p.named(n).opts!!.drm!!
            assertEquals(n, Drm.CLEARKEY, d.scheme)
            assertEquals(n, keys, d.keys)
        }
        val server = p.named("ClearKey server").opts!!.drm!!
        assertEquals(Drm.CLEARKEY, server.scheme); assertEquals("https://ck.example/license", server.licenseUrl); assertTrue(server.keys.isEmpty())
        val lw = p.named("DRM legacy widevine").opts!!.drm!!
        assertEquals(Drm.WIDEVINE, lw.scheme); assertEquals("https://lic.example/legacy", lw.licenseUrl); assertEquals("Bearer x", lw.headers["Authorization"])
        val cfg = p.named("DRM config").opts!!.drm!!
        assertEquals(Drm.WIDEVINE, cfg.scheme); assertEquals("https://lic.example/new", cfg.licenseUrl); assertEquals("t1", cfg.headers["X-Token"])
        val sh = p.named("Stream headers").opts!!
        assertEquals("KodiUA/1", sh.userAgent); assertEquals("http://kodi.ref/", sh.header("Referer")); assertNull(sh.drm)
    }

    @Test fun clearKeyLicense() {
        val d = Drm.of("clearkey", "0123456789abcdef0123456789abcdef:fedcba9876543210fedcba9876543210")!!
        assertEquals("""{"keys":[{"kty":"oct","kid":"ASNFZ4mrze8BI0VniavN7w","k":"_ty6mHZUMhD-3LqYdlQyEA"}],"type":"temporary"}""", d.clearKeyJson())
        // UUID-style ids, several pairs
        val two = Drm.of(null, "01234567-89ab-cdef-0123-456789abcdef:fedcba9876543210fedcba9876543210,11111111111111111111111111111111:22222222222222222222222222222222")!!
        assertEquals(2, two.keys.size)
        assertEquals(Drm.CLEARKEY, two.scheme)
        assertNull(Drm.of(null, "not a key"))
        assertNull(Drm.of("com.apple.fps", "x"))
        // a key that is not 16 bytes is left out rather than failing later
        assertTrue(Drm.of("clearkey", "0123:4567")!!.keys.isEmpty())
    }

    @Test fun optsStorage() {
        assertNull(StreamOpts().encode())
        assertEquals("VLC/3", StreamOpts(mapOf("User-Agent" to "VLC/3")).encode())
        assertEquals("VLC/3", StreamOpts.decode("VLC/3")!!.userAgent)
        val o = StreamOpts(linkedMapOf("User-Agent" to "UA", "Cookie" to "a=\"1\""), Drm(Drm.WIDEVINE, "https://l", emptyMap(), mapOf("X" to "y")), "mpd", -60)
        val back = StreamOpts.decode(o.encode())!!
        assertEquals(o.headers, back.headers)
        assertEquals("https://l", back.drm!!.licenseUrl); assertEquals(mapOf("X" to "y"), back.drm!!.headers)
        assertEquals("mpd", back.manifest); assertEquals(-60, back.shiftMin)
        assertEquals(mapOf("Cookie" to "a=\"1\""), back.extraHeaders)
        val ck = StreamOpts(drm = Drm(Drm.CLEARKEY, null, mapOf("aa" to "bb"), emptyMap()))
        assertEquals(mapOf("aa" to "bb"), StreamOpts.decode(ck.encode())!!.drm!!.keys)
        assertNull(StreamOpts.decode("{broken"))
        // the channel reads the column either way
        val c = Channel(1, 1, "A", null, "G", "http://h", "", null, 0, null, null, "k", o.encode())
        assertEquals("UA", c.ua); assertEquals(-60, c.opts!!.shiftMin)
        assertEquals("Old/1", Channel(1, 1, "A", null, "G", "http://h", "", null, 0, null, null, "k", "Old/1").ua)
    }

    // ---- 4. url|headers

    @Test fun pipeHeaders() {
        val p = fixture("pipe.m3u")
        val a = p.named("Pipe all")
        assertEquals("http://h/a.ts", a.url)
        assertEquals("Mozilla/5.0 (X11)", a.opts!!.userAgent)
        assertEquals("http://ref/", a.opts!!.header("Referer"))
        assertEquals("a=1; b=2", a.opts!!.header("Cookie"))
        assertEquals("http://origin", a.opts!!.header("Origin"))
        val b = p.named("Pipe lowercase and bars")
        assertEquals("http://h/b.m3u8?token=1", b.url); assertEquals("Plain UA 1.0", b.opts!!.userAgent); assertEquals("http://r2/", b.opts!!.header("Referer"))
        assertEquals("1.2.3.4", p.named("Pipe custom header").opts!!.header("X-Forwarded-For"))
        assertEquals("FromPipe", p.named("Pipe overrides VLC").opts!!.userAgent)
        val e = p.named("Trailing bar")
        assertEquals("http://h/e.ts", e.url); assertNull(e.opts)
    }

    @Test fun splitAndJoin() {
        assertEquals("http://h/a.ts" to "VLC/3.0", M3u.splitUrl("http://h/a.ts|User-Agent=VLC/3.0&Referer=http://r/"))
        assertEquals("http://h/a.ts?x=1" to null, M3u.splitUrl("http://h/a.ts?x=1"))
        val h = linkedMapOf("User-Agent" to "Mozilla/5.0 (X11; a+b)", "Cookie" to "k=v&w=1")
        val joined = M3u.withHeaders("http://h/m.mp4", h)
        assertEquals("http://h/m.mp4" to h, M3u.splitHeaders(joined))
        // a bar followed by something else stays part of the address
        assertEquals("http://h/a|b" to emptyMap<String, String>(), M3u.splitHeaders("http://h/a|b"))
        assertEquals("a+b c", M3u.unescape("a+b%20c"))
        assertEquals("100%", M3u.unescape("100%"))
    }

    @Test fun vodKeepsHeadersInAddress() {
        val p = text("#EXTM3U\n#EXTINF:-1 group-title=\"F\",Film\n#EXTVLCOPT:http-user-agent=VodUA/1\nhttp://h/movie/u/p/1.mkv|Referer=http://r/\n")
        val f = p.named("Film")
        assertEquals(Vod.MOVIE, f.kind)
        val (u, h) = M3u.splitHeaders(f.url)
        assertEquals("http://h/movie/u/p/1.mkv", u)
        assertEquals(mapOf("User-Agent" to "VodUA/1", "Referer" to "http://r/"), h)
    }

    // ---- 5. M3U Plus

    @Test fun m3uPlus() {
        val p = fixture("plus.m3u")
        assertEquals(listOf("UK: News", "FR: Sport", "Live S01E01 Channel"), p.live.map { it.name })
        assertEquals(3, p.res.channels); assertEquals(7, p.res.vods)
        val m = p.named("The Movie (2019)")
        assertEquals(Vod.MOVIE, m.kind); assertEquals("2019", m.year); assertEquals("VOD | Action", m.group); assertEquals("http://x/m.jpg", m.logo)
        assertEquals(Vod.MOVIE, p.named("Another Film").kind)
        assertEquals(Vod.MOVIE, p.named("Typed movie").kind)
        val e2 = p.named("Great Show S01 E02")
        assertEquals(Vod.EPISODE, e2.kind); assertEquals("Great Show", e2.series); assertEquals(1, e2.season); assertEquals(2, e2.episode)
        val e3 = p.named("Great Show S01E03")
        assertEquals("Great Show", e3.series); assertEquals(3, e3.episode)
        val c = p.named("Cartoon - S02.E10")
        assertEquals("Cartoon", c.series); assertEquals(2, c.season); assertEquals(10, c.episode)
        val h = p.named("Home video s1e1")
        assertEquals(Vod.EPISODE, h.kind); assertEquals("Home video", h.series)
    }

    // ---- 6. robustness

    @Test fun bomAndCrlf() {
        val p = fixture("crlf_bom.m3u")
        assertEquals("http://epg/x.xml", p.res.epgUrl)
        assertEquals(listOf("Café One", "Two"), p.all.map { it.name })
        assertEquals(listOf("http://h/1.ts", "http://h/2.ts"), p.all.map { it.url })
        assertFalse(p.res.latin1)
        assertEquals(listOf("One", "Two"), fixture("cr.m3u").all.map { it.name })
    }

    @Test fun windows1252() {
        val p = fixture("latin1.m3u")
        assertTrue(p.res.latin1)
        assertEquals("Télé Été – €", p.all.single().name)
        assertEquals("Français", p.all.single().group)
    }

    @Test fun utf16() {
        assertEquals("Россия 1", fixture("utf16.m3u").all.single().name)
    }

    @Test fun bareList() {
        val p = fixture("bare.m3u")
        assertEquals(listOf("channel one", "two", "239.0.0.1", "h", "four"), p.all.map { it.name })
        assertEquals("rtmp://h/live/two", p.all[1].url)
        assertTrue(p.all.all { it.kind == M3u.Entry.LIVE && it.group == "—" })
    }

    @Test fun relativeAddresses() {
        val p = fixture("relative.m3u", "http://srv/lists/main.m3u?u=1")
        assertEquals(listOf("http://srv/lists/one.ts", "http://srv/lists/streams/two.m3u8", "http://srv/abs/three.ts", "http://srv/up/four.ts",
            "http://cdn.example/five.ts", "https://other/six.ts"), p.all.map { it.url })
        assertEquals("http://srv/lists/logos/one.png", p.named("Relative file").logo)
        val f = fixture("relative.m3u", "/storage/emulated/0/lists/main.m3u")
        assertEquals("/storage/emulated/0/lists/one.ts", f.all[0].url)
        assertEquals("/abs/three.ts", f.all[2].url)
        // a document picked with the system picker has no folder to resolve against
        assertEquals("one.ts", fixture("relative.m3u", "content://com.android.providers/document/12").all[0].url)
        assertEquals("file:/sd/lists/one.ts", M3u.resolve("one.ts", "file:///sd/lists/a.m3u"))
    }

    @Test fun hlsGivenAsPlaylist() {
        val m = fixture("hls_master.m3u8", "http://cdn/live/master.m3u8", "My stream")
        assertTrue(m.res.hls)
        assertEquals(1, m.all.size)
        assertEquals("My stream", m.all[0].name); assertEquals("http://cdn/live/master.m3u8", m.all[0].url)
        val media = fixture("hls_media.m3u8", "http://cdn/live/chunks.m3u8")
        assertTrue(media.res.hls)
        assertEquals(listOf("chunks"), media.all.map { it.name })
        // an IPTV list whose address ends in .m3u8 stays a list
        assertFalse(fixture("plus.m3u", "http://srv/get.m3u8").res.hls)
    }

    // ---- 7. catch-up

    private val start = 1_796_151_600_000L
    private val prog = Program(start, start + 3_600_000L, "News")
    private val now = start + 7_200_000L

    private fun ch(e: M3u.Entry) = Channel(1, e.num, e.name, e.logo, e.group, e.url, e.tvgId ?: "", e.catchup, e.catchupDays, e.catchupSrc, null, e.key, e.opts?.encode())

    @Test fun catchupFromPlaylist() {
        val p = fixture("catchup.m3u")
        fun url(n: String) = Catchup.url(ch(p.named(n)), prog, now, 0, null)
        assertEquals("http://arc/1796151600-1796155200.ts", url("Default"))
        // a type without days: a week of archive
        assertEquals(7, p.named("Append").catchupDays)
        assertEquals("http://h/append.m3u8?from=1796151600&dur=3600", url("Append"))
        assertEquals("http://h/shift.ts?utc=1796151600&lutc=1796158800", url("Shift"))
        assertEquals("http://fs/ch/index-1796151600-3600.m3u8?token=x", url("Flussonic HLS"))
        assertEquals("http://fs/ch/timeshift_abs_mono-1796151600.ts", url("Flussonic TS"))
        val local = SimpleDateFormat("yyyy-MM-dd:HH-mm", Locale.US).format(Date(start))
        assertEquals("http://xc:8080/timeshift/u/p/60/$local/77.ts", url("XC"))
        assertEquals("http://vod/20261201190000.mp4", url("Vod"))
        assertEquals("auto" to 6, p.named("Timeshift attribute").let { it.catchup to it.catchupDays })
        assertEquals("auto" to 3, p.named("Tvg rec").let { it.catchup to it.catchupDays })
        assertNull(p.named("Off").catchup)
        assertNull(url("Off"))
    }

    // ---- big lists

    @Test fun bigListBenchmark() {
        val n = 200_000
        val f = java.io.File.createTempFile("big", ".m3u")
        try {
            f.bufferedWriter().use { w ->
                w.write("#EXTM3U url-tvg=\"http://epg/big.xml.gz\"\n")
                for (i in 0 until n) {
                    val g = i % 400
                    when (i % 10) {
                        8 -> w.write("#EXTINF:-1 tvg-name=\"Movie $i (2020)\" tvg-logo=\"http://img.example/m/$i.jpg\" group-title=\"VOD | Group $g\",Movie $i (2020)\nhttp://srv.example:8080/movie/user/pass/$i.mkv\n")
                        9 -> w.write("#EXTINF:-1 tvg-name=\"Show $g S0${i % 9 + 1} E${i % 30 + 1}\" group-title=\"Series | Group $g\",Show $g S0${i % 9 + 1} E${i % 30 + 1}\nhttp://srv.example:8080/series/user/pass/$i.mp4\n")
                        else -> w.write("#EXTINF:-1 tvg-id=\"channel$i.example\" tvg-name=\"Channel $i HD\" tvg-logo=\"http://img.example/logos/$i.png\" group-title=\"Group $g\" catchup=\"default\" catchup-days=\"3\" catchup-source=\"http://srv.example/arc/$i?s={utc}\",Channel $i HD\nhttp://srv.example:8080/live/user/pass/$i.ts\n")
                    }
                }
            }
            val rt = Runtime.getRuntime()
            val counter = object : M3u.Sink {
                var live = 0; var vod = 0
                /** heap in use by the parser near the end of the list, garbage collected */
                var liveSet = 0L
                override fun add(e: M3u.Entry) {
                    if (e.kind == M3u.Entry.LIVE) live++ else vod++
                    if (live + vod == n - 1) { System.gc(); liveSet = rt.totalMemory() - rt.freeMemory() }
                }
            }
            System.gc(); Thread.sleep(100)
            val before = rt.totalMemory() - rt.freeMemory()
            val peak = java.util.concurrent.atomic.AtomicLong(before)
            val running = java.util.concurrent.atomic.AtomicBoolean(true)
            val sampler = Thread { while (running.get()) { peak.accumulateAndGet(rt.totalMemory() - rt.freeMemory(), ::maxOf); Thread.sleep(2) } }.apply { isDaemon = true; start() }
            val t0 = System.nanoTime()
            val r = f.inputStream().use { M3u.parse(it, counter, "http://srv.example/get.php") }
            val ms = (System.nanoTime() - t0) / 1_000_000
            running.set(false); sampler.join()

            assertEquals(n / 10 * 8, r.channels)
            assertEquals(n / 10 * 2, r.vods)
            assertEquals(r.channels, counter.live)
            println("M3U benchmark: ${f.length() / 1024} KiB, $n entries in $ms ms, heap peak +${(peak.get() - before) / (1 shl 20)} MiB (garbage included), in use at entry ${n - 1} after GC +${(counter.liveSet - before) / 1024} KiB, max heap ${rt.maxMemory() / (1 shl 20)} MiB")
            assertTrue("too slow: $ms ms", ms < 20_000)
        } finally { f.delete() }
    }
}
