package com.thoxy.teluma.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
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
import com.thoxy.teluma.player.Playing
import com.thoxy.teluma.player.VodRef
import com.thoxy.teluma.util.Ambient
import com.thoxy.teluma.util.T
import com.thoxy.teluma.util.Time
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.dpf
import com.thoxy.teluma.util.fill
import com.thoxy.teluma.util.picture
import com.thoxy.teluma.util.visible

/** An image drawn center-cropped (poster, backdrop, episode picture), optionally faded into the background. */
@SuppressLint("ViewConstructor")
class ArtView(act: MainActivity, private val fade: Boolean = false, private val radius: Float = 10f) : com.thoxy.teluma.util.DrawnView(act) {
    var url: String? = null
        set(v) { if (field != v) { field = v; invalidate() } }
    /** a progress line at the bottom (episodes, films being watched); < 0 = none */
    var progress = -1f
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.FILTER_BITMAP_FLAG)
    private val src = Rect()
    private val dst = RectF()
    private val ph = fill(T.CELL)
    private val shadeV = Paint()
    private val barBg = fill(0xB3000000.toInt()); private val bar = fill(T.ACCENT)
    private val clip = android.graphics.Path()

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        val bg = M.BG
        shadeV.shader = LinearGradient(0f, h * 0.35f, 0f, h.toFloat(), bg and 0x00FFFFFF, bg, Shader.TileMode.CLAMP)
        clip.reset(); clip.addRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), dpf(radius), dpf(radius), android.graphics.Path.Direction.CW)
    }

    override fun onDraw(c: Canvas) {
        // the faded one is a backdrop: a poster standing in for it becomes a blurred wash of its colours (Ambient)
        val b = App.images.get(url, width, height, this, opaque = true)?.let { if (fade && Ambient.isPoster(it)) Ambient.of(it) else it }
        if (!fade) { c.save(); c.clipPath(clip) }
        if (b == null) { if (!fade) c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), ph) }
        else {
            val s = maxOf(width.toFloat() / b.width, height.toFloat() / b.height)
            val sw = (width / s).toInt(); val sh = (height / s).toInt()
            src.set((b.width - sw) / 2, (b.height - sh) / 2, (b.width + sw) / 2, (b.height + sh) / 2)
            dst.set(0f, 0f, width.toFloat(), height.toFloat())
            c.picture(b, src, dst, p)
        }
        if (progress >= 0f) {
            c.progressBar(dpf(8f), width - dpf(8f), height - dpf(9f), progress, barBg, bar)
        }
        if (!fade) c.restore()
        if (fade) c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), shadeV)
    }
}

// ------------------------------------------------------------------ the poster wall

/**
 * Movies or Series of the touch interface: the categories as the group bar and its sheet, a pane on tablets held
 * sideways (Continue watching, My list, History, then for each playlist with this content its "All" and its
 * categories), a poster wall whose columns follow the width.
 */
