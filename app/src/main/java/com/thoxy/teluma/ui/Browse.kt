package com.thoxy.teluma.ui

import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.RectF
import android.graphics.Typeface
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Vod
import com.thoxy.teluma.util.DrawnView
import com.thoxy.teluma.util.density
import com.thoxy.teluma.util.drawIcon
import com.thoxy.teluma.util.fill
import com.thoxy.teluma.util.place
import com.thoxy.teluma.util.round
import com.thoxy.teluma.util.style
import com.thoxy.teluma.util.textAt
import com.thoxy.teluma.util.tp

/**
 * Colours and unit of the sections of the main menu (movies, series, recordings, My list, search),
 * measured on the reference app at 1920x1080, density 2.
 */
object Tm {
    val BG get() = com.thoxy.teluma.util.T.SURFACE_DARK
    val RAIL get() = com.thoxy.teluma.util.T.SURFACE
    const val FOCUS = 0xFFDEE0E2.toInt()
    val CARD get() = com.thoxy.teluma.util.T.SURFACE
    const val BUTTON = 0xFF272A2D.toInt()
    const val BADGE = 0xFF2196F3.toInt()
    const val WHITE = 0xFFFFFFFF.toInt()
    const val BLACK = 0xFF000000.toInt()
    const val GREY = 0xFFA7A8A9.toInt()
    const val LABEL = 0xFF6C6E70.toInt()
    const val DIM = 0xFF717375.toInt()
    const val FAINT = 0xFF4E5053.toInt()
    const val ICON = 0xFFA4A7A8.toInt()
    const val RAIL_ICON = 0xFF656769.toInt()
}

/** Pixels of the reference screen (1920x1080 at density 2) to pixels of this one. */
fun rp(v: Int): Int = (v * density / 2f + 0.5f).toInt()
fun rpf(v: Float): Float = v * density / 2f

/** Where a child sits in a FrameLayout, in reference pixels (-1 / -2 as usual for the sizes). */
fun at(x: Int, y: Int, w: Int = -2, h: Int = -2, gravity: Int = Gravity.TOP or Gravity.START) =
    FrameLayout.LayoutParams(if (w < 0) w else rp(w), if (h < 0) h else rp(h), gravity).apply {
        if (gravity and Gravity.END == Gravity.END) marginEnd = rp(x) else marginStart = rp(x)
        topMargin = rp(y)
    }

/**
 * Confirmation as the reference shows it: a 528 dp card #232629 in the middle of the dimmed screen, title, grey
 * message, the two answers at the bottom right. No answer has the focus at first: the first arrow or OK only puts it on
 * the harmless one (reference). Back answers no.
 */
