package com.thoxy.teluma.ui

import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Vod
import com.thoxy.teluma.data.VodInfo
import com.thoxy.teluma.feature.Credits
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.style
import com.thoxy.teluma.util.visible

internal fun openTitle(act: MainActivity, v: Vod) = act.push(if (v.kind == Vod.MOVIE) MovieScreen(act, v) else SeriesScreen(act, v))

/** The actors and the saga of the title of a page, with the viewer's TMDB key; [then] on the UI thread, not called without either. */
internal fun loadCredits(v: Vod, info: VodInfo?, then: (cast: List<Credits.Person>, saga: String?, films: List<Vod>) -> Unit) {
    if (!Credits.enabled) return
    App.net.execute {
        val x = try { Credits.of(v, info) } catch (_: Throwable) { null } ?: return@execute
        if (x.cast.isNotEmpty()) App.main.post { then(x.cast, null, emptyList()) }
        val (id, name) = x.saga ?: return@execute
        val l = try { Credits.sagaOf(id, v) } catch (_: Throwable) { emptyList() }
        if (l.isNotEmpty()) App.main.post { then(x.cast, name, l) }
    }
}

/** The actors of a title, each to the page of their titles. */
internal fun castPanel(act: MainActivity, cast: List<Credits.Person>) =
    SidePanel(act, act.getString(R.string.v_cast), cast.map { p -> MenuItem(p.name, p.role) { openPerson(act, p) } }).show()

internal fun openPerson(act: MainActivity, p: Credits.Person) = act.push(if (act.isTv) TvPersonScreen(act, p) else MobilePersonScreen(act, p))

private fun titlesOf(p: Credits.Person, then: (List<Vod>) -> Unit) = App.net.execute {
    val l = try { Credits.titlesOf(p) } catch (_: Throwable) { emptyList() }
    App.main.post { then(l) }
}

/** An actor's films and series that are in the viewer's playlists, as they came out. */
class TvPersonScreen(act: MainActivity, p: Credits.Person) : Screen(act) {
    private val root = FrameLayout(act)
    override val view: View get() = root
    private val rows = CardRows(act)
    private val empty = EmptyView(act, R.drawable.ic_person)

    init {
        root.setBackgroundColor(Tm.BG)
        root.addView(TextView(act).apply { style(28f, Tm.WHITE); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; gravity = Gravity.CENTER_VERTICAL; text = p.name }, at(56, 40, 1808, 76))
        root.addView(rows, FrameLayout.LayoutParams(-1, -1).apply { topMargin = rp(140) })
        root.addView(empty, EmptyView.place())
        rows.cardsTop = 72f; rows.centred = true
        rows.onClick = { r, i -> (r.cards.getOrNull(i)?.tag as? Vod)?.let { openTitle(act, it) } }
        empty.text = act.getString(R.string.loading); empty.visible(true)
        titlesOf(p) { l ->
            rows.rows = listOf(R.string.movies to l.filter { it.kind == Vod.MOVIE }, R.string.series to l.filter { it.kind != Vod.MOVIE }).filter { it.second.isNotEmpty() }
                .map { (name, t) -> CardRows.Row(act.getString(name), t.map(::posterCard), poster = true) }
            empty.text = act.getString(R.string.v_person_none); empty.visible(l.isEmpty())
        }
    }

    override fun onShow() { rows.requestFocus() }
    override fun onKey(e: KeyEvent): Boolean = e.keyCode == KeyEvent.KEYCODE_MENU
    override val ignoreLongBack get() = true
}

/** a poster under the page of a title or of an actor */
internal fun posterCard(v: Vod) = Card(if (v.kind == Vod.EPISODE) v.series ?: v.name else Vod.shortName(v.name, v.year), v.img, VodHeader.rating(v.rating), v)

/** The same page of the touch interface: films then series. */
class MobilePersonScreen(act: MainActivity, p: Credits.Person) : MobilePage(act, p.name, Section.NONE) {
    init {
        val grid = PosterGrid(act)
        body(grid)
        grid.emptyText = ""
        grid.loading = true
        grid.onClick = { i -> (grid.items.getOrNull(i)?.tag as? Vod)?.let { openTitle(act, it) } }
        empty.text = act.getString(R.string.v_person_none)
        titlesOf(p) { l ->
            grid.loading = false
            grid.items = l.sortedBy { it.kind != Vod.MOVIE }.map { v -> posterCard(v).let { c -> PosterGrid.Item(c.title, c.img, listOfNotNull(v.year, c.badge).joinToString("  "), 0f, v) } }
            empty.visible(l.isEmpty())
        }
    }
}

/** Touch interface: a heading and posters that scroll sideways, under the page of a title (the saga, similar titles). */
internal fun posterRow(act: MainActivity, title: String, l: List<Vod>): View = LinearLayout(act).apply {
    orientation = LinearLayout.VERTICAL
    addView(act.text(title, 17f, M.TEXT, bold = true), LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(16), dp(20), dp(16), dp(10)) })
    val row = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(12), 0, dp(12), 0) }
    for (v in l) {
        val c = posterCard(v)
        row.addView(LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(4), dp(4), dp(4), dp(4))
            background = M.ripple(null, 14f); isClickable = true; isFocusable = true; contentDescription = c.spoken
            addView(ArtView(act, radius = 12f).apply { url = v.img }, LinearLayout.LayoutParams(dp(108), dp(162)))
            addView(act.text(c.title, 13f, M.TEXT, lines = 2), LinearLayout.LayoutParams(dp(108), -2).apply { topMargin = dp(6) })
            v.year?.let { addView(act.text(it, 12f, M.TEXT3)) }
            setOnClickListener { openTitle(act, v) }
        }, LinearLayout.LayoutParams(-2, -2))
    }
    addView(HorizontalScrollView(act).apply { isHorizontalScrollBarEnabled = false; clipToPadding = false; addView(row) }, LinearLayout.LayoutParams(-1, -2))
}