class MobileVodScreen(act: MainActivity, private val kind: Int) :
    MobilePage(act, act.getString(if (kind == Vod.MOVIE) R.string.movies else R.string.series), if (kind == Vod.MOVIE) Section.MOVIES else Section.SERIES) {
    private val k = if (kind == Vod.MOVIE) 0 else 1
    private val section = if (kind == Vod.MOVIE) Section.MOVIES else Section.SERIES
    private val catSource = object : CategorySource {
        override fun categories() = cats.map { Category(it.label, header = it.header, pl = it.pl, tag = it) }
        override fun isSelected(c: Category) = c.tag === current
        override fun pick(c: Category) { (c.tag as? Cat)?.let { select(it, user = true) } }
        override fun options(c: Category) { (c.tag as? Cat)?.let { hideCategory(it) } }
        override fun pinned(c: Category) = (c.tag as? Cat)?.let { isPinned(it) } == true
        override fun key(c: Category) = (c.tag as? Cat)?.let { keyOf(it) }
    }
    private val groupBar = GroupBar(act, catSource, section) { sheet = act.categorySheet(catSource) }
    /** the list of every category in its sheet, while it is open */
    private var sheet: CategoryList? = null
    private val grid = PosterGrid(act)
    /** the posters in it: a sideways fling goes to the next or previous category of the bar */
    private val swipe = SwipeFrame(act)
    /** tablets held sideways: the categories as a list at the left of the posters */
    private val catList = CategoryList(act, catSource)
    private val split = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
    private val twoPane get() = act.isTablet && act.landscape
    private class Cat(val id: String?, val pl: Long, val label: String, val header: Boolean = false)
    private var cats: List<Cat> = emptyList()
    private var current: Cat? = null
    private var cw: List<Progress> = emptyList()
    private val filterButton: android.widget.ImageView
    /** the playlist whose titles are shown, 0 where nothing is filtered (My list, History...), and these titles before the filter */
    private var filterPl = 0L
    private var pool: List<Vod> = emptyList()
    // read by the loads on App.io: a category picked while another loads stops the one left behind early
    @Volatile private var gen = 0

    init {
        action(R.drawable.ic_search, act.getString(R.string.search)) { act.push(SearchScreen(act, kind)) }
        filterButton = action(R.drawable.ic_filter_alt, act.getString(R.string.v_filter)) {
            current?.let { c -> filterPanel(act, filterPl, kind, pool, { if (current === c) select(c) }) }
        }
        filterButton.visible(false)
        action(R.drawable.ic_sort, act.getString(R.string.v_sort)) { sortSheet() }
        addChips(groupBar)
        val body = FrameLayout(act)
        swipe.addView(grid, FrameLayout.LayoutParams(-1, -1))
        body.addView(swipe, FrameLayout.LayoutParams(-1, -1))
        swipe.canSwipe = { d -> groupBar.isShown && groupBar.neighbour(d) != null }
        swipe.onSwipe = { d -> groupBar.neighbour(d)?.let { catSource.pick(it) } }
        body.addView(empty, FrameLayout.LayoutParams(-1, -1))
        scrollers = listOf(grid)
        grid.onScrolled = { y -> if (!twoPane) lift.at(y) }
        split.addView(catList, LinearLayout.LayoutParams(dp(260), -1).apply { bottomMargin = dp(8) })
        split.addView(body, LinearLayout.LayoutParams(0, -1, 1f))
        root.addView(split, LinearLayout.LayoutParams(-1, 0, 1f))
        grid.emptyText = ""
        layoutPanes()
        grid.onClick = { i -> open(grid.items.getOrNull(i)?.tag) }
        grid.onLongClick = { i -> sheet(grid.items.getOrNull(i)?.tag) }
        grid.loading = true
        loadCategories()
    }

    private fun loadCategories() {
        val pl = Repo.playlist ?: return
        val pls = Repo.activePlaylists().ifEmpty { listOf(pl) }
        App.io.execute {
            val per = pls.map { it to Repo.vodCategories(it, kind) }
            // the rows a Jellyfin server makes; the films begun are already in "Continue watching" above
            val rows = pls.filter { it.isJellyfin }.flatMap { p -> TvVodScreen.SHELVES.mapNotNull { (id, row, label) ->
                if (id == TvVodScreen.CONT && kind == Vod.MOVIE || JellyfinSync.shelfTitles(p.id, row, kind).isEmpty()) null
                else Cat(id, p.id, act.getString(if (id == TvVodScreen.CONT) R.string.v_next_up else label))
            } }
            val c = pls.flatMap { p -> App.db.continueWatching(p.id) }.filter { it.key.startsWith(if (kind == Vod.MOVIE) "v:" else "e:") && !it.watched }
            App.main.post {
                cw = c
                val l = ArrayList<Cat>()
                if (c.isNotEmpty()) l += Cat(CW, 0, act.getString(R.string.continue_watching))
                l += Cat(TvVodScreen.ML, 0, act.getString(R.string.v_mylist))
                l += Cat(TvVodScreen.HIST, 0, act.getString(R.string.v_history))
                val all = act.getString(if (kind == Vod.MOVIE) R.string.v_all_movies else R.string.v_all_series)
                val withVod = per.filter { it.second.isNotEmpty() }
                for ((p, g) in withVod) {
                    if (withVod.size > 1) l += Cat(null, p.id, p.name, header = true)
                    l += Cat(null, p.id, all)
                    l += rows.filter { it.pl == p.id }
                    g.forEach { l += Cat(it.first, p.id, it.first) }
                }
                cats = l
                val keep = current?.let { cur -> l.indexOfFirst { it.id == cur.id && it.pl == cur.pl && !it.header } }?.takeIf { it >= 0 }
                val last = App.prefs.sv("m_vcat$k")?.let { m -> l.indexOfFirst { !it.header && (it.id ?: "") + "|" + it.pl == m } }?.takeIf { it >= 0 }
                val i = keep ?: last ?: l.indexOfFirst { it.id == null && !it.header }.takeIf { it >= 0 } ?: 0
                current = l.getOrNull(i)
                catList.refresh()
                groupBar.refresh()
                sheet?.takeIf { it.open }?.refresh(center = false)
                l.getOrNull(i)?.let { select(it) }
                if (withVod.isEmpty() && c.isEmpty()) {
                    grid.loading = false; empty.text = act.getString(if (kind == Vod.MOVIE) R.string.v_no_movies else R.string.v_no_series); empty.visible(true) }
            }
        }
    }

    // the year has its own line under the name: not written twice ("Dune (2021)" / "2021")
    private fun card(v: Vod, prog: Map<String, Progress>) = PosterGrid.Item(if (v.kind == Vod.EPISODE) v.series ?: v.name else Vod.shortName(v.name, v.year), v.img,
        listOfNotNull(v.year, VodHeader.rating(v.rating)).joinToString("  "), prog[v.key]?.fraction?.takeIf { it > 0f } ?: 0f, v,
        badge = if (v.kind == Vod.SERIES && VodComfort.newEpisodes.hasNew(seriesIdOf(v))) act.getString(R.string.v_new_episodes) else null)

    /** Continue watching, My list, History and the first "All" lead the bar, never among the recent ones */
    private fun isPinned(c: Cat) = c.id == CW || c.id == TvVodScreen.ML || c.id == TvVodScreen.HIST || c.id == null && cats.firstOrNull { it.id == null && !it.header } === c
    private fun keyOf(c: Cat) = if (c.header || isPinned(c)) null else (c.id ?: "") + "|" + c.pl

    /** [user]: picked (bar, sheet, swipe, pane), the category joins the recent ones */
    private fun select(cat: Cat, user: Boolean = false) {
        current = cat
        catList.mark()
        if (user) RecentGroups.add(section, keyOf(cat))
        groupBar.select()
        sheet?.takeIf { it.open }?.mark()
        // the category is remembered for the next visit of the section
        App.prefs.setSv("m_vcat$k", (cat.id ?: "") + "|" + cat.pl)
        val g = ++gen
        if (cat.id == CW) {
            // the only category shown without App.io: the playlists are read here (once, on a tap) for the same "none" case
            if (Repo.activePlaylists().ifEmpty { listOfNotNull(Repo.playlist) }.isEmpty()) return
            grid.loading = false
            showFilter(0L, VodFilter.NONE, emptyList(), act.getString(R.string.nothing_here))
            grid.items = cw.map { p -> PosterGrid.Item(p.title, p.img, if (p.minutesLeft > 0) act.getString(R.string.p_sleep_left, p.minutesLeft) else Time.clock(p.pos) + " / " + Time.clock(p.dur), p.fraction.coerceAtLeast(0f), p) }
            empty.visible(cw.isEmpty())
            return
        }
        App.io.execute {
            if (g != gen) return@execute
            // the playlists are a query, read here rather than on the main thread
            val pls = Repo.activePlaylists().ifEmpty { listOfNotNull(Repo.playlist) }
            if (pls.isEmpty()) return@execute
            var l: List<Vod> = when (cat.id) {
                TvVodScreen.ML -> pls.flatMap { p -> App.db.myList(p.id).filter { it.kind == (if (kind == Vod.MOVIE) MyList.MOVIE else MyList.SERIES) }.mapNotNull { e -> MyList.vodOf(e)?.also { if (it.pl == 0L) it.pl = p.id } } }
                // the titles of the history only (at most 100), in the order of the history
                TvVodScreen.HIST -> pls.flatMap { p ->
                    val keys = VodHistory.keys(p.id, kind)
                    if (keys.isEmpty()) emptyList<Vod>() else { val by = App.db.vodsByKeys(p.id, kind, keys).associateBy { it.key }; keys.mapNotNull { by[it] } }
                }
                TvVodScreen.CONT, TvVodScreen.NEW -> JellyfinSync.shelfTitles(cat.pl, TvVodScreen.SHELVES.first { it.first == cat.id }.second, kind)
                null -> {
                    val p = pls.firstOrNull { it.id == cat.pl } ?: pls.first()
                    val order = Repo.vodCategories(p, kind).withIndex().associate { it.value.first to it.index }
                    // a title of several categories is there once, in the first one shown
                    App.db.vods(p.id, kind, null).mapNotNull { v -> v.groups.firstNotNullOfOrNull { order[it] }?.let { v to it } }.sortedBy { it.second }.map { it.first }
                }
                else -> App.db.vods(cat.pl.takeIf { it != 0L } ?: pls.first().id, kind, cat.id)
            }
            if (g != gen) return@execute
            val own = cat.id == null || cat.id != TvVodScreen.ML && cat.id != TvVodScreen.HIST && cat.id != TvVodScreen.CONT && cat.id != TvVodScreen.NEW
            val from = if (own) cat.pl.takeIf { it != 0L } ?: pls.first().id else 0L
            val filter = if (own) VodFilter.of(from, kind) else VodFilter.NONE
            val all = l
            l = filter.apply(l)
            if (own || cat.id == TvVodScreen.ML) l = sorted(l)
            val same = if (own && kind == Vod.MOVIE && Versions.on) Versions.group(l).also { x -> l = x.films; l.forEach { it.film = true } }.others else emptyMap()
            val prog = if (kind == Vod.MOVIE) Versions.share(pls.fold(LinkedHashMap<String, Progress>()) { m, p -> m.putAll(App.db.progressMap(p.id)); m }, same) else emptyMap()
            App.main.post {
                if (g != gen) return@post
                grid.loading = false
                grid.items = LazyCards(l.size) { card(l[it], prog) }
                grid.setFocus(0)
                showFilter(from, filter, all, act.getString(R.string.nothing_here))
                empty.visible(l.isEmpty())
            }
        }
    }

    /** the filter button (in the accent colour while something is filtered) and the words of an empty wall, which say when the filter is why */
    private fun showFilter(pl: Long, f: VodFilter, all: List<Vod>, none: String) {
        filterPl = pl; pool = all
        filterButton.visible(pl != 0L)
        filterButton.drawable?.setTint(if (f.on) T.ACCENT else M.TEXT)
        val why = f.on && all.isNotEmpty()
        empty.text = if (why) act.getString(R.string.v_filter_empty, filterWords(act, f)) else none
        if (why) empty.action(act.getString(R.string.v_filter_clear), R.drawable.ic_cancel) { VodFilter.keep(pl, kind, VodFilter.NONE); current?.let { select(it) } } else empty.noAction()
    }

    private fun sorted(l: List<Vod>): List<Vod> {
        val pl = Repo.playlist ?: return l
        return when (App.prefs.plInt(pl.id, "vsort$k", 0)) {
            1 -> l.sortedBy { (if (it.kind == Vod.EPISODE) it.series ?: it.name else it.name).lowercase() }
            2 -> l.sortedByDescending { it.rating?.replace(',', '.')?.toFloatOrNull() ?: 0f }
            3 -> Vod.lastAdded(l)
            else -> l
        }
    }

    private fun sortSheet() {
        val pl = Repo.playlist ?: return
        if (current?.id == TvVodScreen.HIST) {
            act.confirm2(act.getString(R.string.p_clear_history_q), null, act.getString(R.string.p_clear), act.getString(R.string.v_cancel)) { VodHistory.clear(kind); current?.let { select(it) } }
            return
        }
        val cur = App.prefs.plInt(pl.id, "vsort$k", 0)
        SidePanel(act, act.getString(R.string.v_sort), listOf(R.string.v_sort_playlist, R.string.v_sort_name, R.string.v_sort_rating, R.string.v_sort_added).mapIndexed { i, s ->
            MenuItem(act.getString(s), checked = i == cur) { App.prefs.plPut(pl.id, "vsort$k", i); current?.let { select(it) } }
        }).show()
    }

    private fun hideCategory(cat: Cat) {
        val id = cat.id ?: return
        if (id == CW || id == TvVodScreen.ML || id == TvVodScreen.HIST || id == TvVodScreen.CONT || id == TvVodScreen.NEW || cat.header) return
        val pl = if (cat.pl != 0L) cat.pl else Repo.playlist?.id ?: return
        act.confirm2(act.getString(R.string.v_hide_group_q), act.getString(R.string.v_hide_group_sub), act.getString(R.string.v_hide_group), act.getString(R.string.v_cancel)) {
            App.io.execute { App.db.setFlag(pl, "hide", "vg$k:$id", true); App.main.post { current = null; loadCategories() } }
        }
    }

    private fun open(tag: Any?) {
        when (tag) {
            // with the playlist it was watched from: its account is the one the stream counts for
            is Progress -> { act.play(Playing(Playing.VOD, tag.title, tag.url, resumeKey = tag.key, img = tag.img, startMs = tag.pos, pl = tag.pl.takeIf { it != 0L })); act.push(act.player()) }
            is Vod -> act.push(if (tag.kind == Vod.MOVIE) MovieScreen(act, tag) else SeriesScreen(act, tag))
        }
    }

    private fun sheet(tag: Any?) {
        val v = tag as? Vod ?: return
        val name = if (v.kind == Vod.EPISODE) v.series ?: v.name else v.name
        SidePanel(act, name, listOfNotNull(
            MenuItem(act.getString(R.string.v_watch), icon = R.drawable.ic_play_arrow, quick = true) { open(v) },
            MenuItem(act.getString(R.string.mylist_toggle), icon = R.drawable.ic_bookmark, quick = true) { act.toggleMyList(MyList.entryOf(v)) { if (current?.id == TvVodScreen.ML) current?.let { select(it) } } },
            if (VodHistory.has(kind, v)) MenuItem(act.getString(R.string.v_remove_history), icon = R.drawable.ic_delete, quick = true) { VodHistory.remove(kind, v); current?.let { select(it) } } else null,
        )).show()
    }

    /** a Jellyfin server's rows, or the resume points it keeps, moved */
    private val shelvesChanged = Runnable { if (act.top === this@MobileVodScreen) refreshContinue() }

    override fun onShow() { refreshContinue(); JellyfinSync.refresh(shelvesChanged) }

    private fun refreshContinue() {
        // back from a title: My list, History and the progress may have changed
        val pl = Repo.playlist ?: return
        val pls = Repo.activePlaylists().ifEmpty { listOf(pl) }
        App.io.execute {
            val c = pls.flatMap { p -> App.db.continueWatching(p.id) }.filter { it.key.startsWith(if (kind == Vod.MOVIE) "v:" else "e:") && !it.watched }
            App.main.post {
                val had = cw.isNotEmpty()
                cw = c
                if (had != c.isNotEmpty()) loadCategories()
                else current?.let { if (it.id == CW || it.id == TvVodScreen.ML || it.id == TvVodScreen.HIST || it.id == TvVodScreen.CONT) select(it) }
            }
        }
    }

    override fun reselected() { grid.setFocus(0) }

    private fun layoutPanes() {
        catList.visible(twoPane)
        groupBar.visible(!twoPane)
        if (twoPane) { catList.refresh(); sheet?.takeIf { it.open }?.sheet?.close() }
    }

    override fun onConfig() { super.onConfig(); layoutPanes() }

    companion object { const val CW = "\u0000cw" }
}

