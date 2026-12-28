package com.thoxy.teluma.ui

import android.os.SystemClock
import com.thoxy.teluma.App
import com.thoxy.teluma.R

/**
 * Settings > Playback > stop when nobody is there: after the chosen time without a key or a touch, a question for a
 * minute, then playback stops and the app closes, so that the device can go to sleep. Off by default.
 */
class IdleStop(private val act: MainActivity) {
    private var last = SystemClock.elapsedRealtime()
    private var asking: android.app.Dialog? = null

    /** a key, a touch */
    fun touch() { last = SystemClock.elapsedRealtime() }

    fun start() { touch(); App.main.removeCallbacks(look); App.main.postDelayed(look, LOOK_MS) }
    fun stop() { App.main.removeCallbacks(look); asking?.dismiss(); asking = null }

    private val look = object : Runnable {
        override fun run() {
            App.main.postDelayed(this, LOOK_MS)
            // nothing plays: the time starts with the next stream
            if (!act.somethingPlays) { touch(); return }
            if (asking == null && due(SystemClock.elapsedRealtime() - last, minutes)) ask()
        }
    }

    private fun ask() {
        fun end() { asking = null; act.stopPlayback(); act.finish() }
        // nobody can answer in the small window
        if (act.isInPictureInPictureMode) { end(); return }
        act.dark.off()
        var left = ANSWER_S
        lateinit var d: android.app.Dialog
        fun stay() { asking = null; touch() }
        d = act.confirm2(act.getString(R.string.p_still_q), act.getString(R.string.idle_sub, left), act.getString(R.string.p_still_continue), act.getString(R.string.p_still_stop), onNo = { end() }) { stay() }
        // Back is a key too: somebody is there
        d.setOnCancelListener { stay() }
        asking = d
        App.main.postDelayed({ if (asking === d) { d.setOnDismissListener(null); d.dismiss(); end() } }, left * 1000L)
    }

    companion object {
        private const val LOOK_MS = 15_000L
        private const val ANSWER_S = 60
        /** offered, in minutes (0: off) */
        val CHOICES = listOf(0, 30, 60, 120, 180, 240, 360, 480)
        var minutes: Int
            get() = App.prefs.i("idle_stop", 0)
            set(v) = App.prefs.setI("idle_stop", v)

        /** the question comes a minute before the time is up */
        internal fun due(idleMs: Long, minutes: Int) = minutes > 0 && idleMs >= minutes * 60_000L - ANSWER_S * 1000L
    }
}
