package com.thoxy.teluma.player

import android.os.SystemClock
import android.util.Log

/**
 * Timeline of a channel change in logcat (tag TelumaZap): what happened how long after the stream was asked for
 * (connection, first picture, sound...). Off unless the build is debuggable or `adb shell setprop log.tag.TelumaZap D`.
 */
object ZapTrace {
    const val TAG = "TelumaZap"
    @Volatile private var active = false
    @Volatile private var t0 = 0L
    private val once = HashSet<String>()

    private val debuggable by lazy {
        try { com.thoxy.teluma.App.app.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0 } catch (_: Throwable) { false }
    }

    /** A new stream is asked for: times count from here. */
    fun start(what: String) {
        active = debuggable || Log.isLoggable(TAG, Log.DEBUG)
        if (!active) return
        t0 = SystemClock.elapsedRealtime()
        synchronized(once) { once.clear() }
        Log.i(TAG, "---- zap $what")
    }

    val on get() = active

    /** [event] [ms] after the start; with [first], only its first time per stream */
    fun mark(event: String, first: Boolean = false) {
        if (!active) return
        if (first && !synchronized(once) { once.add(event.substringBefore(' ')) }) return
        Log.i(TAG, "+%5d ms  %s".format(SystemClock.elapsedRealtime() - t0, event))
    }
}
