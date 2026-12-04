package com.thoxy.teluma.ui

import com.thoxy.teluma.data.Epg
import com.thoxy.teluma.data.Program

/**
 * The time cursor of the guide grid, kept out of the view so it can be tested:
 * [viewStart] is the time at the left edge of the grid, the focus time picks the programme of the focused row.
 *
 * Teluma's own navigation: Right and Left walk the programmes of a row (future, catch-up past), while
 * a move to another channel (Up / Down, pages, digits) lands on the programme on air, the grid back at now,
 * unless Appearance > TV guide > "keep the time when changing channels" is on.
 */
object GuideTime {
    const val HALF = 1_800_000L
    const val HOUR = 3_600_000L

    fun floor30(t: Long) = t - Math.floorMod(t, HALF)
    fun floorHour(t: Long) = t - Math.floorMod(t, HOUR)

    /** Start of the cell that holds [t] in a row whose programmes are [l] (no guide: one "no information" cell per hour). */
    fun slot(l: List<Program>?, t: Long): Long =
        if (l.isNullOrEmpty()) floorHour(t) else Epg.find(l, t)?.start ?: floorHour(t)

    /**
     * The grid shows now from its left edge and the focus is on the cell airing at [now];
     * [listAt] gives the programmes of the focused row around a moment.
     */
    fun onLive(listAt: (Long) -> List<Program>?, viewStart: Long, focusTime: Long, now: Long) =
        viewStart == floor30(now) && slot(listAt(focusTime), focusTime) == slot(listAt(now), now)

    /** The cursor (viewStart, focusTime) on the live programme. */
    fun live(now: Long) = floor30(now) to now

    /**
     * The cursor after a move to another channel: on its live programme, or with [keepTime] where it was
     * (the focus never left of the grid's edge).
     */
    fun afterRowChange(viewStart: Long, focusTime: Long, now: Long, keepTime: Boolean): Pair<Long, Long> =
        if (keepTime) viewStart to maxOf(focusTime, viewStart) else live(now)

    /**
     * Where now lies against the grid that shows [viewStart] for [span] ms: -1 left of it (the grid shows the future),
     * 1 right of it (the past), 0 on screen.
     */
    fun nowSide(viewStart: Long, span: Long, now: Long) = when {
        now < viewStart -> -1
        now >= viewStart + span -> 1
        else -> 0
    }
}
