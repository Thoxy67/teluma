package com.thoxy.teluma

import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.LiveFallback
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class LiveFallbackTest {
    @Test fun otherFormat() {
        assertEquals("http://h:8080/live/u/p/12.m3u8", LiveFallback.otherFormat("http://h:8080/live/u/p/12.ts"))
        assertEquals("http://h:8080/live/u/p/12.ts", LiveFallback.otherFormat("http://h:8080/live/u/p/12.m3u8"))
        assertEquals("https://h/sub/live/u%23x/p%2F1/12.m3u8?token=a", LiveFallback.otherFormat("https://h/sub/live/u%23x/p%2F1/12.ts?token=a"))
        assertEquals("http://h/live/u/p/12.ts", LiveFallback.otherFormat("http://h/live/u/p/12.M3U8"))
        // what the account allows
        assertEquals("http://h/live/u/p/1.m3u8", LiveFallback.otherFormat("http://h/live/u/p/1.ts", listOf("m3u8", "ts")))
        assertEquals("http://h/live/u/p/1.m3u8", LiveFallback.otherFormat("http://h/live/u/p/1.ts", listOf("hls")))
        assertNull(LiveFallback.otherFormat("http://h/live/u/p/1.ts", listOf("ts")))
        assertNull(LiveFallback.otherFormat("http://h/live/u/p/1.m3u8", listOf("m3u8")))
        // not an Xtream live address
        assertNull(LiveFallback.otherFormat("http://h/movie/u/p/1.mp4"))
        assertNull(LiveFallback.otherFormat("http://h/u/p/1"))
        assertNull(LiveFallback.otherFormat("http://h/hls/stream/index.m3u8"))
        assertNull(LiveFallback.otherFormat("rtmp://h/live/stream"))
        assertNull(LiveFallback.otherFormat("stalker://itv?cmd=x"))
    }

    @Test fun formats() {
        assertEquals("ts", LiveFallback.xtreamFormat("http://h/live/u/p/1.ts"))
        assertEquals("m3u8", LiveFallback.xtreamFormat("http://h/live/u/p/1.m3u8?x=1"))
        assertNull(LiveFallback.xtreamFormat("http://h/movie/u/p/1.mkv"))
        assertEquals("http://h/live/u/p/1.m3u8", LiveFallback.withFormat("http://h/live/u/p/1.ts", "m3u8"))
        assertEquals("http://other/stream.ts", LiveFallback.withFormat("http://other/stream.ts", "m3u8"))
    }

    private var ids = 0L
    private fun ch(name: String, pl: Long, epg: String = "", url: String = "http://h$pl/${ids + 1}.ts") =
        Channel(++ids, 1, name, null, "g", url, epg, null, 0, null, null, "k$ids", null).also { it.pl = pl }

    @Test fun sameChannelByGuideId() {
        val c = ch("FR| TF1 FHD", 1, epg = "tf1.fr")
        val a = ch("TF1 Backup", 2, epg = "")
        val b = ch("Une autre", 2, epg = "TF1.fr")
        assertSame(b, LiveFallback.sameChannel(c, listOf(a, b)))
    }

    @Test fun anIdGivenToEverythingSaysNothing() {
        val c = ch("Cooking One", 1, epg = "generic.xx")
        val l = listOf(ch("Racing World", 2, epg = "generic.xx"), ch("Kids Planet", 2, epg = "generic.xx"), ch("Cooking One HD", 2, epg = "generic.xx"))
        assertSame(l[2], LiveFallback.sameChannel(c, l))
        assertNull(LiveFallback.sameChannel(c, l.take(2)))
        assertEquals(listOf(l[2]), LiveFallback.sources(c, listOf(c) + l))
    }

    @Test fun anotherNumberIsAnotherChannel() {
        val c = ch("Arena Live 3", 1, epg = "arena3.xx")
        val four = ch("Arena Live 4 HD", 2, epg = "arena3.xx"); val three = ch("Arena 3 FHD (50 FPS)", 2, epg = "arena3.xx")
        assertSame(three, LiveFallback.sameChannel(c, listOf(four, three)))
        assertNull(LiveFallback.sameChannel(c, listOf(four)))
    }

    @Test fun sameChannelByName() {
        val c = ch("FR| TF1 FHD", 1)
        val own = ch("TF1 HD", 1)              // same playlist: not a fallback
        val tf1s = ch("TF1 Séries Films", 2)
        val tf1 = ch("TF1 HD", 2)
        assertSame(tf1, LiveFallback.sameChannel(c, listOf(own, tf1s, tf1)))
        // Canal+ is not Canal
        assertNull(LiveFallback.sameChannel(ch("Canal+ HD", 1), listOf(ch("Canal", 2), ch("Canal+ Sport", 2))))
        assertSame(null, LiveFallback.sameChannel(ch("E4", 1), listOf(ch("E4 +1", 2))))
        // first playlist in the order given wins
        val x = ch("M6", 3); val y = ch("M6 HD", 2)
        assertSame(x, LiveFallback.sameChannel(ch("FR: M6", 1), listOf(x, y)))
    }

    @Test fun noCandidate() {
        val c = ch("TF1", 1, url = "http://same/1.ts")
        assertNull(LiveFallback.sameChannel(c, emptyList()))
        // the same address in another playlist is the same failing stream
        assertNull(LiveFallback.sameChannel(c, listOf(ch("TF1", 2, url = "http://same/1.ts"))))
        // a different guide id does not block the name match
        assertSame(null, LiveFallback.sameChannel(ch("TF1", 1, epg = "a"), listOf(ch("France 2", 2, epg = "b"))))
        // too short to tell
        assertNull(LiveFallback.sameChannel(ch("1", 1), listOf(ch("1", 2))))
    }
}
