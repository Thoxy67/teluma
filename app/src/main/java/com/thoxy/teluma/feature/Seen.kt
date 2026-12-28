package com.thoxy.teluma.feature

import com.thoxy.teluma.App
import com.thoxy.teluma.data.JellyfinSync
import com.thoxy.teluma.data.Progress

/**
 * Films and episodes marked by hand as seen or not (the reference 6.0 has it): the mark is a resume point at the end,
 * as a film watched leaves it. The server of a Jellyfin title is told too.
 */
object Seen {
    class Title(val key: String, val name: String, val img: String?, val url: String, val durationSec: Int,
                /** what Trakt knows it by */
                val ref: com.thoxy.teluma.player.VodRef? = null)

    /** The points of [l] marked seen at [now], one ms apart in their order: the last one is where the series goes on from. */
    fun points(l: List<Title>, now: Long): List<Pair<Progress, Long>> =
        l.mapIndexed { i, t -> NextUp.ended(t.key, t.durationSec * 1000L, t.name, t.img, t.url) to now - (l.size - 1 - i) }

    /** [done] runs on the UI thread once it is written. */
    fun mark(pl: Long, l: List<Title>, on: Boolean, done: () -> Unit) {
        App.io.execute {
            if (on) for ((p, at) in points(l, System.currentTimeMillis())) App.db.putProgress(pl, p, at)
            else for (t in l) App.db.deleteProgress(pl, t.key)
            JellyfinSync.seen(l.map { it.url }, on)
            Trakt.seen(l.mapNotNull { it.ref }, on)
            HomeRows.progressChanged()
            App.main.post(done)
        }
    }
}
