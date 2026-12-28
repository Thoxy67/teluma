package com.thoxy.teluma.ui

import android.text.format.Formatter
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Db
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.data.Vod
import com.thoxy.teluma.feature.Downloads
import com.thoxy.teluma.feature.seriesId
import com.thoxy.teluma.player.Playing
import com.thoxy.teluma.player.VodRef

// Films and episodes kept to watch offline (feature/Downloads): what the pages of a title, the list of the recordings
// (TV) and the page of the downloads (touch) have in common.

/** a word or two: the state, how far it is */
internal fun MainActivity.downloadState(d: Db.Download): String {
    val n = Downloads.nowOf(d)
    val part = Downloads.fraction(n?.got ?: d.got, n?.total ?: d.total)
    val far = if (part >= 0f) " " + java.text.NumberFormat.getPercentInstance().format(part.toDouble()) else ""
    return when (d.state) {
        Db.Download.DONE -> getString(R.string.dl_here)
        Db.Download.FAILED -> getString(R.string.rec_failed)
        Db.Download.PAUSED -> getString(R.string.dl_paused) + far
        else -> getString(if (n != null && n.waits == 0) R.string.dl_running else R.string.dl_waiting) + far
    }
}

/** the same with what it has of how much, and what it waits for or failed on */
internal fun MainActivity.downloadLine(d: Db.Download): String {
    val n = Downloads.nowOf(d)
    val got = n?.got ?: d.got; val total = n?.total ?: d.total
    fun size(b: Long) = Formatter.formatShortFileSize(this, b)
    val sizes = when { d.state == Db.Download.DONE -> size(got); got > 0 && total > 0 -> size(got) + " / " + size(total); got > 0 -> size(got); else -> null }
    val why = if (d.state == Db.Download.FAILED) d.why else n?.waits?.takeIf { it != 0 && d.state != Db.Download.PAUSED }?.let { getString(it) }
    return listOfNotNull(downloadState(d) + (why?.let { ": $it" } ?: ""), sizes).joinToString("  ·  ")
}

internal fun MainActivity.downloadPlace(d: Db.Download): String? =
    if (d.series != null) getString(R.string.season_episode, d.season, d.episode) else d.year

/** Plays the file, from where the title was left; an episode is followed by the next one of its series that is there. */
internal fun MainActivity.playDownload(d: Db.Download) {
    if (Downloads.playUrl(this, d) == null) { downloadPanel(d); return }
    App.io.execute {
        val prog = App.db.progressMap(d.pl)
        App.main.post {
            if (isDestroyed) return@post
            val l = if (d.series == null) listOf(d) else Downloads.all().filter { it.pl == d.pl && it.series == d.series && it.skey == d.skey && it.state == Db.Download.DONE }
                .sortedWith(compareBy({ it.season }, { it.episode }))
            fun playing(x: Db.Download, at: Long): Playing {
                val i = l.indexOfFirst { it.id == x.id }
                return Playing(Playing.VOD, x.title, x.url, resumeKey = x.k, img = x.img, subtitle = listOfNotNull(x.series, downloadPlace(x)).joinToString(" · ").ifEmpty { null }, startMs = at,
                    next = if (App.prefs.vodNextEpisode) ({ l.getOrNull(i + 1)?.let { playing(it, 0) } }) else null, prev = { l.getOrNull(i - 1)?.let { playing(it, 0) } },
                    vod = VodRef(x.skey?.let { seriesId(x.pl, it) }, x.series ?: x.title, x.year, x.season, x.episode), pl = x.pl)
            }
            play(playing(d, prog[d.k]?.takeIf { it.resumable && App.prefs.vodResume }?.pos ?: 0))
            push(player())
        }
    }
}

