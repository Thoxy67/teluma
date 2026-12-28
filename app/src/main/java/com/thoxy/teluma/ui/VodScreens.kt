package com.thoxy.teluma.ui

import android.content.Intent
import android.net.Uri
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Episode
import com.thoxy.teluma.data.JellyfinSync
import com.thoxy.teluma.data.Progress
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.data.SeriesInfo
import com.thoxy.teluma.data.Versions
import com.thoxy.teluma.data.Vod
import com.thoxy.teluma.data.VodFilter
import com.thoxy.teluma.data.VodInfo
import com.thoxy.teluma.feature.Credits
import com.thoxy.teluma.feature.MyList
import com.thoxy.teluma.feature.NextUp
import com.thoxy.teluma.feature.OnlineMeta
import com.thoxy.teluma.feature.Seen
import com.thoxy.teluma.feature.Similar
import com.thoxy.teluma.feature.VodComfort
import com.thoxy.teluma.feature.seriesId
import com.thoxy.teluma.player.Playing
import com.thoxy.teluma.player.VodRef
import com.thoxy.teluma.util.style
import com.thoxy.teluma.util.textAt
import com.thoxy.teluma.util.visible

// The phone keeps its own screens (PhoneVodScreens.kt); everything else gets the TV ones.
fun VodScreen(act: MainActivity, kind: Int): Screen = if (!act.isTv) MobileVodScreen(act, kind) else TvVodScreen(act, kind)
fun MovieScreen(act: MainActivity, vod: Vod): Screen = if (!act.isTv) MobileMovieScreen(act, vod) else TvMovieScreen(act, vod)
fun SeriesScreen(act: MainActivity, vod: Vod): Screen = if (!act.isTv) MobileSeriesScreen(act, vod) else TvSeriesScreen(act, vod)

/** Movies and series watched, the latest first (keys of [Vod.key]); kept per playlist. */
object VodHistory {
    private fun k(kind: Int) = if (kind == Vod.MOVIE) "vhist0" else "vhist1"
    fun keys(pl: Long, kind: Int) = App.prefs.plStr(pl, k(kind)).split('\n').filter { it.isNotBlank() }
    fun add(kind: Int, v: Vod) {
        val pl = Repo.plOf(v)
        App.prefs.plPut(pl, k(kind), (listOf(v.key) + keys(pl, kind).filter { it != v.key }).take(100).joinToString("\n"))
    }
    fun has(kind: Int, v: Vod) = v.key in keys(Repo.plOf(v), kind)
    /** of every playlist that is on: the History category shows them together */
    fun clear(kind: Int) { for (pl in Repo.active.keys + listOfNotNull(Repo.playlist?.id)) App.prefs.plPut(pl, k(kind), "") }
    fun remove(kind: Int, v: Vod) {
        val pl = Repo.plOf(v)
        App.prefs.plPut(pl, k(kind), keys(pl, kind).filter { it != v.key }.joinToString("\n"))
    }
}

/** What the Teluma additions keep about a series is named by its playlist and key (intro, new episodes). */
internal fun seriesIdOf(v: Vod) = seriesId(if (v.pl != 0L) v.pl else Repo.playlist?.id ?: 0L, v.key)

/** The provider now lists [si]'s episodes: what "New episodes" compares (Teluma addition). */
internal fun learnEpisodes(v: Vod, si: SeriesInfo?) {
    val n = si?.seasons?.values?.sumOf { it.size } ?: return
    val pl = if (v.pl != 0L) v.pl else Repo.playlist?.id ?: return
    VodComfort.newEpisodes.known(seriesIdOf(v), n, v.key in VodHistory.keys(pl, Vod.SERIES), System.currentTimeMillis())
}

/** Details of the titles looked at, so that going back and forth over a wall asks the server once. */
private object InfoCache {
    val movies = HashMap<String, VodInfo?>()
    val series = HashMap<String, SeriesInfo?>()
}

/**
 * The content of Movies and Series, also that of My movies / My shows in My list: the details of the focused title
 * over a wall of posters headed by the name of the list and "1 / 200"; search and sorting at the top right.
 */
