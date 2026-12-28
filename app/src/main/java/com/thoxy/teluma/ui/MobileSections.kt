package com.thoxy.teluma.ui

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Db
import com.thoxy.teluma.data.Program
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.data.Vod
import com.thoxy.teluma.feature.History
import com.thoxy.teluma.feature.MyList
import com.thoxy.teluma.feature.Recorder
import com.thoxy.teluma.feature.Reminders
import com.thoxy.teluma.player.Playing
import com.thoxy.teluma.util.T
import com.thoxy.teluma.util.Time
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.dpf
import com.thoxy.teluma.util.drawIcon
import com.thoxy.teluma.util.fill
import com.thoxy.teluma.util.margins
import com.thoxy.teluma.util.textAt
import com.thoxy.teluma.util.tp
import com.thoxy.teluma.util.visible
import org.json.JSONObject

/**
 * A page of the touch interface: its top bar (title, back arrow on pages that are not sections), then its content.
 * A section shows the navigation; Back goes to TV (the home section).
 */
abstract class MobilePage(act: MainActivity, title: String, private val section: Int = Section.NONE) : Screen(act), MobileSection {
    override val navSection get() = section
    protected val root = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(M.BG) }
    override val view: View get() = root
    protected val bar: LinearLayout = act.topBar(title, if (section == Section.NONE) ({ act.goBack() }) else null)
    protected val empty = EmptyState(act, if (section == Section.NONE) R.drawable.ic_search else Section.icon(section))
    private var barChips: View? = null
    /** the bar (and the chips under it) over what scrolls */
    val lift = BarLift(act) { listOfNotNull(bar, barChips) }

    init { root.addView(bar, LinearLayout.LayoutParams(-1, -2)) }

    /** room kept under the last row for what floats over the page (the mini player of tablets and of phones held sideways) */
    var footer = 0
        set(v) {
            if (field == v) return
            field = v
            for (x in scrollers) { (x as? ListPane)?.let { it.padBottom = dp(16) + v; it.relayoutRows() }; (x as? PosterGrid)?.footer = v }
        }
    /** the lists and poster walls of the page that [footer] is for */
    protected var scrollers: List<View> = emptyList()

    /** the rest of the page: [v] one over the other, the words of an empty page in the middle */
    protected fun body(vararg v: View) = FrameLayout(act).also { b ->
        scrollers = v.toList()
        for (x in v) b.addView(x, FrameLayout.LayoutParams(-1, -1))
        b.addView(empty, FrameLayout.LayoutParams(-1, -1))
        for (x in v) { (x as? ListPane)?.onScrolled = { y -> lift.at(y) }; (x as? PosterGrid)?.onScrolled = { y -> lift.at(y) } }
        root.addView(b, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    /** adds an icon button at the right of the top bar */
    protected fun action(icon: Int, desc: String, go: () -> Unit): android.widget.ImageView = act.iconButton(icon, desc) { go() }.also { bar.addView(it) }

    override fun reselected() {}

    private val hasBack = section == Section.NONE

    /** The chips of the page: under the top bar, or in it in place of the title on a phone held sideways (short). */
    private var chipsAt = 1
    protected fun addChips(c: View, at: Int = 1) { barChips = c; chipsAt = at; placeChips() }

    private fun placeChips() {
        val c = barChips ?: return
        (c.parent as? android.view.ViewGroup)?.removeView(c)
        val short = act.isPhone && act.landscape
        val ti = if (hasBack) 1 else 0
        bar.getChildAt(ti).visible(!short)
        if (short) bar.addView(c, ti + 1, LinearLayout.LayoutParams(0, -2, 1f))
        else root.addView(c, chipsAt.coerceAtMost(root.childCount), LinearLayout.LayoutParams(-1, -2))
    }

    override fun onConfig() { placeChips() }
}

/** Rows of the touch lists: a picture (logo, poster) or an icon, two lines, a progress line, a mark at the right. */
class MobileRows(private val act: MainActivity) : ListPane(act) {
    class Row(val title: String, val sub: String? = null, val img: String? = null, val icon: Int = 0, val progress: Float = -1f,
              val mark: Int = 0, val dim: Boolean = false, val header: Boolean = false, val tag: Any? = null, val wideImg: Boolean = false)

    var rows: List<Row> = emptyList()
        set(v) { field = v; count = v.size; relayoutRows(); invalidate() }
    var onRow: ((Row) -> Unit)? = null
    var onRowLong: ((Row) -> Unit)? = null

    init {
        val tT = tp(16f, M.TEXT).apply { typeface = M.medium }; val tTd = tp(16f, M.TEXT3).apply { typeface = M.medium }; val tS = tp(13.5f, M.TEXT2)
        val tTon = tp(16f, M.ON_SEL).apply { typeface = M.medium }; val tSon = tp(13.5f, M.ON_SEL2)
        val tH = tp(14f, M.PRIMARY).apply { typeface = M.medium }
        val disc = fill(M.TINT)
        val bg = fill(M.RAISED); val bmp = Paint(Paint.FILTER_BITMAP_FLAG); val dst = Rect(); val rr = RectF()
        val barBg = fill(0x26FFFFFF); val barFg = fill(T.ACCENT)
        val icons = HashMap<Int, android.graphics.drawable.Drawable?>()
        rowH = touchRow(74); gap = 0; radius = dpf(16f); padH = dp(12); padBottom = dp(16)
        segments = true; cardColor = M.SURFACE; checkedPillColor = M.SEL
        inCard = { i -> rows.getOrNull(i)?.header == false }
        heightOf = { i -> rows.getOrNull(i)?.let { if (!it.header) rowH else dp(if (it.title.isEmpty()) 14 else 48) } ?: rowH }
        focusable = { i -> rows.getOrNull(i)?.header != true }
        headingOf = { i -> rows.getOrNull(i)?.header == true }
        binder = { c: Canvas, i: Int, r: RectF, _: Boolean ->
            val row = rows[i]
            if (row.header) c.textAt(row.title, r.left + dpf(12f), r.bottom - dpf(16f), tH, r.width() - dpf(24f))
            else {
                val on = i == checked
                var x = r.left + dpf(12f)
                val ih = minOf(r.height() - dpf(18f), dpf(56f))
                if (row.img != null || row.icon != 0) {
                    val iw = if (row.wideImg) ih * 1.45f else ih * 0.7f
                    val w = if (row.img != null || row.wideImg) iw else ih
                    val ic = icons.getOrPut(row.icon) { if (row.icon == 0) null else act.getDrawable(row.icon)?.mutate() }
                    if (row.img != null) c.channelLogo(row.img, x, r.centerY() - ih / 2, w, ih, this, bg, bmp, dst, rr)
                    else if (row.wideImg) {
                        // no picture: a tile of the same size with the pictogram of its kind
                        rr.set(x, r.centerY() - ih / 2, x + w, r.centerY() + ih / 2); c.drawRoundRect(rr, dpf(8f), dpf(8f), bg)
                        c.drawIcon(ic, x + w / 2 - dpf(12f), r.centerY() - dpf(12f), dpf(24f), M.TEXT2)
                    } else {
                        if (!on) c.drawCircle(x + ih / 2, r.centerY(), dpf(21f), disc)
                        c.drawIcon(ic, x + ih / 2 - dpf(11f), r.centerY() - dpf(11f), dpf(22f), if (on) M.ON_SEL else M.ON_TINT)
                    }
                    x += w + dpf(14f)
                }
                val markW = if (row.mark != 0) dpf(40f) else 0f
                val w = r.right - x - dpf(12f) - markW
                val two = !row.sub.isNullOrEmpty()
                c.textAt(row.title, x, if (two) r.top + r.height() * 0.36f else r.centerY(), if (on) tTon else if (row.dim) tTd else tT, w)
                if (two) c.textAt(row.sub, x, r.top + r.height() * 0.64f, if (on) tSon else tS, w)
                if (row.progress >= 0f) {
                    val by = r.bottom - dpf(8f)
                    c.progressBar(x, x + w, by, row.progress, barBg, barFg)
                }
                if (row.mark != 0) c.drawIcon(icons.getOrPut(row.mark) { act.getDrawable(row.mark)?.mutate() }, r.right - dpf(36f), r.centerY() - dpf(11f), dpf(22f), if (on) M.ON_SEL else if (row.mark == R.drawable.ic_chevron_right) M.TEXT3 else M.PRIMARY)
            }
        }
        onClick = { i -> rows.getOrNull(i)?.let { onRow?.invoke(it) } }
        onLongClick = { i -> rows.getOrNull(i)?.let { r -> onRowLong?.invoke(r) } }
    }
}

// ------------------------------------------------------------------ Settings

/**
 * Settings as a section: the root list of [SettingsMenu]; each part opens as a page (phones) or a side sheet. On
 * tablets the list and the page sit side by side: the pages open in the right pane ([DockHost]).
 */
class MobileSettingsScreen(act: MainActivity) : MobilePage(act, act.getString(R.string.settings), Section.SETTINGS), DockHost {
    private val list = MobileRows(act)
    private var items: List<MenuItem> = emptyList()
    private val split = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
    /** tablets: where the pages show (empty: a dim Settings mark) */
    override val dock: View = FrameLayout(act).apply {
        addView(android.widget.ImageView(act).apply {
            setImageDrawable(act.getDrawable(R.drawable.ic_settings)?.mutate()?.apply { setTint(M.TEXT3) })
            alpha = 0.35f; scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
        }, FrameLayout.LayoutParams(dp(72), dp(72), Gravity.CENTER))
        addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob -> if (l != ol || t != ot || r != or || b != ob) post { act.relayoutPanels() } }
    }

    init {
        root.addView(split, LinearLayout.LayoutParams(-1, 0, 1f))
        scrollers = listOf(list)
        list.onScrolled = { y -> lift.at(y) }
        list.onRow = { r ->
            (r.tag as? MenuItem)?.let { m ->
                // tablets: one page at a time in the pane
                if (act.isTablet) { val i = list.rows.indexOf(r); act.closeAllPanels(); list.checked = i; list.invalidate() }
                m.action?.invoke()
            }
        }
        layoutSplit()
        bind()
    }

    private fun layoutSplit() {
        split.removeAllViews()
        split.addView(list, LinearLayout.LayoutParams(if (act.isTablet) dp(if (act.landscape) 360 else 300) else 0, -1, if (act.isTablet) 0f else 1f))
        if (act.isTablet) split.addView(dock, LinearLayout.LayoutParams(0, -1, 1f).apply { margins(dp(4), dp(8), dp(16), dp(16)) })
        dock.background = M.round(SidePanel.BODY, 28f)
        dock.clipToOutline = true
    }

    override fun onConfig() { super.onConfig(); layoutSplit() }

    private fun icon(label: String): Int = when (label) {
        act.getString(R.string.st_general) -> R.drawable.ic_settings
        act.getString(R.string.playlists_menu) -> R.drawable.ic_playlist_check
        act.getString(R.string.st_epg) -> R.drawable.ic_calendar
        act.getString(R.string.sport) -> R.drawable.ic_sport_outline
        act.getString(R.string.st_appearance) -> R.drawable.ic_palette
        act.getString(R.string.st_playback) -> R.drawable.ic_play_arrow
        act.getString(R.string.st_remote) -> R.drawable.ic_tv
        act.getString(R.string.st_parental) -> R.drawable.ic_lock
        act.getString(R.string.st_advanced) -> R.drawable.ic_more
        act.getString(R.string.link_title) -> R.drawable.ic_cast
        else -> R.drawable.ic_logo_mono
    }

    /** a few of the things found in a part, in the words they have there */
    private fun about(label: String): String? = when (label) {
        act.getString(R.string.st_appearance) -> listOf(R.string.t_theme_colors, R.string.t_text_size, R.string.t_language)
        act.getString(R.string.st_playback) -> listOf(R.string.km_a_audio_tracks, R.string.km_a_subtitles, R.string.st_buffer)
        else -> null
    }?.joinToString(", ") { act.getString(it) }

    private fun bind() {
        items = SettingsMenu(act).rootItems()
        // in groups, as the system's settings: what is watched, how it looks and plays, the rest
        val ends = setOf(R.string.sport, R.string.st_playback).map { act.getString(it) }
        val rows = ArrayList<MobileRows.Row>()
        for (it in items) {
            rows += MobileRows.Row(it.label, it.value ?: about(it.label), icon = icon(it.label), mark = R.drawable.ic_chevron_right, tag = it)
            if (it.label in ends) rows += MobileRows.Row("", header = true)
        }
        list.rows = rows
    }

    override fun onShow() {
        bind()
        // a page closed: nothing is picked in the list any more
        if (act.panelCount == 0 && list.checked >= 0) { list.checked = -1; list.invalidate() }
    }
}