/** What can be done with a download, whatever its state. */
internal fun MainActivity.downloadPanel(d: Db.Download, play: (() -> Unit)? = null) {
    val done = d.state == Db.Download.DONE
    val going = d.state == Db.Download.WAITING || d.state == Db.Download.RUNNING
    val there = done && Downloads.playUrl(this, d) != null
    SidePanel(this, d.title, listOfNotNull(
        MenuItem(downloadLine(d), info = true),
        if (there) MenuItem(getString(R.string.v_watch), icon = R.drawable.ic_play_arrow) { (play ?: { playDownload(d) })() } else null,
        if (there) MenuItem(getString(R.string.v_external), icon = R.drawable.ic_external) { openExternalFile(com.thoxy.teluma.feature.RecordingProvider.download(this, d.id), d.title) } else null,
        if (going) MenuItem(getString(R.string.dl_pause), icon = R.drawable.ic_pause) { Downloads.pause(d) } else null,
        if (!done && !going && d.pl > 0) MenuItem(getString(R.string.dl_resume), icon = R.drawable.ic_download) { Downloads.resume(this, d) } else null,
        MenuItem(getString(R.string.dl_delete), icon = R.drawable.ic_delete) { deleteDownload(d) },
    )).show()
}

internal fun MainActivity.deleteDownload(d: Db.Download) =
    confirm2(getString(R.string.dl_delete_q), d.title, getString(R.string.v_delete), getString(R.string.v_cancel)) { Downloads.delete(this, d) }

/** The downloads as the lists show them: the films, then each series with its episodes in order. */
internal fun downloadGroups(l: List<Db.Download>): List<Pair<String?, List<Db.Download>>> =
    l.groupBy { it.series }.toList().sortedWith(compareBy({ it.first != null }, { it.first?.lowercase() }))
        .map { (s, x) -> s to if (s == null) x.sortedBy { it.title.lowercase() } else x.sortedWith(compareBy({ it.season }, { it.episode })) }

/** Whether a page has to draw a title's downloads again: what is called at each change, and once a second while one comes. */
internal class DownloadWatch(private val state: () -> Any?, private val changed: () -> Unit) {
    private var last: Any? = state()
    private val listener: () -> Unit = { val s = state(); if (s != last) { last = s; changed() } }
    init { Downloads.listeners += listener }
    fun stop() { Downloads.listeners -= listener }
}

/** Touch: every download; tap plays a whole one, else its actions (long press: always those). Opened from the recordings. */
class MobileDownloadsScreen(act: MainActivity) : MobilePage(act, act.getString(R.string.dl_list)) {
    private val list = MobileRows(act)
    private val listener: () -> Unit = { load() }

    init {
        body(list)
        empty.text = act.getString(R.string.dl_none)
        list.onRow = { r -> (r.tag as? Db.Download)?.let { if (it.state == Db.Download.DONE) act.playDownload(it) else act.downloadPanel(it) } }
        list.onRowLong = { r -> (r.tag as? Db.Download)?.let { act.downloadPanel(it) } }
        Downloads.listeners += listener
        load()
    }

    override fun onDestroy() { Downloads.listeners -= listener }

    private fun load() {
        val l = Downloads.all()
        list.rows = downloadGroups(l).flatMap { (s, x) ->
            listOf(MobileRows.Row(s ?: act.getString(R.string.movies), header = true)) + x.map { d ->
                val n = Downloads.nowOf(d)
                MobileRows.Row(d.title, listOfNotNull(downloadPlaceOf(d), act.downloadLine(d)).joinToString("  ·  "), d.img, icon = R.drawable.ic_download, wideImg = d.kind != Vod.MOVIE,
                    progress = if (d.state == Db.Download.DONE) -1f else Downloads.fraction(n?.got ?: d.got, n?.total ?: d.total), dim = d.state == Db.Download.FAILED, tag = d)
            }
        }
        empty.visibility = if (l.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE
    }

    private fun downloadPlaceOf(d: Db.Download) = act.downloadPlace(d)?.takeIf { it.isNotBlank() }

    override fun onShow() { load() }
}