class VodWall(private val act: MainActivity, var kind: Int) {
    val backdrop = Backdrop(act)
    val header = VodHeader(act, 516)
    val grid = CardGrid(act)
    val gridTitle = TextView(act).apply { style(16f, Tm.WHITE); typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL); maxLines = 1; gravity = Gravity.CENTER_VERTICAL }
    val counter = TextView(act).apply { style(16f, Tm.GREY); maxLines = 1; gravity = Gravity.CENTER_VERTICAL }
    val empty = EmptyView(act, if (kind == Vod.MOVIE) R.drawable.ic_movie_outline else R.drawable.ic_series_outline)
    /** nothing to show: the wall then only needs the room it has */
    val blank get() = empty.visibility == View.VISIBLE
    /** what was watched of the films shown, by [Vod.key] */
    var progress: Map<String, Progress> = emptyMap()
        set(v) { field = Versions.share(v, others) }
    /** the other versions of the films shown, set before [progress] */
    var others: Map<String, List<Vod>> = emptyMap()
    /** search and sorting stand on one bar */
    private val tools = View(act).apply { background = android.graphics.drawable.GradientDrawable().apply { setColor(REST_DISC); cornerRadius = rpf(44f) } }
    // back from the search or the sorting the reference puts the focus on the wall again
    val search = IconButton(act, R.drawable.ic_search) { openSearch() }
    val sort = IconButton(act, R.drawable.ic_sort) { if (history) clearHistory() else sortPanel() }
    /** genre, year, rating (Teluma addition): only over the titles of a playlist, see [show] */
    private val filter = IconButton(act, R.drawable.ic_filter_alt) { openFilter() }
    private var filterPl = 0L
    /** the titles before the filter: what can be chosen is read from them */
    private var pool: List<Vod> = emptyList()
    /** the History category: the reference puts a bin there instead of the sorting */
    var history = false
        set(v) { field = v; sort.setIcon(if (v) R.drawable.ic_delete else R.drawable.ic_sort) }
    /** the history was cleared */
    var onCleared: (() -> Unit)? = null
    /** a playlist heading has the focus (several playlists on): its categories as rows of posters */
    val rows = CardRows(act)
    var last: View = grid
    var vods: List<Vod> = emptyList(); private set
    /** the sorting changed */
    var onSort: (() -> Unit)? = null
    /** Left from the search button */
    var onLeft: (() -> Unit)? = null

    /** The search button opens the search of the section; long Menu over the wall the search of everything (reference). */
    fun openSearch(global: Boolean = false) { last = body(); act.push(if (global) SearchScreen(act) else SearchScreen(act, kind)) }
    @Volatile private var infoGen = 0
    private val k get() = if (kind == Vod.MOVIE) 0 else 1

    private fun body(): View = if (rows.visibility == View.VISIBLE) rows else grid

    fun addTo(pane: FrameLayout) {
        pane.addView(backdrop, at(576, 0, -1, 756))
        pane.addView(header, at(56, 40, 1464, -2))
        pane.addView(tools, at(1700, 36, 176, 88))
        pane.addView(filter, at(1616, 40, 80, 80)); filter.visible(false)
        pane.addView(search, at(1704, 40, 80, 80)); pane.addView(sort, at(1792, 40, 80, 80))
        pane.addView(gridTitle, at(56, 534, -2, 43))
        pane.addView(counter, at(56, 534, -2, 43, Gravity.TOP or Gravity.END))
        pane.addView(grid, FrameLayout.LayoutParams(-1, -1).apply { topMargin = rp(575) })
        pane.addView(empty, EmptyView.place())
        pane.addView(rows, FrameLayout.LayoutParams(-1, -1).apply { topMargin = rp(531) })
        rows.visibility = View.GONE
        rows.dimWhenAway = false
        rows.onFocusChange = { rows.focused?.let { (r, i) -> showDetails(r.cards.getOrNull(i)?.tag as? Vod) } }
        rows.onClick = { r, i -> (r.cards.getOrNull(i)?.tag as? Vod)?.let { act.push(if (kind == Vod.MOVIE) MovieScreen(act, it) else SeriesScreen(act, it)) } }
        rows.onUp = { last = search; search.requestFocus() }
        grid.onFocusChange = { i -> counter.text = counterText(i + 1, vods.size); showDetails(vods.getOrNull(i)) }
        grid.onClick = { i -> vods.getOrNull(i)?.let { act.push(if (kind == Vod.MOVIE) MovieScreen(act, it) else SeriesScreen(act, it)) } }
        grid.onUp = { last = search; search.requestFocus() }
        // Left from the search button goes back to the categories (reference)
        search.onDir = { d -> when (d) { KeyEvent.KEYCODE_DPAD_RIGHT -> { last = sort; sort.requestFocus() }; KeyEvent.KEYCODE_DPAD_DOWN -> { last = body(); last.requestFocus() }; KeyEvent.KEYCODE_DPAD_LEFT -> if (filterPl != 0L) { last = filter; filter.requestFocus() } else onLeft?.invoke() } }
        filter.onDir = { d -> when (d) { KeyEvent.KEYCODE_DPAD_RIGHT -> { last = search; search.requestFocus() }; KeyEvent.KEYCODE_DPAD_DOWN -> { last = body(); last.requestFocus() }; KeyEvent.KEYCODE_DPAD_LEFT -> onLeft?.invoke() } }
        sort.onDir = { d -> when (d) { KeyEvent.KEYCODE_DPAD_LEFT -> { last = search; search.requestFocus() }; KeyEvent.KEYCODE_DPAD_DOWN -> { last = body(); last.requestFocus() } } }
    }

    fun focus() { if (blank && filterPl != 0L && last === grid) last = filter; last.requestFocus() }

    /** Shows or hides the whole wall (My list switches between it and its lists of programmes). */
    fun visible(on: Boolean) {
        for (v in listOf(backdrop, header, grid, tools, search, sort)) v.visible(on)
        filterOn(0L)
        if (!on) { empty.visible(false); gridTitle.visible(false); counter.visible(false); rows.visible(false) }
    }

    fun nameOf(v: Vod) = if (v.kind == Vod.EPISODE) v.series ?: v.name else v.name

    /**
     * The poster of [v], how far a film was watched on it; a series the viewer watches with episodes added since gets
     * "New episodes" (Teluma additions). The year is with the details: at the end of the name it only cut it short.
     */
    fun card(v: Vod) = Card(if (v.kind == Vod.MOVIE) Vod.shortName(v.name, v.year) else nameOf(v), v.img, VodHeader.rating(v.rating), v,
        progress = progress[v.key]?.takeIf { it.resumable }?.fraction ?: -1f, seen = progress[v.key]?.watched == true,
        corner = if (v.kind == Vod.SERIES && VodComfort.newEpisodes.hasNew(seriesIdOf(v))) act.getString(R.string.v_new_episodes)
            // (how long is left tells more than the bar alone)
            else progress[v.key]?.minutesLeft?.takeIf { it > 0 }?.let { act.getString(R.string.p_sleep_left, it) })

    /** The tags of the posters again (the background check of new episodes is done). */
    fun refreshTags() {
        if (grid.visibility != View.VISIBLE || vods.isEmpty()) return
        grid.items = cards(vods)
    }

    private fun cards(l: List<Vod>): List<Card> = LazyCards(l.size) { card(l[it]) }

    /** Back from a film: how far it was watched may have changed. */
    fun refreshProgress() {
        if (kind != Vod.MOVIE || vods.isEmpty()) return
        val pls = vods.mapTo(HashSet()) { Repo.plOf(it) }
        App.io.execute {
            val p = pls.flatMap { App.db.progressMap(it).entries }.associate { it.key to it.value }
            App.main.post { progress = p; refreshTags() }
        }
    }

    /** [l] in the order the sorting of the section asks for */
    fun sorted(l: List<Vod>): List<Vod> {
        val pl = Repo.playlist ?: return l
        return when (App.prefs.plInt(pl.id, "vsort$k", 0)) {
            1 -> l.sortedBy { nameOf(it).lowercase() }
            2 -> l.sortedByDescending { it.rating?.replace(',', '.')?.toFloatOrNull() ?: 0f }
            3 -> Vod.lastAdded(l)
            else -> l
        }
    }

    /** The categories of a playlist one under the other (focus on its heading). */
    fun showRows(r: List<CardRows.Row>) {
        filterOn(0L)
        rows.rows = r; rows.focusRow(0)
        rows.visibility = View.VISIBLE; grid.visibility = View.GONE; gridTitle.visible(false); counter.visible(false); empty.visible(r.isEmpty())
        last = rows
        showDetails(r.firstOrNull()?.cards?.firstOrNull()?.tag as? Vod)
    }

    /** the filter button, for the titles of playlist [pl] (0: none), in the accent colour while something is filtered */
    private fun filterOn(pl: Long, f: VodFilter = VodFilter.NONE) {
        filterPl = pl
        if (pl == 0L && last === filter) last = grid
        filter.visible(pl != 0L); filter.tint = if (f.on) com.thoxy.teluma.util.T.ACCENT else Tm.ICON
        (tools.layoutParams as FrameLayout.LayoutParams).let { it.width = rp(if (pl != 0L) 264 else 176); it.marginStart = rp(if (pl != 0L) 1612 else 1700); tools.layoutParams = it }
    }

    private fun openFilter() {
        val pl = filterPl.takeIf { it != 0L } ?: return
        filterPanel(act, pl, kind, pool, { onSort?.invoke() }) { last = if (blank) filter else body(); App.main.post { last.requestFocus() } }
    }

    /** the sentence of a wall without titles, when it is not the filter that left none */
    var none: CharSequence = ""

    /** [pl]: the playlist whose filter [f] made [l] of [pool]; 0 where there is no filter (My list, History) */
    fun show(l: List<Vod>, title: CharSequence, keepFocus: Boolean, pl: Long = 0L, f: VodFilter = VodFilter.NONE, pool: List<Vod> = l) {
        this.pool = pool
        filterOn(pl, f)
        if (pl != 0L) empty.text = if (f.on && pool.isNotEmpty()) act.getString(R.string.v_filter_empty, filterWords(act, f)) else none
        rows.visibility = View.GONE; grid.visibility = View.VISIBLE
        if (last === rows) last = grid
        val at = if (keepFocus) grid.focus else 0
        vods = l
        gridTitle.text = if (f.on) VodHeader.meta(title.toString(), filterWords(act, f)) else title
        grid.items = cards(l)
        grid.setFocus(at.coerceAtMost((l.size - 1).coerceAtLeast(0)))
        empty.visible(l.isEmpty()); gridTitle.visible(l.isNotEmpty()); counter.visible(l.isNotEmpty())
        counter.text = counterText(grid.focus + 1, l.size)
        showDetails(l.getOrNull(grid.focus))
        // nothing left by the filter: the focus is on what undoes it
        if (l.isEmpty() && f.on && last === grid) { val had = grid.isFocused; last = filter; if (had) filter.requestFocus() }
    }

    private val infoLoad = Runnable { loadInfo() }
    private var shown: Vod? = null

    /** Name and rating at once; the rest comes from the server once the focus has stayed a moment. */
    private fun showDetails(v: Vod?) {
        shown = v
        infoGen++
        App.main.removeCallbacks(infoLoad)
        if (v == null) { header.show(null, null, null, null, null, null); backdrop.url = null; return }
        val known = if (kind == Vod.MOVIE) InfoCache.movies.containsKey(v.key) else InfoCache.series.containsKey(v.key)
        if (known) bindInfo(v) else {
            // a film's year shows at once in the line under its name, which drops the year it ends with
            if (kind == Vod.MOVIE) header.show(Vod.shortName(nameOf(v), v.year), VodHeader.rating(v.rating), VodHeader.meta(v.year), null, null, null)
            else header.show(nameOf(v), VodHeader.rating(v.rating), null, null, null, null)
            App.main.postDelayed(infoLoad, 300)
        }
    }

    private fun loadInfo() {
        val v = shown ?: return
        val g = infoGen
        val kind = kind
        App.net.execute {
            // the focus went on to another title meanwhile
            if (g != infoGen) return@execute
            if (kind == Vod.MOVIE) { val i = OnlineMeta.movie(v, try { Repo.vodInfo(v) } catch (_: Throwable) { null }); synchronized(InfoCache) { InfoCache.movies[v.key] = i } }
            else {
                val base = try { Repo.seriesInfo(v) } catch (_: Throwable) { null }
                val had = VodComfort.newEpisodes.hasNew(seriesIdOf(v))
                learnEpisodes(v, base)
                if (VodComfort.newEpisodes.hasNew(seriesIdOf(v)) != had) App.main.post { refreshTags() }
                val i = OnlineMeta.series(v, base); synchronized(InfoCache) { InfoCache.series[v.key] = i }
            }
            App.main.post { if (g == infoGen) bindInfo(v) }
        }
    }

    private fun bindInfo(v: Vod) {
        if (kind == Vod.MOVIE) {
            val i = InfoCache.movies[v.key]
            header.show(Vod.shortName(nameOf(v), i?.year ?: v.year), VodHeader.rating(v.rating ?: i?.rating), VodHeader.meta(i?.year ?: v.year, VodHeader.duration(act, i?.durationSec ?: 0), i?.genre, i?.ratings),
                i?.cast, i?.director, i?.plot, i?.audio, i?.subs)
            backdrop.url = i?.backdrop ?: v.img
        } else {
            val s = InfoCache.series[v.key]
            val n = s?.seasons?.size ?: 0
            header.show(nameOf(v), VodHeader.rating(v.rating ?: s?.info?.rating), VodHeader.meta(if (n > 0) act.resources.getQuantityString(R.plurals.v_seasons, n, n) else null, s?.info?.genre, s?.info?.ratings),
                s?.info?.cast, s?.info?.director, s?.info?.plot, s?.info?.audio, s?.info?.subs)
            backdrop.url = s?.info?.backdrop ?: v.img
        }
    }

    private fun clearHistory() {
        act.confirm2(act.getString(R.string.p_clear_history_q), null, act.getString(R.string.p_clear), act.getString(R.string.v_cancel)) {
            VodHistory.clear(kind); onCleared?.invoke()
        }
    }

    private fun sortPanel() {
        val pl = Repo.playlist ?: return
        val cur = App.prefs.plInt(pl.id, "vsort$k", 0)
        val labels = listOf(R.string.v_sort_playlist, R.string.v_sort_name, R.string.v_sort_rating, R.string.v_sort_added)
        SidePanel(act, act.getString(R.string.v_sort), labels.mapIndexed { i, s ->
            MenuItem(act.getString(s), checked = i == cur) { App.prefs.plPut(pl.id, "vsort$k", i); onSort?.invoke() }
        }, initial = cur).apply { onClose = { last = body(); App.main.post { last.requestFocus() } } }.show()
    }
}

