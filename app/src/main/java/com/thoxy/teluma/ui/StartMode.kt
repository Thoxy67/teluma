package com.thoxy.teluma.ui

import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.player.Playing

/** Settings > General > When the app starts: what opens, also when the app is back after [AWAY_MS] in the background. */
object StartMode {
    const val LAST = 0
    const val CHANNEL = 1
    const val GUIDE = 2
    const val MOVIES = 3
    const val SERIES = 4
    const val MYLIST = 5
    const val RECORDINGS = 6
    const val SPORT = 7
    val ALL = listOf(LAST, CHANNEL, GUIDE, MOVIES, SERIES, MYLIST, RECORDINGS, SPORT)

    /** back sooner than this, the app is as it was left */
    const val AWAY_MS = 5 * 60_000L

    /** without a choice: the switch there was before, the last channel or the guide */
    var mode: Int
        get() = App.prefs.i("start_mode", -1).let { if (it in ALL) it else if (App.prefs.autoplay) LAST else GUIDE }
        set(v) { App.prefs.setI("start_mode", v); App.prefs.autoplay = v == LAST || v == CHANNEL }

    /** a film, an episode or a recording left unfinished goes on instead */
    var film: Boolean
        get() = App.prefs.b("start_film", false)
        set(v) = App.prefs.setB("start_film", v)

    /** the channel of [CHANNEL]: "<playlist>/<key>" */
    fun setFixed(c: Channel) { App.prefs.setSv("start_ch", "${c.pl}/${c.key}"); App.prefs.setSv("start_ch_name", c.name) }
    val fixedName: String? get() = App.prefs.sv("start_ch_name")
    private val fixed: Channel? get() = App.prefs.sv("start_ch")?.let { Repo.channel(it.substringBefore('/').toLongOrNull() ?: 0L, it.substringAfter('/')) }

    /** the channel the app starts with, null for a mode without one; the fixed one gone from the playlist: the last one */
    val channel: Channel? get() = when (mode) { LAST -> Repo.lastChannel; CHANNEL -> fixed ?: Repo.lastChannel; else -> null }

    fun label(m: Int) = when (m) {
        LAST -> R.string.sm_last; CHANNEL -> R.string.sm_channel; GUIDE -> R.string.tv_guide; MOVIES -> R.string.movies; SERIES -> R.string.series
        MYLIST -> R.string.mylist; RECORDINGS -> R.string.recordings; else -> R.string.sport
    }

    /** the section a mode opens over the home screen (Section.*), or null */
    fun section(m: Int): Int? = when (m) {
        MOVIES -> Section.MOVIES; SERIES -> Section.SERIES; MYLIST -> Section.MYLIST; RECORDINGS -> Section.RECORDINGS; SPORT -> Section.SPORT; else -> null
    }

    /** The unfinished film, episode or recording watched last, asked from the database; null when there is none. */
    fun unfinished(done: (Playing?) -> Unit) {
        val pls = Repo.activePlaylists().map { it.id }
        App.io.execute {
            val p = App.db.continueWatching(pls).firstOrNull()?.takeIf { it.resumable && !it.watched }
            App.main.post { done(p?.let { Playing(Playing.VOD, it.title, it.url, resumeKey = it.key, img = it.img, startMs = it.pos, pl = it.pl) }) }
        }
    }
}