// ------------------------------------------------------------------ the page of a title

/**
 * The page of a movie or a series: the backdrop at the top, the poster beside the title and the details, the
 * buttons, the plot and the cast; a series adds its seasons (chips) and episodes. Sideways and on tablets the
 * poster and the text sit side by side under a lower backdrop.
 */
abstract class MobileDetailScreen(act: MainActivity, first: Vod) : Screen(act) {
    internal val versions = FilmVersions(act, first)
    /** the version on the page */
    protected val vod get() = versions.vod
    private val root = FrameLayout(act)
    override val view: View get() = root
    private val scroll = ScrollView(act).apply { isFillViewport = true }
    protected val col = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
    /** tablets held sideways: a second column at the right (a series' seasons and episodes) */
    private val panes = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
    private val sideScroll = ScrollView(act)
    protected val sideCol = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(16), 0, 0) }
    protected val twoPane get() = act.isTablet && act.landscape
    private val hero = object : FrameLayout(act) {
        override fun onMeasure(ws: Int, hs: Int) {
            val w = MeasureSpec.getSize(ws)
            // a phone held upright gives the picture more of its height: the page opens on the title's artwork
            val h = if (!act.landscape && !act.isTablet) (act.resources.displayMetrics.heightPixels * 0.44f).toInt().coerceAtMost(w * 5 / 4)
                else minOf(w * 9 / 16, (act.resources.displayMetrics.heightPixels * (if (act.landscape) 0.42f else 0.36f)).toInt())
            super.onMeasure(ws, MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
        }
    }
    protected val backdrop = ArtView(act, fade = true)
    private val poster = ArtView(act, radius = 16f)
    private val head = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
    protected val titleView = act.text(null, 28f, M.TEXT, lines = 3).apply { typeface = M.medium }
    protected val meta = act.text(null, 13.5f, M.TEXT2, lines = 3)
    protected val buttons = ActionRow(act)
    protected val plot = act.text(null, 15f, M.TEXT, lines = 0).apply { setLineSpacing(0f, 1.2f) }
    protected val credits = act.text(null, 13.5f, M.TEXT3, lines = 0)
    protected var inList = false
    /** the saga of the film (TMDB, the viewer's key), then its similar titles, at the end of the page */
    private val more = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
    private var saga: View? = null
    private var near: View? = null
    protected var cast: List<Credits.Person> = emptyList(); private set
    protected val name get() = if (vod.kind == Vod.EPISODE) vod.series ?: vod.name else vod.name

    init {
        root.setBackgroundColor(M.BG)
        root.addView(panes, FrameLayout.LayoutParams(-1, -1))
        panes.addView(scroll, LinearLayout.LayoutParams(0, -1, 1f))
        panes.addView(sideScroll, LinearLayout.LayoutParams(0, -1, 1f))
        sideScroll.addView(sideCol, FrameLayout.LayoutParams(-1, -2))
        sideScroll.visibility = View.GONE
        scroll.addView(col, FrameLayout.LayoutParams(-1, -2))
        hero.addView(backdrop, FrameLayout.LayoutParams(-1, -1))
        col.addView(hero, LinearLayout.LayoutParams(-1, -2))
        val text = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.BOTTOM }
        text.addView(titleView)
        text.addView(meta, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        head.addView(poster)
        head.addView(text, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(16) })
        col.addView(head, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(16), 0, dp(16), 0) })
        col.addView(buttons, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(12), dp(16), dp(12), 0) })
        col.addView(plot, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(16), dp(14), dp(16), 0) })
        col.addView(credits, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(16), dp(10), dp(16), dp(8)) })
        col.addView(more, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(24) })
        App.io.execute {
            val l = try { Similar.of(first) } catch (_: Throwable) { emptyList() }
            if (l.isNotEmpty()) App.main.post { near = posterRow(act, act.getString(R.string.v_similar), l); posters() }
        }
        // the back arrow over the backdrop
        root.addView(act.iconButton(R.drawable.ic_back, act.getString(R.string.km_k_back)) { act.goBack() }.apply {
            background = M.ripple(M.round(0x66000000, 24f), 24f)
        }, FrameLayout.LayoutParams(dp(M.TOUCH), dp(M.TOUCH)).apply { marginStart = dp(8); topMargin = dp(8) })
        backdrop.url = vod.img
        poster.url = vod.img
        // the year is in the line under the title
        titleView.text = Vod.shortName(name, vod.year)
        buttons.stretchPrimary = phoneUpright
        meta.text = listOfNotNull(vod.year, VodHeader.rating(vod.rating)).joinToString("  •  ")
        layoutHead()
    }

    /** the poster pulled up over the bottom of the backdrop, smaller on phones held upright */
    private fun layoutHead() {
        val w = dp(if (act.isTablet) 150 else if (act.landscape) 120 else 104)
        poster.layoutParams = LinearLayout.LayoutParams(w, w * 3 / 2)
        (head.layoutParams as LinearLayout.LayoutParams).topMargin = -w * 3 / 4
        head.requestLayout()
    }

    override fun onConfig() { layoutHead(); hero.requestLayout(); placeSide(); buttons.stretchPrimary = phoneUpright }

    private val phoneUpright get() = !act.isTablet && !act.landscape

    /** puts [views] in the right column on a tablet held sideways, else at the end of the page */
    protected fun placeSide(vararg views: View) {
        val l = if (views.isEmpty()) sideViews else views.toList().also { sideViews = it }
        for (v in l) {
            val lp = v.layoutParams
            (v.parent as? android.view.ViewGroup)?.removeView(v)
            (if (twoPane) sideCol else col).addView(v, lp)
        }
        sideScroll.visible(twoPane && l.isNotEmpty())
        // the episodes come before the other titles
        col.removeView(more); col.addView(more)
    }

    private fun posters() { more.removeAllViews(); listOfNotNull(saga, near).forEach { more.addView(it) } }

    /** The actors (their names open their pages) and the saga, once the details are known. */
    protected fun credits(info: VodInfo?) = loadCredits(vod, info) { people, saga, films ->
        if (cast.isEmpty() && people.isNotEmpty()) { cast = people; linkCast(); buttons() }
        if (saga != null) { this.saga = posterRow(act, saga, films); posters() }
    }

    private fun linkCast() {
        val t = credits.text.toString()
        val s = android.text.SpannableString(t)
        for (p in cast) { val i = t.indexOf(p.name, ignoreCase = true); if (i >= 0) s.setSpan(object : android.text.style.ClickableSpan() {
            override fun onClick(v: View) = openPerson(act, p)
            override fun updateDrawState(d: android.text.TextPaint) { d.color = M.TEXT; d.isUnderlineText = true }
        }, i, i + p.name.length, 0) }
        credits.text = s
        credits.movementMethod = android.text.method.LinkMovementMethod.getInstance()
    }

    protected fun castButton() { if (cast.isNotEmpty()) button(act.getString(R.string.v_cast), R.drawable.ic_person) { castPanel(act, cast) } }
    private var sideViews: List<View> = emptyList()

    protected fun button(label: String, icon: Int, primary: Boolean = false, long: (() -> Unit)? = null, go: () -> Unit) = buttons.add(label, icon, primary, long, go)

    protected fun listButton() = button(act.getString(if (inList) R.string.v_remove_mylist else R.string.v_add_mylist), if (inList) R.drawable.ic_bookmark_remove else R.drawable.ic_bookmark_add) {
        MyList.toggle(MyList.entryOf(listed ?: vod)) { on -> listed = if (on) vod else null; inList = on; act.toast(act.getString(if (on) R.string.v_added_mylist else R.string.v_removed_mylist)); buttons() }
    }

    /** the provider's trailer, else a search on YouTube; long press: the search ([com.thoxy.teluma.feature.Trailer]) */
    protected fun trailerButton(i: VodInfo?) {
        fun open(search: Boolean) { if (!com.thoxy.teluma.feature.Trailer.open(act, i?.trailer, name, vod.year ?: i?.year, search)) act.toast(act.getString(R.string.v_trailer_failed)) }
        button(act.getString(R.string.v_trailer), R.drawable.ic_trailer, long = { open(true) }) { open(false) }
    }

    protected fun externalButton(url: String?) {
        url ?: return
        button(act.getString(R.string.v_external), R.drawable.ic_external) { act.openExternalGated(url, name, Repo.playlistOf(vod), vod = true) }
    }

    protected fun historyButton(kind: Int) {
        if (VodHistory.has(kind, vod)) button(act.getString(R.string.v_remove_history), R.drawable.ic_delete) { VodHistory.remove(kind, vod); buttons() }
    }

    protected fun loadListState(then: () -> Unit) {
        App.io.execute { val v = versions.listed(); App.main.post { listed = v; inList = v != null; then() } }
    }
    /** the version of the film kept in My list */
    private var listed: Vod? = null

    protected fun details(i: VodInfo?, extra: String? = null) {
        meta.text = VodHeader.meta(extra, i?.year ?: vod.year, VodHeader.duration(act, i?.durationSec ?: 0), i?.genre, VodHeader.rating(vod.rating ?: i?.rating), i?.ratings)
        plot.text = i?.plot ?: ""
        plot.visible(!i?.plot.isNullOrBlank())
        // Jellyfin titles name their audio and subtitle languages
        credits.text = listOfNotNull(i?.director?.takeIf { it.isNotBlank() }?.let { act.getString(R.string.director, it) },
            i?.cast?.takeIf { it.isNotBlank() }?.let { act.getString(R.string.cast, it) },
            i?.audio?.takeIf { it.isNotBlank() }?.let { act.getString(R.string.v_audio) + " " + it },
            i?.subs?.takeIf { it.isNotBlank() }?.let { act.getString(R.string.v_subs) + " " + it }).joinToString("\n")
        if (cast.isNotEmpty()) linkCast()
        credits.visible(credits.text.isNotEmpty())
        i?.backdrop?.let { backdrop.url = it }
    }

    protected abstract fun buttons()
}