/**
 * Movies or series. Categories: My list, History, All, then those of the playlist; the content is a [VodWall].
 */
class TvVodScreen(act: MainActivity, private val kind: Int) : BrowseScreen(act, if (kind == Vod.MOVIE) MenuRail.MOVIES else MenuRail.SERIES) {
    private val k = if (kind == Vod.MOVIE) 0 else 1
    private val wall = VodWall(act, kind)
    private val grid get() = wall.grid

    /**
     * A row of the categories: My list, History, then for each playlist that is on (under its heading when there
     * are several) "All" and its categories. [id]: null = all; [ML] / [HIST]; [HEAD] for a heading.
     */
    private class Cat(val id: String?, val pl: Long, val label: String, /** titles in it, -1 while not known */ var count: Int = -1)
    private var catList: List<Cat> = emptyList()
    /** several playlists have this kind of content: their categories go under headings */
    private var heads = false
    private val catIds: List<String?> get() = catList.map { it.id }
    private var current = -1
    // read by the loads on App.io: each focus step on a category queues one, and those already left behind stop early
    @Volatile private var gen = 0
    private val folded: Set<Long> get() = (App.prefs.sv("vfold$k") ?: "").split(',').mapNotNull { it.toLongOrNull() }.toSet()

    override val fits get() = wall.blank

    init {
        wall.addTo(pane)
        wall.none = act.getString(if (kind == Vod.MOVIE) R.string.v_no_movies else R.string.v_no_series)
        wall.empty.text = wall.none
        wall.onSort = { select(current, force = true) }
        wall.onCleared = { select(current, force = true) }
        cats.onFocusChange = { i -> select(i) }
        cats.onLongClick = { i -> categoryMenu(i) }
        // Menu on a category asks the same as long OK (reference)
        cats.onMenu = { categoryMenu(cats.focus) }
        grid.onLeft = { setState(CATS) }
        wall.rows.onLeft = { setState(CATS) }
        wall.onLeft = { setState(CATS) }
        // several playlists: headings drawn as the reference (My list and History in the same type, without chevron)
        val head = GroupRowPainter(act, Tm.WHITE, Tm.BLACK, Tm.GREY)
        val medium = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        val tC = com.thoxy.teluma.util.tp(16f, Tm.WHITE); val tCF = com.thoxy.teluma.util.tp(16f, Tm.BLACK)
        val tN = com.thoxy.teluma.util.tp(14f, Tm.GREY); val tNF = com.thoxy.teluma.util.tp(14f, 0xFF4A5260.toInt())
        val tM = com.thoxy.teluma.util.tp(16f, Tm.WHITE).apply { typeface = medium }; val tMF = com.thoxy.teluma.util.tp(16f, Tm.BLACK).apply { typeface = medium }
        cats.heightOf = { i -> catList.getOrNull(i)?.let { c -> if (heads && (c.id == HEAD || c.id == ML || c.id == HIST)) rp(80) else rp(77) } ?: rp(77) }
        cats.binder = { c: android.graphics.Canvas, i: Int, r: android.graphics.RectF, f: Boolean ->
            val cat = catList.getOrNull(i)
            when {
                cat != null && cat.id == HEAD ->
                    head.drawHeader(c, com.thoxy.teluma.data.Group(cat.label, emptyList(), com.thoxy.teluma.data.Group.HEADER, HEAD, pl = cat.pl), r, f, cat.pl in folded)
                cat != null && heads && (cat.id == ML || cat.id == HIST) -> c.textAt(cat.label, r.left + rpf(24f), r.centerY(), if (f) tMF else tM, r.width() - rpf(40f))
                else -> {
                    // how many titles, as the groups of the guide tell their channels (same setting)
                    var room = r.width() - rpf(64f)
                    if (cat != null && cat.count >= 0 && App.prefs.groupCounts) {
                        val n = cat.count.toString(); val p = if (f) tNF else tN; val w = p.measureText(n)
                        c.textAt(n, r.right - rpf(24f) - w, r.centerY(), p, w + 1f)
                        room -= w + rpf(8f)
                    }
                    c.textAt(cat?.label, r.left + rpf(if (heads) 48f else 24f), r.centerY(), if (f) tCF else tC, room - rpf(if (heads) 24f else 0f))
                }
            }
        }
        cats.onClick = { i ->
            val cat = catList.getOrNull(i)
            if (cat != null && cat.id == HEAD) {
                // OK on a playlist heading folds or unfolds its categories
                val f = folded
                App.prefs.setSv("vfold$k", (if (cat.pl in f) f - cat.pl else f + cat.pl).joinToString(","))
                loadCategories(null, focusHead = cat.pl)
            } else setState(CONTENT)
        }
        loadCategories(null)
        if (kind == Vod.SERIES) checkNewEpisodes()
    }

