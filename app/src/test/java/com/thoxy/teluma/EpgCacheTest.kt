package com.thoxy.teluma

import com.thoxy.teluma.data.Catchup
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Epg
import com.thoxy.teluma.data.Program
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class EpgCacheTest {
    private val h = 3_600_000L
    private val now = 1_796_151_600_000L
    private var loads = 0
    private val tasks = ArrayList<() -> Unit>()

    @Before fun seams() {
        Epg.clear()
        Epg.later = { tasks += it }
        Epg.onDb = { it() }
        Epg.onMain = { it() }
        Epg.load = { _, ids, from, to ->
            loads++
            // one programme an hour across the window asked
            val l = ArrayList<Program>()
            var t = from - from % h
            while (t < to) { l += Program(t, t + h, "P$t"); t += h }
            ids.associateWith { l }
        }
    }

    @After fun reset() { Epg.clear() }

    private fun run() { while (tasks.isNotEmpty()) tasks.removeAt(0)() }

    private fun ch() = Channel(1, 1, "A", null, "G", "http://a", "a.fr", null, 0, null, null, "m:A", null).also { it.pl = 7 }

    @Test fun twoMomentsDoNotEvictEachOther() {
        val c = ch()
        val later = now + 40 * h
        assertNull(Epg.of(c, now)); run()
        assertEquals("P${now}", Epg.now(c, now)?.title)
        // another day while now is loaded: nothing of today is drawn for it
        assertNull(Epg.of(c, later)); run()
        assertEquals(2, loads)
        assertEquals("P${now}", Epg.now(c, now)?.title)
        assertEquals("P${later}", Epg.now(c, later)?.title)
        run()
        assertEquals(2, loads)
    }

    @Test fun twoMomentsAskedTogetherAreBothLoaded() {
        val c = ch()
        Epg.of(c, now); Epg.of(c, now + 40 * h); run()
        assertEquals(2, loads)
        assertEquals("P${now}", Epg.now(c, now)?.title)
        assertEquals("P${now + 40 * h}", Epg.now(c, now + 40 * h)?.title)
        run()
        assertEquals(2, loads)
    }

    @Test fun searchHitsFollowTheChannelsShift() {
        val c = Channel(1, 1, "A", null, "G", "http://h/a.ts", "a.fr", "shift", 7, "http://arc/{utc}.ts", null, "m:A", null).also { it.epgOffset = 60 }
        val plain = Channel(2, 2, "A", null, "G", "http://h/b.ts", "a.fr", null, 0, null, null, "m:B", null)
        val p = Program(now - 4 * h, now - 3 * h, "Film")
        val s = Epg.shifted(p, c)
        assertEquals(p.start + h, s.start); assertEquals(p.stop + h, s.stop)
        assertSame(p, Epg.shifted(p, plain))
        assertTrue(Catchup.urls(c, s, now, 0, null).first().contains("${s.start / 1000}"))
        assertSame(plain, Epg.ownerOf(listOf(c, plain)))
        assertEquals(h, Epg.maxShift(listOf(c, plain)))
    }
}
