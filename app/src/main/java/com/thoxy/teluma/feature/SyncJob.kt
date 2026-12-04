package com.thoxy.teluma.feature

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import com.thoxy.teluma.App
import com.thoxy.teluma.data.Playlist
import com.thoxy.teluma.data.Repo

/**
 * Periodic refresh while the app is not on screen (the framework's JobScheduler, with a network): the playlist and
 * guide that are due by the update settings are downloaded, so the app opens on a fresh list. On screen, the app
 * updates by itself when it starts (Repo.autoSync).
 */
class SyncJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        if (com.thoxy.teluma.ui.MainActivity.current?.isResumedNow == true) return false
        App.io.execute {
            val lists = App.db.playlists()
            val pl = lists.firstOrNull { it.id == App.prefs.playlistId } ?: lists.firstOrNull()
            val what = pl?.let { due(it, System.currentTimeMillis()) } ?: NONE
            val done: (Throwable?) -> Unit = { jobFinished(params, false) }
            when (what) {
                PLAYLIST -> Repo.sync(pl!!, epg = true, reload = false, onDone = done)
                GUIDE -> Repo.syncEpgOnly(pl!!, onDone = done)
                else -> jobFinished(params, false)
            }
        }
        return true
    }

    // an update that was cut off is complete or not at all (written aside): the next run does it again
    override fun onStopJob(params: JobParameters) = false

    companion object {
        private const val ID = 7001
        const val NONE = 0; const val PLAYLIST = 1; const val GUIDE = 2

        /** What is out of date for [pl] at [now], by the playlist and guide update intervals. */
        fun due(pl: Playlist, now: Long): Int {
            val h = 3_600_000L
            return when {
                now - pl.updated > App.prefs.plHours(pl.id) * h -> PLAYLIST
                now - pl.epgUpdated > App.prefs.epgHours * h && (pl.epgSources().isNotEmpty() || pl.type == Playlist.TYPE_STALKER) -> GUIDE
                else -> NONE
            }
        }

        /** every [hours] hours, between 1 and 24 */
        fun periodMs(hours: Int) = hours.coerceIn(1, 24) * 3_600_000L

        /** Schedules the job, or schedules it again when the update interval changed. */
        fun schedule(ctx: Context) {
            val js = ctx.getSystemService(JobScheduler::class.java) ?: return
            val period = periodMs(minOf(App.prefs.playlistHours, App.prefs.epgHours))
            if (js.getPendingJob(ID)?.intervalMillis == period) return
            js.schedule(JobInfo.Builder(ID, ComponentName(ctx, SyncJob::class.java))
                .setPeriodic(period)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .build())
        }
    }
}