    /**
     * Teluma addition: the series the viewer watches are asked again for their episodes (one after the other, each at
     * most every few hours, a few of them), so that their posters say "New episodes" when the provider added some.
     */
    private fun checkNewEpisodes() {
        App.io.execute {
            if (com.thoxy.teluma.feature.EpisodeCheck.run { v, si -> synchronized(InfoCache) { if (!OnlineMeta.enabled) InfoCache.series[v.key] = si } }) App.main.post { wall.refreshTags() }
        }
    }

    private fun loadCategories(keep: String?, focusHead: Long = 0) {
        val pl = Repo.playlist ?: return
        // every playlist that is on (with one IPTV playlist, the Jellyfin accounts next to it)
        val pls = Repo.activePlaylists().ifEmpty { listOf(pl) }
        App.io.execute {
            val per = pls.map { it to Repo.vodCategories(it, kind) }
            // the rows a Jellyfin server makes, right after "All"
            val rows = pls.filter { it.isJellyfin }.flatMap { p ->
                SHELVES.map { (id, row, label) -> Cat(id, p.id, act.getString(label), JellyfinSync.shelfTitles(p.id, row, kind).size) }
            }.filter { it.count > 0 }
            val want = if (kind == Vod.MOVIE) MyList.MOVIE else MyList.SERIES
            val mine = App.db.myList(pls.mapTo(HashSet()) { it.id }).count { it.kind == want }
            val seen = pls.sumOf { VodHistory.keys(it.id, kind).size }
            App.main.post {
                val l = ArrayList<Cat>()
                l += Cat(ML, 0, act.getString(R.string.v_mylist), mine); l += Cat(HIST, 0, act.getString(R.string.v_history), seen)
                val all = act.getString(if (kind == Vod.MOVIE) R.string.v_all_movies else R.string.v_all_series)
                val f = folded
                // a playlist without movies (or series) is left out; headings only when several remain (reference)
                val withVod = per.filter { it.second.isNotEmpty() }
                heads = withVod.size > 1
                for ((p, g) in withVod) {
                    if (heads) l += Cat(HEAD, p.id, p.name)
                    if (heads && p.id in f) continue
                    l += Cat(null, p.id, all)
                    l += rows.filter { it.pl == p.id }
                    g.forEach { l += Cat(it.first, p.id, it.first, it.second) }
                }
                catList = l
                catLabels = l.map { it.label }
                cats.relayoutRows()
                val i = when {
                    focusHead != 0L -> l.indexOfFirst { it.id == HEAD && it.pl == focusHead }
                    keep != null -> l.indexOfFirst { it.id == keep }
                    // several playlists: the reference opens on "All" of the playlist where something was watched (history),
                    // on the heading of the first playlist before that
                    l.any { it.id == HEAD } -> withVod.map { it.first }.firstOrNull { VodHistory.keys(it.id, kind).isNotEmpty() }
                        ?.let { p -> l.indexOfFirst { it.id == null && it.pl == p.id } }?.takeIf { it >= 0 }
                        ?: l.indexOfFirst { it.id == HEAD }
                    else -> 2
                }.let { if (it < 0) 2.coerceAtMost(l.size - 1) else it }
                cats.setFocus(i)
                select(i, force = true)
            }
        }
    }

    private fun select(i: Int, force: Boolean = false, keepFocus: Boolean = false) {
        val cat = catList.getOrNull(i) ?: return
        if (i == current && !force) return
        current = i
        val id = cat.id
        val title = cat.label
        val g = ++gen
        App.io.execute {
            // a later focus step queued its own load: this one is not shown, so it does not read anything either
            if (g != gen) return@execute
            // the playlists are a query, read here rather than on the main thread at each focus step
            val pls = Repo.activePlaylists().ifEmpty { listOfNotNull(Repo.playlist) }
            if (id == HEAD) {
                // a heading: the categories of that playlist one under the other
                val p = pls.firstOrNull { it.id == cat.pl } ?: return@execute
                val lead = if (!p.isJellyfin) emptyList() else SHELVES.map { (_, row, label) -> act.getString(label) to JellyfinSync.shelfTitles(p.id, row, kind) }
                val rows = (lead.asSequence() + Repo.vodCategories(p, kind).asSequence().map { (c, _) -> c to App.db.vods(p.id, kind, c).let { v -> if (kind == Vod.MOVIE && Versions.on) Versions.group(v.take(90)).films.onEach { it.film = true } else v }.take(30) }).mapNotNull { (c, v) ->
                    if (v.isEmpty()) null else CardRows.Row(c, v.map { wall.card(it) }, poster = true)
                }.toList()
                App.main.post { if (g == gen) { wall.showRows(rows); relayout() } }
                return@execute
            }
            var l: List<Vod> = when (id) {
                ML -> pls.flatMap { p -> App.db.myList(p.id).filter { it.kind == (if (kind == Vod.MOVIE) MyList.MOVIE else MyList.SERIES) }.mapNotNull { e -> MyList.vodOf(e)?.also { if (it.pl == 0L) it.pl = p.id } } }
                // the titles of the history only (at most 100), in the order of the history
                HIST -> pls.flatMap { p ->
                    val keys = VodHistory.keys(p.id, kind)
                    if (keys.isEmpty()) emptyList<Vod>() else { val by = App.db.vodsByKeys(p.id, kind, keys).associateBy { it.key }; keys.mapNotNull { by[it] } }
                }
                CONT, NEW -> JellyfinSync.shelfTitles(cat.pl, SHELVES.first { it.first == id }.second, kind)
                null -> {
                    // "All": the categories one after the other, each in the order of the playlist
                    val p = pls.firstOrNull { it.id == cat.pl } ?: pls.first()
                    val order = Repo.vodCategories(p, kind).withIndex().associate { it.value.first to it.index }
                    // a title of several categories is there once, in the first one shown
                    App.db.vods(p.id, kind, null).mapNotNull { v -> v.groups.firstNotNullOfOrNull { order[it] }?.let { v to it } }.sortedBy { it.second }.map { it.first }
                }
                else -> App.db.vods(cat.pl.takeIf { it != 0L } ?: pls.first().id, kind, id)
            }
            if (g != gen) return@execute
            // the filter is for the titles of a playlist, not for what the viewer or the server put together
            val own = id == null || id != ML && id != HIST && id != CONT && id != NEW
            val from = if (own) cat.pl.takeIf { it != 0L } ?: pls.first().id else 0L
            val filter = if (own) VodFilter.of(from, kind) else VodFilter.NONE
            val pool = l
            l = filter.apply(l)
            if (own || id == ML) l = wall.sorted(l)
            val same = if (own && kind == Vod.MOVIE && Versions.on) Versions.group(l).also { x -> l = x.films; l.forEach { it.film = true } }.others else emptyMap()
            val prog = if (kind == Vod.MOVIE) pls.flatMap { App.db.progressMap(it.id).entries }.associate { it.key to it.value } else emptyMap()
            if (g != gen) return@execute
            App.main.post {
                if (g != gen) return@post
                wall.history = id == HIST; wall.others = same; wall.progress = prog; if (!own) wall.empty.text = wall.none
                wall.show(l, title, keepFocus, from, filter, pool)
                cat.count = pool.size; cats.invalidate()
                relayout()
            }
        }
    }

