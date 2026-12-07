package com.thoxy.teluma.ui

import android.annotation.SuppressLint
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.HapticFeedbackConstants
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
        for (s in barSections) bar.addView(item(s, Section.label(s), Section.icon(s), labels = true, rail = false).also { barItems[s] = it }, LinearLayout.LayoutParams(0, dp(68), 1f))
        bar.addView(item(MORE, R.string.m_more, R.drawable.ic_more_horiz, labels = true, rail = false).also { barItems[MORE] = it }, LinearLayout.LayoutParams(0, dp(68), 1f))

        railItems.removeAllViews(); railViews.clear()
        rail.setBackgroundColor(M.SURFACE)
        val labels = act.isTablet
        val h = dp(if (labels) 68 else 52)
        val w = dp(if (labels) 84 else 64)
        railItems.setPadding(0, dp(8), 0, dp(8))
        for (s in railSections) railItems.addView(item(s, Section.label(s), Section.icon(s), labels, rail = true).also { railViews[s] = it }, LinearLayout.LayoutParams(w, h))
        railItems.addView(item(MORE, R.string.m_more, R.drawable.ic_more_horiz, labels, rail = true).also { railViews[MORE] = it }, LinearLayout.LayoutParams(w, h))
        railItems.addView(View(act), LinearLayout.LayoutParams(1, 0, 1f))
        railItems.addView(item(Section.SETTINGS, Section.label(Section.SETTINGS), Section.icon(Section.SETTINGS), labels, rail = true).also { railViews[Section.SETTINGS] = it },
            LinearLayout.LayoutParams(w, h))
        select(selected)
    }

    private fun item(id: Int, label: Int, icon: Int, labels: Boolean, rail: Boolean): View {
        val box = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            contentDescription = act.getString(label)
            tooltipText = act.getString(label)
            isClickable = true; isFocusable = true
            background = android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(0x22FFFFFF), null, null)
            setOnClickListener { performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); pick(id) }
        }
        val ic = ImageView(act).apply {
            setImageDrawable(act.getDrawable(icon)?.mutate())
            scaleType = ImageView.ScaleType.CENTER
            tag = "icon"
        }
        box.addView(ic, LinearLayout.LayoutParams(dp(56), dp(32)))
        if (labels) box.addView(TextView(act).apply {
            text = act.getString(label); style(if (rail) 11f else 11.5f, M.TEXT2); maxLines = 1; gravity = Gravity.CENTER
            ellipsize = android.text.TextUtils.TruncateAt.END; tag = "label"
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4); marginStart = dp(2); marginEnd = dp(2) })
        return box
    }

    private fun pick(id: Int) {
        if (id == MORE) { more(); return }
        act.openSection(id)
    }

    /** "More": the sections that do not fit, as a sheet. */
    private fun more() {
        val l = if (act.railNav) moreRail else moreBar
        SidePanel(act, act.getString(R.string.m_more), l.map { s ->
            MenuItem(act.getString(Section.label(s)), icon = Section.icon(s), checked = null) { act.openSection(s) }
        } + MenuItem(act.getString(R.string.remote_title), icon = R.drawable.ic_remote, checked = null) { act.openRemote() } +
            MenuItem(act.getString(R.string.watch_device), icon = R.drawable.ic_cast, checked = null) { act.watchFromDevice() }).show()
    }

    /** The section shown as current ([Section.NONE] for none). */
    fun select(id: Int) {
        selected = id
        fun paint(v: View?, on: Boolean) {
            v ?: return
            val ic = v.findViewWithTag<ImageView>("icon")
            ic.background = if (on) GradientDrawable().apply { setColor(M.SEL); cornerRadius = dp(16).toFloat() } else null
            ic.drawable?.setTint(if (on) M.ON_SEL else M.TEXT2)
            v.findViewWithTag<TextView>("label")?.apply { setTextColor(if (on) M.TEXT else M.TEXT2); typeface = if (on) M.medium else android.graphics.Typeface.DEFAULT }
            v.isSelected = on
        }
        val inMoreBar = id in moreBar
        val inMoreRail = id in moreRail
        for ((s, v) in barItems) paint(v, s == id || s == MORE && inMoreBar)
        for ((s, v) in railViews) paint(v, s == id || s == MORE && inMoreRail)
    }

    /** Shows the bar or the rail as the device is held; [on] false hides both (pages without navigation). */
    fun show(on: Boolean) {
        bar.visible(on && !act.railNav)
        rail.visible(on && act.railNav)
    }
}
