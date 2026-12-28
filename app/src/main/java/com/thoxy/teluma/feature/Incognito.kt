package com.thoxy.teluma.feature

import com.thoxy.teluma.App

/**
 * Settings > General > Incognito: while it is on, what is watched leaves nothing behind — no history, no recent
 * channel, no last channel, no resume point. For a time or until it is switched off; for everything, or for films and
 * series only.
 */
object Incognito {
    private const val KEY = "incognito"
    private const val ALWAYS = "always"
    /** minutes offered; -1: until it is switched off, 0: off */
    val CHOICES = listOf(0, 10, 30, 60, 120, -1)

    /** 0 off, -1 always, else when it ends */
    val until: Long get() = parse(App.prefs.sv(KEY), System.currentTimeMillis())
    val on get() = until != 0L

    internal fun parse(kept: String?, now: Long): Long = if (kept == ALWAYS) -1 else kept?.toLongOrNull()?.takeIf { it > now } ?: 0

    fun set(minutes: Int) = App.prefs.setSv(KEY, when { minutes == 0 -> null; minutes < 0 -> ALWAYS; else -> (System.currentTimeMillis() + minutes * 60_000L).toString() })

    /** films, episodes and recordings only: live TV is remembered as usual */
    var vodOnly: Boolean
        get() = App.prefs.b("incognito_vod", false)
        set(v) = App.prefs.setB("incognito_vod", v)

    /** what plays now leaves no trace ([vod]: a film, an episode, a recording) */
    fun hides(vod: Boolean) = on && (vod || !vodOnly)
}