    /** Long OK or Menu on a category of the playlist asks at once whether to hide it (no menu in between). */
    private fun categoryMenu(i: Int) {
        val cat = catList.getOrNull(i) ?: return
        val id = cat.id ?: return
        if (id == ML || id == HIST || id == HEAD || id == CONT || id == NEW) return
        val pl = if (cat.pl != 0L) cat.pl else Repo.playlist?.id ?: return
        act.confirm2(act.getString(R.string.v_hide_group_q), act.getString(R.string.v_hide_group_sub), act.getString(R.string.v_hide_group), act.getString(R.string.v_cancel)) {
            App.io.execute { App.db.setFlag(pl, "hide", "vg$k:$id", true); App.main.post { current = -1; loadCategories(null) } }
        }
    }

    override fun focusContent() { wall.focus() }

    /** a held Back does nothing in Movies and Series (reference; My list and Recordings go back) */
    override val ignoreLongBack get() = true

    private var menuHeld = false

    /** Long Menu over the content opens the search of everything (the categories ignore it). */
    override fun onKey(e: KeyEvent): Boolean {
        if (e.keyCode != KeyEvent.KEYCODE_MENU || state != CONTENT) return false
        if (e.repeatCount == 0) { menuHeld = false; return false }
        if (!menuHeld && ListPane.heldLong(e)) { menuHeld = true; wall.openSearch(global = true) }
        return true
    }

    override fun onState() { if (state != CONTENT) wall.last = grid }

    override fun onShow() {
        super.onShow()
        // back from a page: My list and History may have changed there
        val id = catIds.getOrNull(current)
        if (id == ML || id == HIST) select(current, force = true, keepFocus = true) else wall.refreshProgress()
        JellyfinSync.refresh(shelvesChanged)
    }

    /** A Jellyfin server's rows moved (watched elsewhere, or just now here): a wall being browsed is not taken from under the focus. */
    private val shelvesChanged = Runnable {
        if (act.top !== this@TvVodScreen) return@Runnable
        val id = catIds.getOrNull(current)
        when {
            id == CONT -> select(current, force = true, keepFocus = true)
            state != CONTENT && catList.isNotEmpty() && cats.hasFocus() -> refreshShelves()
            else -> wall.refreshProgress()
        }
    }

    /** The lines of the server's rows as they are now; the others, and the one under the focus, stay. */
    private fun refreshShelves() {
        val pls = catList.filter { it.id == null }.map { it.pl }
        App.io.execute {
            val now = pls.associateWith { p -> SHELVES.map { (id, row, label) -> Cat(id, p, act.getString(label), JellyfinSync.shelfTitles(p, row, kind).size) }.filter { it.count > 0 } }
            App.main.post {
                val cur = catList.getOrNull(current) ?: return@post
                val l = ArrayList<Cat>()
                for (c in catList) { if (c.id == CONT || c.id == NEW) continue; l += c; if (c.id == null) l += now[c.pl].orEmpty() }
                val i = l.indexOfFirst { it.id == cur.id && it.pl == cur.pl }
                if (i < 0 || l.map { it.id to it.pl } == catList.map { it.id to it.pl }) { wall.refreshProgress(); return@post }
                catList = l; catLabels = l.map { it.label }
                current = i
                cats.relayoutRows(); cats.setFocus(i)
                wall.refreshProgress()
            }
        }
    }

    companion object {
        /** the rows of a Jellyfin server: "Continue watching" and "Recently added" */
        const val CONT = "\u0000cont"
        const val NEW = "\u0000new"
        val SHELVES = listOf(Triple(CONT, JellyfinSync.CONTINUE, R.string.continue_watching), Triple(NEW, JellyfinSync.ADDED, R.string.v_recently_added))
        const val ML = "\u0000ml"
        const val HIST = "\u0000hist"
        const val HEAD = "\u0000head"
    }
}

/** What the pages of a movie and of a series share: details at the top left, backdrop, buttons at 408 dp. */
abstract class TvDetailScreen(act: MainActivity, first: Vod) : Screen(act) {
    internal val versions = FilmVersions(act, first)
    /** the version on the page */
    protected val vod get() = versions.vod
    protected val root = FrameLayout(act)
    override val view: View get() = root
    protected val backdrop = Backdrop(act)
    protected val header = VodHeader(act, 756)
    protected val poster = ArtView(act, radius = 12f)
    protected val bar = ButtonBar(act)
    protected var inList = false
    protected val name get() = if (vod.kind == Vod.EPISODE) vod.series ?: vod.name else vod.name

    /** Similar titles (Teluma addition): under the buttons, their heads showing at the bottom of the screen */
    protected val similar = CardRows(act)
    protected var stage = BUTTONS
        private set

    init {
        root.setBackgroundColor(Tm.BG)
        root.addView(backdrop, at(576, 0, -1, 756))
        // the title's poster at the left of its details (this app's own: the page is recognised at a glance, and a
        // title without much text no longer leaves the top of the screen empty)
        root.addView(poster, at(56, 48, 448, 672))
        root.addView(header, at(56 + 448 + 56, 40, 1920 - 56 - 448 - 56 - 56, -2))
        root.addView(similar, FrameLayout.LayoutParams(-1, -1).apply { topMargin = rp(938) })
        root.addView(bar, at(0, 792, -1, 140))
        poster.url = vod.img
        backdrop.url = vod.img
        // a film: its year at once in the line under its name, which drops the year it ends with (series: the seasons go there)
        if (vod.kind == Vod.MOVIE) header.show(Vod.shortName(name, vod.year), VodHeader.rating(vod.rating), VodHeader.meta(vod.year), null, null, null)
        else header.show(name, VodHeader.rating(vod.rating), null, null, null, null)
        similar.visible(false)
        similar.dimAlpha = 120
        // the focused poster grows: clear of the heading and of the bottom of the screen; the others keep their place
        similar.cardsTop = 72f; similar.centred = true
        similar.onUp = { go(before) }
        similar.onClick = { r, i -> (r.cards.getOrNull(i)?.tag as? Vod)?.let { act.push(if (it.kind == Vod.MOVIE) MovieScreen(act, it) else SeriesScreen(act, it)) } }
        bar.onDown = { down() }
        App.io.execute {
            val l = try { Similar.of(vod) } catch (_: Throwable) { emptyList() }
            if (l.isNotEmpty()) App.main.post {
                near = CardRows.Row(act.getString(R.string.v_similar), l.map(::posterCard), poster = true)
                posters()
            }
        }
    }

    /** the saga of the film (TMDB, the viewer's key) over its similar titles */
    private var saga: CardRows.Row? = null
    private var near: CardRows.Row? = null
    protected var cast: List<Credits.Person> = emptyList(); private set

    private fun posters() {
        val on = similar.focused?.first
        similar.rows = listOfNotNull(saga, near)
        // what came meanwhile does not take the focus from the row that has it
        similar.focusRow(similar.rows.indexOf(on).coerceAtLeast(0))
        arrange()
    }

    /** The actors and the saga, once the details are known. */
    protected fun credits(info: VodInfo?) = loadCredits(vod, info) { people, name, films ->
        if (cast.isEmpty() && people.isNotEmpty()) { cast = people; buttons() }
        if (name != null) { saga = CardRows.Row(name, films.map(::posterCard), poster = true); posters() }
    }

    protected fun castButton(): ButtonBar.Btn? = if (cast.isEmpty()) null else
        ButtonBar.Btn(R.drawable.ic_person, act.getString(R.string.v_cast), round = true) { castPanel(act, cast) }

    /** Down from the buttons */
    protected open fun down() { if (similar.rows.isNotEmpty()) go(SIMILAR) }

    /** where Up from the similar titles goes back to */
    private var before = BUTTONS

    /** What has the focus: the part of the page it belongs to comes up, the buttons and what is above it leave. */
    protected fun go(s: Int) {
        if (s == SIMILAR) before = stage
        stage = s
        arrange()
        focusStage()
    }

