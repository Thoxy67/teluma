package com.thoxy.teluma

import com.thoxy.teluma.data.Program
import com.thoxy.teluma.ui.GuideTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GuideTimeTest {
    private val m = 60_000L
    private val h = 3_600_000L
    // a day at 20:10 (UTC), programmes 19:00-20:00, 20:00-21:30, 21:30-22:00, 22:00-23:00
    private val day = 1_764_720_000_000L - Math.floorMod(1_764_720_000_000L, 24 * h)
    private val now = day + 20 * h + 10 * m
    private val list = listOf(
        Program(day + 19 * h, day + 20 * h, "a"), Program(day + 20 * h, day + 21 * h + 30 * m, "live"),
        Program(day + 21 * h + 30 * m, day + 22 * h, "c"), Program(day + 22 * h, day + 23 * h, "d"),
    )
    private val at: (Long) -> List<Program>? = { list }

    @Test fun liveCursor() {
        val (vs, ft) = GuideTime.live(now)
        assertEquals(day + 20 * h, vs)
        assertEquals(now, ft)
        assertTrue(GuideTime.onLive(at, vs, ft, now))
    }

    @Test fun onLiveTellsFutureAndPast() {
        val vs = GuideTime.floor30(now)
        // anywhere in the airing programme counts as live
        assertTrue(GuideTime.onLive(at, vs, day + 21 * h, now))
        // Right x1: the next programme, the grid has followed it
        assertFalse(GuideTime.onLive(at, day + 21 * h + 30 * m, day + 21 * h + 30 * m, now))
        // the airing programme but the grid scrolled away (a long one walked hour by hour)
        assertFalse(GuideTime.onLive(at, vs + 30 * m, day + 21 * h, now))
        // catch-up past
        assertFalse(GuideTime.onLive(at, day + 19 * h, day + 19 * h, now))
        // no guide: hours
        val none: (Long) -> List<Program>? = { emptyList() }
        assertTrue(GuideTime.onLive(none, vs, day + 20 * h + 50 * m, now))
        assertFalse(GuideTime.onLive(none, vs, day + 21 * h, now))
        // still loading (null): hours as well
        assertTrue(GuideTime.onLive({ null }, vs, now, now))
    }

    @Test fun rowChangeLandsOnLive() {
        // Right x3 then Down: back to now on the new row
        val future = GuideTime.afterRowChange(day + 22 * h, day + 22 * h + 5 * m, now, keepTime = false)
        assertEquals(GuideTime.live(now), future)
        // Left x3 (catch-up) then Up: back to now as well
        val past = GuideTime.afterRowChange(day + 17 * h, day + 17 * h, now, keepTime = false)
        assertEquals(GuideTime.live(now), past)
        // the setting "keep the time": unchanged, the focus never left of the grid
        assertEquals(day + 22 * h to day + 22 * h + 5 * m, GuideTime.afterRowChange(day + 22 * h, day + 22 * h + 5 * m, now, keepTime = true))
        assertEquals(day + 22 * h to day + 22 * h, GuideTime.afterRowChange(day + 22 * h, day + 21 * h, now, keepTime = true))
    }

    @Test fun nowSide() {
        val span = 2 * h
        assertEquals(0, GuideTime.nowSide(GuideTime.floor30(now), span, now))
        assertEquals(-1, GuideTime.nowSide(day + 22 * h, span, now))
        assertEquals(1, GuideTime.nowSide(day + 17 * h, span, now))
        assertEquals(1, GuideTime.nowSide(now - span, span, now))
    }

    @Test fun floors() {
        assertEquals(day + 20 * h, GuideTime.floor30(now))
        assertEquals(day + 20 * h + 30 * m, GuideTime.floor30(day + 20 * h + 59 * m))
        assertEquals(day + 20 * h, GuideTime.floorHour(day + 20 * h + 59 * m))
        assertEquals(day + 20 * h, GuideTime.slot(list, now))
        assertEquals(day + 23 * h, GuideTime.slot(list, day + 23 * h + 10 * m))
    }
}