/** Movie page: Resume / Watch / From the start, trailer, external player, My list. */
class MobileMovieScreen(act: MainActivity, first: Vod) : MobileDetailScreen(act, first) {
    private var info: VodInfo? = null
    private var resume: Progress? = null
    private var seen = false
    private fun download() = com.thoxy.teluma.feature.Downloads.of(Repo.plOf(vod), vod.key)
    // (its state, not how far it is: the buttons are made again)
    private val downloads = DownloadWatch({ download()?.state }) { buttons() }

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
            App.main.post { if (vod !== this.vod) return@post; info = i; details(i); buttons(); if (cast.isEmpty()) credits(i) }
        }
    }

    override fun buttons() {
        buttons.removeAllViews()
        val r = resume
        if (r != null && App.prefs.vodResume) {
            // long press: ExoPlayer or mpv for this play only
            button(act.getString(R.string.v_resume) + "  " + Time.clock(r.pos), R.drawable.ic_play_arrow, primary = true, long = { act.pickEngine { play(r.pos) } }) { play(r.pos) }
            button(act.getString(R.string.v_watch_start), R.drawable.ic_start, long = { act.pickEngine { play(0) } }) { play(0) }
        } else button(act.getString(R.string.v_watch), R.drawable.ic_play_arrow, primary = true, long = { act.pickEngine { play(0) } }) { play(0) }
        versions.label?.let { button(act.getString(R.string.v_version_is, it), R.drawable.ic_layers) { versions.pick() } }
        trailerButton(info)
        externalButton(vod.url)
        castButton()
        listButton()
        // Teluma addition: kept to watch offline
        if (vod.url != null) button(act.getString(when (download()?.state) { null -> R.string.dl_download; com.thoxy.teluma.data.Db.Download.DONE -> R.string.dl_here; com.thoxy.teluma.data.Db.Download.PAUSED -> R.string.dl_paused
            com.thoxy.teluma.data.Db.Download.FAILED -> R.string.rec_failed; com.thoxy.teluma.data.Db.Download.WAITING -> R.string.dl_waiting; else -> R.string.dl_running }), if (download()?.state == com.thoxy.teluma.data.Db.Download.DONE) R.drawable.ic_file else R.drawable.ic_download) {
            download()?.let { d -> act.downloadPanel(d) { play(resume?.pos?.takeIf { App.prefs.vodResume } ?: 0) } } ?: com.thoxy.teluma.feature.Downloads.film(act, vod, vod.year ?: info?.year, info?.durationSec ?: 0)
        }
        if (vod.url != null) button(act.getString(if (seen) R.string.v_mark_unseen else R.string.v_mark_seen), if (seen) R.drawable.ic_check_circle else R.drawable.ic_check) {
            versions.mark(!seen, info) { loadProgress() }
        }
        historyButton(Vod.MOVIE)
    }

    private fun play(at: Long) {
        val url = vod.url ?: return
        VodHistory.add(Vod.MOVIE, vod)
        act.play(Playing(Playing.VOD, vod.name, url, resumeKey = vod.key, img = vod.img, subtitle = vod.year, startMs = at,
            vod = VodRef(null, vod.name, vod.year ?: info?.year, imdbId = info?.imdbId, tmdbId = info?.tmdbId ?: vod.tmdbId), pl = vod.pl.takeIf { it != 0L },
            about = listOf(meta.text, plot.text.takeIf { plot.visibility == View.VISIBLE }, credits.text.takeIf { credits.visibility == View.VISIBLE })
                .filter { !it.isNullOrBlank() }.joinToString("\n\n").ifBlank { null }))
        act.push(act.player())
    }

    override fun onShow() {
        loadProgress()
        versions.pull { loadProgress() }
    }

    private fun loadProgress() = App.io.execute {
        val p = versions.progress()
        App.main.post { resume = p?.takeIf { it.resumable }; seen = p?.watched == true; loadListState { buttons() } }
    }
}

