package com.thoxy.teluma

import com.thoxy.teluma.data.Servers
import com.thoxy.teluma.data.StreamLogin
import com.thoxy.teluma.data.Playlist
import com.thoxy.teluma.feature.link.Slots
import com.thoxy.teluma.feature.link.acctOf
import com.thoxy.teluma.feature.link.hashed
import org.junit.Assert.*
import org.junit.Test

class ServersTest {
    @Test fun originDropsWhatDoesNotMatter() {
        assertEquals("http://a.tv", Servers.origin("HTTP://A.tv:80/live/u/p/1.ts"))
        assertEquals("http://a.tv:8080", Servers.origin("http://a.tv:8080?x=1"))
        assertEquals("https://a.tv", Servers.origin("https://me:pw@a.tv:443/x"))
        assertEquals("https://a.tv:80", Servers.origin("https://a.tv:80/x"))
        assertNull(Servers.origin("rtsp://a.tv/x")); assertNull(Servers.origin("/sdcard/a.m3u")); assertNull(Servers.origin("http:///x"))
    }

    @Test fun onlyTheServerIsSwapped() {
        val m = mapOf("http://a.tv:8080" to "https://b.tv")
        assertEquals("https://b.tv/live/U/P%2F/1.ts?t=1", Servers.swap("http://a.tv:8080/live/U/P%2F/1.ts?t=1", m))
        assertEquals("https://b.tv/1.ts|User-Agent=x", Servers.swap("http://A.tv:8080/1.ts|User-Agent=x", m))
        assertEquals("http://a.tv/1.ts", Servers.swap("http://a.tv/1.ts", m))
        assertEquals("http://c.tv/?u=http://a.tv:8080/", Servers.swap("http://c.tv/?u=http://a.tv:8080/", m))
    }

    @Test fun typedServers() {
        assertEquals(listOf("http://b.tv:8080", "https://c.tv"), Servers.parse("b.tv:8080, https://c.tv/get.php?username=u\n a.tv b.tv:8080", "http://a.tv/x"))
        assertEquals(listOf("https://b.tv"), Servers.parse("b.tv", "https://a.tv"))
        assertTrue(Servers.parse("  ", "http://a.tv").isEmpty())
    }

    @Test fun theFirstThatAnswers() {
        assertEquals("a", Servers.choose(listOf("a", "b")) { true })
        assertEquals("b", Servers.choose(listOf("a", "b", "c")) { it != "a" })
        assertNull(Servers.choose(listOf("a", "b")) { false })
    }

    @Test fun theAccountOfAPlainList() {
        val l = (1..10).map { "http://a.tv:80/live/us%40er/pw/$it.ts" }
        StreamLogin.find(l)!!.let { assertEquals("us@er", it.user); assertEquals("pw", it.pass); assertEquals("http://a.tv:80", it.server) }
        assertNotNull(StreamLogin.find((1..9).map { "http://a.tv/u/p/$it" } + "http://x.org/radio.mp3"))
        // several accounts in one list, public streams, paths that only look alike
        assertNull(StreamLogin.find((1..5).map { "http://a.tv/u/p/$it" } + (1..5).map { "http://a.tv/u2/p/$it" }))
        assertNull(StreamLogin.find((1..5).map { "http://cdn.org/hls/news/chan$it/index.m3u8" }))
        assertNull(StreamLogin.find(emptyList()))
        // a panel's for sure, or a guess its panel has to confirm
        assertTrue(StreamLogin.find((1..9).map { "http://a.tv/live/u/p/$it.ts" })!!.sure); assertTrue(StreamLogin.find((1..9).map { "http://a.tv/u/p/$it.m3u8" })!!.sure)
        assertFalse(StreamLogin.find((1..9).map { "http://a.tv/news/hd/$it" })!!.sure)
    }

    @Test fun aFileAndItsXtreamAccountAreOne() {
        val file = Playlist(1, "f", Playlist.TYPE_M3U, "content://x/list.m3u", "", "", "", "", 0, 0, "")
        val xt = Playlist(2, "x", Playlist.TYPE_XTREAM, "http://a.tv", "u", "p", "", "", 0, 0, "")
        assertNotEquals(acctOf(xt), acctOf(file))
        try {
            Slots.fromStreams = { if (it.id == 1L) hashed("cred|u|p") else null }
            assertEquals(acctOf(xt), acctOf(file))
        } finally { Slots.fromStreams = { null } }
    }
}
