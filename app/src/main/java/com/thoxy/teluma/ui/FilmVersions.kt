package com.thoxy.teluma.ui

import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Jellyfin
import com.thoxy.teluma.data.JellyfinSync
import com.thoxy.teluma.data.Progress
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.data.Versions
import com.thoxy.teluma.data.Vod
import com.thoxy.teluma.data.VodInfo
import com.thoxy.teluma.feature.Seen
import com.thoxy.teluma.player.VodRef

/**
 * The versions of the film of a page (TV and touch), the one it plays, and what they share: the resume point, "seen", My
 * list. A series, or a film alone, is its only version.
 */
internal class FilmVersions(private val act: MainActivity, private val first: Vod) {
    /** the one the page is about */
    var vod = first; private set
    var all = listOf(first); private set
    private var labels: List<String> = emptyList()
    /** the files a Jellyfin server has of each of them (none: it has one, or is not Jellyfin's) */
    private var files: List<List<Jellyfin.Source>> = emptyList()

    /** a line of the choice: version [vod], and which of its files */
    private class Choice(val vod: Vod, val file: Jellyfin.Source?, val label: String)

    private fun choices(): List<Choice> = all.flatMapIndexed { i, v ->
        val own = labels.getOrNull(i)?.takeIf { all.size > 1 }
        val f = files.getOrNull(i).orEmpty()
        if (f.size < 2) listOf(Choice(v, null, own ?: v.name))
        else Jellyfin.versionLabels(v.name, f).mapIndexed { n, t -> Choice(v, f[n], listOfNotNull(own, t).joinToString("  ·  ")) }
    }

    private fun played(l: List<Choice>): Choice? {
        val mine = l.filter { it.vod === vod }
        val file = vod.url?.takeIf { mine.size > 1 }?.let { JellyfinSync.source(it) }
        return mine.firstOrNull { it.file != null && it.file.id == file } ?: mine.firstOrNull()
    }

    /** what the version played is called; null: there is only one */
    val label: String? get() = choices().let { if (it.size < 2) null else played(it)?.label }
    /** another version is on the page: its details, its buttons */
    var onChange: () -> Unit = {}

    /** Looks them up, and calls [done] (again once a Jellyfin server said which files it has); from a wall that shows one card per film, the version chosen before, else the one watched last, comes up. */
    fun load(done: () -> Unit) {
        if (first.kind != Vod.MOVIE) { done(); return }
        App.io.execute {
            val l = try { Versions.find(first) } catch (_: Throwable) { listOf(first) }
            val names = if (l.size < 2) emptyList() else Versions.labels(l, { Repo.active[it.pl]?.name }, act.getString(R.string.v_version_plain))
            val mine = l.firstOrNull { it.key == first.key && it.pl == first.pl } ?: first
            val want = if (l.size < 2 || !first.film) mine else Versions.chosen(first, l)
                ?: l.mapNotNull { v -> App.db.progressAt(Repo.plOf(v), v.key)?.let { v to it.second } }.maxByOrNull { it.second }?.first ?: mine
            App.main.post {
                all = l; labels = names
                val moved = want.key != vod.key || want.pl != vod.pl
                vod = want
                if (moved) onChange()
                done()
            }
            if (l.none { Jellyfin.isUrl(it.url) }) return@execute
            App.net.execute {
                val f = l.map { v -> v.url?.takeIf { Jellyfin.isUrl(it) }?.let { JellyfinSync.sources(it) }.orEmpty() }
                if (f.any { it.size > 1 }) App.main.post { if (all === l) { files = f; done() } }
            }
        }
    }

    fun pick() {
        val l = choices(); val now = played(l)
        SidePanel(act, act.getString(R.string.v_versions), l.map { c ->
            MenuItem(c.label, c.file?.name?.ifEmpty { null } ?: c.vod.name, checked = c === now) {
                if (all.size > 1) Versions.choose(c.vod, all)
                if (c.file != null) JellyfinSync.choose(c.vod.url!!, c.file.id)
                if (c !== now) { vod = c.vod; onChange() }
            }
        }, initial = l.indexOf(now)).show()
    }

    /** The latest resume point of all of them (not on the main thread). */
    fun progress(): Progress? = Versions.progress(all)

    /** The one kept in My list (not on the main thread). */
    fun listed(): Vod? = all.firstOrNull { App.db.inMyList(Repo.plOf(it), it.key) }

    /** Seen: the one on the page; not seen: none of them. */
    fun mark(on: Boolean, info: VodInfo?, done: () -> Unit) {
        val l = (if (on) listOf(vod) else all).filter { it.url != null }
        var left = l.size
        for (v in l) Seen.mark(Repo.plOf(v), listOf(Seen.Title(v.key, v.name, v.img, v.url!!, info?.durationSec ?: 0,
            // Trakt is told once
            if (v === vod) VodRef(null, v.name, v.year ?: info?.year, imdbId = info?.imdbId, tmdbId = info?.tmdbId ?: vod.tmdbId) else null)), on) { if (--left == 0) done() }
    }

    /** The resume points Jellyfin servers keep, then [done] (on the UI thread); nothing without one. */
    fun pull(done: () -> Unit) {
        val l = all.filter { Jellyfin.isUrl(it.url) }.ifEmpty { return }
        App.net.execute { l.forEach { try { Repo.pullProgress(it) } catch (_: Throwable) {} }; App.main.post(done) }
    }
}
