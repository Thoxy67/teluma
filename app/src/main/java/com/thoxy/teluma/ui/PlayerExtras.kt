package com.thoxy.teluma.ui

import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.LiveFallback
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.feature.IntroMark
import com.thoxy.teluma.feature.OpenSubtitles
import com.thoxy.teluma.feature.SubHit
import com.thoxy.teluma.player.Languages
import com.thoxy.teluma.player.Playback
import com.thoxy.teluma.player.Playing
import com.thoxy.teluma.player.SoundFx
import com.thoxy.teluma.player.VodRef

// What the two players (TV and touch) offer alike: each shows it its own way.

/** the speeds offered for films and replays */
internal val SPEEDS = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)

internal fun MainActivity.speedLabel(v: Float) = if (v == 1f) getString(R.string.m_speed_normal) else "×" + (if (v == v.toInt().toFloat()) v.toInt().toString() else v.toString())

/** [p] can be played faster or slower: not live, and not in a watch party, where everyone goes at the normal speed */
internal fun speedable(p: Playing) = p.kind != Playing.LIVE && !com.thoxy.teluma.feature.link.Party.active

internal fun MainActivity.setSpeed(v: Float) { Playback.speed = v; refreshRates() }

internal fun MainActivity.boostLabel(db: Int) = if (db == 0) getString(R.string.off) else "+$db dB"

/** night mode is made by an effect of Android on ExoPlayer's sound: neither mpv nor Android 8 has it */
internal val MainActivity.nightModeHere get() = SoundFx.canNight && engine?.name != "mpv"

/** Online subtitles of [ref]: OpenSubtitles is searched, [show] gets what it found (never an empty list). */
internal fun MainActivity.searchSubtitles(ref: VodRef, show: (List<SubHit>) -> Unit) {
    val p = playing
    toast(getString(R.string.p_subs_searching))
    App.net.execute {
        val r = runCatching { OpenSubtitles.search(ref) }
        App.main.post {
            if (playing !== p) return@post
            val hits = r.getOrNull().orEmpty().take(30)
            if (r.isFailure) toast(getString(R.string.p_subs_failed, r.exceptionOrNull()?.message ?: ""))
            else if (hits.isEmpty()) toast(getString(R.string.p_subs_none))
            else show(hits)
        }
    }
}

internal fun subtitleLabel(h: SubHit) =
    listOfNotNull(Languages.displayName(h.lang) ?: h.lang.ifBlank { null }, h.release.ifBlank { null }, if (h.hearingImpaired) "SDH" else null).joinToString("  ·  ")

/** The subtitle picked is loaded and shown. */
internal fun MainActivity.loadSubtitle(h: SubHit) {
    val p = playing
    App.net.execute {
        val r = runCatching { OpenSubtitles.download(h) }
        App.main.post {
            if (playing !== p) return@post
            val f = r.getOrNull()
            if (f == null) { toast(getString(R.string.p_subs_failed, r.exceptionOrNull()?.message ?: "")); return@post }
            val ok = engine?.addSubtitle(f.path, h.lang.ifBlank { null }, h.release.ifBlank { null } ?: "OpenSubtitles") == true
            toast(getString(if (ok) R.string.p_subs_loaded else R.string.p_subs_failed_engine))
        }
    }
}

/** The viewer asked to share their intro mark of this series with IntroDB, for this episode (never done on its own). */
internal fun MainActivity.shareIntroMark(m: IntroMark) {
    val ref = playing?.vod ?: return
    App.net.execute {
        val r = runCatching {
            val imdb = com.thoxy.teluma.feature.SkipSources.imdbOf(ref) ?: throw java.io.IOException("IMDb ?")
            com.thoxy.teluma.feature.IntroDb.submit(ref, imdb, m.startMs, m.endMs)
        }
        App.main.post { toast(if (r.isSuccess) getString(R.string.p_intro_shared) else getString(R.string.p_intro_share_failed, r.exceptionOrNull()?.message ?: "")) }
    }
}

/**
 * "Other sources": the channel playing as the other playlists have it, and its other versions in its own (HD, 4K...).
 * The one picked plays like any channel picked in a list: its PIN, and its place among its account's streams.
 */
internal fun MainActivity.sourcesPanel() {
    val p = playing ?: return
    val c = p.channel ?: return
    val all = Repo.channels
    // thousands of names are compared: off the UI thread
    App.io.execute {
        val found = LiveFallback.sources(c, all)
        App.main.post {
            if (playing?.channel !== c) return@post
            if (found.isEmpty()) { toast(getString(R.string.p_sources_none)); return@post }
            SidePanel(this, getString(R.string.p_sources), (listOf(c) + found).map { s ->
                MenuItem(s.name, Repo.active[s.pl]?.name, checked = s === c) { if (s !== c) playChannel(s, p.group) }
            }, initial = 0).show()
        }
    }
}