fun MainActivity.confirm2(title: String, message: String?, yes: String, no: String, onNo: (() -> Unit)? = null, /** TV: [yes] has the focus at once */ ready: Boolean = false, ok: () -> Unit): android.app.Dialog {
    if (!isTv) return touchDialog(title, message, yes, no, { onNo?.invoke() }, ok).apply { setOnCancelListener { onNo?.invoke() } }
    val d = android.app.Dialog(this, android.R.style.Theme_Translucent_NoTitleBar)
    val card = android.widget.LinearLayout(this).apply {
        orientation = android.widget.LinearLayout.VERTICAL
        background = android.graphics.drawable.GradientDrawable().apply { setColor(com.thoxy.teluma.util.T.FLOAT); cornerRadius = rpf(24f) }
        setPaddingRelative(rp(48), rp(36), rp(24), rp(25))
    }
    // an empty title: the reference's message-only dialog (grey text at the top, no title line)
    if (title.isNotEmpty()) card.addView(TextView(this).apply { text = title; style(20f, Tm.WHITE); typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) })
    if (!message.isNullOrBlank()) card.addView(TextView(this).apply {
        text = message; style(16f, if (title.isEmpty()) 0xFFADAEAF.toInt() else 0xFFC8C9CA.toInt()); includeFontPadding = false
        if (android.os.Build.VERSION.SDK_INT >= 28) lineHeight = rp(38)
    }, android.widget.LinearLayout.LayoutParams(-1, -2).apply { topMargin = rp(if (title.isEmpty()) 10 else 44); marginEnd = rp(24) })
    val row = android.widget.LinearLayout(this).apply { gravity = Gravity.END }
    fun button(label: String, click: () -> Unit) = TextView(this).apply {
        text = label; style(14f, Tm.WHITE); gravity = Gravity.CENTER; maxLines = 1
        setPadding(rp(32), 0, rp(32), 0)
        isFocusable = true; isFocusableInTouchMode = true; defaultFocusHighlightEnabled = false
        // focused: a light pill with black text (reference)
        val pill = android.graphics.drawable.GradientDrawable().apply { setColor(0xFFE0E2E4.toInt()); cornerRadius = rpf(16f) }
        setOnFocusChangeListener { _, f -> background = if (f) pill else null; setTextColor(if (f) Tm.BLACK else Tm.WHITE) }
        setOnClickListener { d.dismiss(); click() }
    }
    val cancel = button(no) { onNo?.invoke() }
    d.setOnCancelListener { onNo?.invoke() }
    row.addView(cancel, android.widget.LinearLayout.LayoutParams(-2, dialogButtonH(rp(72))))
    val accept = button(yes, ok)
    row.addView(accept, android.widget.LinearLayout.LayoutParams(-2, dialogButtonH(rp(72))))
    card.addView(row, android.widget.LinearLayout.LayoutParams(-1, -2).apply { topMargin = rp(8) })
    val root = FrameLayout(this).apply { setBackgroundColor(0x99000000.toInt()) }
    root.addView(card, FrameLayout.LayoutParams(dialogW(rp(1056)), -2, Gravity.CENTER))
    d.setContentView(root)
    // the dialog must not bring the system bars back over a TV screen
    d.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
    d.window?.setLayout(-1, -1)
    d.show()
    if (isTv && android.os.Build.VERSION.SDK_INT >= 30) d.window?.insetsController?.let {
        it.hide(android.view.WindowInsets.Type.systemBars()); it.systemBarsBehavior = android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }
    if (ready) { accept.requestFocus(); return d }
    // the row of answers holds the focus until the first key, which gives it to the harmless answer
    row.isFocusable = true; row.isFocusableInTouchMode = true; row.defaultFocusHighlightEnabled = false
    row.setOnKeyListener { _, k, e ->
        when (k) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) { row.isFocusable = false; cancel.requestFocus() }
                true
            }
            else -> false
        }
    }
    row.requestFocus()
    return d
}

/** Row of a settings panel that shows its value and opens the list of choices. */
fun <V> choiceItem(act: MainActivity, label: String, values: List<V>, current: V, name: (V) -> String, set: (V) -> Unit) =
    MenuItem(label, name(current), keepOpen = true) {
        SidePanel(act, label, values.map { v -> MenuItem(name(v), checked = v == current) { set(v) } }).show()
    }