// ------------------------------------------------------------------ History

/** The channels and programmes watched (History of the player), the latest first. */
class MobileHistoryScreen(act: MainActivity) : MobilePage(act, act.getString(R.string.history), Section.HISTORY) {
    private val list = MobileRows(act)

    init {
        body(list)
        empty.text = act.getString(R.string.nothing_here)
        list.onRow = { r -> open(r.tag as History.Entry) }
        list.onRowLong = { r ->
            val e = r.tag as History.Entry
            act.confirm2(act.getString(R.string.v_delete_program_q), e.title, act.getString(R.string.v_delete), act.getString(R.string.v_cancel)) { History.remove(e); load() }
        }
        load()
    }

    private fun load() {
        val now = Time.now()
        val l = History.all().sortedByDescending { it.at }
        val rows = ArrayList<MobileRows.Row>()
        var day = -1L
        for (e in l) {
            val c = e.channel
            // what was watched on a channel behind the PIN does not show until it is given
            if (c != null && Repo.isLocked(c)) continue
            val d = Time.startOfDay(e.at)
            if (d != day) { day = d; rows += MobileRows.Row(Time.day(d), header = true) }
            val archive = e.stop <= now && c?.hasCatchup == true && e.stop > now - c.catchupDays * 86_400_000L
            rows += MobileRows.Row(e.title, e.chName + "  ·  " + Time.range(e.start, e.stop), e.logo, wideImg = true,
                progress = if (e.start <= now && now < e.stop) (now - e.start).toFloat() / (e.stop - e.start).coerceAtLeast(1) else -1f,
                mark = if (archive) R.drawable.ic_history else 0, dim = c == null, tag = e)
        }
        list.rows = rows
        empty.visible(rows.isEmpty())
    }

