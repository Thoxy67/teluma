package com.thoxy.teluma

import com.thoxy.teluma.data.Catchup
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Program
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CatchupTest {
    private val start = 1_796_151_600_000L
    private val now = start + 7_200_000L

    @Test fun catchupPlaceholders() {
        val end = start + 3_600_000L
        fun t(s: String) = Catchup.template(s, start, end, now)
        assertEquals("1796158800/1796158800/1796158800/1796158800", t("{timestamp}/\${timestamp}/{now}/\${now}"))
        assertEquals("60/120", t("{duration:60}/\${offset:60}"))
        assertEquals("7200/7200", t("{offset}/\${offset}"))
        assertEquals("3600/3600", t("{duration}/\${duration}"))
        assertEquals("1796151600/1796151600/1796151600", t("{utc}/{start}/\${start}"))
        assertEquals("1796155200/1796155200/1796155200", t("{utcend}/{end}/\${end}"))
        assertEquals("2026-12-01 19:00:00|20:00|21", t("{utc:Y-m-d H:M:S}|{end:H:M}|{lutc:H}"))
        assertEquals("190000-200000", t("\${start:HMS}-\${end:HMS}"))
        assertEquals("2026", t("{timestamp:Y}"))
    }

    @Test fun flussonicRewrites() {
        assertEquals("http://h/ch/video-100-60.m3u8", Catchup.flussonic("http://h/ch/video.m3u8", false, 100, 60))
        assertEquals("http://h/ch/timeshift_abs-100.ts?t=1", Catchup.flussonic("http://h/ch/mpegts?t=1", false, 100, 60))
        assertEquals("http://h/ch/timeshift_abs-100.ts", Catchup.flussonic("http://h/ch/index.m3u8", true, 100, 60))
        assertEquals("http://h/index-100-60.m3u8", Catchup.flussonic("http://h/index.m3u8", false, 100, 60))
        assertEquals("http://h/ch/timeshift_abs-100.ts", Catchup.flussonic("http://h/ch/stream", false, 100, 60))
        // a single path part is the stream itself, not an output name to replace
        assertEquals("http://h/ch1/timeshift_abs-100.ts", Catchup.flussonic("http://h/ch1", false, 100, 60))
        assertEquals("http://h/ch1/timeshift_abs-100.ts?t=1", Catchup.flussonic("http://h/ch1/?t=1", false, 100, 60))
        assertNotNull(Catchup.xcFromUrl("http://h:80/u/p/5", start, 30))
        assertNull(Catchup.xcFromUrl("http://h/a.ts", start, 30))
    }

    private fun ch(url: String, type: String?, src: String? = null) = Channel(1, 1, "A", null, "G", url, "", type, 3, src, null, "k", null)
    private val prog = Program(start, start + 3_600_000L, "P")

    @Test fun autoTriesTheAddressForms() {
        fun urls(u: String, src: String? = null) = Catchup.urls(ch(u, "auto", src), prog, now, 0, null, java.util.TimeZone.getTimeZone("UTC"))
        // an Xtream live address: its timeshift first, utc / lutc last
        assertEquals(listOf("http://h/timeshift/u/p/60/2026-12-01:19-00/7.ts", "http://h/live/u/p/7.ts?utc=1796151600&lutc=1796158800"),
            urls("http://h/live/u/p/7.ts"))
        // a Flussonic address: its archive names, then utc / lutc
        val fs = urls("http://h/tf1/index.m3u8")
        assertEquals("http://h/tf1/index-1796151600-3600.m3u8", fs.first())
        assertTrue("http://h/tf1/archive-1796151600-3600.m3u8" in fs)
        assertTrue("http://h/tf1/timeshift_rel-7200.m3u8" in fs)
        assertEquals("http://h/tf1/index.m3u8?utc=1796151600&lutc=1796158800", fs.last())
        assertEquals("http://h/tf1/timeshift_abs-1796151600.ts", urls("http://h/tf1/mpegts").first())
        // anything else: only utc / lutc
        assertEquals(listOf("http://h/a.ts?utc=1796151600&lutc=1796158800"), urls("http://h/a.ts"))
        // the first one is what url() gives
        assertEquals(urls("http://h/live/u/p/7.ts").first(), Catchup.url(ch("http://h/live/u/p/7.ts", "auto"), prog, now, 0, null, java.util.TimeZone.getTimeZone("UTC")))
    }

    @Test fun appendedQueriesJoinTheAddress() {
        fun one(u: String, src: String) = Catchup.urls(ch(u, "append", src), prog, now, 0, null).single()
        assertEquals("http://h/a.ts?token=1&utc=1796151600", one("http://h/a.ts?token=1", "?utc={utc}"))
        assertEquals("http://h/a.ts?utc=1796151600", one("http://h/a.ts", "&utc={utc}"))
        assertEquals("http://h/a.ts?utc=1796151600", one("http://h/a.ts", "?utc={utc}"))
        assertEquals("http://h/a.ts?token=1&utc=1796151600", one("http://h/a.ts?token=1", "utc={utc}"))
        assertEquals("http://h/a/1796151600.ts", one("http://h/a", "/{utc}.ts"))
    }

    @Test fun autoTellsAddressesApart() {
        fun urls(u: String) = Catchup.urls(ch(u, "auto"), prog, now, 0, null, java.util.TimeZone.getTimeZone("UTC"))
        // three parts, but no stream number: no account in it
        assertEquals(listOf("http://h/fr/news/one.ts?utc=1796151600&lutc=1796158800"), urls("http://h/fr/news/one.ts"))
        // EDEM: utc / lutc only
        assertEquals(listOf("http://x.edem.tv/iptv/TOKEN/123/index.m3u8?utc=1796151600&lutc=1796158800"), urls("http://x.edem.tv/iptv/TOKEN/123/index.m3u8"))
    }

    @Test fun fallbacksPerType() {
        // shift with a source on another host: the source, then the live address's own form
        assertEquals(listOf("http://arc/1796151600.ts", "http://h/a.ts?utc=1796151600&lutc=1796158800"),
            Catchup.urls(ch("http://h/a.ts", "shift", "http://arc/{utc}.ts"), prog, now, 0, null))
        // Flussonic on an address of no known shape: as an output name, then as the stream
        val fs = Catchup.urls(ch("http://h/ch/stream", "flussonic", null), prog, now, 0, null)
        assertEquals("http://h/ch/timeshift_abs-1796151600.ts", fs.first())
        assertTrue("http://h/ch/stream/timeshift_abs-1796151600.ts" in fs)
        assertEquals(fs, fs.distinct())
        // no catch-up, no address
        assertEquals(emptyList<String>(), Catchup.urls(ch("http://h/a.ts", null), prog, now, 0, null))
    }
}

class ArchiveFallbackTest {
    @Test fun nextArchiveWalksTheList() {
        val p = com.thoxy.teluma.player.Playing(com.thoxy.teluma.player.Playing.CATCHUP, "P", "a", base = 60_000, alternates = listOf("b", "c"))
        val b = p.nextArchive()!!
        assertEquals("b" to listOf("c"), b.url to b.alternates)
        assertEquals(60_000L, b.base)
        val c = b.nextArchive()!!
        assertEquals("c", c.url)
        assertNull(c.nextArchive())
        // live never takes this path
        assertNull(com.thoxy.teluma.player.Playing(com.thoxy.teluma.player.Playing.LIVE, "L", "a", alternates = listOf("b")).nextArchive())
    }
}
