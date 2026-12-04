package com.thoxy.teluma

import com.thoxy.teluma.data.Catchup
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.M3u
import com.thoxy.teluma.data.Program
import com.thoxy.teluma.data.Xtream
import com.thoxy.teluma.data.Xmltv
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ParserTest {
    @Test fun extinfAttributes() {
        val l = """#EXTINF:-1 tvg-id="tf1.fr" tvg-name="TF1 HD" tvg-logo="http://x/a=b.png" group-title="France, HD" catchup="default" catchup-days=7,TF1 HD"""
        val a = M3u.attributes(l)
        assertEquals("tf1.fr", a["tvg-id"])
        assertEquals("http://x/a=b.png", a["tvg-logo"])
        assertEquals("France, HD", a["group-title"])
        assertEquals("7", a["catchup-days"])
        assertEquals("TF1 HD", M3u.titleOf(l))
    }

    @Test fun titleWithCommaInAttribute() {
        assertEquals("Name, with comma", M3u.titleOf("""#EXTINF:-1 group-title="A, B",Name, with comma"""))
        assertEquals("Plain", M3u.titleOf("#EXTINF:-1,Plain"))
    }

    @Test fun header() {
        assertEquals("http://epg/x.xml.gz", M3u.attributes("""#EXTM3U url-tvg="http://epg/x.xml.gz" refresh="3600"""")["url-tvg"])
    }

    @Test fun urlOptions() {
        assertEquals("http://h/a.ts" to "VLC/3.0", M3u.splitUrl("http://h/a.ts|User-Agent=VLC/3.0&Referer=http://r/"))
        assertEquals("http://h/a.m3u8" to "Mozilla/5.0 (X11)", M3u.splitUrl("http://h/a.m3u8|user-agent=Mozilla%2F5.0%20(X11)"))
        assertEquals("http://h/a.ts" to null, M3u.splitUrl("http://h/a.ts|Referer=http://r/"))
        assertEquals("http://h/a.ts?x=1" to null, M3u.splitUrl("http://h/a.ts?x=1"))
        assertEquals("udp://@239.0.0.1:1234" to null, M3u.splitUrl("udp://@239.0.0.1:1234"))
    }

    @Test fun xmltvTime() {
        assertEquals(1_796_151_600_000L, Xmltv.time("20261201200000 +0100")) // 2026-12-01 19:00:00 UTC
        assertEquals(1_796_151_600_000L, Xmltv.time("20261201190000 +0000"))
        assertEquals(1_796_151_600_000L, Xmltv.time("20261201130000 -0600"))
        assertEquals(1_796_151_600_000L, Xmltv.time("20261201190000"))
        assertEquals(0L, Xmltv.time("bad"))
    }

    @Test fun nameMatching() {
        assertEquals(Xmltv.norm("TF1"), Xmltv.norm("FR: TF1 FHD"))
        assertEquals(Xmltv.norm("Canal+"), Xmltv.norm("canal+ hd"))
    }

    // 2026-12-01 19:00:00 UTC, one hour long, watched two hours after its start
    private val start = 1_796_151_600_000L
    private val prog = Program(start, start + 3_600_000L, "News")
    private val now = start + 7_200_000L

    private fun channel(url: String, catchup: String?, days: Int, src: String? = null, sid: String? = null) =
        Channel(1, 1, "TF1", null, "G", url, "", catchup, days, src, sid, "k", null)

    @Test fun catchupTemplate() {
        assertEquals("?utc=1796151600&lutc=1796158800&d=3600", Catchup.template("?utc={utc}&lutc={lutc}&d={duration}", start, start + 3_600_000L, now))
        assertEquals("a/1796151600-1796155200.m3u8", Catchup.template("a/\${start}-\${end}.m3u8", start, start + 3_600_000L, now))
        assertEquals("2026/12/01/19-00-00", Catchup.template("{Y}/{m}/{d}/{H}-{M}-{S}", start, start + 3_600_000L, now))
        // month and minutes must not be mixed up, the end has its own date
        assertEquals("2026-12-01T19:00:00_2026-12-01T20:00:00", Catchup.template("{utc:Y-m-dTH:M:S}_{utcend:Y-m-dTH:M:S}", start, start + 3_600_000L, now))
        assertEquals("s=20261201190000", Catchup.template("s=\${start:YmdHMS}", start, start + 3_600_000L, now))
    }

    @Test fun catchupUrls() {
        assertNull(Catchup.url(channel("http://h/a.ts", null, 0), prog, now, 0, null))
        assertEquals("http://h/a.ts?utc=1796151600&lutc=1796158800", Catchup.url(channel("http://h/a.ts", "shift", 3), prog, now, 0, null))
        assertEquals("http://h/a.ts?t=1&utc=1796151610&lutc=1796158800", Catchup.url(channel("http://h/a.ts?t=1", "shift", 3), prog, now, 10, null))
        assertEquals("http://h/tf1/index-1796151600-3600.m3u8", Catchup.url(channel("http://h/tf1/index.m3u8", "flussonic", 3), prog, now, 0, null))
        assertEquals("http://h/tf1/timeshift_abs-1796151600.ts", Catchup.url(channel("http://h/tf1/mpegts", "fs", 3), prog, now, 0, null))
        assertEquals("http://h/a.m3u8?from=1796151600", Catchup.url(channel("http://h/a.m3u8", "append", 3, "?from={utc}"), prog, now, 0, null))
        assertEquals("http://arc/1796151600.ts", Catchup.url(channel("http://h/a.ts", "default", 3, "http://arc/{utc}.ts"), prog, now, 0, null))
        assertNull(Catchup.url(channel("http://h/a.ts", "default", 3), prog, now, 0, null))
        val x = Catchup.url(channel("http://h/live/u/p/7.ts", "xc", 3, sid = "7"), prog, now, 0, Xtream("http://h:8080/", "u", "p"))!!
        assertEquals(true, x.startsWith("http://h:8080/timeshift/u/p/60/2026-12-0") && x.endsWith("/7.ts"))
    }
}