/** Series page: Watch / Resume the next episode, the seasons as chips, the episodes with their progress. */
class MobileSeriesScreen(act: MainActivity, first: Vod) : MobileDetailScreen(act, first) {
    private val seasons = Chips(act)
    private val episodes = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
    private var data: Map<Int, List<Episode>> = emptyMap()
    private var progress: Map<String, Progress> = emptyMap()
    private var info: VodInfo? = null
    private var season = -1
    private val all get() = data.values.flatten()
    private fun download(e: Episode) = com.thoxy.teluma.feature.Downloads.of(Repo.plOf(vod), e.key)
    private val downloads = DownloadWatch({ all.map { download(it)?.state } }) { showSeason() }

    override fun onDestroy() { super.onDestroy(); downloads.stop() }

    init {
        seasons.layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
        episodes.layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(12), dp(4), dp(12), dp(24)) }
        placeSide(seasons, episodes)
        seasons.onPick = { i -> season = data.keys.toList().getOrElse(i) { -1 }; showSeason() }
        plot.text = act.getString(R.string.loading)
        buttons()
        load()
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
                data = eps; progress = prog; info = si?.info
                val n = eps.size
                details(si?.info, if (n > 0) act.resources.getQuantityString(R.plurals.v_seasons, n, n) else null)
                if (eps.isEmpty()) { plot.text = act.getString(R.string.nothing_here); plot.visible(true) }
                val next = nextUp()
                season = next?.season ?: eps.keys.firstOrNull() ?: -1
                seasons.set(eps.keys.map { Chips.Chip(act.getString(R.string.v_season) + " " + it) }, eps.keys.indexOf(season))
                seasons.visible(eps.size > 1)
                showSeason()
                buttons()
                credits(si?.info)
            }
        }
    }

    private fun nextUp(): Episode? = NextUp.of(all, progress.values)

    private fun showSeason() {
        episodes.removeAllViews()
        val l = data[season].orEmpty()
        l.forEachIndexed { i, e -> episodes.addView(episodeRow(e, i == 0, i == l.size - 1), LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(2) }) }
    }

    private fun episodeRow(e: Episode, first: Boolean, last: Boolean): View {
        val row = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(10), dp(12), dp(10)); minimumHeight = dp(M.TOUCH)
            background = M.ripple(M.segment(M.SURFACE, first, last), 20f); isClickable = true
            setOnClickListener { play(e, ask = false) }
            setOnLongClickListener { epSheet(e); true }
        }
        val thumb = ArtView(act, radius = 12f).apply { url = if (hidesPicture(this@MobileSeriesScreen.progress[e.key])) vod.img else e.img ?: vod.img; progress = this@MobileSeriesScreen.progress[e.key]?.fraction ?: -1f }
        row.addView(thumb, LinearLayout.LayoutParams(dp(136), dp(77)))
        val t = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        t.addView(act.text("${e.num}. ${e.title}", 15f, M.TEXT, bold = true, lines = 2))
        val sub = listOfNotNull(if (e.durationSec > 0) act.getString(R.string.minutes, (e.durationSec + 59) / 60) else null, download(e)?.let { act.downloadState(it) }).joinToString("  •  ")
        if (sub.isNotEmpty()) t.addView(act.text(sub, 12.5f, M.TEXT3))
        if (!e.plot.isNullOrBlank()) t.addView(act.text(e.plot, 13f, M.TEXT2, lines = 2), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
        row.addView(t, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(12) })
        row.contentDescription = e.title
        return row
    }

    private fun epSheet(e: Episode) {
        val p = progress[e.key]?.takeIf { it.resumable }
        val seen = progress[e.key]?.watched == true
        val season = data[e.season].orEmpty()
        val done = season.isNotEmpty() && season.all { progress[it.key]?.watched == true }
        SidePanel(act, e.title, listOfNotNull(
            p?.let { MenuItem(act.getString(R.string.v_resume) + "  " + Time.clock(it.pos), icon = R.drawable.ic_play_arrow) { go(e, it.pos) } },
            MenuItem(act.getString(R.string.v_watch_start), icon = R.drawable.ic_start) { go(e, 0) },
            // the player for this play only (the long press of Watch on the page)
            MenuItem(act.getString(R.string.player_engine), icon = R.drawable.ic_tv) { act.pickEngine { go(e, p?.pos ?: 0) } },
            MenuItem(act.getString(R.string.v_external), icon = R.drawable.ic_external) { act.openExternalGated(e.url, name, Repo.playlistOf(vod), vod = true) },
            MenuItem(act.getString(if (seen) R.string.v_mark_unseen else R.string.v_mark_seen), icon = R.drawable.ic_check) { mark(listOf(e), !seen) },
            MenuItem(act.getString(if (done) R.string.v_season_unseen else R.string.v_season_seen), icon = R.drawable.ic_playlist_check) { mark(season, !done) },
            MenuItem(act.getString(R.string.v_before_seen), icon = R.drawable.ic_playlist_check) { mark(all.let { l -> l.take(l.indexOf(e) + 1) }, true) },
            download(e).let { d -> MenuItem(d?.let { act.downloadState(it) } ?: act.getString(R.string.dl_download), icon = R.drawable.ic_download) {
                if (d != null) act.downloadPanel(d) { go(e, p?.pos ?: 0) } else com.thoxy.teluma.feature.Downloads.episodes(act, vod, listOf(e), vod.year ?: info?.year) } },
            MenuItem(act.getString(R.string.dl_season), icon = R.drawable.ic_download) { com.thoxy.teluma.feature.Downloads.episodes(act, vod, season, vod.year ?: info?.year) },
            all.all { progress[it.key]?.watched == true }.let { every ->
                MenuItem(act.getString(if (every) R.string.v_series_unseen else R.string.v_series_seen), icon = R.drawable.ic_playlist_check) { mark(all, !every) } },
        )).show()
    }

    private fun refOf(e: Episode) = VodRef(seriesIdOf(vod), name, vod.year ?: info?.year, e.season, e.num, info?.imdbId, info?.tmdbId ?: vod.tmdbId)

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

    private fun mark(l: List<Episode>, on: Boolean) =
        Seen.mark(Repo.plOf(vod), l.map { Seen.Title(it.key, it.title, it.img ?: vod.img, it.url, it.durationSec, refOf(it)) }, on) { loadProgress() }

    override fun buttons() {
        buttons.removeAllViews()
        val e = nextUp()
        val tag = if (e != null) "  S${e.season} E${e.num}" else ""
        val resumed = e != null && progress[e.key]?.resumable == true && App.prefs.vodResume
        if (e != null) button(act.getString(if (resumed) R.string.v_resume else R.string.v_watch) + tag, R.drawable.ic_play_arrow, primary = true,
            long = { act.pickEngine { play(e, ask = false) } }) { play(e, ask = false) }
        trailerButton(info)
        castButton()
        listButton()
        if (all.size > 1) button(act.getString(R.string.v_shuffle), R.drawable.ic_shuffle) { shuffle() }
        historyButton(Vod.SERIES)
    }

    private fun nextOf(e: Episode): Episode? = all.let { it.getOrNull(it.indexOf(e) + 1) }

    private fun playing(e: Episode, at: Long): Playing = Playing(
        Playing.VOD, e.title, e.url, resumeKey = e.key, img = e.img ?: vod.img,
        subtitle = name + " · " + act.getString(R.string.season_episode, e.season, e.num), startMs = at,
        next = if (App.prefs.vodNextEpisode) ({ nextOf(e)?.let { playing(it, 0) } }) else null,
        prev = { all.let { l -> l.getOrNull(l.indexOf(e) - 1) }?.let { playing(it, 0) } },
        vod = VodRef(seriesIdOf(vod), name, vod.year ?: info?.year, e.season, e.num, info?.imdbId, info?.tmdbId ?: vod.tmdbId), pl = vod.pl.takeIf { it != 0L },
        // the touch player lists the season under the video: an episode picked there resumes as from this page
        episodes = { data[e.season].orEmpty().map { o -> playing(o, progress[o.key]?.takeIf { it.resumable && App.prefs.vodResume }?.pos ?: 0) } },
    )

    private fun go(e: Episode, at: Long) {
        VodHistory.add(Vod.SERIES, vod)
        VodComfort.newEpisodes.watched(seriesIdOf(vod), all.size)
        act.play(playing(e, at)); act.push(act.player())
    }

    /** an episode started resumes where it was (a seen one starts again), as on TV */
    private fun play(e: Episode, ask: Boolean) {
        val p = progress[e.key]?.takeIf { it.resumable }
        if (p != null && App.prefs.vodResume && ask) { epSheet(e); return }
        go(e, if (p != null && App.prefs.vodResume) p.pos else 0)
    }

    override fun onShow() {
        loadProgress()
    }

    private fun loadProgress() = App.io.execute { val prog = App.db.progressMap(Repo.plOf(vod)); App.main.post { progress = prog; if (data.isNotEmpty()) showSeason(); loadListState { buttons() } } }
}
