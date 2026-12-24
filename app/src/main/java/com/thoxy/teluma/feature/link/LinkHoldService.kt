package com.thoxy.teluma.feature.link

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.feature.MediaControls

/**
 * Keeps the app running while a stream it handed to an external player plays there ([Link.handOverExternal]): that
 * stream holds one of the account's connections, and the other linked devices count it only as long as this app says
 * so. In the background without this, the system freezes the app within minutes. Gone when the app is back in front.
 */
class LinkHoldService : Service() {
    override fun attachBaseContext(base: Context) = super.attachBaseContext(com.thoxy.teluma.util.Lang.wrap(base))
    override fun onBind(intent: Intent?): IBinder? = null

    private var last = 0

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        last = startId
        try {
            MediaControls.channel(this)
            val n = Notification.Builder(this, MediaControls.CHANNEL).setSmallIcon(R.drawable.ic_tv).setContentTitle(getString(R.string.link_title))
                .setContentText(intent?.getStringExtra(TITLE)).setContentIntent(MediaControls.openApp(this)).setOngoing(true).build()
            when {
                // a film may be longer than what "data sync" has left of its 6 hours a day (Android 15)
                Build.VERSION.SDK_INT >= 34 -> startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                Build.VERSION.SDK_INT >= 29 -> startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                else -> startForeground(ID, n)
            }
            instance = this
        } catch (e: Exception) {
            // refused: the place is said for as long as the system lets the app run
            LinkLog.i { "external player: no foreground service ($e)" }
            stopSelf()
            return START_NOT_STICKY
        }
        // the app came back before this started
        if (!wanted) leave()
        return START_NOT_STICKY
    }

    private fun leave() {
        instance = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(last)
    }

    override fun onDestroy() { if (instance === this) instance = null; super.onDestroy() }

    // the system's time for it is over: staying would close the app
    override fun onTimeout(startId: Int) = leave()
    override fun onTimeout(startId: Int, fgsType: Int) = leave()

    companion object {
        private const val ID = 47_834
        private const val TITLE = "title"
        private var instance: LinkHoldService? = null
        private var wanted = false

        /** From the screen that has just opened the other player (Android lets an app in front start it). */
        fun start(title: String) {
            wanted = true
            try { App.app.startForegroundService(Intent(App.app, LinkHoldService::class.java).putExtra(TITLE, title)) }
            catch (e: Exception) { wanted = false; LinkLog.i { "external player: no foreground service ($e)" } }
        }

        /** (Still starting, it leaves by itself: stopped before it is in the foreground, Android closes the app.) */
        fun stop() { wanted = false; instance?.leave() }
    }
}