/** Round 40 dp button with an icon (settings wheel, search, sorting, bin): light disc with a black icon when focused. */
@SuppressLint("ViewConstructor")
class IconButton(private val act: MainActivity, icon: Int, private val scale: Float = 0.6f, /** disc behind the icon off the focus; 0 = none */ private val rest: Int = 0,
                 private val click: () -> Unit) : DrawnView(act) {
    private var d = act.getDrawable(icon)!!.mutate()
    fun setIcon(icon: Int) { d = act.getDrawable(icon)!!.mutate(); describe(icon); invalidate() }
    /** the words of the icon, for a screen reader */
    private fun describe(icon: Int) {
        contentDescription = when (icon) {
            R.drawable.ic_search -> act.getString(R.string.search)
            R.drawable.ic_sort -> act.getString(R.string.v_sort)
            R.drawable.ic_filter_alt -> act.getString(R.string.v_filter)
            R.drawable.ic_delete -> act.getString(R.string.delete)
            R.drawable.ic_settings -> act.getString(R.string.settings)
            else -> null
        }
    }
    private val disc = fill(Tm.FOCUS)
    private val restDisc = fill(rest)
    var tint = Tm.ICON
        set(v) { field = v; invalidate() }
    /** Return true when the key is handled (the focus went somewhere); unhandled keys do nothing. */
    var onDir: ((Int) -> Unit)? = null

    init { isFocusable = true; defaultFocusHighlightEnabled = false; describe(icon); setOnClickListener { click() } }

    override fun onDraw(c: Canvas) {
        val f = isFocused
        if (f || rest != 0) c.drawCircle(width / 2f, height / 2f, width / 2f, if (f) disc else restDisc)
        // a 24 dp icon in the 40 dp disc (measured on the reference: bin 28 x 36 px, search 34 px)
        val s = width * scale
        c.drawIcon(d, (width - s) / 2f, (height - s) / 2f, s, if (f) Tm.BLACK else tint)
    }

    override fun onFocusChanged(gain: Boolean, direction: Int, r: android.graphics.Rect?) { super.onFocusChanged(gain, direction, r); invalidate() }

    override fun onKeyDown(k: Int, e: KeyEvent): Boolean = when (k) {
        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> { onDir?.invoke(k); true }
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> { if (e.repeatCount == 0) click(); true }
        else -> super.onKeyDown(k, e)
    }
}

/** Title of a section at the top right: one 38 dp line of light text ending 88 dp from the right edge. */
fun sectionTitle(act: MainActivity) = TextView(act).apply {
    style(28f, Tm.WHITE); typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
    maxLines = 1; gravity = Gravity.END
}

/** the disc behind a round button while it does not have the focus (the reference 6.0) */
const val REST_DISC = 0x14FFFFFF

/** An empty section, as the reference 6.0: a large icon over what is missing. */
@SuppressLint("ViewConstructor")
class EmptyView(private val act: MainActivity, icon: Int) : TextView(act) {
    init {
        style(18f, Tm.WHITE); maxLines = 2; gravity = Gravity.CENTER; visibility = View.GONE
        compoundDrawablePadding = rp(28); setPadding(rp(56), 0, rp(56), 0)
        icon(icon)
    }

    fun icon(id: Int) {
        val d = act.getDrawable(id)?.mutate() ?: return
        d.setTint(Tm.GREY); d.setBounds(0, 0, rp(128), rp(128))
        setCompoundDrawables(null, d, null, null)
    }

    companion object { fun place() = at(0, 400, -1, -2) }
}

/** Grey sentence of an empty section (18 dp). */
fun emptyText(act: MainActivity) = TextView(act).apply { style(16f, Tm.GREY); maxLines = 1; gravity = Gravity.CENTER; visibility = View.GONE }

/**
 * The open main menu, measured on the reference 6.0: a card 240 dp wide, 16 dp from the start of the screen and in the
 * middle of its height, corners 12 dp; the logo in 64 dp, then the entries, 40 dp high and 4 dp apart (dp everywhere).
 */
object MenuCard {
    const val W = 240
    const val M = 16
    const val PAD = 8
    const val HEAD = 64
    const val ROW = 40
    const val GAP = 4
    /** from the start of the screen to the icons (20 dp) and to the labels */
    const val ICON = 36f
    const val LABEL = 68f

    private fun dp(v: Int) = com.thoxy.teluma.util.dp(v)
    fun height(n: Int) = dp(HEAD + n * (ROW + GAP) - GAP + PAD)
    fun top(h: Int, n: Int) = ((h - height(n)) / 2).coerceAtLeast(0)

    fun draw(c: Canvas, w: Int, h: Int, n: Int, p: android.graphics.Paint) {
        val t = top(h, n).toFloat()
        c.round(dp(M).toFloat(), t, (w - dp(M)).toFloat(), t + height(n), dp(1) * com.thoxy.teluma.util.T.R_FLOAT, p)
    }