    protected open fun focusStage() { if (stage == SIMILAR) similar.requestFocus() else bar.requestFocus() }

    /** the similar titles show their heads under the buttons, unless something else is there */
    protected open val similarWaits get() = stage == BUTTONS

    protected open fun arrange() {
        bar.visible(stage == BUTTONS)
        similar.visible(similar.rows.isNotEmpty() && (stage == SIMILAR || similarWaits))
        (similar.layoutParams as FrameLayout.LayoutParams).topMargin = rp(if (stage == SIMILAR) 556 else 938)
        similar.requestLayout()
        header.plotBottom = if (stage == BUTTONS) 756 else 516
        // what comes up needs the room: the poster gets smaller above it
        val h = when (stage) { BUTTONS -> 672; SIMILAR -> 480; else -> 540 }
        (poster.layoutParams as FrameLayout.LayoutParams).apply { height = rp(h); width = rp(h * 2 / 3) }
        poster.requestLayout()
    }

    protected fun listButton() = ButtonBar.Btn(if (inList) R.drawable.ic_bookmark_remove else R.drawable.ic_bookmark_add,
        act.getString(if (inList) R.string.v_remove_mylist else R.string.v_add_mylist), round = true) {
        MyList.toggle(MyList.entryOf(listed ?: vod)) { on -> listed = if (on) vod else null; inList = on; act.toast(act.getString(if (on) R.string.v_added_mylist else R.string.v_removed_mylist)); buttons() }
    }

    /** the provider's trailer, else a search on YouTube; long OK: the search ([com.thoxy.teluma.feature.Trailer]) */
    protected fun trailerButton(year: () -> String?, trailer: () -> String?): ButtonBar.Btn {
        fun open(search: Boolean) { if (!com.thoxy.teluma.feature.Trailer.open(act, trailer(), name, vod.year ?: year(), search)) act.toast(act.getString(R.string.v_trailer_failed)) }
        return ButtonBar.Btn(R.drawable.ic_trailer, act.getString(R.string.v_trailer), { open(true) }, round = true) { open(false) }
    }

    /** Keeps the title to watch offline (Teluma addition), or what becomes of it. */
    protected fun downloadButton(play: () -> Unit, add: () -> Unit): ButtonBar.Btn {
        val d = com.thoxy.teluma.feature.Downloads.of(Repo.plOf(vod), vod.key)
        return ButtonBar.Btn(if (d?.state == com.thoxy.teluma.data.Db.Download.DONE) R.drawable.ic_file else R.drawable.ic_download, d?.let { act.downloadState(it) } ?: act.getString(R.string.dl_download), round = true) {
            if (d == null) add() else act.downloadPanel(d, play)
        }
    }

    protected fun externalButton(url: () -> String?) = ButtonBar.Btn(R.drawable.ic_external, act.getString(R.string.v_external), round = true) {
        url()?.let { u -> act.openExternalGated(u, name, Repo.playlistOf(vod), vod = true) }
    }

    protected fun loadListState(then: () -> Unit) {
        App.io.execute { val v = versions.listed(); App.main.post { listed = v; inList = v != null; then() } }
    }

    /** the version of the film kept in My list */
    private var listed: Vod? = null

    /** Last button while the title is in the history; it leaves the page as it is, the focus on the button before. */
    protected fun historyButton(kind: Int): ButtonBar.Btn? = if (!VodHistory.has(kind, vod)) null else
        ButtonBar.Btn(R.drawable.ic_delete, act.getString(R.string.v_remove_history), round = true) { VodHistory.remove(kind, vod); buttons() }

    protected abstract fun buttons()

    override fun onKey(e: KeyEvent): Boolean = e.keyCode == KeyEvent.KEYCODE_MENU

    override val ignoreLongBack get() = true

    companion object {
        const val BUTTONS = 0
        const val SEASONS = 1
        const val EPISODES = 2
        const val SIMILAR = 3
    }
}

/** Movie page: Watch (or Resume and Play from beginning) - Open in external player - Watch trailer - My list. */
class TvMovieScreen(act: MainActivity, first: Vod) : TvDetailScreen(act, first) {
    private var info: VodInfo? = null
    private var resume: Progress? = null
    private var seen = false
    private val downloads = DownloadWatch({ com.thoxy.teluma.feature.Downloads.of(Repo.plOf(vod), vod.key)?.let { act.downloadState(it) } }) { buttons() }

    override fun onDestroy() { super.onDestroy(); downloads.stop() }

    init {
        buttons()
        versions.onChange = { info = null; load(); buttons() }
        versions.load { if (versions.label != null) { loadProgress(); versions.pull { loadProgress() } } }
        load()
    }

    private fun load() {
        val vod = vod
        App.net.execute {
            val i = OnlineMeta.movie(vod, try { Repo.vodInfo(vod) } catch (_: Throwable) { null })
            App.main.post {
                if (vod !== this.vod) return@post
                info = i
                header.show(Vod.shortName(name, i?.year ?: vod.year), VodHeader.rating(vod.rating ?: i?.rating), VodHeader.meta(i?.year ?: vod.year, VodHeader.duration(act, i?.durationSec ?: 0), i?.genre, i?.ratings),
                    i?.cast, i?.director, i?.plot, i?.audio, i?.subs)
                backdrop.url = i?.backdrop ?: vod.img
                if (cast.isEmpty()) credits(i)
            }
        }
    }

    override fun buttons() {
        val r = resume
        bar.buttons = buildList {
            if (r != null && App.prefs.vodResume) {
                add(ButtonBar.Btn(R.drawable.ic_play_arrow, act.getString(R.string.v_resume), { act.pickEngine { play(r.pos) } }) { play(r.pos) })
                add(ButtonBar.Btn(R.drawable.ic_start, act.getString(R.string.v_watch_start), { act.pickEngine { play(0) } }) { play(0) })
            } else add(ButtonBar.Btn(R.drawable.ic_play_arrow, act.getString(R.string.v_watch), { act.pickEngine { play(0) } }) { play(0) })
            versions.label?.let { add(ButtonBar.Btn(R.drawable.ic_layers, act.getString(R.string.v_version_is, it)) { versions.pick() }) }
            add(externalButton { vod.url })
            add(trailerButton({ info?.year }) { info?.trailer })
            add(listButton())
            if (vod.url != null) add(downloadButton({ play(resume?.pos?.takeIf { App.prefs.vodResume } ?: 0) }) { com.thoxy.teluma.feature.Downloads.film(act, vod, vod.year ?: info?.year, info?.durationSec ?: 0) })
            if (vod.url != null) add(ButtonBar.Btn(if (seen) R.drawable.ic_check_circle else R.drawable.ic_check, act.getString(if (seen) R.string.v_mark_unseen else R.string.v_mark_seen), round = true) {
                versions.mark(!seen, info) { loadProgress() }
            })
            castButton()?.let { add(it) }
            historyButton(Vod.MOVIE)?.let { add(it) }
        }
    }

    private fun play(at: Long) {
        val url = vod.url ?: return
        VodHistory.add(Vod.MOVIE, vod)
        act.play(Playing(Playing.VOD, vod.name, url, resumeKey = vod.key, img = vod.img, subtitle = vod.year, startMs = at,
            vod = VodRef(null, vod.name, vod.year ?: info?.year, imdbId = info?.imdbId, tmdbId = info?.tmdbId ?: vod.tmdbId), pl = vod.pl.takeIf { it != 0L }))
        act.push(act.player())
    }

    override fun onShow() {
        focusStage()
        loadProgress()
        versions.pull { loadProgress() }
    }

    private fun loadProgress() = App.io.execute {
        val all = versions.progress(); val p = all?.takeIf { it.resumable }
        App.main.post { val had = resume != null; resume = p; seen = all?.watched == true; if (had != (p != null)) bar.setFocus(0); loadListState { buttons() } }
    }
}

