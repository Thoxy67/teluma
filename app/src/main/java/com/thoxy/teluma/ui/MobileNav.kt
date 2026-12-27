package com.thoxy.teluma.ui

import android.annotation.SuppressLint
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Vod
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.style
import com.thoxy.teluma.util.visible

/**
 * Sections of the phone and tablet interface, in the order of the TV main menu. TV is the home section, the others
 * replace each other above it (MainActivity.openSection).
 */
object Section {
    const val NONE = -1
    const val SEARCH = 0
    const val TV = 1
    const val SPORT = 2
    const val MOVIES = 3
    const val SERIES = 4
    const val RECORDINGS = 5
    const val MYLIST = 6
    const val SETTINGS = 7
    const val HISTORY = 8
    const val REMINDERS = 9

    fun label(id: Int) = when (id) {
        SEARCH -> R.string.search; TV -> R.string.tv; SPORT -> R.string.sport; MOVIES -> R.string.movies; SERIES -> R.string.series
        RECORDINGS -> R.string.recordings; MYLIST -> R.string.mylist; SETTINGS -> R.string.settings; HISTORY -> R.string.history
        else -> R.string.reminders
    }

    fun icon(id: Int) = when (id) {
        SEARCH -> R.drawable.ic_search; TV -> R.drawable.ic_tv; SPORT -> R.drawable.ic_sport_outline; MOVIES -> R.drawable.ic_movie_outline
        SERIES -> R.drawable.ic_series_outline; RECORDINGS -> R.drawable.ic_dvr_outline; MYLIST -> R.drawable.ic_bookmark; SETTINGS -> R.drawable.ic_settings
        HISTORY -> R.drawable.ic_history; else -> R.drawable.ic_bell
    }

    /** the icon of the section shown: filled where there is one */
    fun iconOn(id: Int) = when (id) {
        TV -> R.drawable.ic_tv_fill; MOVIES -> R.drawable.ic_movie; SERIES -> R.drawable.ic_series; RECORDINGS -> R.drawable.ic_dvr; else -> icon(id)
    }

    /** The screen of a section (TV: none, it is the home screen under the others). */
    fun screen(act: MainActivity, id: Int): Screen? = when (id) {
        SEARCH -> SearchScreen(act)
        SPORT -> SportScreen(act)
        MOVIES -> VodScreen(act, Vod.MOVIE)
        SERIES -> VodScreen(act, Vod.SERIES)
        RECORDINGS -> RecordingsScreen(act)
        MYLIST -> MyListScreen(act)
        SETTINGS -> MobileSettingsScreen(act)
        HISTORY -> MobileHistoryScreen(act)
        REMINDERS -> MobileMyListScreen(act, MobileMyListScreen.REMINDERS)
        else -> null
    }
}

/**
 * The navigation of the touch interface: a bottom bar on phones held upright (Search, TV, Sport, Movies, Series and
 * More for the rest), a rail on the left on tablets and phones held sideways (every section; labels on tablets).
 */
@SuppressLint("ViewConstructor")
class MobileNav(private val act: MainActivity) {
    val bar = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private val railItems = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
    val rail = ScrollView(act).apply { isVerticalScrollBarEnabled = false; isFillViewport = true; addView(railItems) }
    private var selected = Section.TV
    private val barItems = HashMap<Int, View>()
    private val railViews = HashMap<Int, View>()

    private val barSections = listOf(Section.SEARCH, Section.TV, Section.SPORT, Section.MOVIES, Section.SERIES)
    private val moreBar = listOf(Section.RECORDINGS, Section.MYLIST, Section.HISTORY, Section.REMINDERS, Section.SETTINGS)
    /** the rail of a phone held sideways is short: Recordings and My list go to More there (tablets show them) */
    private val railSections get() = if (act.isTablet) listOf(Section.SEARCH, Section.TV, Section.SPORT, Section.MOVIES, Section.SERIES, Section.RECORDINGS, Section.MYLIST) else barSections
    private val moreRail get() = if (act.isTablet) listOf(Section.HISTORY, Section.REMINDERS) else listOf(Section.RECORDINGS, Section.MYLIST, Section.HISTORY, Section.REMINDERS)
    private val MORE = 100

