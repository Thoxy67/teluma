package com.thoxy.teluma

import com.thoxy.teluma.data.Playlist
import com.thoxy.teluma.data.XtreamDetect
import com.thoxy.teluma.feature.link.Link
import com.thoxy.teluma.player.Playback
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a stream counts against (GATE-05), an M3U of an Xtream account's limit (PROTO-02), what a shared playlist brings (SHARE-01/03). */
class PlaybackSlotTest {
    private fun pl(id: Long, url: String = "http://a.tv") = Playlist(id, "p$id", Playlist.TYPE_M3U, url, "", "", "", "", 0, 0, "")

    @Test fun aFilmCarriesItsPlaylist() {
        val seven = pl(7)
        val active = mapOf(7L to seven)
        // a film served from another host than its playlist: the playlist it came with, not a guess from its address
        assertEquals(seven, Playback.playlistFor(null, 7, active, "http://cdn.elsewhere/f/1.mp4") { null })
        // a channel's own playlist first
        val other = pl(3)
        assertEquals(other, Playback.playlistFor(other, 7, active, "x") { null })
        // nothing carried: the address decides
        assertEquals(seven, Playback.playlistFor(null, null, active, "x") { seven })
        assertNull(Playback.playlistFor(null, 9, active, "x") { null })
    }

    @Test fun anXtreamShapedM3uLearnsItsLimit() {
        assertEquals(1, XtreamDetect.limitOf("""{"user_info":{"auth":1,"max_connections":"1"}}"""))
        assertEquals(3, XtreamDetect.limitOf("""{"user_info":{"auth":"1","max_connections":3}}"""))
        assertNull(XtreamDetect.limitOf("""{"user_info":{"auth":0,"max_connections":"1"}}"""))
        assertNull(XtreamDetect.limitOf("""{"user_info":{"auth":1}}"""))
    }

    @Test fun sharedPlaylistCarriesItsUserAgentAndIsChecked() {
        val l = Link.sharedList("""[
            {"name":"A","type":1,"url":"http://h:8080","user":"u","pass":"p","opts":3,"prefs":{"ua":"X-Player/1","conn_user":2,"evil":"x"}},
            {"name":"B","type":9,"url":"http://h"},
            {"name":"C","type":0,"url":"file:///sdcard/a.m3u"},
            {"name":"D","type":0,"url":"content://x/y"}]""")
        assertEquals(1, l.size)
        assertEquals("X-Player/1", l[0].prefs["ua"])
        assertEquals(2, l[0].prefs["conn_user"])
        assertTrue("evil" !in l[0].prefs)
    }
}

class SharedIdentityTest {
    @org.junit.Test fun sharedPlaylistIdentity() {
        val l = com.thoxy.teluma.feature.link.Link
        org.junit.Assert.assertTrue(l.sameSource(1, "http://Panel.tv:8080/", "u", "p", 0, "http://panel.tv:8080/get.php?username=u&password=p&type=m3u_plus", "", ""))
        org.junit.Assert.assertFalse(l.sameSource(1, "http://panel.tv:8080/", "u", "p", 1, "http://panel.tv:8080/", "v", "p"))
        org.junit.Assert.assertTrue(l.sameSource(0, "http://Lists.example/a.m3u/", "", "", 0, "http://lists.example/a.m3u", "", ""))
        org.junit.Assert.assertFalse(l.sameSource(0, "http://lists.example/a.m3u", "", "", 0, "http://lists.example/b.m3u", "", ""))
    }
}