/**
 * Series page, as the reference 6.0: Watch S1 E1 - Open in external player - Watch trailer - My list, and under them the
 * seasons as chips over the episodes of the one chosen. Down from the buttons brings them up (the buttons leave the
 * screen); the focused episode has its name, its length and its place at the bottom, its story in place of the series'.
 */
class TvSeriesScreen(act: MainActivity, first: Vod) : TvDetailScreen(act, first) {
    private val rows = CardRows(act)
    private var data: Map<Int, List<Episode>> = emptyMap()
    private var progress: Map<String, Progress> = emptyMap()
    private var info: VodInfo? = null
    /** the server answered: whether there are episodes is known */
    private var loaded = false
    private val chips = SeasonChips(act)
    private val epName = TextView(act).apply { style(16f, Tm.WHITE); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; gravity = Gravity.CENTER_VERTICAL }
    private val epPlace = TextView(act).apply { style(16f, Tm.GREY); maxLines = 1; gravity = Gravity.CENTER_VERTICAL }
    /** the focused episode of each season */
    private val kept = HashMap<Int, Int>()
    private val inRows get() = stage == EPISODES
    private val menu = OptionsMenu(act)
    private val downloads = DownloadWatch({ all.map { com.thoxy.teluma.feature.Downloads.of(Repo.plOf(vod), it.key)?.state } }) { season(chips.current) }

    override fun onDestroy() { super.onDestroy(); downloads.stop() }

    init {
        root.addView(chips, at(0, 938, -1, 64))
        root.addView(rows, FrameLayout.LayoutParams(-1, -1).apply { topMargin = rp(1004) })
        root.addView(epName, at(56, 1006, 1500, 48))
        root.addView(epPlace, at(56, 1006, -2, 48, Gravity.TOP or Gravity.END))
        epName.visible(false); epPlace.visible(false)
        rows.wrap = true
        rows.headings = false; rows.counter = false; rows.cardsTop = 20f
        chips.onUp = { go(BUTTONS) }
        chips.onDown = { go(EPISODES) }
        chips.onPick = { season(it) }
        rows.onUp = { go(SEASONS) }
        rows.onDown = { if (similar.rows.isNotEmpty()) go(SIMILAR) }
        rows.onFocusChange = { rows.focused?.let { kept[chips.current] = it.second }; episodeLine() }
        // the reference resumes a started episode at once (a seen one starts again)
        rows.onClick = { r, i -> (r.cards[i].tag as? Episode)?.let { play(it, ask = false) } }
        // long OK (and Menu) on an episode: its small menu (reference)
        rows.onLongClick = { r, i -> (r.cards[i].tag as? Episode)?.let { epMenu(it) } }
        root.addView(menu, FrameLayout.LayoutParams(rp(480), rp(MENU_H)))
        menu.onClose = { closeMenu() }
        buttons()
        load()
    }

    private companion object {
        /** the chips of the seasons and the episodes once they are up (reference px) */
        const val CHIPS = 622
        const val ROWS = 688
        /** the menu of an episode: seven rows */
        const val MENU_H = 576
    }

    private var menuFor: Episode? = null
    private var menuKey = false

    private fun epMenu(e: Episode) {
        menuFor = e
        val seen = progress[e.key]?.watched == true
        val season = data[e.season].orEmpty()
        val all = season.isNotEmpty() && season.all { progress[it.key]?.watched == true }
        val seriesSeen = this.all.all { progress[it.key]?.watched == true }
        val dl = com.thoxy.teluma.feature.Downloads.of(Repo.plOf(vod), e.key)
        menu.labels = listOf(act.getString(R.string.v_external), act.getString(if (seen) R.string.v_mark_unseen else R.string.v_mark_seen),
            act.getString(if (all) R.string.v_season_unseen else R.string.v_season_seen),
            act.getString(R.string.v_before_seen), act.getString(if (seriesSeen) R.string.v_series_unseen else R.string.v_series_seen),
            dl?.let { act.downloadState(it) } ?: act.getString(R.string.dl_download), act.getString(R.string.dl_season))
        menu.onPick = { i ->
            closeMenu()
            when (i) {
                0 -> act.openExternalGated(e.url, name, Repo.playlistOf(vod), vod = true)
                1 -> mark(listOf(e), !seen)
                2 -> mark(season, !all)
                3 -> mark(this.all.let { l -> l.take(l.indexOf(e) + 1) }, true)
                4 -> mark(this.all, !seriesSeen)
                5 -> if (dl != null) act.downloadPanel(dl) { play(e, ask = false) } else com.thoxy.teluma.feature.Downloads.episodes(act, vod, listOf(e), vod.year ?: info?.year)
                else -> com.thoxy.teluma.feature.Downloads.episodes(act, vod, season, vod.year ?: info?.year)
            }
        }
        // just above the focused card (its frame starts 4 px over the picture), 4 px in from its left
        (menu.layoutParams as FrameLayout.LayoutParams).apply { marginStart = rp(56); topMargin = rp(ROWS + 18 - MENU_H); menu.layoutParams = this }
        rows.looksFocused = true
        menu.open()
    }

    private fun mark(l: List<Episode>, on: Boolean) =
        Seen.mark(Repo.plOf(vod), l.map { Seen.Title(it.key, it.title, it.img ?: vod.img, it.url, it.durationSec, refOf(it)) }, on) { loadProgress() }

    private fun refOf(e: Episode) = VodRef(seriesIdOf(vod), name, vod.year ?: info?.year, e.season, e.num, info?.imdbId, info?.tmdbId ?: vod.tmdbId)

    private fun closeMenu() { if (!menu.isOpen) return; menu.close(); rows.looksFocused = false; rows.requestFocus() }

    /** Menu on an episode card opens its menu when the key comes up (held, it does nothing: reference). */
    override fun onKey(e: KeyEvent): Boolean {
        if (e.keyCode == KeyEvent.KEYCODE_MENU && menu.isOpen) { if (e.repeatCount == 0) closeMenu(); menuKey = false; return true }
        if (e.keyCode == KeyEvent.KEYCODE_MENU && e.repeatCount == 0) menuKey = inRows && rows.isFocused
        return super.onKey(e)
    }

    override fun onKeyUp(e: KeyEvent): Boolean {
        if (e.keyCode != KeyEvent.KEYCODE_MENU || !menuKey) return false
        menuKey = false
        if (!ListPane.heldLong(e)) rows.focused?.let { (r, i) -> (r.cards.getOrNull(i)?.tag as? Episode)?.let { epMenu(it) } }
        return true
    }

    override fun onBack(): Boolean { if (menu.isOpen) { closeMenu(); return true }; return false }

    override fun down() { if (data.isNotEmpty()) go(SEASONS) else super.down() }

    override fun focusStage() {
        when (stage) { SEASONS -> chips.requestFocus(); EPISODES -> rows.requestFocus(); else -> super.focusStage() }
        episodeLine()
    }

    override val similarWaits get() = stage == BUTTONS && loaded && data.isEmpty()

    override fun arrange() {
        super.arrange()
        val up = stage == SEASONS || stage == EPISODES
        val on = data.isNotEmpty() && stage != SIMILAR
        chips.visible(on); rows.visible(on); epName.visible(on && up); epPlace.visible(on && up)
        (chips.layoutParams as FrameLayout.LayoutParams).topMargin = rp(if (up) CHIPS else 938)
        (rows.layoutParams as FrameLayout.LayoutParams).topMargin = rp(if (up) ROWS else 1004)
        chips.requestLayout(); rows.requestLayout()
        // the seasons stay readable while their chips have the focus
        rows.dimAlpha = if (up) 178 else 90
    }