    fun build() {
        bar.removeAllViews(); barItems.clear()
        bar.setBackgroundColor(M.SURFACE)
        for (s in barSections) bar.addView(item(s, Section.label(s), Section.icon(s), labels = true, rail = false).also { barItems[s] = it }, LinearLayout.LayoutParams(0, dp(72), 1f))
        bar.addView(item(MORE, R.string.m_more, R.drawable.ic_more_horiz, labels = true, rail = false).also { barItems[MORE] = it }, LinearLayout.LayoutParams(0, dp(72), 1f))

        railItems.removeAllViews(); railViews.clear()
        rail.setBackgroundColor(M.SURFACE)
        val labels = act.isTablet
        val h = dp(if (labels) 68 else 50)
        val w = dp(if (labels) 88 else 72)
        railItems.setPadding(0, dp(if (labels) 12 else 6), 0, dp(if (labels) 12 else 6))
        for (s in railSections) railItems.addView(item(s, Section.label(s), Section.icon(s), labels, rail = true).also { railViews[s] = it }, LinearLayout.LayoutParams(w, h))
        railItems.addView(item(MORE, R.string.m_more, R.drawable.ic_more_horiz, labels, rail = true).also { railViews[MORE] = it }, LinearLayout.LayoutParams(w, h))
        railItems.addView(View(act), LinearLayout.LayoutParams(1, 0, 1f))
        railItems.addView(item(Section.SETTINGS, Section.label(Section.SETTINGS), Section.icon(Section.SETTINGS), labels, rail = true).also { railViews[Section.SETTINGS] = it },
            LinearLayout.LayoutParams(w, h))
        select(selected)
    }

    /** An icon over its word; the pill of the section shown grows from the middle of the icon. */
    @SuppressLint("ViewConstructor")
    private inner class Item(id: Int, label: Int, private val icon: Int, private val iconOn: Int, labels: Boolean, rail: Boolean) : LinearLayout(act) {
        private val pill = GradientDrawable().apply { setColor(M.SEL); cornerRadius = dp(16).toFloat() }
        private val image = ImageView(act).apply { scaleType = ImageView.ScaleType.CENTER }
        private val word = if (labels) TextView(act) else null
        private var on = false
        private var anim: android.animation.ValueAnimator? = null
        private var size = 0f

        init {
            orientation = VERTICAL; gravity = Gravity.CENTER
            contentDescription = act.getString(label)
            tooltipText = act.getString(label)
            isClickable = true; isFocusable = true
            background = android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(0x22FFFFFF), null, null).apply { radius = dp(36) }
            setOnClickListener { Haptics.pick(this); pick(id) }
            addView(image, LayoutParams(dp(60), dp(32)))
            word?.let { w ->
                w.text = act.getString(label); w.style(if (rail) 11.5f else 12f, M.TEXT2); w.maxLines = 1; w.gravity = Gravity.CENTER
                w.ellipsize = android.text.TextUtils.TruncateAt.END
                addView(w, LayoutParams(-1, -2).apply { topMargin = dp(4); marginStart = dp(1); marginEnd = dp(1) })
            }
            show(false)
        }

        private fun grow(f: Float) {
            size = f
            val side = (dp(60) * (1 - f) / 2).toInt()
            image.background = if (f <= 0f) null else android.graphics.drawable.InsetDrawable(pill, side, 0, side, 0)
            image.setPadding(0, 0, 0, 0)
        }
        private fun show(yes: Boolean) {
            image.setImageDrawable(act.getDrawable(if (yes) iconOn else icon)?.mutate()?.apply { setTint(if (yes) M.ON_SEL else M.TEXT2) })
            word?.apply { setTextColor(if (yes) M.TEXT else M.TEXT2); typeface = M.medium }
        }

