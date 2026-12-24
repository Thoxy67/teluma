package com.thoxy.teluma.feature.link

import android.util.Log

/**
 * What the linked devices decide, in logcat (tag TelumaLink): places asked and given, take-overs, relays opened, their
 * viewers and their reconnections. Off unless the build is debuggable or `adb shell setprop log.tag.TelumaLink D`.
 */
internal object LinkLog {
    const val TAG = "TelumaLink"
    private val debuggable by lazy {
        try { com.thoxy.teluma.App.app.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0 } catch (_: Throwable) { false }
    }
    val on get() = try { debuggable || Log.isLoggable(TAG, Log.DEBUG) } catch (_: Throwable) { false }
    fun i(msg: () -> String) {
        val m = msg()
        if (on) Log.i(TAG, m)
        // (the journal keeps it whatever the build: what the user's report is read for)
        com.thoxy.teluma.feature.Journal.add("link", m)
    }
}

/**
 * A background thread of the link: what it throws (no memory, a socket call refused by the system) is logged and ends
 * that thread alone, where an uncaught error would end the app and every stream with it. [failed]: what to undo then.
 */
internal fun linkThread(name: String, failed: () -> Unit = {}, run: () -> Unit): Thread = Thread({
    try { run() } catch (t: Throwable) {
        LinkLog.i { "$name: $t" }
        try { failed() } catch (_: Throwable) {}
    }
}, name).apply { isDaemon = true }
