package com.thoxy.teluma

import android.app.Application
import android.os.Handler
import android.os.Looper
import com.thoxy.teluma.data.Db
import com.thoxy.teluma.data.Prefs
import com.thoxy.teluma.util.Images
import com.thoxy.teluma.util.Time
import com.thoxy.teluma.util.density
import com.thoxy.teluma.util.scaledDensity
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class App : Application() {
    /** the language chosen in the app (Android < 13; 13+ applies it by itself), see util.Lang */
    override fun attachBaseContext(base: android.content.Context) = super.attachBaseContext(com.thoxy.teluma.util.Lang.wrap(base))

    override fun onCreate() {
        super.onCreate()
        app = this
        density = resources.displayMetrics.density
        scaledDensity = density * resources.configuration.fontScale
        // before anything that could fail: what ends the app is written down
        runCatching { com.thoxy.teluma.feature.Journal.start(this) }
        prefs = Prefs(this)
        db = Db(this)
        com.thoxy.teluma.data.StreamLogin.start()
        images = Images(this)
        // mpv's class loads its native libraries (~27 MB) the first time it is touched: done now, beside the start,
        // instead of on the UI thread in the middle of the first channel played
        if (prefs.engine == com.thoxy.teluma.player.Engine.MPV) Thread { runCatching { Class.forName("dev.jdtech.mpv.MPVLib") } }.start()
        // Settings > About > Cache: the image limit, and once a day the cheap cleaning pass, once the start is done
        main.postDelayed({ io.execute { runCatching { com.thoxy.teluma.feature.Cache.housekeeping() } } }, 20_000)
        main.postDelayed({ io.execute { com.thoxy.teluma.player.CaBundle.look() } }, 3_000)
        io.execute { com.thoxy.teluma.feature.link.TimeShift.clean() }
        io.execute { runCatching { com.thoxy.teluma.feature.SeriesRules.load() } }
        io.execute { images.diskLimit = com.thoxy.teluma.feature.Cache.imageLimit() }
        runCatching { com.thoxy.teluma.feature.SyncJob.schedule(this) }
        // the linked devices' ways come up with the process, not with a screen: iroh's endpoint dials the devices it
        // knows at once, so the first stream of a limited account does not wait for them
        if (com.thoxy.teluma.data.Secrets.has("link_code")) runCatching { com.thoxy.teluma.feature.link.Link.start() }
        Time.h24 = android.text.format.DateFormat.is24HourFormat(this)
        // Settings > General > start when the device wakes up: only a running process hears the screen coming on
        registerReceiver(object : android.content.BroadcastReceiver() {
            override fun onReceive(c: android.content.Context, i: android.content.Intent) {
                if (prefs.wakeStart && com.thoxy.teluma.ui.MainActivity.current?.isResumedNow != true) com.thoxy.teluma.feature.AlarmReceiver.launch(c)
            }
        }, android.content.IntentFilter(android.content.Intent.ACTION_SCREEN_ON))
    }

    /** the system runs short of memory: decoded images go first (they come back from the disk cache) */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        images.trimMemory(level)
    }

    @Deprecated("Deprecated in Java")
    override fun onLowMemory() {
        super.onLowMemory()
        images.clearMemory()
    }

    companion object {
        lateinit var app: App; private set
        lateinit var db: Db; private set
        lateinit var prefs: Prefs; private set
        lateinit var images: Images; private set
        val main = Handler(Looper.getMainLooper())
        /** network + sync */
        val io: ExecutorService = Executors.newFixedThreadPool(3)
        /**
         * playlist and guide updates, Jellyfin reads, the address a zap waits for: as many threads as they need, so
         * that a long update never queues behind, nor starves, the 3 [io] threads (nor a zap behind an update)
         */
        val sync: ExecutorService = Executors.newCachedThreadPool()
        /** what other sites say of a film or a match (OnlineMeta, OpenSubtitles): slow ones never hold back the reads of [io] */
        val net: ExecutorService = Executors.newFixedThreadPool(4)
        /** quick database reads for the UI (EPG of visible rows) */
        val dbx: ExecutorService = Executors.newSingleThreadExecutor()
    }
}
