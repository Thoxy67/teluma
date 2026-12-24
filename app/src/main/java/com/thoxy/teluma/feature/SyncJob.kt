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
 * Periodic refresh (the framework's JobScheduler, with a network): the playlist and guide that are due by the update
 * settings are downloaded, so the app opens on a fresh list. On screen, the app updates by itself when it starts
 * (Repo.autoSync); left open for days, this job keeps it fresh.
 */
class SyncJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        val shown = com.thoxy.teluma.ui.MainActivity.current?.isResumedNow == true
        // the update of the start is running; a clock not set yet says everything is due
        if (shown && Repo.busy || !com.thoxy.teluma.data.SyncGuard.clockPlausible(System.currentTimeMillis())) return false
        App.io.execute {
            // every playlist that is on (not only the one on screen), each as it is due
            val todo = Repo.activePlaylists().filter { !it.isJellyfin }.mapNotNull { pl -> due(pl, System.currentTimeMillis()).takeIf { it != NONE }?.let { pl to it } }
            if (todo.isEmpty()) { jobFinished(params, false); return@execute }
            val left = java.util.concurrent.atomic.AtomicInteger(todo.size)
            // a failure of one does not stop the others; the job ends after the last
            val done: (Throwable?) -> Unit = { if (left.decrementAndGet() == 0) jobFinished(params, false) }
            App.main.post {
                for ((pl, what) in todo) if (what == PLAYLIST) Repo.sync(pl, epg = guideToo(pl), reload = shown, onDone = done) else Repo.syncEpgOnly(pl, onDone = done)
            }
        }
        return true
    }

    // an update that was cut off is complete or not at all (written aside): the next run does it again
    override fun onStopJob(params: JobParameters) = false

    companion object {
        private const val ID = 7001
        const val NONE = 0; const val PLAYLIST = 1; const val GUIDE = 2

        private fun plan(pl: Playlist, now: Long) = com.thoxy.teluma.data.SyncGuard.plan(now, pl.updated, pl.epgUpdated, App.prefs.plHours(pl.id), App.prefs.epgHours,
            false, false, false, pl.epgSources().isNotEmpty() || pl.type == Playlist.TYPE_STALKER)

        /** What is out of date for [pl] at [now], by the playlist and guide update intervals ([PLAYLIST]: the list, and its guide if due). */
        fun due(pl: Playlist, now: Long): Int = plan(pl, now).let { (list, guide) -> if (list) PLAYLIST else if (guide) GUIDE else NONE }

        private fun guideToo(pl: Playlist) = plan(pl, System.currentTimeMillis()).second

        /** every [hours] hours, between 1 and 24 */
        fun periodMs(hours: Int) = hours.coerceIn(1, 24) * 3_600_000L

        /** Schedules the job, or schedules it again when the update interval changed. */
        fun schedule(ctx: Context) {
            val js = ctx.getSystemService(JobScheduler::class.java) ?: return
            // the shortest interval of the playlists that are on: each is then updated only when its own is over
            val hours = (App.prefs.enabledPlaylists + App.prefs.playlistId).minOfOrNull { App.prefs.plHours(it) } ?: App.prefs.playlistHours
            val period = periodMs(minOf(hours, App.prefs.epgHours))
            if (js.getPendingJob(ID)?.intervalMillis == period) return
            js.schedule(JobInfo.Builder(ID, ComponentName(ctx, SyncJob::class.java))
                .setPeriodic(period)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .build())
        }
    }
}
