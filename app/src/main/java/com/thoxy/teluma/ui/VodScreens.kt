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
import com.thoxy.teluma.data.Progress
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.data.SeriesInfo
import com.thoxy.teluma.data.Vod
import com.thoxy.teluma.data.VodInfo
import com.thoxy.teluma.feature.MyList
import com.thoxy.teluma.feature.NextUp
import com.thoxy.teluma.feature.OnlineMeta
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
    fun add(kind: Int, key: String) {
        val pl = Repo.playlist ?: return
        App.prefs.plPut(pl.id, k(kind), (listOf(key) + keys(pl.id, kind).filter { it != key }).take(100).joinToString("\n"))
    }
    fun has(kind: Int, key: String) = Repo.playlist?.let { key in keys(it.id, kind) } ?: false
    fun clear(kind: Int) { val pl = Repo.playlist ?: return; App.prefs.plPut(pl.id, k(kind), "") }
    fun remove(kind: Int, key: String) {
        val pl = Repo.playlist ?: return
        App.prefs.plPut(pl.id, k(kind), keys(pl.id, kind).filter { it != key }.joinToString("\n"))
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
    val empty = emptyText(act)
    // back from the search or the sorting the reference puts the focus on the wall again
    val search = IconButton(act, R.drawable.ic_search) { openSearch() }
    val sort = IconButton(act, R.drawable.ic_sort) { if (history) clearHistory() else sortPanel() }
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
    private var infoGen = 0
    private val k get() = if (kind == Vod.MOVIE) 0 else 1

    private fun body(): View = if (rows.visibility == View.VISIBLE) rows else grid

    fun addTo(pane: FrameLayout) {
        pane.addView(backdrop, at(576, 0, -1, 756))
        pane.addView(header, at(56, 40, 1464, -2))
        pane.addView(search, at(1696, 40, 80, 80)); pane.addView(sort, at(1792, 40, 80, 80))
        pane.addView(gridTitle, at(56, 534, -2, 43))
        pane.addView(counter, at(56, 534, -2, 43, Gravity.TOP or Gravity.END))
        pane.addView(grid, FrameLayout.LayoutParams(-1, -1).apply { topMargin = rp(575) })
        pane.addView(empty, at(0, 518, -1, 43))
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
        search.onDir = { d -> when (d) { KeyEvent.KEYCODE_DPAD_RIGHT -> { last = sort; sort.requestFocus() }; KeyEvent.KEYCODE_DPAD_DOWN -> { last = body(); last.requestFocus() }; KeyEvent.KEYCODE_DPAD_LEFT -> onLeft?.invoke() } }
        sort.onDir = { d -> when (d) { KeyEvent.KEYCODE_DPAD_LEFT -> { last = search; search.requestFocus() }; KeyEvent.KEYCODE_DPAD_DOWN -> { last = body(); last.requestFocus() } } }
    }

    /** Shows or hides the whole wall (My list switches between it and its lists of programmes). */
    fun visible(on: Boolean) {
        for (v in listOf(backdrop, header, grid, search, sort)) v.visible(on)
        if (!on) { empty.visible(false); gridTitle.visible(false); counter.visible(false); rows.visible(false) }
    }

    fun nameOf(v: Vod) = if (v.kind == Vod.EPISODE) v.series ?: v.name else v.name

    /** The poster of [v]; a series the viewer watches with episodes added since gets "New episodes" (Teluma addition). */
    fun card(v: Vod) = Card(nameOf(v), v.img, VodHeader.rating(v.rating), v,
        corner = if (v.kind == Vod.SERIES && VodComfort.newEpisodes.hasNew(seriesIdOf(v))) act.getString(R.string.v_new_episodes) else null)

    /** The tags of the posters again (the background check of new episodes is done). */
    fun refreshTags() {
        if (grid.visibility != View.VISIBLE || vods.isEmpty()) return
        // thousands of posters for a big category: made on App.io, dropped if the wall shows another list by then
        // (or a later refresh is on its way)
        val l = vods
        val g = ++tagGen
        App.io.execute {
            val cards = l.map { card(it) }
            App.main.post { if (g == tagGen && vods === l && grid.visibility == View.VISIBLE) grid.items = cards }
        }
    }
    private var tagGen = 0

    /** [l] in the order the sorting of the section asks for */
    fun sorted(l: List<Vod>): List<Vod> {
        val pl = Repo.playlist ?: return l
        return when (App.prefs.plInt(pl.id, "vsort$k", 0)) {
            1 -> l.sortedBy { nameOf(it).lowercase() }
            2 -> l.sortedByDescending { it.rating?.replace(',', '.')?.toFloatOrNull() ?: 0f }
            else -> l
        }
    }

    /** The categories of a playlist one under the other (focus on its heading). */
    fun showRows(r: List<CardRows.Row>) {
        rows.rows = r; rows.focusRow(0)
        rows.visibility = View.VISIBLE; grid.visibility = View.GONE; gridTitle.visible(false); counter.visible(false); empty.visible(r.isEmpty())
        last = rows
        showDetails(r.firstOrNull()?.cards?.firstOrNull()?.tag as? Vod)
    }

    /** [cards]: the posters of [l] when they were made with the list off the main thread (a big category makes thousands). */
    fun show(l: List<Vod>, title: CharSequence, keepFocus: Boolean, cards: List<Card>? = null) {
        rows.visibility = View.GONE; grid.visibility = View.VISIBLE
        if (last === rows) last = grid
        val at = if (keepFocus) grid.focus else 0
        vods = l
        gridTitle.text = title
        grid.items = cards ?: l.map { card(it) }
        grid.setFocus(at.coerceAtMost((l.size - 1).coerceAtLeast(0)))
        empty.visible(l.isEmpty()); gridTitle.visible(l.isNotEmpty()); counter.visible(l.isNotEmpty())
        counter.text = counterText(grid.focus + 1, l.size)
        showDetails(l.getOrNull(grid.focus))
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
        App.io.execute {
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
        val labels = listOf(R.string.v_sort_playlist, R.string.v_sort_name, R.string.v_sort_rating)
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
    private class Cat(val id: String?, val pl: Long, val label: String)
    private var catList: List<Cat> = emptyList()
    /** several playlists have this kind of content: their categories go under headings */
    private var heads = false
    private val catIds: List<String?> get() = catList.map { it.id }
    private var current = -1
    // read by the loads on App.io: each focus step on a category queues one, and those already left behind stop early
    @Volatile private var gen = 0
    private val folded: Set<Long> get() = (App.prefs.sv("vfold$k") ?: "").split(',').mapNotNull { it.toLongOrNull() }.toSet()

    init {
        wall.addTo(pane)
        wall.empty.text = act.getString(if (kind == Vod.MOVIE) R.string.v_no_movies else R.string.v_no_series)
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
        val tM = com.thoxy.teluma.util.tp(16f, Tm.WHITE).apply { typeface = medium }; val tMF = com.thoxy.teluma.util.tp(16f, Tm.BLACK).apply { typeface = medium }
        cats.heightOf = { i -> catList.getOrNull(i)?.let { c -> if (heads && (c.id == HEAD || c.id == ML || c.id == HIST)) rp(80) else rp(77) } ?: rp(77) }
        cats.binder = { c: android.graphics.Canvas, i: Int, r: android.graphics.RectF, f: Boolean ->
            val cat = catList.getOrNull(i)
            when {
                cat != null && cat.id == HEAD ->
                    head.drawHeader(c, com.thoxy.teluma.data.Group(cat.label, emptyList(), com.thoxy.teluma.data.Group.HEADER, HEAD, pl = cat.pl), r, f, cat.pl in folded)
                cat != null && heads && (cat.id == ML || cat.id == HIST) -> c.textAt(cat.label, r.left + rpf(24f), r.centerY(), if (f) tMF else tM, r.width() - rpf(40f))
                else -> c.textAt(cat?.label, r.left + rpf(if (heads) 48f else 24f), r.centerY(), if (f) tCF else tC, r.width() - rpf(64f))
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
            val pls = Repo.activePlaylists().ifEmpty { listOfNotNull(Repo.playlist) }
            val now = System.currentTimeMillis()
            var changed = false
            var asked = 0
            for (p in pls) {
                val keys = VodHistory.keys(p.id, Vod.SERIES).take(com.thoxy.teluma.feature.NewEpisodes.CHECK_MAX)
                if (keys.isEmpty()) continue
                // only the series of the history, not every series of the playlist
                val by = App.db.vodsByKeys(p.id, Vod.SERIES, keys).associateBy { it.key }
                for (k in keys) {
                    val v = by[k] ?: continue
                    if (v.kind != Vod.SERIES || !VodComfort.newEpisodes.due(seriesIdOf(v), now)) continue
                    if (asked++ >= com.thoxy.teluma.feature.NewEpisodes.CHECK_MAX) break
                    val had = VodComfort.newEpisodes.hasNew(seriesIdOf(v))
                    val si = try { Repo.seriesInfo(v) } catch (_: Throwable) { null } ?: continue
                    synchronized(InfoCache) { if (!OnlineMeta.enabled) InfoCache.series[v.key] = si }
                    learnEpisodes(v, si)
                    if (VodComfort.newEpisodes.hasNew(seriesIdOf(v)) != had) changed = true
                    Thread.sleep(300)
                }
            }
            if (changed) App.main.post { wall.refreshTags() }
        }
    }

    private fun loadCategories(keep: String?, focusHead: Long = 0) {
        val pl = Repo.playlist ?: return
        // every playlist that is on (with one IPTV playlist, the Jellyfin accounts next to it)
        val pls = Repo.activePlaylists().ifEmpty { listOf(pl) }
        App.io.execute {
            val per = pls.map { it to Repo.vodCategories(it, kind) }
            App.main.post {
                val l = ArrayList<Cat>()
                l += Cat(ML, 0, act.getString(R.string.v_mylist)); l += Cat(HIST, 0, act.getString(R.string.v_history))
                val all = act.getString(if (kind == Vod.MOVIE) R.string.v_all_movies else R.string.v_all_series)
                val f = folded
                // a playlist without movies (or series) is left out; headings only when several remain (reference)
                val withVod = per.filter { it.second.isNotEmpty() }
                heads = withVod.size > 1
                for ((p, g) in withVod) {
                    if (heads) l += Cat(HEAD, p.id, p.name)
                    if (heads && p.id in f) continue
                    l += Cat(null, p.id, all)
                    g.forEach { l += Cat(it.first, p.id, it.first) }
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
                val rows = Repo.vodCategories(p, kind).mapNotNull { (c, _) ->
                    val v = App.db.vods(p.id, kind, c).take(30)
                    if (v.isEmpty()) null else CardRows.Row(c, v.map { wall.card(it) }, poster = true)
                }
                App.main.post { if (g == gen) wall.showRows(rows) }
                return@execute
            }
            var l: List<Vod> = when (id) {
                ML -> pls.flatMap { p -> App.db.myList(p.id).filter { it.kind == (if (kind == Vod.MOVIE) MyList.MOVIE else MyList.SERIES) }.mapNotNull { e -> MyList.vodOf(e)?.also { it.pl = p.id } } }
                // the titles of the history only (at most 100), in the order of the history
                HIST -> pls.flatMap { p ->
                    val keys = VodHistory.keys(p.id, kind)
                    if (keys.isEmpty()) emptyList<Vod>() else { val by = App.db.vodsByKeys(p.id, kind, keys).associateBy { it.key }; keys.mapNotNull { by[it] } }
                }
                null -> {
                    // "All": the categories one after the other, each in the order of the playlist
                    val p = pls.firstOrNull { it.id == cat.pl } ?: pls.first()
                    val order = Repo.vodCategories(p, kind).withIndex().associate { it.value.first to it.index }
                    App.db.vods(p.id, kind, null).filter { it.group in order }.sortedBy { order[it.group] }
                }
                else -> App.db.vods(cat.pl.takeIf { it != 0L } ?: pls.first().id, kind, id)
            }
            if (g != gen) return@execute
            if (id != HIST) l = wall.sorted(l)
            // the posters are made here too: thousands of them would hold the main thread (card() reads no view)
            val cards = l.map { wall.card(it) }
            App.main.post { if (g == gen) { wall.history = id == HIST; wall.show(l, title, keepFocus, cards) } }
        }
    }

    /** Long OK or Menu on a category of the playlist asks at once whether to hide it (no menu in between). */
    private fun categoryMenu(i: Int) {
        val cat = catList.getOrNull(i) ?: return
        val id = cat.id ?: return
        if (id == ML || id == HIST || id == HEAD) return
        val pl = if (cat.pl != 0L) cat.pl else Repo.playlist?.id ?: return
        act.confirm2(act.getString(R.string.v_hide_group_q), act.getString(R.string.v_hide_group_sub), act.getString(R.string.v_hide_group), act.getString(R.string.v_cancel)) {
            App.io.execute { App.db.setFlag(pl, "hide", "vg$k:$id", true); App.main.post { current = -1; loadCategories(null) } }
        }
    }

    override fun focusContent() { wall.last.requestFocus() }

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
        if (id == ML || id == HIST) select(current, force = true, keepFocus = true)
    }

    companion object {
        const val ML = "\u0000ml"
        const val HIST = "\u0000hist"
        const val HEAD = "\u0000head"
    }
}

/** What the pages of a movie and of a series share: details at the top left, backdrop, buttons at 408 dp. */
abstract class TvDetailScreen(act: MainActivity, protected val vod: Vod) : Screen(act) {
    protected val root = FrameLayout(act)
    override val view: View get() = root
    protected val backdrop = Backdrop(act)
    protected val header = VodHeader(act, 756)
    protected val poster = ArtView(act, radius = 12f)
    protected val bar = ButtonBar(act)
    protected var inList = false
    protected val name get() = if (vod.kind == Vod.EPISODE) vod.series ?: vod.name else vod.name

    init {
        root.setBackgroundColor(Tm.BG)
        root.addView(backdrop, at(576, 0, -1, 756))
        // the title's poster at the left of its details (this app's own: the page is recognised at a glance, and a
        // title without much text no longer leaves the top of the screen empty)
        root.addView(poster, at(56, 48, 448, 672))
        root.addView(header, at(56 + 448 + 56, 40, 1920 - 56 - 448 - 56 - 56, -2))
        root.addView(bar, at(0, 804, -1, 96))
        poster.url = vod.img
        backdrop.url = vod.img
        // a film: its year at once in the line under its name, which drops the year it ends with (series: the seasons go there)
        if (vod.kind == Vod.MOVIE) header.show(Vod.shortName(name, vod.year), VodHeader.rating(vod.rating), VodHeader.meta(vod.year), null, null, null)
        else header.show(name, VodHeader.rating(vod.rating), null, null, null, null)
    }

    protected fun listButton() = ButtonBar.Btn(if (inList) R.drawable.ic_bookmark_remove else R.drawable.ic_bookmark_add,
        act.getString(if (inList) R.string.v_remove_mylist else R.string.v_add_mylist)) {
        MyList.toggle(MyList.entryOf(vod)) { on -> inList = on; act.toast(act.getString(if (on) R.string.v_added_mylist else R.string.v_removed_mylist)); buttons() }
    }

    protected fun trailerButton(trailer: () -> String?) = ButtonBar.Btn(R.drawable.ic_trailer, act.getString(R.string.v_trailer)) {
        val t = trailer()
        val ok = !t.isNullOrBlank() && try {
            act.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(if (t.startsWith("http")) t else "https://www.youtube.com/watch?v=$t"))); true
        } catch (_: Throwable) { false }
        if (!ok) act.toast(act.getString(R.string.v_trailer_failed))
    }

    protected fun externalButton(url: () -> String?) = ButtonBar.Btn(R.drawable.ic_external, act.getString(R.string.v_external)) {
        url()?.let { u -> act.openExternalGated(u, name, Repo.playlistOf(vod), vod = true) }
    }

    protected fun loadListState(then: () -> Unit) {
        val pl = Repo.playlist ?: return
        App.io.execute { val on = App.db.inMyList(pl.id, vod.key); App.main.post { inList = on; then() } }
    }

    /** Last button while the title is in the history; it leaves the page as it is, the focus on the button before. */
    protected fun historyButton(kind: Int): ButtonBar.Btn? = if (!VodHistory.has(kind, vod.key)) null else
        ButtonBar.Btn(R.drawable.ic_delete, act.getString(R.string.v_remove_history)) { VodHistory.remove(kind, vod.key); buttons() }

    protected abstract fun buttons()

    override fun onKey(e: KeyEvent): Boolean = e.keyCode == KeyEvent.KEYCODE_MENU

    override val ignoreLongBack get() = true
}

/** Movie page: Watch (or Resume and Play from beginning) - Open in external player - Watch trailer - My list. */
class TvMovieScreen(act: MainActivity, vod: Vod) : TvDetailScreen(act, vod) {
    private var info: VodInfo? = null
    private var resume: Progress? = null

    init {
        buttons()
        App.io.execute {
            val i = OnlineMeta.movie(vod, try { Repo.vodInfo(vod) } catch (_: Throwable) { null })
            App.main.post {
                info = i
                header.show(Vod.shortName(name, i?.year ?: vod.year), VodHeader.rating(vod.rating ?: i?.rating), VodHeader.meta(i?.year ?: vod.year, VodHeader.duration(act, i?.durationSec ?: 0), i?.genre, i?.ratings),
                    i?.cast, i?.director, i?.plot, i?.audio, i?.subs)
                backdrop.url = i?.backdrop ?: vod.img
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
            add(externalButton { vod.url })
            add(trailerButton { info?.trailer })
            add(listButton())
            historyButton(Vod.MOVIE)?.let { add(it) }
        }
    }

    private fun play(at: Long) {
        val url = vod.url ?: return
        VodHistory.add(Vod.MOVIE, vod.key)
        act.play(Playing(Playing.VOD, vod.name, url, resumeKey = vod.key, img = vod.img, subtitle = vod.year, startMs = at,
            vod = VodRef(null, vod.name, vod.year ?: info?.year, imdbId = info?.imdbId, tmdbId = info?.tmdbId), pl = vod.pl.takeIf { it != 0L }))
        act.push(act.player())
    }

    override fun onShow() {
        bar.requestFocus()
        App.io.execute { Repo.pullProgress(vod); val p = App.db.progress(vod.key)?.takeIf { it.resumable }; App.main.post { val had = resume != null; resume = p; if (had != (p != null)) bar.setFocus(0); loadListState { buttons() } } }
    }
}

/**
 * Series page: Watch S1 E1 - Open in external player - Watch trailer - My list, and under them one row of episode
 * thumbnails per season. Down from the buttons brings the seasons up (the buttons leave the screen), season by season.
 */
class TvSeriesScreen(act: MainActivity, vod: Vod) : TvDetailScreen(act, vod) {
    private val rows = CardRows(act)
    private var data: Map<Int, List<Episode>> = emptyMap()
    private var progress: Map<String, Progress> = emptyMap()
    private var info: VodInfo? = null
    private var inRows = false
    private val menu = CardMenu(act, act.getString(R.string.v_external))

    init {
        root.addView(rows, FrameLayout.LayoutParams(-1, -1).apply { topMargin = rp(938) })
        rows.wrap = true
        bar.onDown = { if (rows.rows.isNotEmpty()) seasons(true) }
        rows.onUp = { seasons(false) }
        // the reference resumes a started episode at once (a seen one starts again)
        rows.onClick = { r, i -> (r.cards[i].tag as? Episode)?.let { play(it, ask = false) } }
        // long OK (and Menu) on an episode: its small menu (reference)
        rows.onLongClick = { r, i -> (r.cards[i].tag as? Episode)?.let { epMenu(it) } }
        root.addView(menu, FrameLayout.LayoutParams(rp(396), rp(96)))
        menu.onClose = { closeMenu() }
        buttons()
        load()
    }

    private var menuFor: Episode? = null
    private var menuKey = false

    private fun epMenu(e: Episode) {
        menuFor = e
        menu.onPick = { closeMenu(); e.url.let { u -> act.openExternalGated(u, name, Repo.playlistOf(vod), vod = true) } }
        // just above the focused card (its frame starts 4 px over the picture), 4 px in from its left
        (menu.layoutParams as FrameLayout.LayoutParams).apply { leftMargin = rp(56); topMargin = rp(658 + 1 + 55 - 99) }
        menu.requestLayout()
        rows.looksFocused = true
        menu.open()
    }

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

    private fun seasons(on: Boolean) {
        inRows = on
        (rows.layoutParams as FrameLayout.LayoutParams).topMargin = rp(if (on) 658 else 938)
        rows.requestLayout()
        bar.visible(!on)
        header.plotBottom = if (on) 516 else 756
        // the rows of episodes come up to 658: the poster gets smaller above them
        (poster.layoutParams as FrameLayout.LayoutParams).apply { height = rp(if (on) 576 else 672); width = rp(if (on) 384 else 448) }
        poster.requestLayout()
        if (on) rows.requestFocus() else { rows.focusRow(0); bar.requestFocus() }
    }

    private fun load() {
        val pl = Repo.playlist ?: return
        App.io.execute {
            val base: SeriesInfo? = try { Repo.seriesInfo(vod) } catch (_: Throwable) { null }
            learnEpisodes(vod, base)
            val si = OnlineMeta.series(vod, base)
            val eps: Map<Int, List<Episode>> = si?.seasons ?: if (vod.kind == Vod.EPISODE && vod.series != null) {
                App.db.m3uEpisodes(if (vod.pl != 0L) vod.pl else pl.id, vod.series).filter { it.url != null }.map { Episode(it.url!!, it.season, it.episode, it.name, it.url, null, it.img, 0) }
                    .groupBy { it.season }.toSortedMap()
            } else emptyMap()
            val prog = App.db.progressMap(pl.id)
            App.main.post {
                data = eps; progress = prog; info = si?.info
                val n = eps.size
                header.show(name, VodHeader.rating(vod.rating ?: si?.info?.rating), VodHeader.meta(if (n > 0) act.resources.getQuantityString(R.plurals.v_seasons, n, n) else null, si?.info?.genre, si?.info?.ratings),
                    si?.info?.cast, si?.info?.director, si?.info?.plot, si?.info?.audio, si?.info?.subs)
                backdrop.url = si?.info?.backdrop ?: vod.img
                cards()
                buttons()
            }
        }
    }

    private val all get() = data.values.flatten()

    /**
     * The episode to go on with (reference): the one played last, or the one after it once it is seen; the first
     * when none was played. [progress] lists the latest first.
     */
    private fun nextUp(): Episode? = NextUp.of(all, progress.values)

    /** the cards again (their progress bars), each row keeping its focused card */
    private fun keepCards() {
        val foc = rows.rows.map { it.focus }
        cards()
        rows.rows.forEachIndexed { i, r -> r.focus = foc.getOrElse(i) { 0 } }
    }

    private fun cards() {
        rows.rows = data.map { (s, l) ->
            CardRows.Row(act.getString(R.string.v_season) + " " + s, l.map { e -> Card("E${e.num}. ${e.title}", e.img ?: vod.img, tag = e, progress = progress[e.key]?.fraction ?: -1f) })
        }
    }

    override fun buttons() {
        val e = nextUp()
        val tag = if (e != null) " S${e.season} E${e.num}" else ""
        bar.buttons = buildList {
            val resumed = e != null && progress[e.key]?.resumable == true && App.prefs.vodResume
            add(ButtonBar.Btn(R.drawable.ic_play_arrow, act.getString(if (resumed) R.string.v_resume else R.string.v_watch) + tag,
                { e?.let { ep -> act.pickEngine { play(ep, ask = false) } } }) { e?.let { play(it, ask = false) } })
            add(externalButton { e?.url })
            add(trailerButton { info?.trailer })
            add(listButton())
            historyButton(Vod.SERIES)?.let { add(it) }
        }
    }

    private fun nextOf(e: Episode): Episode? = all.let { it.getOrNull(it.indexOf(e) + 1) }

    private fun playing(e: Episode, at: Long): Playing = Playing(
        Playing.VOD, e.title, e.url, resumeKey = e.key, img = e.img ?: vod.img,
        subtitle = name + " · " + act.getString(R.string.season_episode, e.season, e.num), startMs = at,
        next = if (App.prefs.vodNextEpisode) ({ nextOf(e)?.let { playing(it, 0) } }) else null,
        prev = { all.let { l -> l.getOrNull(l.indexOf(e) - 1) }?.let { playing(it, 0) } },
        vod = VodRef(seriesIdOf(vod), name, vod.year ?: info?.year, e.season, e.num, info?.imdbId, info?.tmdbId), pl = vod.pl.takeIf { it != 0L },
    )

    private fun play(e: Episode, ask: Boolean) {
        val p = progress[e.key]?.takeIf { it.resumable }
        fun go(at: Long) {
            VodHistory.add(Vod.SERIES, vod.key)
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
        if (inRows) rows.requestFocus() else bar.requestFocus()
        val pl = Repo.playlist ?: return
        App.io.execute { val prog = App.db.progressMap(pl.id); App.main.post { progress = prog; keepCards(); loadListState { buttons() } } }
    }
}
