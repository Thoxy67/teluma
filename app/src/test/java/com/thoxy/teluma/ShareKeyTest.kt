package com.thoxy.teluma

import com.thoxy.teluma.data.Playlist
import com.thoxy.teluma.feature.link.ShareKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** What names a film to the other devices holds no sign-in, and is found again by a device with the same account. */
class ShareKeyTest {
    private fun pl(type: Int, url: String, user: String = "", pass: String = "") = Playlist(1, "p", type, url, user, pass, "", "", 0, 0, "")
    private val xtream = pl(Playlist.TYPE_XTREAM, "http://tv.example:8080", "anna", "s3cret/é")
    private val own = "e:http://tv.example:8080/series/anna/s3cret%2F%C3%A9/123.mkv"

    @Test fun anEpisodeGoesWithoutTheSignIn() {
        val k = ShareKey.hide(own)
        assertEquals("e:#series/123.mkv", k)
        assertEquals(own, ShareKey.open(k, xtream))
        // the same account given as an M3U link
        assertEquals("e:http://tv.example/series/anna/pw/123.mkv", ShareKey.open(k, pl(Playlist.TYPE_M3U, "http://tv.example/get.php?username=anna&password=pw&type=m3u_plus")))
        assertNull(ShareKey.open(k, null))
    }

    @Test fun nothingOfAnAddressIsLeft() {
        for (a in listOf("v:http://h.example/get/film.mp4?token=s3cret", "e:https://anna:s3cret@h.example/x/y/z/ep.mkv", "http://h.example/movie/anna/s3cret/9.mp4?x=s3cret",
            "v:rtsp://anna:s3cret@h.example/a", "u:http://h.example/anna/s3cret/1", own)) {
            val k = ShareKey.hide(a)
            for (bad in listOf("anna", "s3cret", "example", "://")) assertFalse("$a -> $k", bad in k)
            assertEquals("hidden once is hidden", k, ShareKey.hide(k))
        }
        assertEquals("a film", ShareKey.title("a film"))
        assertFalse("s3cret" in ShareKey.title("http://h.example/anna/s3cret/1.ts?p=s3cret"))
    }

    @Test fun otherKeysAreAsTheyWere() {
        for (k in listOf("v:123", "m:TF1#2", "u:-1829", "4521")) { assertEquals(k, ShareKey.hide(k)); assertEquals(k, ShareKey.open(k, xtream)) }
        assertNull(ShareKey.open(ShareKey.hide("v:http://h.example/a.mp4"), xtream))
    }
}