    /** the line at the bottom, and the story of the focused episode while the episodes have the focus */
    private fun episodeLine() {
        val (r, i) = rows.focused ?: return
        val e = r.cards.getOrNull(i)?.tag as? Episode ?: return
        epName.text = android.text.SpannableStringBuilder("E${e.num}. ${e.title}").apply {
            VodHeader.duration(act, e.durationSec)?.let { d ->
                append("   ")
                val from = length
                append(d)
                setSpan(android.text.style.ForegroundColorSpan(Tm.GREY), from, length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        epPlace.text = counterText(i + 1, r.cards.size)
        header.episode(if (stage == EPISODES) e.plot else null)
    }

    private fun load() {
        val pl = Repo.playlist ?: return
        val vod = vod
        App.net.execute {
            val base: SeriesInfo? = try { Repo.seriesInfo(vod) } catch (_: Throwable) { null }
            learnEpisodes(vod, base)
            val si = OnlineMeta.series(vod, base)
            val eps: Map<Int, List<Episode>> = (si?.seasons ?: if (vod.kind == Vod.EPISODE && vod.series != null) {
                App.db.m3uEpisodes(if (vod.pl != 0L) vod.pl else pl.id, vod.series).filter { it.url != null }.map { Episode(it.url!!, it.season, it.episode, it.name, it.url, null, it.img, 0) }
                    .groupBy { it.season }.toSortedMap()
            } else emptyMap()).ifEmpty { com.thoxy.teluma.feature.Downloads.episodes(vod) }
            val prog = App.db.progressMap(Repo.plOf(vod))
            App.main.post {
                loaded = true; data = eps; progress = prog; info = si?.info
                val n = eps.size
                header.show(name, VodHeader.rating(vod.rating ?: si?.info?.rating), VodHeader.meta(if (n > 0) act.resources.getQuantityString(R.plurals.v_seasons, n, n) else null, si?.info?.genre, si?.info?.ratings),
                    si?.info?.cast, si?.info?.director, si?.info?.plot, si?.info?.audio, si?.info?.subs)
                backdrop.url = si?.info?.backdrop ?: vod.img
                cards()
                buttons()
                credits(si?.info)
            }
        }
    }

    private val all get() = data.values.flatten()

    /**
     * The episode to go on with (reference): the one played last, or the one after it once it is seen; the first
     * when none was played. [progress] lists the latest first.
     */
    private fun nextUp(): Episode? = NextUp.of(all, progress.values)

    /** the seasons and the cards again; the page opens on the season and the episode to go on with */
    private fun cards() {
        val nums = data.keys.toList()
        if (chips.labels.isEmpty() && nums.isNotEmpty()) {
            val next = nextUp()
            chips.labels = nums.map { act.getString(R.string.v_season) + " " + it }
            chips.current = nums.indexOf(next?.season).coerceAtLeast(0)
            next?.let { kept[chips.current] = data[it.season]?.indexOf(it)?.coerceAtLeast(0) ?: 0 }
        }
        season(chips.current)
        arrange()
    }

    private fun season(i: Int) {
        val l = data.values.elementAtOrNull(i) ?: return
        rows.rows = listOf(CardRows.Row(chips.labels.getOrElse(i) { "" }, l.map { e ->
            val p = progress[e.key]
            Card("E${e.num}. ${e.title}", if (hidesPicture(p)) vod.img else e.img ?: vod.img, tag = e, progress = if (p != null && !p.watched) p.fraction else -1f, seen = p?.watched == true,
                corner = com.thoxy.teluma.feature.Downloads.of(Repo.plOf(vod), e.key)?.takeIf { it.state == com.thoxy.teluma.data.Db.Download.DONE }?.let { act.getString(R.string.dl_here) })
        }).apply { focus = (kept[i] ?: 0).coerceIn(0, l.size - 1) })
        episodeLine()
    }

    override fun buttons() {
        val e = nextUp()
        val tag = if (e != null) " S${e.season} E${e.num}" else ""
        bar.buttons = buildList {
            val resumed = e != null && progress[e.key]?.resumable == true && App.prefs.vodResume
            add(ButtonBar.Btn(R.drawable.ic_play_arrow, act.getString(if (resumed) R.string.v_resume else R.string.v_watch) + tag,
                { e?.let { ep -> act.pickEngine { play(ep, ask = false) } } }) { e?.let { play(it, ask = false) } })
            add(externalButton { e?.url })
            add(trailerButton({ info?.year }) { info?.trailer })
            add(listButton())
            if (all.size > 1) add(ButtonBar.Btn(R.drawable.ic_shuffle, act.getString(R.string.v_shuffle), round = true) { shuffle() })
            castButton()?.let { add(it) }
            historyButton(Vod.SERIES)?.let { add(it) }
        }
    }

    /** Teluma addition: the episodes in a new order, one after the other; each from its start. */
    private fun shuffle() {
        val l = all.shuffled()
        VodHistory.add(Vod.SERIES, vod)
        act.play(shuffled(l, 0)); act.push(act.player())
    }

    private fun shuffled(l: List<Episode>, i: Int): Playing = Playing(
        Playing.VOD, l[i].title, l[i].url, resumeKey = l[i].key, img = l[i].img ?: vod.img,
        subtitle = name + " · " + act.getString(R.string.season_episode, l[i].season, l[i].num),
        next = { if (i + 1 < l.size) shuffled(l, i + 1) else null }, prev = { if (i > 0) shuffled(l, i - 1) else null },
        vod = refOf(l[i]), pl = vod.pl.takeIf { it != 0L })

    private fun nextOf(e: Episode): Episode? = all.let { it.getOrNull(it.indexOf(e) + 1) }

    private fun playing(e: Episode, at: Long): Playing = Playing(
        Playing.VOD, e.title, e.url, resumeKey = e.key, img = e.img ?: vod.img,
        subtitle = name + " · " + act.getString(R.string.season_episode, e.season, e.num), startMs = at,
        next = if (App.prefs.vodNextEpisode) ({ nextOf(e)?.let { playing(it, 0) } }) else null,
        prev = { all.let { l -> l.getOrNull(l.indexOf(e) - 1) }?.let { playing(it, 0) } },
        vod = VodRef(seriesIdOf(vod), name, vod.year ?: info?.year, e.season, e.num, info?.imdbId, info?.tmdbId ?: vod.tmdbId), pl = vod.pl.takeIf { it != 0L },
        // the player offers the season under its controls: an episode picked there resumes as from this page
        episodes = { data[e.season].orEmpty().map { o -> playing(o, progress[o.key]?.takeIf { it.resumable && App.prefs.vodResume }?.pos ?: 0) } },
    )

    private fun play(e: Episode, ask: Boolean) {
        val p = progress[e.key]?.takeIf { it.resumable }
        fun go(at: Long) {
            VodHistory.add(Vod.SERIES, vod)
            VodComfort.newEpisodes.watched(seriesIdOf(vod), all.size)
            act.play(playing(e, at)); act.push(act.player())
        }
        if (p != null && App.prefs.vodResume) {
            if (!ask) { go(p.pos); return }
            SidePanel(act, e.title, listOf(
                MenuItem(act.getString(R.string.v_resume)) { go(p.pos) },
                MenuItem(act.getString(R.string.v_watch_start)) { go(0) },
            )).show()
            return
        }
        go(0)
    }

    override fun onShow() {
        focusStage()
        loadProgress()
    }

    private fun loadProgress() = App.io.execute { val prog = App.db.progressMap(Repo.plOf(vod)); App.main.post { progress = prog; cards(); loadListState { buttons() } } }
}

/** Settings > Other > VOD: the picture of an episode not started yet tells its story; the series' own stands for it. */
internal fun hidesPicture(p: com.thoxy.teluma.data.Progress?) = p == null && App.prefs.b("vod_hide_img", false)