    private fun open(e: History.Entry) {
        val c = e.channel ?: return
        val p = Program(e.start, e.stop, e.title)
        val now = Time.now()
        when {
            p.isNow(now) -> act.watchChannel(c, null)
            else -> act.programSheet(c, p, null)
        }
    }

    override fun onShow() { load() }
}

// ------------------------------------------------------------------ My list

/** My list: programmes, reminders, movies, series (chips), as on TV. */
class MobileMyListScreen(act: MainActivity, start: Int = PROGRAMS) :
    MobilePage(act, act.getString(if (start == REMINDERS) R.string.reminders else R.string.mylist), if (start == REMINDERS) Section.REMINDERS else Section.MYLIST) {
    private val chips = Chips(act)
    private val list = MobileRows(act)
    private val grid = PosterGrid(act)
    private var current = start
    private var gen = 0

    init {
        addChips(chips)
        body(list, grid)
        chips.set(listOf(R.string.v_my_tv, R.string.v_my_reminders, R.string.v_my_movies, R.string.v_my_series).map { Chips.Chip(act.getString(it)) }, current)
        chips.onPick = { i -> current = i; lift.at(0); load() }
        list.onRow = { r -> open(r.tag) }
        list.onRowLong = { r -> remove(r.tag) }
        grid.onClick = { i -> (grid.items.getOrNull(i)?.tag as? Vod)?.let { v -> act.push(if (v.kind == Vod.MOVIE) MovieScreen(act, v) else SeriesScreen(act, v)) } }
        grid.onLongClick = { i -> (grid.items.getOrNull(i)?.tag as? Vod)?.let { v -> act.toggleMyList(MyList.entryOf(v)) { load() } } }
        load()
    }

    private fun load() {
        val pl = Repo.playlist ?: return
        val g = ++gen
        val i = current
        list.visible(i < MOVIES); grid.visible(i >= MOVIES)
        val on = Repo.active.keys
        App.io.execute {
            val rem = if (i == REMINDERS) App.db.reminders().filter { it.pl == pl.id || it.pl in on } else emptyList()
            val want = when (i) { PROGRAMS -> MyList.PROGRAM; MOVIES -> MyList.MOVIE; else -> MyList.SERIES }
            val l = if (i == REMINDERS) emptyList() else App.db.myList(on + pl.id).filter { it.kind == want }
            App.main.post {
                if (g != gen) return@post
                val now = Time.now()
                when (i) {
                    PROGRAMS -> list.rows = l.mapNotNull { e ->
                        val o = try { JSONObject(e.data!!) } catch (_: Throwable) { return@mapNotNull null }
                        val a = o.optLong("start"); val b = o.optLong("stop")
                        MobileRows.Row(e.title, (e.sub ?: "") + "  ·  " + Time.day(a) + "  " + Time.range(a, b), e.img, wideImg = true,
                            progress = if (a <= now && now < b) (now - a).toFloat() / (b - a).coerceAtLeast(1) else -1f, tag = e)
                    }
                    REMINDERS -> list.rows = rem.sortedBy { it.start }.map { r ->
                        MobileRows.Row(r.title, r.chName + "  ·  " + Time.day(r.start) + "  " + Time.range(r.start, r.stop), Repo.channel(r.pl, r.ch)?.logo, wideImg = true, mark = R.drawable.ic_bell, tag = r)
                    }
                    else -> grid.items = l.mapNotNull { MyList.vodOf(it) }.map { v -> PosterGrid.Item(v.name, v.img, v.year, 0f, v) }
                }
                val none = if (i < MOVIES) list.rows.isEmpty() else grid.items.isEmpty()
                empty.text = act.getString(when (i) { PROGRAMS -> R.string.v_no_programs; REMINDERS -> R.string.v_no_reminders; MOVIES -> R.string.v_no_movies; else -> R.string.v_no_series })
                empty.visible(none)
            }
        }
    }

    private fun open(tag: Any?) {
        when (tag) {
            is Db.Reminder -> remove(tag)
            is Db.ListEntry -> {
                val o = try { JSONObject(tag.data!!) } catch (_: Throwable) { return }
                val c = MyList.channelOf(tag)?.let { (pl, ch) -> Repo.channel(pl, ch) } ?: return
                act.programSheet(c, Program(o.getLong("start"), o.getLong("stop"), tag.title), null)
            }
        }
    }

    private fun remove(tag: Any?) {
        when (tag) {
            is Db.Reminder -> act.confirm2(act.getString(R.string.v_delete_reminder_q), null, act.getString(R.string.v_delete), act.getString(R.string.v_cancel)) {
                Reminders.delete(act, tag); App.main.postDelayed({ load() }, 150)
            }
            is Db.ListEntry -> act.confirm2(act.getString(R.string.v_delete_program_q), null, act.getString(R.string.v_delete), act.getString(R.string.v_cancel)) {
                MyList.toggle(tag) { load() }
            }
        }
    }

    override fun onShow() { load() }

    companion object {
        const val PROGRAMS = 0
        const val REMINDERS = 1
        const val MOVIES = 2
    }
}

