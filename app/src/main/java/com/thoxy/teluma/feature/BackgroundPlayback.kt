package com.thoxy.teluma.feature

import android.os.Build
import com.thoxy.teluma.App
import com.thoxy.teluma.ui.MainActivity

/**
 * Sound in the background on phones and tablets (Teluma addition): with the setting on, the app leaving the screen
 * (Home, another app, the screen turned off, the picture-in-picture window closed) does not stop what plays. Only the
 * pictures stop (the engine leaves its video track out); [PlaybackService] keeps the process and the notification.
 * Back in front, the pictures come back on the stream that went on playing. TV is never concerned.
 */
class BackgroundPlayback(private val act: MainActivity, private val controls: MediaControls) {
    /** the app is out of sight and the sound goes on */
    var active = false; private set

    /** The activity stops: true when playback goes on in the background (the caller then leaves it alone). */
    fun onStop(): Boolean {
        if (act.isTv || !enabled || act.isFinishing || act.isChangingConfigurations || act.playing == null) return false
        val e = act.engine ?: return false
        active = true
        act.saveProgress()
        e.setVideoEnabled(false)
        controls.startService()
        return true
    }

    /** The activity is in front again: the pictures come back, the service and its notification go. */
    fun onStart(): Boolean {
        if (!active) return false
        active = false
        act.engine?.setVideoEnabled(true)
        controls.stopService()
        controls.sync(true)
        return true
    }

    companion object {
        /** Settings > General (phones and tablets): picture-in-picture when leaving the app while a video plays */
        var pipOnLeave: Boolean
            get() = App.prefs.b("pip_leave", true)
            set(v) = App.prefs.setB("pip_leave", v)

        /** Settings > General (phones and tablets), and the player's options: the sound goes on in the background */
        var enabled: Boolean
            get() = App.prefs.b("bg_audio", false)
            set(v) = App.prefs.setB("bg_audio", v)

        /** Turns the setting on or off; on, Android 13+ is asked for the notification (its controls). */
        fun set(act: MainActivity, on: Boolean) {
            enabled = on
            if (on && Build.VERSION.SDK_INT >= 33) act.withPermission(android.Manifest.permission.POST_NOTIFICATIONS) {}
        }
    }
}
