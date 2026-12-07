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
    fun i(msg: () -> String) { if (on) Log.i(TAG, msg()) }
}
