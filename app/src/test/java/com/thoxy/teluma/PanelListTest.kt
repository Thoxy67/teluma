package com.thoxy.teluma

import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.PanelList
import com.thoxy.teluma.data.Xtream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** An M3U list put together from the panel's own lists while get.php does not answer: nothing changes key. */
class PanelListTest {
    private fun known(key: String, url: String) = Channel(1, 1, key.substring(2), null, "G", url, "", null, 0, null, null, key, null)
    private fun row(sid: String, name: String) = Xtream.LiveRow(1, name, null, "G", sid, null, null, 0)

    @Test fun channelsKeepTheirKeyAndAddress() {
        val tf1 = known("m:TF1", "http://cdn/u/p/7"); val second = known("m:TF1#2", "http://cdn/u/p/8")
        val l = PanelList.channels(listOf(row("8", "TF1"), row("7", "TF1 HD"), row("9", "TF1"), row("7", "TF1 HD")), listOf(tf1, second)) { "http://h/live/u/p/$it.ts" }
        assertEquals(listOf("m:TF1#2", "m:TF1", "m:TF1#3", "m:TF1 HD"), l.map { it.key })
        assertEquals(listOf("http://cdn/u/p/8", "http://cdn/u/p/7", "http://cdn/u/p/9", "http://cdn/u/p/7"), l.map { it.url })
        assertSame(tf1, l[1].known); assertNull(l[2].known)
    }

    @Test fun aFirstListHasThePanelsAddresses() {
        val l = PanelList.channels(listOf(row("1", "A"), row("2", "A")), emptyList()) { "http://h/live/u/p/$it.ts" }
        assertEquals(listOf("m:A" to "http://h/live/u/p/1.ts", "m:A#2" to "http://h/live/u/p/2.ts"), l.map { it.key to it.url })
    }

    @Test fun filmsAreWrittenAsTheOthers() {
        assertEquals("http://cdn:80/movie/u/p/9.avi", PanelList.film("http://cdn:80/movie/u/p/42.mkv", "9", "avi"))
        assertEquals("http://cdn/movie/u/p/9.mp4", PanelList.film("http://cdn/movie/u/p/42.mkv", "9", ""))
        assertNull(PanelList.film(null, "9", "mkv")); assertNull(PanelList.film("http://h/films/42.mkv", "9", "mkv"))
    }
}