// ------------------------------------------------------------------ Recordings

/** The recordings: running, scheduled and done ones; tap plays a done one, long press for the actions. */
class MobileRecordingsScreen(act: MainActivity) : MobilePage(act, act.getString(R.string.recordings), Section.RECORDINGS) {
    private val list = MobileRows(act)
    private val listener: () -> Unit = { load() }

    init {
        action(R.drawable.ic_download, act.getString(R.string.dl_list)) { act.push(MobileDownloadsScreen(act)) }
        action(R.drawable.ic_settings, act.getString(R.string.settings)) { SettingsMenu(act).recordings() }
        body(list)
        empty.text = act.getString(R.string.nothing_here)
        list.onRow = { r -> open(r.tag as Db.Recording) }
        list.onRowLong = { r -> menu(r.tag as Db.Recording) }
        Recorder.listeners += listener
        load()
    }

    override fun onDestroy() { Recorder.listeners -= listener }

    private fun load() {
        Recorder.all { l ->
            all = l
            // by title or by channel: those of one together, the latest first
            list.rows = (when (App.prefs.i("rec_sort", 0)) { 1 -> l.sortedBy { it.title.lowercase() }; 2 -> l.sortedBy { it.chName.lowercase() }; else -> l }).map { rec ->
                val state = act.getString(when (rec.state) { Db.Recording.SCHEDULED -> R.string.rec_scheduled; Db.Recording.RUNNING -> R.string.rec_running; Db.Recording.DONE -> R.string.rec_done; Db.Recording.PARTIAL -> R.string.rec_partial; else -> R.string.rec_failed })
                val size = (rec.why?.takeIf { rec.state == Db.Recording.PARTIAL || rec.state == Db.Recording.FAILED }?.let { ": $it" } ?: "") +
                    if (rec.size > 0) "  ·  \u2068%.0f MB\u2069".format(rec.size / 1048576.0) else ""
                MobileRows.Row(rec.title, rec.chName + "  ·  " + Time.day(rec.start) + " " + Time.range(rec.start, rec.stop) + "  ·  " + state + size,
                    Repo.channel(rec.pl, rec.ch)?.logo, icon = R.drawable.ic_dvr, wideImg = true,
                    mark = if (rec.state == Db.Recording.RUNNING) R.drawable.ic_record else 0, dim = rec.state == Db.Recording.FAILED, tag = rec)
            }
            empty.visible(l.isEmpty())
        }
    }

