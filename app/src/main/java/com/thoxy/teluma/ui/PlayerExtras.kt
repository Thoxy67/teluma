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

internal fun MainActivity.offsetLabel(db: Int) = if (db == 0) getString(R.string.m_speed_normal) else (if (db > 0) "+" else "−") + kotlin.math.abs(db) + " dB"

/** The channel playing [d] dB louder (or softer) than it was, kept for it. */
internal fun MainActivity.stepVolumeOffset(d: Int) {
    val p = playing ?: return
    val c = p.channel ?: return
    App.prefs.setI("vo_" + c.key, (Playback.volumeOffset(p) + d).coerceIn(-SoundFx.OFFSET_MAX, SoundFx.OFFSET_MAX))
    refreshRates()
}

internal fun MainActivity.chapterLabel(i: Int): String = chapters.getOrNull(i)?.title ?: getString(R.string.p_chapter_n, i + 1)

/** the chapter playing, -1 without */
internal val MainActivity.chapterNow: Int get() = com.thoxy.teluma.player.Chapters.at(chapters, engine?.position ?: 0)

/** The subtitles of what plays [d] tenths of a second later (or earlier), kept for this channel or film. */
internal fun MainActivity.stepSubtitleDelay(d: Int) {
    val p = playing ?: return
    App.prefs.setI("so_" + (p.channel?.key ?: p.resumeKey ?: return), (Playback.subtitleDelay(p) + d * 100).coerceIn(-60_000, 60_000))
    refreshRates()
}

/** Touch: a value moved by steps ("+ 1 dB", "- 1 dB"). */
internal fun MainActivity.stepSheet(title: Int, unit: String, value: () -> String, step: (Int) -> Unit) {
    val build = { listOf(1, -1).map { d -> MenuItem((if (d > 0) "+ " else "− ") + unit, value(), keepOpen = true) { step(d); refreshPanels() } } }
    SidePanel(this, getString(title), build(), builder = build).show()
}

/** The guide's menu: [c] beside what plays now, in multiview. */
internal fun MainActivity.addToMultiview(c: com.thoxy.teluma.data.Channel) = watchGate(c) {
    val now = playing?.takeIf { it.kind == Playing.LIVE }?.channel
    push(MultiviewScreen(this, now ?: c, listOf(c)))
}

/** A channel chosen for a setting: the one that plays, the recent ones, or any other through the search. */
internal fun MainActivity.pickChannel(title: String, done: (com.thoxy.teluma.data.Channel) -> Unit) {
    val near = (listOfNotNull(playing?.channel, Repo.lastChannel) + Repo.groups.firstOrNull { it.special == com.thoxy.teluma.data.Group.RECENT }?.channels.orEmpty()).distinctBy { "${it.pl}/${it.key}" }.take(12)
    SidePanel(this, title, listOf(MenuItem(getString(R.string.search), icon = R.drawable.ic_search) {
        val s = SearchScreen(this)
        (s as? TvSearchScreen)?.pickChannel = done
        (s as? MobileSearchScreen)?.pickChannel = done
        push(s)
    }) + near.map { c -> MenuItem(c.name) { done(c) } }).show()
}

/** The next key pressed on the remote, whatever it is; Back gives up. */
internal fun MainActivity.captureKey(done: (Int) -> Unit) {
    val d = confirm2(getString(R.string.km_add), getString(R.string.km_press), getString(android.R.string.cancel), "") {}
    d.setOnKeyListener { _, code, e ->
        if (e.action == android.view.KeyEvent.ACTION_DOWN && e.repeatCount == 0) { d.dismiss(); if (code != android.view.KeyEvent.KEYCODE_BACK && code != 0) App.main.post { done(code) } }
        true
    }
}

internal fun MainActivity.incognitoLabel(): String = com.thoxy.teluma.feature.Incognito.until.let {
    when { it == 0L -> getString(R.string.off); it < 0 -> getString(R.string.on); else -> getString(R.string.p_sleep_left, com.thoxy.teluma.util.Time.minutes(it - System.currentTimeMillis()).coerceAtLeast(1)) }
}

/** Incognito: for how long, and for what. */
internal fun MainActivity.incognitoPanel() {
    val x = com.thoxy.teluma.feature.Incognito
    val build = {
        x.CHOICES.map { m ->
            MenuItem(when { m == 0 -> getString(R.string.off); m < 0 -> getString(R.string.inc_always); else -> getString(R.string.minutes, m) },
                checked = when { m == 0 -> !x.on; m < 0 -> x.until < 0; else -> false }) { x.set(m); toast(getString(if (m == 0) R.string.inc_off else R.string.inc_on)); refreshPanels() }
        } + MenuItem(getString(R.string.inc_vod_only), keepOpen = true, switch = x.vodOnly) { x.vodOnly = !x.vodOnly; refreshPanels() } +
            MenuItem(getString(R.string.inc_note), enabled = false)
    }
    SidePanel(this, getString(R.string.t_incognito), build(), builder = build).show()
}

/** A subtitle file of the device or of a network storage, added to the film playing. */
internal fun MainActivity.pickSubtitleFile() {
    val p = playing ?: return
    fun load(name: String, read: () -> ByteArray?) {
        App.io.execute {
            val f = runCatching {
                val b = read() ?: return@runCatching null
                require(b.size <= SUB_MAX)
                val ext = name.substringAfterLast('.', "").lowercase().takeIf { it in SUB_TYPES } ?: "srt"
                val dir = java.io.File(cacheDir, "subs").apply { mkdirs() }
                // a name of its own: the file added before it stays a track of the film as long as that one plays
                dir.listFiles()?.forEach { if (it.name.startsWith("picked") && System.currentTimeMillis() - it.lastModified() > 86_400_000L) it.delete() }
                java.io.File(dir, "picked-${b.contentHashCode()}.$ext").apply { writeText(com.thoxy.teluma.util.Text.decode(b)) }
            }.getOrNull()
            App.main.post {
                if (playing?.url != p.url) return@post
                val ok = f != null && engine?.addSubtitle(f.path, null, name.substringBeforeLast('.')) == true
                toast(getString(if (ok) R.string.p_subs_loaded else R.string.p_subs_failed_engine))
            }
        }
    }
    val net = com.thoxy.teluma.feature.NetStorage
    withAllFiles {
        push(FilePickerScreen(this, FilePickerScreen.SUBTITLE, onPick = { place -> pop(); load(net.nameOf(place)) { if (net.isNet(place)) net.readText(place).toByteArray() else java.io.File(place).readBytes() } },
            onSystem = { pickFile(Picked.SUBTITLE) { uri -> pop(); val u = android.net.Uri.parse(uri)
                load(com.thoxy.teluma.util.Text.displayName(this, u)) { contentResolver.openInputStream(u)?.use { it.readBytes() } } } }))
    }
}

/** the kinds of subtitle files both engines read */
internal val SUB_TYPES = setOf("srt", "ass", "ssa", "vtt")
private const val SUB_MAX = 8 shl 20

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