    /** background of the menu: [closed] over the whole strip, or the card for [entries] of them once it is open (0 = closed) */
    class Back(closed: Int, private val entries: () -> Int) : android.graphics.drawable.Drawable() {
        private val strip = fill(closed)
        private val card = fill(com.thoxy.teluma.util.T.FLOAT)
        override fun draw(c: Canvas) {
            val n = entries()
            if (n == 0) c.drawRect(bounds, strip) else draw(c, bounds.width(), bounds.height(), n, card)
        }
        override fun setAlpha(a: Int) {}
        override fun setColorFilter(f: android.graphics.ColorFilter?) {}
        @Deprecated("Deprecated in Java") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
    }
}

/**
 * Main menu: a strip of icons next to the categories of a section, the entries with their names once it has the focus.
 * Up / Down move without wrapping, OK opens, Right goes back to the section, Back leaves the app.
 */
@SuppressLint("ViewConstructor")
class MenuRail(private val act: MainActivity, private val current: Int) : DrawnView(act) {
    /** the sections shown, in order (Sport may be left out, see SportPrefs.hidden) */
    private val order = ORDER.filter { it != SPORT || !com.thoxy.teluma.feature.SportPrefs.hidden }
    private val currentIdx = order.indexOf(current)
    var expanded = false
        set(v) { if (v && !field) motion.play(); field = v; if (v) focusIdx = currentIdx; invalidate() }
    var onClose: (() -> Unit)? = null
    private var focusIdx = currentIdx
    private val icons = order.map { act.getDrawable(ICONS[it])!!.mutate() }
    private val bg = fill(Tm.BG)
    private val card = fill(com.thoxy.teluma.util.T.FLOAT)
    private val pill = fill(0xFFE0E2E4.toInt())
    private val currentPill = fill(0x16FFFFFF)
    private val t = tp(16f, Tm.WHITE)
    private val tF = tp(16f, Tm.BLACK)
    private val logo = LogoTile(act)
    /** the logo lights up each time the menu comes on screen and each time it opens (its name shows) */
    private val motion = LogoAnim(this)