    private fun open(r: Db.Recording) {
        val url = Recorder.playUrl(act, r)
        if (r.playable && url != null) {
            act.watchGate(Repo.channel(r.pl, r.ch)) {
                act.play(Playing(Playing.VOD, r.title, url, subtitle = r.chName, resumeKey = "r:${r.id}"))
                act.push(act.player())
            }
        } else menu(r)
    }

    private var all: List<Db.Recording> = emptyList()

    private fun menu(r: Db.Recording) {
        val same = act.sameTitle(all, r)
        SidePanel(act, r.title, listOfNotNull(
            if (same.size > 1) MenuItem(act.getString(R.string.rec_delete_title, same.size), icon = R.drawable.ic_delete) { act.deleteRecordings(r.title, same) { load() } } else null,
            if (r.playable) MenuItem(act.getString(R.string.v_watch), icon = R.drawable.ic_play_arrow, quick = true) { open(r) } else null,
            if (r.playable) MenuItem(act.getString(R.string.g_external), icon = R.drawable.ic_external, quick = true) { act.openExternalRecording(r.id, r.title) } else null,
            if (r.playable) MenuItem(act.getString(R.string.r_save_dl), icon = R.drawable.ic_download, quick = true) { com.thoxy.teluma.feature.RecordingExport.save(act, r) } else null,
            if (r.state == Db.Recording.RUNNING) MenuItem(act.getString(R.string.rec_stop), icon = R.drawable.ic_cancel, quick = true) { Recorder.stop(r.id) } else null,
            MenuItem(act.getString(R.string.delete), icon = R.drawable.ic_delete, quick = true) { Recorder.delete(act, r) { load() } },
        )).show()
    }

    override fun onShow() { load() }
}
