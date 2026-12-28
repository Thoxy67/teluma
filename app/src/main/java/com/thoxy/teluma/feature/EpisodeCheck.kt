package com.thoxy.teluma.feature

import android.content.Intent
import android.net.Uri
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.data.SeriesInfo
import com.thoxy.teluma.data.Vod
import com.thoxy.teluma.ui.VodHistory
import com.thoxy.teluma.ui.learnEpisodes
import com.thoxy.teluma.ui.seriesIdOf

/**
 * The series the viewer watches are asked again for their episodes (one after the other, each at most every few hours, a
 * few of them): their posters then say "New episodes" when the provider added some, and a notification does too when it
 * is asked for (Settings > Other > VOD), from the update in the background as well.
 */
object EpisodeCheck {
    var tell: Boolean get() = App.prefs.b("vod_new_notify", false); set(v) = App.prefs.setB("vod_new_notify", v)

    /** Network and database: not on the UI thread. True when a badge changed. [read]: what was read of a series. */
    @Synchronized fun run(read: (Vod, SeriesInfo) -> Unit = { _, _ -> }): Boolean {
        val now = System.currentTimeMillis()
        val news = VodComfort.newEpisodes
        var changed = false
        var asked = 0
        for (p in Repo.activePlaylists()) {
            val keys = VodHistory.keys(p.id, Vod.SERIES).take(NewEpisodes.CHECK_MAX)
            if (keys.isEmpty()) continue
            // only the series of the history, not every series of the playlist
            val by = App.db.vodsByKeys(p.id, Vod.SERIES, keys).associateBy { it.key }
            for (k in keys) {
                val v = by[k] ?: continue
                if (v.kind != Vod.SERIES || !news.due(seriesIdOf(v), now)) continue
                if (asked++ >= NewEpisodes.CHECK_MAX) return changed
                val had = news.hasNew(seriesIdOf(v))
                val si = try { Repo.seriesInfo(v) } catch (_: Throwable) { null } ?: continue
                read(v, si)
                learnEpisodes(v, si)
                val has = news.hasNew(seriesIdOf(v))
                if (has != had) changed = true
                if (has && !had && tell) say(v)
                Thread.sleep(300)
            }
        }
        return changed
    }

    private fun say(v: Vod) {
        val app = App.app
        AlarmReceiver.notify(app, ("ep|" + v.pl + v.key).hashCode(), v.name, app.getString(R.string.v_new_episodes),
            Intent(Intent.ACTION_VIEW, Uri.parse(HomeRows.vodLink(v.key, Repo.plOf(v))), app, com.thoxy.teluma.ui.MainActivity::class.java))
    }
}