    init { isFocusable = true; defaultFocusHighlightEnabled = false }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible) motion.play() else motion.stop()
    }

    /** the entries under the logo, the whole in the middle of the screen, open or closed ([MenuCard]) */
    private fun top(i: Int): Int = MenuCard.top(height, order.size) + rp(2 * (MenuCard.HEAD + i * (MenuCard.ROW + MenuCard.GAP)))

    override fun onDraw(c: Canvas) {
        // same heading as the main menu of the TV guide: the app icon on the axis of the entries' icons, the name with their labels
        val ly = MenuCard.top(height, order.size) + rpf(68f)
        if (expanded) {
            MenuCard.draw(c, width, height, order.size, card)
            logo.draw(c, rpf(2 * MenuCard.ICON + 20f), ly, rpf(64f), rpf(2 * MenuCard.LABEL), width - rpf(2 * MenuCard.LABEL + 64f), motion)
        } else {
            c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bg)
            logo.draw(c, rpf(56f), ly, rpf(64f), motion = motion)
        }
        val l = rpf(2f * (MenuCard.M + MenuCard.PAD)); val rad = rpf(2 * com.thoxy.teluma.util.T.R_ROW)
        for (i in order.indices) {
            val y = top(i).toFloat()
            val f = expanded && isFocused && i == focusIdx
            if (f) c.round(l, y, width - l, y + rpf(80f), rad, pill)
            // the open menu marks the current section with a faint pill while the focus is elsewhere (the reference)
            else if (expanded && i == currentIdx) c.round(l, y, width - l, y + rpf(80f), rad, currentPill)
            c.drawIcon(icons[i], rpf(if (expanded) 2 * MenuCard.ICON else 36f), y + rpf(20f), rpf(40f),
                if (f) Tm.BLACK else if (expanded || i == currentIdx) Tm.WHITE else 0xFF76787A.toInt())
            if (expanded) c.textAt(act.getString(LABELS[order[i]]), rpf(2 * MenuCard.LABEL), y + rpf(40f), if (f) tF else t, width - l - rpf(2 * MenuCard.LABEL + 16f))
        }
        nodes.drawn()
    }

    private val nodes = DrawnNodes(this, object : DrawnItems {
        override fun ids() = order.indices.toList()
        override fun box(id: Int, out: RectF): Boolean {
            if (id !in order.indices) return false
            val y = top(id).toFloat()
            out.set(0f, y, width.toFloat(), y + rpf(80f))
            return true
        }
        override fun label(id: Int) = order.getOrNull(id)?.let { act.getString(LABELS[it]) } ?: ""
        override val current get() = focusIdx
        override fun click(id: Int, long: Boolean) = pick(id)
    })

    /** OK on entry [i]: its section, or back to the one it is already */
    private fun pick(i: Int) { if (i == currentIdx) onClose?.invoke() else open(act, order[i]) }

    override fun onFocusChanged(gain: Boolean, direction: Int, r: android.graphics.Rect?) { super.onFocusChanged(gain, direction, r); invalidate() }

    override fun onKeyDown(k: Int, e: KeyEvent): Boolean {
        when (k) {
            KeyEvent.KEYCODE_DPAD_UP -> { if (focusIdx > 0) { focusIdx--; invalidate() }; return true }
            KeyEvent.KEYCODE_DPAD_DOWN -> { if (focusIdx < order.size - 1) { focusIdx++; invalidate() }; return true }
            KeyEvent.KEYCODE_DPAD_LEFT -> return true
            KeyEvent.KEYCODE_DPAD_RIGHT -> { onClose?.invoke(); return true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (e.repeatCount == 0) pick(focusIdx)
                return true
            }
        }
        return super.onKeyDown(k, e)
    }

    companion object {
        const val SEARCH = 0
        const val TV = 1
        const val MOVIES = 2
        const val SERIES = 3
        const val RECORDINGS = 4
        const val MYLIST = 5
        const val SETTINGS = 6
        const val SPORT = 7
        /** the entries from the top: Search, TV, Sport, Movies, Series, Recordings, My list, Settings */
        private val ORDER = intArrayOf(SEARCH, TV, SPORT, MOVIES, SERIES, RECORDINGS, MYLIST, SETTINGS)
        // by section id
        private val LABELS = intArrayOf(R.string.g_search, R.string.tv, R.string.movies, R.string.series, R.string.recordings, R.string.mylist, R.string.settings, R.string.sport)
        private val ICONS = intArrayOf(R.drawable.ic_search, R.drawable.ic_tv, R.drawable.ic_movie_outline, R.drawable.ic_series_outline, R.drawable.ic_dvr_outline, R.drawable.ic_bookmark, R.drawable.ic_settings, R.drawable.ic_sport_outline)

        fun open(act: MainActivity, section: Int) {
            when (section) {
                SEARCH -> act.replace(SearchScreen(act))
                SPORT -> act.replace(SportScreen(act))
                TV -> { act.popToRoot(); (act.top as? GuideScreen)?.showGroups() }
                MOVIES -> act.replace(VodScreen(act, Vod.MOVIE))
                SERIES -> act.replace(VodScreen(act, Vod.SERIES))
                RECORDINGS -> act.replace(RecordingsScreen(act))
                MYLIST -> act.replace(MyListScreen(act))
                SETTINGS -> SettingsMenu(act).open()
            }
        }
    }
}

/**
 * A section of the main menu, laid out like the reference: the strip of the main menu (56 dp), the categories of the
 * section (252 dp, the focused row never moves) and the content, which is as wide as the screen and starts 308 dp from
 * the left while the categories show. Right or OK on a category gives the whole screen to the content. The open main
 * menu is a card over the section, which stays where it is under a shade.
 * Back: content -> categories -> main menu -> out of the app.
 */
