package com.thoxy.teluma.ui

import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Group
import com.thoxy.teluma.data.Program
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.data.Vod
import com.thoxy.teluma.util.Time
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.dpf
import com.thoxy.teluma.util.style
import com.thoxy.teluma.util.visible

/**
 * Search of the touch interface: a field (keyboard or voice), chips for the kind of result (all, channels,
 * programmes, movies, series), the results by kind. [scope] (Movies or Series) starts on that kind.
 */
class MobileSearchScreen(act: MainActivity, scope: Int? = null) :
    MobilePage(act, act.getString(R.string.search), if (scope == null) Section.SEARCH else Section.NONE) {
    private val input = EditText(act)
    private val chips = Chips(act)
    private val results = MobileRows(act)
    /** a channel is looked for on behalf of another screen (multiview): only channels are found, the one picked is given to it */
    var pickChannel: ((Channel) -> Unit)? = null
    private class Hit(val kind: Int, val row: MobileRows.Row, val go: () -> Unit, val part: Int = -1)
    private var hits: List<Hit> = emptyList()
    private var kind = when (scope) { Vod.MOVIE -> MOVIES; Vod.SERIES -> SERIES; else -> ALL }
    private var gen = 0
    /** the search running on App.io: cancelled by the next one and when the screen goes, so its scan of the guide stops */
    private var signal: android.os.CancellationSignal? = null
    private val clear = act.iconButton(R.drawable.ic_cancel, act.getString(R.string.wz_clear), M.TEXT2) { reselected() }.apply { visibility = android.view.View.GONE }
    private val run = Runnable { search(input.text.toString().trim()) }

    init {
        val field = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply { setColor(M.RAISED); cornerRadius = dpf(28f) }
            setPaddingRelative(dp(16), 0, dp(4), 0)
            addView(android.widget.ImageView(act).apply { setImageDrawable(act.getDrawable(R.drawable.ic_search)?.mutate()?.apply { setTint(M.TEXT2) }) }, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(12) })
        }
        input.apply {
            hint = act.getString(R.string.search_hint); setSingleLine(); style(16f, M.TEXT); setHintTextColor(M.TEXT2)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = null; setPadding(0, dp(12), 0, dp(12))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) { clear.visible(!s.isNullOrEmpty()); App.main.removeCallbacks(run); App.main.postDelayed(run, 350) }
            })
            setOnEditorActionListener { _, _, _ -> hideKeyboard(); true }
        }
        field.addView(input, LinearLayout.LayoutParams(0, -2, 1f))
        field.addView(clear)
        field.addView(act.iconButton(R.drawable.ic_mic, act.getString(R.string.v_search_speak)) {
            if (!act.voiceSearch(act.getString(R.string.v_search_speak)) { said -> input.setText(said); input.setSelection(said.length) }) act.toast(act.getString(R.string.v_no_results))
        })
        root.addView(field, LinearLayout.LayoutParams(-1, dp(56)).apply { setMargins(dp(12), 0, dp(12), dp(6)) })
        addChips(chips, 2)
        chips.set(listOf(R.string.all, R.string.v_channels, R.string.v_programs, R.string.v_movies, R.string.v_series).map { Chips.Chip(act.getString(it)) }, kind)
        chips.onPick = { i -> kind = i; show() }
        body(results)
        // the field between the bar and the chips has the page's colour: they do not lift one without the other
        results.onScrolled = null
        results.onRow = { r ->
            when (val t = r.tag) {
                is Hit -> { remember(); hideKeyboard(); t.go() }
                // a search made before (Teluma addition): made again
                is String -> { hideKeyboard(); input.setText(t); input.setSelection(t.length) }
                CLEAR -> act.confirm2(act.getString(R.string.v_clear_history_q), null, act.getString(R.string.p_clear), act.getString(R.string.v_cancel)) { App.prefs.searchPast = emptyList(); show() }
            }
        }
        // held: this one is forgotten
        results.onRowLong = { r -> (r.tag as? String)?.let { q -> App.prefs.searchPast -= q; show() } }
        show()
    }

    /** What was searched is kept once something of it was opened, not every word typed on the way. */
    private fun remember() {
        val q = input.text.toString().trim()
        if (q.length < 2 || pickChannel != null || !App.prefs.searchHistory || com.thoxy.teluma.feature.Incognito.on) return
        App.prefs.searchPast = listOf(q) + App.prefs.searchPast.filterNot { it.equals(q, true) }
    }

    private fun hideKeyboard() { act.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(input.windowToken, 0) }

    private fun search(q: String) {
        if (Repo.playlist == null) return
        // a search still running for an older text must not post its results over the cleared field
        if (q.length < 2) { gen++; signal?.cancel(); signal = null; hits = emptyList(); show(); return }
        val g = ++gen
        signal?.cancel()
        val sig = android.os.CancellationSignal().also { signal = it }
        val s = SearchQuery(q, sig)
        val all = Repo.allGroup
        App.io.execute { try {
            val out = ArrayList<Hit>()
            val chans = s.channels()
            val onAir = s.onAir(chans)
            chans.forEach { c ->
                out += Hit(CHANNELS, MobileRows.Row(c.name, onAir[c]?.title ?: c.group, c.logo, icon = R.drawable.ic_tv, wideImg = true), { pickChannel.let { pick -> if (pick != null) { act.pop(); pick(c) } else act.watchChannel(c, all) } })
            }
            val now = Time.now()
            // a single list here, not one per channel: on air and to come first, then the latest past ones
            s.programs().flatMap { (c, l) -> l.map { c to it } }
                .sortedWith(Comparator { a, b -> SearchQuery.order(now).compare(a.second, b.second) })
                .take(MAX_PROGRAMS).forEach { (c, p) ->
                out += Hit(PROGRAMS, MobileRows.Row(p.title, c.name + "  ·  " + Time.day(p.start) + " " + Time.range(p.start, p.stop), c.logo, wideImg = true,
                    progress = if (p.isNow(now)) p.progress(now) else -1f, mark = if (SearchQuery.archived(p, c, now)) R.drawable.ic_history else 0), { openProgram(c, p, all) }, SearchQuery.part(p, now))
            }
            s.vods(limit = 200).forEach { v ->
                val series = v.kind != Vod.MOVIE
                out += Hit(if (series) SERIES else MOVIES, MobileRows.Row(if (v.kind == Vod.EPISODE) v.series ?: v.name else v.name,
                    listOfNotNull(v.year, v.group).joinToString("  ·  "), v.img, icon = if (series) R.drawable.ic_series_outline else R.drawable.ic_movie_outline), { act.push(if (series) SeriesScreen(act, v) else MovieScreen(act, v)) })
            }
            App.main.post { if (g == gen) { hits = out; show() } }
        } catch (_: android.os.OperationCanceledException) {
            // a later search (or the screen closing) cancelled this one: nothing to show
        } }
    }

    /** the results of the chip picked, under a heading per kind when all are shown */
    private fun show() {
        val rows = ArrayList<MobileRows.Row>()
        val names = listOf(0, R.string.v_channels, R.string.v_programs, R.string.v_movies, R.string.v_series)
        for (k in CHANNELS..SERIES) {
            if (kind != ALL && kind != k || pickChannel != null && k != CHANNELS) continue
            val l = hits.filter { it.kind == k }
            if (l.isEmpty()) continue
            if (kind == ALL && k != PROGRAMS) rows += MobileRows.Row(act.getString(names[k]) + "  " + l.size, header = true)
            var part = -1
            l.forEach { h ->
                // the programmes under On now, To come and Catch-up
                if (h.part != part && h.part >= 0) { part = h.part; rows += MobileRows.Row(act.getString(SearchQuery.PARTS[part]) + "  " + l.count { it.part == part }, header = true) }
                rows += MobileRows.Row(h.row.title, h.row.sub, h.row.img, h.row.icon, h.row.progress, h.row.mark, wideImg = h.row.wideImg, tag = h)
            }
        }
        val q = input.text.toString().trim()
        if (q.isEmpty() && pickChannel == null && App.prefs.searchHistory) {
            val past = App.prefs.searchPast
            if (past.isNotEmpty()) {
                rows += MobileRows.Row(act.getString(R.string.v_search_history), header = true)
                past.forEach { rows += MobileRows.Row(it, icon = R.drawable.ic_history, tag = it) }
                rows += MobileRows.Row(act.getString(R.string.p_clear), icon = R.drawable.ic_delete, tag = CLEAR)
            }
        }
        results.rows = rows
        empty.text = act.getString(if (q.length < 2) R.string.search_hint else R.string.v_no_results)
        empty.visible(rows.isEmpty())
    }

    private fun openProgram(c: Channel, p: Program, g: Group?) {
        val now = Time.now()
        if (p.stop <= now) { if (act.playCatchup(c, p, g)) act.push(act.player()) else act.programSheet(c, p, g) }
        else if (p.start <= now) act.watchChannel(c, g)
        else act.programSheet(c, p, g)
    }

    override fun onShow() { if (hits.isEmpty()) { input.requestFocus(); act.getSystemService(InputMethodManager::class.java)?.showSoftInput(input, 0) } }
    override fun onHide() { hideKeyboard() }
    override fun onDestroy() { signal?.cancel(); signal = null }
    override fun reselected() { input.setText(""); input.requestFocus() }

    companion object {
        private val CLEAR = Any()
        const val ALL = 0
        const val CHANNELS = 1
        const val PROGRAMS = 2
        const val MOVIES = 3
        const val SERIES = 4
        /** a common word is found thousands of times in a guide of two weeks */
        private const val MAX_PROGRAMS = 300
    }

}
