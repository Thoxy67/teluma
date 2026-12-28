package com.thoxy.teluma.ui

import com.thoxy.teluma.R
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Epg
import com.thoxy.teluma.data.Group
import com.thoxy.teluma.data.Program
import com.thoxy.teluma.util.Time

/**
 * "Go back to…" (Teluma addition): the archive of a channel by the clock, for the channels that have one and no guide,
 * or when the hour is known and not the programme.
 */
object GoBack {
    /** minutes ago offered first, then whole days */
    internal val STEPS = listOf(15, 30, 60, 120, 180, 360, 720)
    private const val PART = 2 * 3_600_000L

    /** the part of an archive without a guide that starts at [at], to the minute */
    fun blank(name: String, at: Long): Program = (at / 60_000 * 60_000).let { Program(it, it + PART, name + "  " + Time.hm(it)) }
}

internal fun MainActivity.watchAt(c: Channel, g: Group?, at: Long) {
    val p = Epg.of(c, at)?.let { Epg.find(it, at) }
    val ok = if (p != null) playCatchup(c, p, g, (at - p.start).coerceAtLeast(0)) else playCatchup(c, GoBack.blank(c.name, at), g)
    if (!ok) toast(getString(R.string.g_no_catchup)) else if (top?.isPlayer != true) push(player())
}

internal fun MainActivity.goBackPanel(c: Channel, g: Group?) {
    val now = System.currentTimeMillis()
    fun open(title: String, l: List<MenuItem>) = SidePanel(this, title, l).show()
    val oldest = now - c.catchupDays.coerceAtLeast(1) * 86_400_000L
    fun hours(day: Long) = open(Time.day(day), (0..23).map { java.util.Calendar.getInstance().run { timeInMillis = day; set(java.util.Calendar.HOUR_OF_DAY, it); set(java.util.Calendar.MINUTE, 0); set(java.util.Calendar.SECOND, 0); timeInMillis } }
        .filter { it in oldest..now }.map { t -> MenuItem(Time.hm(t)) { closeAllPanels(); watchAt(c, g, t) } })
    open(getString(R.string.gb_title), GoBack.STEPS.map { m ->
        MenuItem(if (m < 60) getString(R.string.minutes, m) else resources.getQuantityString(R.plurals.n_hours, m / 60, m / 60), Time.hm(now - m * 60_000L)) { watchAt(c, g, now - m * 60_000L) }
    } + (0..c.catchupDays.coerceIn(1, 30)).map { d -> now - d * 86_400_000L }.map { t -> MenuItem(Time.day(t), keepOpen = true) { hours(t) } })
}
