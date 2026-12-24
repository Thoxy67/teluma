package com.thoxy.teluma.feature

import android.app.Notification
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import com.thoxy.teluma.R

/**
 * Keeps the process, and the engine playing in it, alive while the sound goes on with the app in the background
 * (phones and tablets, Teluma addition): foreground, media playback, with the media notification of [MediaControls].
 * The playback itself stays in the activity's player; this only holds the process and the notification.
 */
class PlaybackService : Service() {
    override fun attachBaseContext(base: android.content.Context) = super.attachBaseContext(com.thoxy.teluma.util.Lang.wrap(base))
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() { super.onCreate(); instance = this }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val c = MediaControls.current
        // started for the foreground, it must go there even when the app came back meanwhile: then it leaves at once
        val n = c?.takeIf { it.foreground }?.notification() ?: placeholder()
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(MediaControls.NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            else startForeground(MediaControls.NOTIFICATION_ID, n)
        } catch (_: Throwable) { stopSelf(); return START_NOT_STICKY }
        inForeground = true
        if (c?.foreground != true) leave() else c.sync()
        return START_NOT_STICKY
    }

    private fun placeholder(): Notification {
        MediaControls.channel(this)
        return Notification.Builder(this, MediaControls.CHANNEL).setSmallIcon(R.drawable.ic_tv).setContentTitle(getString(R.string.app_name)).build()
    }

    private var inForeground = false

    // the screen is off: without these the processor and the Wi-Fi go to sleep under the stream after a while
    private val cpu by lazy { getSystemService(android.os.PowerManager::class.java)?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "teluma:playback")?.apply { setReferenceCounted(false) } }
    @Suppress("DEPRECATION") // its replacement only works with the screen on
    private val wifi by lazy { applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)?.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "teluma:playback")?.apply { setReferenceCounted(false) } }
    private var held = false

    /** the device stays awake for the sound: while it plays, not while it is paused */
    private fun keep(on: Boolean) {
        if (held == on) return
        held = on
        if (on) hold() else letGo()
    }

    @android.annotation.SuppressLint("WakelockTimeout") // let go on pause, stop and when the service leaves
    private fun hold() {
        try { cpu?.acquire() } catch (_: Throwable) {}
        try { wifi?.acquire() } catch (_: Throwable) {}
    }

    // each by itself: one that fails does not keep the other
    private fun letGo() {
        try { cpu?.takeIf { it.isHeld }?.release() } catch (_: Throwable) {}
        try { wifi?.takeIf { it.isHeld }?.release() } catch (_: Throwable) {}
    }

    private fun leave() {
        keep(false)
        inForeground = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** The app was swiped away from the recent apps: playback stops with it. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        MediaControls.current?.stopAll()
        leave()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        keep(false)
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        private var instance: PlaybackService? = null

        /** The sound plays ([on]) or is paused, with the app in the background. */
        fun hold(on: Boolean) { instance?.takeIf { it.inForeground }?.keep(on) }

        /** Takes the notification down and stops the service when it runs (when it is still starting, it stops itself). */
        fun finish() { instance?.takeIf { it.inForeground }?.leave() }
    }
}