        fun select(yes: Boolean) {
            isSelected = yes
            if (yes == on) return
            on = yes
            show(yes)
            anim?.cancel()
            if (!isLaidOut || !Motion.on || !yes) { grow(if (yes) 1f else 0f); return }
            anim = android.animation.ValueAnimator.ofFloat(maxOf(size, 0.3f), 1f).apply {
                duration = Motion.MEDIUM; interpolator = Motion.enter
                addUpdateListener { grow(it.animatedValue as Float) }
                start()
            }
        }
    }

    private fun item(id: Int, label: Int, icon: Int, labels: Boolean, rail: Boolean): View =
        Item(id, label, icon, if (id == MORE) icon else Section.iconOn(id), labels, rail)

    private fun pick(id: Int) {
        if (id == MORE) { more(); return }
        act.openSection(id)
    }

    /** "More": the sections that do not fit, as a sheet. */
    private fun more() {
        val l = if (act.railNav) moreRail else moreBar
        val tiles = l.map { s -> Triple(act.getString(Section.label(s)), Section.icon(s)) { act.openSection(s) } } +
            Triple(act.getString(R.string.remote_title), R.drawable.ic_remote) { act.openRemote() } +
            Triple(act.getString(R.string.watch_device), R.drawable.ic_cast) { act.watchFromDevice() }
        lateinit var panel: SidePanel
        val grid = TileGrid(act, tiles.map { it.first to it.second }, l.indexOf(selected)) { i -> panel.close(); tiles[i].third() }
        panel = SidePanel(act, act.getString(R.string.m_more), emptyList(), topView = grid)
        panel.show()
    }

    /** The section shown as current ([Section.NONE] for none). */
    fun select(id: Int) {
        selected = id
        fun paint(v: View, on: Boolean) = (v as Item).select(on)
        val inMoreBar = id in moreBar
        val inMoreRail = id in moreRail
        for ((s, v) in barItems) paint(v, s == id || s == MORE && inMoreBar)
        for ((s, v) in railViews) paint(v, s == id || s == MORE && inMoreRail)
    }

    private var shown = false
    /** the keyboard is up: the bottom bar leaves it its room */
    var typing = false
        set(v) { if (field != v) { field = v; show(shown) } }

    /** Shows the bar or the rail as the device is held; [on] false hides both (pages without navigation). */
    fun show(on: Boolean) {
        shown = on
        bar.visible(on && !act.railNav && !typing)
        rail.visible(on && act.railNav)
    }
}

/** The entries of a menu as tiles, two or three in a row: a large pictogram and its word. The one in use is filled. */
@SuppressLint("ViewConstructor")
class TileGrid(private val act: MainActivity, items: List<Pair<String, Int>>, selected: Int, pick: (Int) -> Unit) : LinearLayout(act) {
    init {
        orientation = VERTICAL
        val cols = if (act.isPhone && act.landscape) 2 else 3
        for (r in items.indices step cols) {
            val line = LinearLayout(act).apply { orientation = HORIZONTAL }
            for (i in r until r + cols) line.addView(items.getOrNull(i)?.let { (label, icon) -> tile(label, icon, i == selected) { pick(i) } } ?: View(act),
                LayoutParams(0, dp(H), 1f).apply { val m = dp(4); setMargins(m, m, m, m) })
            addView(line, LayoutParams(-1, -2))
        }
        // its height before it is laid out, for the sheet that goes round it
        minimumHeight = (items.size + cols - 1) / cols * dp(H + 8)
    }

    private fun tile(label: String, icon: Int, on: Boolean, go: () -> Unit) = LinearLayout(act).apply {
        orientation = VERTICAL; gravity = Gravity.CENTER
        background = M.ripple(M.round(if (on) M.SEL else M.RAISED, 20f), 20f)
        isClickable = true; isFocusable = true; isSelected = on
        contentDescription = label
        setPadding(dp(6), dp(8), dp(6), dp(8))
        setOnClickListener { Haptics.tap(this); go() }
        addView(ImageView(act).apply { setImageDrawable(act.getDrawable(icon)?.mutate()?.apply { setTint(if (on) M.ON_SEL else M.PRIMARY) }) }, LayoutParams(dp(26), dp(26)))
        addView(act.text(label, 13f, if (on) M.ON_SEL else M.TEXT, lines = 2).apply { gravity = Gravity.CENTER; typeface = M.medium }, LayoutParams(-1, -2).apply { topMargin = dp(8) })
    }

    private companion object { const val H = 96 }
}
