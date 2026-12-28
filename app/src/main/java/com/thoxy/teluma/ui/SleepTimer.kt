package com.thoxy.teluma.ui

import android.content.Context
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Epg
import com.thoxy.teluma.player.Playing
import com.thoxy.teluma.util.Time

/**
 * The sleep timer of both players: after some minutes, or when what plays is over (the programme on air, the film, the
 * episode, the recording, the replay). It outlives the player screen that set it.
 */
object SleepTimer {
    val MINUTES = listOf(0, 15, 30, 45, 60, 90, 120, 180, 240)
    private const val LOOK_MS = 5_000L

    private var at = 0L
    private var min = 0
    private var atEnd = false
    /** the live programme it waits the end of: its channel and when it stops */
    private var mark: Pair<String, Long>? = null

    val on get() = at > 0 || atEnd
    /** the choice in force, among [MINUTES] */
    fun isSet(minutes: Int) = !atEnd && minutes == (if (at == 0L) 0 else min)
    val endSet get() = atEnd

    private val fire = Runnable { off(); MainActivity.current?.let { it.stopPlayback(); it.finish() } }
    /** a minute before the end (Teluma addition): who still watches says so with one key */
    private var warning: android.app.Dialog? = null
    private const val WARN_MS = 60_000L
    private const val MORE = 30
    private val warn = Runnable {
        val act = MainActivity.current?.takeIf { it.isResumedNow && !it.isFinishing && !it.isInPictureInPictureMode } ?: return@Runnable
        // (a wait set again from here: the choice in the menu shows 30 minutes)
        warning = act.confirm2(act.getString(R.string.sl_soon), act.getString(R.string.sl_soon_sub), act.getString(R.string.sl_more, MORE), act.getString(android.R.string.ok), ready = true) { set(MORE) }
    }
    private val look = object : Runnable {
        override fun run() {
            if (!atEnd) return
            App.main.postDelayed(this, LOOK_MS)
            val act = MainActivity.current ?: return
            val c = act.playing?.takeIf { it.kind == Playing.LIVE }?.channel
            // rewound live TV: the moment on screen counts, not the clock
            val now = act.shiftWall.takeIf { it > 0 } ?: Time.now()
            val (m, over) = live(mark, c?.let { "${it.pl}/${it.key}" }, c?.let { Epg.now(it, now)?.stop }, now)
            mark = m
            if (over) fire.run()
        }
    }

    /**
     * One look at live TV: the programme waited for ([mark]: its channel and its end), from the channel on screen and
     * the end of what it shows. Another channel starts the wait again with its own programme; true: it is over.
     */
    internal fun live(mark: Pair<String, Long>?, channel: String?, stop: Long?, now: Long): Pair<Pair<String, Long>?, Boolean> = when {
        channel == null -> null to false
        mark == null || mark.first != channel -> stop?.let { channel to it } to false
        else -> mark to (now >= mark.second)
    }

    private fun off() {
        App.main.removeCallbacks(fire); App.main.removeCallbacks(look); App.main.removeCallbacks(warn)
        try { warning?.dismiss() } catch (_: IllegalArgumentException) {}
        warning = null
        at = 0; min = 0; atEnd = false; mark = null
    }

    fun set(minutes: Int) {
        off()
        if (minutes <= 0) return
        min = minutes; at = Time.now() + minutes * 60_000L
        App.main.postDelayed(fire, minutes * 60_000L)
        App.main.postDelayed(warn, minutes * 60_000L - WARN_MS)
    }

    fun setEnd() { off(); atEnd = true; look.run() }

    /** A film, an episode, a recording or a replay came to its end: true when playback stops there (the timer then ends the app). */
    fun ended(): Boolean {
        if (!atEnd) return false
        App.main.post(fire)
        return true
    }

    fun label(ctx: Context): String = when {
        atEnd -> ctx.getString(R.string.sl_at_end)
        at == 0L -> ctx.getString(R.string.off)
        else -> ctx.getString(R.string.p_sleep_left, Time.minutes(at - Time.now()))
    }

    /** The choices, each with whether it is the one in force and what it does (closing the menu is the caller's). */
    fun choices(ctx: Context): List<Triple<String, Boolean, () -> Unit>> =
        MINUTES.map { m -> Triple(if (m == 0) ctx.getString(R.string.off) else ctx.getString(R.string.minutes, m), isSet(m)) { set(m) } }
            .toMutableList().apply { add(1, Triple(ctx.getString(R.string.sl_when_over), atEnd) { setEnd() }) }
}