abstract class BrowseScreen(act: MainActivity, section: Int) : Screen(act) {
    /** content, as wide as the screen */
    protected val pane = FrameLayout(act)
    protected val cats = ListPane(act)
    private val rail = MenuRail(act, section)
    private val shade = View(act).apply { setBackgroundColor(0x99000000.toInt()); visibility = View.GONE }
    protected var state = CATS
        private set
    /** distance of a category name from the left of its row (reference px) */
    protected open val catInset = 24
    /**
     * The content is only as wide as what the categories leave it: what stands at its right (title, buttons) or in its
     * middle is then whole on the screen. A wall of posters keeps the width of the screen, its posters run out of it.
     */
    protected open val fits get() = false
    protected fun relayout() = layout.requestLayout()
    protected var catLabels: List<String> = emptyList()
        set(v) { field = v; cats.count = v.size }

    @SuppressLint("ViewConstructor")
    private val layout = object : ViewGroup(act) {
        override fun onMeasure(ws: Int, hs: Int) {
            val w = MeasureSpec.getSize(ws); val h = MeasureSpec.getSize(hs)
            setMeasuredDimension(w, h)
            fun ex(v: Int) = MeasureSpec.makeMeasureSpec(v, MeasureSpec.EXACTLY)
            pane.measure(ex(if (fits && state != CONTENT) w - rp(112 + 504) else w), ex(h)); cats.measure(ex(rp(504)), ex(h))
            rail.measure(ex(rp(if (state == MENU) 2 * (MenuCard.W + 2 * MenuCard.M) else 112)), ex(h)); shade.measure(ex(w), ex(h))
        }
        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val w = r - l; val h = b - t
            val rw = rp(112)
            val shift = if (state == CONTENT) 0 else rw + rp(504)
            pane.place(w, shift, 0, shift + pane.measuredWidth, h)
            cats.place(w, rw, 0, rw + rp(504), h)
            shade.place(w, 0, 0, w, h)
            rail.place(w, 0, 0, rail.measuredWidth, h)
        }
    }
    override val view: View get() = layout

    init {
        layout.setBackgroundColor(Tm.BG)
        layout.clipChildren = true
        layout.addView(pane); layout.addView(cats); layout.addView(shade); layout.addView(rail)
        val tC = tp(16f, Tm.WHITE); val tCF = tp(16f, Tm.BLACK)
        cats.rowH = rp(77); cats.gap = 0; cats.padH = rp(32); cats.padV = 0; cats.radius = rpf(12f)
        cats.anchor = rp(502); cats.wrap = true; cats.pageKeys = false
        cats.focusPillColor = Tm.FOCUS; cats.checkedPillColor = Tm.BUTTON; cats.showFocusAlways = true
        cats.binder = { c: Canvas, i: Int, r: RectF, f: Boolean ->
            c.textAt(catLabels.getOrNull(i), r.left + rpf(catInset.toFloat()), r.centerY(), if (f) tCF else tC, r.width() - rpf(catInset + 16f))
        }
        cats.onLeft = { setState(MENU); true }
        cats.onRight = { setState(CONTENT); true }
        cats.onClick = { setState(CONTENT) }
        rail.onClose = { setState(CATS) }
        rail.isFocusable = false
    }

    protected fun setState(s: Int) {
        state = s
        rail.expanded = s == MENU
        rail.isFocusable = s == MENU
        cats.isFocusable = s == CATS
        val side = if (s == CONTENT) View.GONE else View.VISIBLE
        cats.visibility = side; rail.visibility = side
        shade.visibility = if (s == MENU) View.VISIBLE else View.GONE
        layout.requestLayout()
        onState()
        focusNow()
    }

    private fun focusNow() {
        when (state) { MENU -> rail.requestFocus(); CATS -> cats.requestFocus(); else -> focusContent() }
    }

    /** The content has the whole screen: give the focus to what had it last. */
    protected abstract fun focusContent()
    protected open fun onState() {}

    override fun onShow() { focusNow() }

    override fun onBack(): Boolean {
        when (state) { CONTENT -> setState(CATS); CATS -> setState(MENU); else -> act.leave() }
        return true
    }

    companion object {
        const val CONTENT = 0
        const val CATS = 1
        const val MENU = 2
    }
}
