package com.thoxy.teluma

import com.thoxy.teluma.data.Also
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Program
import com.thoxy.teluma.data.Vod
import com.thoxy.teluma.ui.LazyCards
import com.thoxy.teluma.ui.SearchQuery
import com.thoxy.teluma.ui.shownUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class UiLogicTest {
    private val h = 3_600_000L
    private val now = 1_764_720_000_000L

    private fun channel(key: String, pl: Long, days: Int = 0) =
        Channel(1, 1, "One", null, "News", "http://h/1", "one", if (days > 0) "default" else null, days, null, null, key, null).also { it.pl = pl }

    // ---- LazyCards

    @Test fun cardsAreMadeWhenAskedFor() {
        val made = ArrayList<Int>()
        val l = LazyCards(50_000) { made += it; "card $it" }
        assertEquals(50_000, l.size)
        assertTrue(made.isEmpty())
        assertEquals("card 49999", l[49_999])
        assertSame(l[7], l[7])
        assertEquals(listOf(49_999, 7), made)
        assertNull(l.getOrNull(50_000))
    }

    @Test fun onlyTheLastCardsAreKept() {
        val l = LazyCards(1000) { Any() }
        val first = l[0]
        val used = l[1]
        for (i in 2 until 2 + LazyCards.KEPT - 1) { l[i]; assertSame(used, l[1]) }
        assertNotSame(first, l[0])
    }

    // ---- the addresses of the settings rows

    @Test fun addressesWithoutTheirPassword() {
        assertEquals("http://h:8080/get.php?username=bob&password=••••&type=m3u", shownUrl("http://h:8080/get.php?username=bob&password=s3cret&type=m3u"))
        assertEquals("http://bob:••••@h/list.m3u", shownUrl("http://bob:s3cret@h/list.m3u"))
        assertEquals("https://h/guide.xml?TOKEN=••••", shownUrl("https://h/guide.xml?TOKEN=abc"))
        assertEquals("http://h:8080/guide.xml.gz", shownUrl("http://h:8080/guide.xml.gz"))
    }

    // ---- search

    @Test fun pastProgrammesOfTheArchiveOnly() {
        val past = Program(now - 30 * h, now - 29 * h, "p")
        val old = Program(now - 80 * h, now - 79 * h, "o")
        val next = Program(now + h, now + 2 * h, "n")
        val with = channel("a", 1, days = 3); val without = channel("b", 1)
        assertTrue(SearchQuery.shown(next, without, now, pastToo = false))
        assertTrue(SearchQuery.shown(past, with, now, pastToo = false))
        assertFalse(SearchQuery.shown(old, with, now, pastToo = true))
        assertFalse(SearchQuery.shown(past, without, now, pastToo = false))
        assertTrue(SearchQuery.shown(past, without, now, pastToo = true))
        // on air: not in the archive yet
        assertFalse(SearchQuery.archived(Program(now - h, now + h, "live"), with, now))
    }

    @Test fun filmsOfHiddenCategories() {
        fun vod(kind: Int) = Vod(1, kind, "Dune", null, "Adults", null, "1", null, null, null, null, 0, 0)
        assertTrue(SearchQuery.hiddenVod(vod(Vod.MOVIE), setOf("vg0:Adults")))
        assertFalse(SearchQuery.hiddenVod(vod(Vod.SERIES), setOf("vg0:Adults")))
        assertTrue(SearchQuery.hiddenVod(vod(Vod.SERIES), setOf("vg1:Adults")))
        // in another category too, which is shown
        val both = Vod(1, Vod.MOVIE, "Dune", null, "Adults", null, "1", null, null, null, null, 0, 0, listOf("SF"))
        assertFalse(SearchQuery.hiddenVod(both, setOf("vg0:Adults")))
        assertTrue(SearchQuery.hiddenVod(both, setOf("vg0:Adults", "vg0:SF")))
    }

    @Test fun aChannelInSeveralGroups() {
        val c = channel("k", 1).also { it.also = listOf("Sport", "HD") }
        assertEquals(listOf("News", "Sport", "HD"), c.groups)
        assertTrue(c.anyGroup { it == "HD" }); assertTrue(c.anyGroup { it == "News" }); assertFalse(c.anyGroup { it == "UK" })
        // moved by hand: the channel read again is where the playlist has it
        val again = c.fresh()
        c.group = "Mine"; c.also = emptyList(); c.name = "1"
        assertEquals(listOf("News", "Sport", "HD"), again.groups); assertEquals("One", again.name); assertTrue(again.same(c))
        assertEquals(listOf("Mine"), c.groups)
        assertNull(Also.pack(emptyList())); assertEquals(emptyList<String>(), Also.unpack(null))
        assertEquals(listOf("A, B", "C|D"), Also.unpack(Also.pack(listOf("A, B", "C|D"))))
    }

    @Test fun sameChannelOfTheSamePlaylist() {
        val a = channel("k", 1)
        assertTrue(a.same(channel("k", 1)))
        assertFalse(a.same(channel("k", 2)))
        assertFalse(a.same(null))
    }
}
