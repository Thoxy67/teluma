package com.thoxy.teluma.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.text.StaticLayout
import android.text.TextPaint
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.OverScroller
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Epg
import com.thoxy.teluma.data.Program
import com.thoxy.teluma.feature.SportScores
import com.thoxy.teluma.util.DrawnView
import com.thoxy.teluma.util.Rtl
import com.thoxy.teluma.util.T
import com.thoxy.teluma.util.Time
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.dpf
import com.thoxy.teluma.util.drawIcon
import com.thoxy.teluma.util.drawUpright
import com.thoxy.teluma.util.fill
import com.thoxy.teluma.util.line
import com.thoxy.teluma.util.picture
import com.thoxy.teluma.util.round
import com.thoxy.teluma.util.tp
import com.thoxy.teluma.util.upright

/**
 * The TV guide: channel column on the left, programmes on a time line, all drawn in one view.
 * Positions, sizes and colours are those measured on the reference guide at 1920x1080 (1 dp = 2 px):
 * rows 39 dp, channel column 270 dp, half an hour = 160 dp, the focused row is the fourth one once the list scrolls.
 */
class EpgGrid(ctx: Context) : DrawnView(ctx) {
    var channels: List<Channel> = emptyList()
        set(v) { field = v; focusRow = focusRow.coerceIn(0, (v.size - 1).coerceAtLeast(0)); scrollToFocus(); invalidate(); notifyFocus() }

    var onFocus: ((Channel?, Program?) -> Unit)? = null
    var onClick: ((Channel, Program?) -> Unit)? = null
    var onLongClick: ((Channel, Program?) -> Unit)? = null
    var onLeftEdge: (() -> Boolean)? = null
    /** Channel whose stream is playing (marked in the channel column). */
    var playing: Channel? = null
        set(v) { field = v; invalidate() }
    /** False while the groups column or the main menu has the keys: the row stays marked, no cell is focused. */
    var focusShown = true
        set(v) { if (field != v) { field = v; invalidate() } }
    /** A card is open over the guide: it is dimmed; with [spotlightRow] (popup menu) the focused row stays lit. */
    var spotlight = false
        set(v) { if (field != v) { field = v; invalidate() } }
    var spotlightRow = false
        set(v) { if (field != v) { field = v; invalidate() } }
    /** Colour of the frame around the focused row (popup menu, reorder mode); 0 = none. */
    var outline = 0
        set(v) { if (field != v) { field = v; invalidate() } }
    /** Manager modes: the state icon of each channel, drawn at the right of the channel column. */
    var marks: ((Channel) -> Drawable?)? = null
        set(v) { field = v; invalidate() }
    var markTint: ((Channel) -> Int)? = null

    /**
     * Laid over the playing video (Guide key of the player): see-through, 8 dp lower, and the focused row opens
     * (110 dp more) on the logo of its channel and the details of the programme under the focus.
     */
    var overlay = false
        set(v) { field = v; bg.color = if (v) 0xB80E1012.toInt() else BG; scrollToFocus(); invalidate() }
    var detailDesc: String? = null
        set(v) { field = v; descLayout = null; invalidate() }
    var detailGroup = ""
    private var descLayout: StaticLayout? = null
    private val extra get() = if (overlay) dp(110) else 0
    private val topPad get() = if (overlay) dp(8) else 0

    var focusRow = 0; private set
    private var focusTime = 0L
    private var viewStart = 0L
    private var rowScroll = 0f

    private val wide get() = width > dp(900)
    /**
     * Touch interface, a phone held upright: a narrow channel column (the logo, the number or a short name under it)
     * so that the time line keeps most of the width
     */
    var narrow = false
        set(v) { field = v; rescale(); invalidate() }
    /** Touch interface: the minutes the grid shows across its width (0: the reference's 160 dp per half hour) */
    var spanMinutes = 0
        set(v) { field = v; rescale(); invalidate() }
    /** touch interface: a tap on the channel column (null: as a tap on its programme on air) */
    var onChannelClick: ((Channel) -> Unit)? = null
    /** touch interface: the time the grid shows changed (dragged, flung, a day picked...); posted after the frame */
    var onView: (() -> Unit)? = null
    /** channel column; narrower windows (tablet layout) scale its content */
    private val chW get() = if (narrow) dp(NARROW_W) else if (wide) dp(270) else if (width > dp(600)) dp(220) else dp(150)
    private val k get() = chW / dpf(270f)
    /** the guide screen: 31 dp to the rows, rule 28 dp down; over the video: 30 dp, rule 27 dp (+ the 8 dp of [topPad]) */
    private val headerH get() = (if (overlay) dp(30) else dp(31)) + topPad
    /** room under the last channel once the list is scrolled to its end (8 dp on the reference guide) */
    private val endPad get() = if (overlay) 0 else dp(8)
    private val ruleY get() = (if (overlay) dpf(27f) else dpf(28f)) + topPad
    /** height of a channel row (touch interface: taller rows, 48 dp at least) */
    var step = dp(39)
        set(v) { field = v; clampRows(); invalidate() }
    /** touch interface: a tap on a programme opens it at once (TV: the first tap only moves the focus there) */
    var tapOpens = false
    /** half the gap between cells: 2 dp, a clear gutter around the rounded cells */
    private val inset = dpf(2f)
    private val gridLeft get() = chW
    private val gridW get() = (width - gridLeft).coerceAtLeast(1)
    /** 30 minutes = 160 dp, or [spanMinutes] across the width */
    private var msPerPx = 1_800_000f / dpf(160f)
    private fun rescale() {
        // Appearance > TV guide > visible time (TV)
        val m = if (spanMinutes > 0) spanMinutes else com.thoxy.teluma.App.prefs.i("guide_span", 0) * 60
        msPerPx = if (m > 0 && width > 0) m * 60_000f / gridW else 1_800_000f / dpf(160f)
    }
    private val span get() = (gridW * msPerPx).toLong()
    /** rows that fit entirely */
    private fun visibleRows() = ((height - headerH - extra) / step).coerceAtLeast(1)
    /** the focused row sits here once the list scrolls */
    private val pinRow get() = (visibleRows() / 2).coerceAtMost(3)

    private val bg = fill(BG)
    private val cellP = fill(0)
    private val line = fill(0xFF313336.toInt())
    /** the now line in the theme colour, strong enough to be found at a glance */
    private val nowP = fill(0)
    private val nowDot = fill(0)
    /** the progress of what is on, as a thin bar of the theme colour along the bottom of its cell */
    private val liveBar = fill(0)
    private val dim = fill(0x94000000.toInt())
    private val outlineP = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dpf(1f) }
    private val condensed = Typeface.create("sans-serif-condensed", Typeface.NORMAL)
    /** other rows: titles in light grey, "no information" darker (both measured on the reference) */
    private val tCell = tp(15f, 0xFFAAABAC.toInt()).apply { typeface = condensed }
    private val tCellNone = tp(15f, 0xFF717375.toInt()).apply { typeface = condensed }
    private val tCellRow = tp(15f, 0xFFFFFFFF.toInt()).apply { typeface = condensed }
    /** the score of a game on now, at the end of its cell */
    private val tScore = tp(13f, 0xFFFFFFFF.toInt()).apply { typeface = condensed }
    /** titles of programmes already over: dimmed, the guide reads from now on */
    private val tCellPast = tp(15f, 0xFF76787B.toInt()).apply { typeface = condensed }
    private val tCellRowPast = tp(15f, 0xFFB4B6B9.toInt()).apply { typeface = condensed }
    private val tCellF = tp(15f, T.onPill(0xFF000000.toInt())).apply { typeface = condensed }
    private val tNum = tp(15f, 0xFFFFFFFF.toInt())
    private val tNumA = tp(15f, ACCENT)
    private val tName = tp(14f, 0xFFFFFFFF.toInt(), true)
    private val tNameA = tp(14f, ACCENT, true)
    private val tDate = tp(16f, ACCENT_LIGHT).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
    private val tDateOverlay = tp(14f, ACCENT_LIGHT).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
    private val tTick = tp(14f, GREY)
    private val tEmpty = tp(16f, GREY)
    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val icCatchup = ctx.getDrawable(R.drawable.ic_history)
    private val icPlay = ctx.getDrawable(R.drawable.ic_play)
    private val dst = Rect()
    /** rounded cells (6 dp): the modern take on the reference's square blocks */
    private val radius = dpf(6f)
    private val noInfo = ctx.getString(R.string.g_no_info)
    private val emptyText = ctx.getString(R.string.g_no_channels)
    private val dateFormat = java.text.SimpleDateFormat("EEE d MMM", java.util.Locale.getDefault())

    companion object {
        val BG get() = T.SURFACE_DARK
        const val GREY = 0xFFA7A8A9.toInt()
        /** colour of the selected channel and of the date: the theme colour, the reference blues with the default theme */
        val ACCENT get() = T.ACCENT
        val ACCENT_LIGHT get() = T.ACCENT_LIGHT
        private const val HOUR = 3_600_000L
        /** how long Left or Right is held before the guide goes by days, and the time between two days (ms) */
        private const val DAY_HOLD = 1200L
        private const val DAY_EVERY = 500L
        const val OUTLINE_MENU = 0xFFDDDFE1.toInt()
        const val OUTLINE_IDLE = 0xFF8D8F92.toInt()
        /** width of the [narrow] channel column (dp) */
        const val NARROW_W = 76
    }

    // hidden (under the player, behind another screen) the grid skips the stream of loaded batches; it catches up
    // when it shows again (onVisibilityAggregated)
    private val epgListener: () -> Unit = { if (isShown) { invalidate(); notifyFocus() } }
    private val tickRunnable = object : Runnable {
        override fun run() { invalidate(); postDelayed(this, 30_000) }
    }

    init {
        isFocusable = true
        defaultFocusHighlightEnabled = false
        isClickable = true
        resetTime()
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); Epg.listeners += epgListener; postDelayed(tickRunnable, 30_000) }
    override fun onDetachedFromWindow() { super.onDetachedFromWindow(); Epg.listeners -= epgListener; removeCallbacks(tickRunnable); nameTicker.hide() }
    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        // what the guide loaded while the grid was hidden: drawn and told to the focus listener now
        if (isVisible) { invalidate(); notifyFocus() } else nameTicker.hide()
    }

    private fun floor30(t: Long) = GuideTime.floor30(t)
    private fun floorHour(t: Long) = GuideTime.floorHour(t)

    /** Back to the programme on air, the grid at now (Back key in the guide, "Return to current programmes"). Returns false if already there. */
    fun resetTime(): Boolean {
        val now = Time.now()
        val changed = !isOnLive(now)
        val (vs, ft) = GuideTime.live(now)
        viewStart = vs; focusTime = ft
        invalidate(); notifyFocus()
        return changed
    }

    /** The focus is on the airing programme of its row, the grid at now. */
    fun isOnLive(now: Long = Time.now()): Boolean {
        val c = channels.getOrNull(focusRow)
        return GuideTime.onLive({ t -> c?.let { Epg.of(it, t) } }, viewStart, focusTime, now)
    }

    /** [live]: a move of the user (digits), onto the channel's live programme as Up / Down do (see [moveRow]). */
    fun focusChannel(c: Channel?, live: Boolean = false) {
        val i = channels.indexOf(c ?: return)
        if (i >= 0) if (live) moveRow(i) else setRow(i)
    }

    fun focusedChannel(): Channel? = channels.getOrNull(focusRow)

    /** One page of channels up (-1) or down (+1): as many rows as fit, the focus stays on the fourth one. */
    fun page(dir: Int) = moveRow(focusRow + dir * visibleRows())

    /**
     * The user moves to another channel (Up / Down, pages, digits): the focus lands on its programme on air and the
     * grid goes back to now, wherever Right / Left had taken it (Teluma's choice), unless Appearance > TV guide >
     * "keep the time when changing channels" is on. Only the cursor changes: as cheap as before while Up / Down is held.
     */
    fun moveRow(r: Int) {
        if (channels.isEmpty()) return
        val (vs, ft) = GuideTime.afterRowChange(viewStart, focusTime, Time.now(), App.prefs.b("guide_keep_time", false))
        viewStart = vs; focusTime = ft
        setRow(r)
    }

    fun setRow(r: Int) {
        if (channels.isEmpty()) return
        focusRow = r.coerceIn(0, channels.size - 1)
        if (focusTime < viewStart) focusTime = viewStart
        scrollToFocus(animate = true); invalidate(); notifyFocus()
    }

    private var rowAnim: android.animation.ValueAnimator? = null

    /** [animate]: Appearance > TV guide > animated channel scrolling, for the moves of the focus only. */
    private fun scrollToFocus(animate: Boolean = false) {
        val max = (channels.size * step + extra + endPad - (height - headerH)).toFloat().coerceAtLeast(0f)
        val target = ((focusRow - pinRow) * step).toFloat().coerceIn(0f, max)
        rowAnim?.cancel(); rowAnim = null
        if (!animate || target == rowScroll || kotlin.math.abs(target - rowScroll) > step * 3 || !com.thoxy.teluma.App.prefs.b("anim_scroll", true)) { rowScroll = target; return }
        rowAnim = android.animation.ValueAnimator.ofFloat(rowScroll, target).apply {
            duration = 120; interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener { rowScroll = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    private fun clampRows() {
        val max = (channels.size * step + extra + endPad - (height - headerH)).toFloat().coerceAtLeast(0f)
        rowScroll = rowScroll.coerceIn(0f, max)
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { rescale(); scrollToFocus() }

    /** touch interface: the grid shows now (the now line is on it) */
    val showsNow get() = GuideTime.nowSide(viewStart, span, Time.now()) == 0
    /** touch interface: the time in the middle of what the grid shows */
    val viewMiddle get() = viewStart + span / 2

    /** Touch interface: the grid moved to the same time of day on the day that starts at [day] (the focus with it). */
    fun showDay(day: Long) {
        val vs = day + (viewStart - Time.startOfDay(viewStart))
        val d = vs - viewStart
        viewStart = vs; clampTime()
        focusTime += d
        if (focusTime < viewStart || focusTime >= viewStart + span) focusTime = viewStart
        invalidate(); notifyFocus()
    }

    fun focusedProgram(): Program? {
        val c = channels.getOrNull(focusRow) ?: return null
        val l = Epg.of(c, focusTime) ?: return null
        return Epg.find(l, focusTime)
    }

    private var lastNotified: Any? = null
    private fun notifyFocus() {
        val c = channels.getOrNull(focusRow)
        val p = focusedProgram()
        val key = Triple(c, p, if (p == null) floorHour(focusTime) else 0L)
        if (key == lastNotified) return
        lastNotified = key
        onFocus?.invoke(c, p)
    }

    /** Start and end of the "no information" cell at the focus (a channel without guide has one cell per hour). */
    fun focusedHour(): LongRange = floorHour(focusTime).let { it until it + HOUR }

    fun moveTime(forward: Boolean, allowPast: Boolean = false): Boolean {
        val c = channels.getOrNull(focusRow) ?: return if (forward) false else onLeftEdge?.invoke() ?: false
        val l = Epg.of(c, focusTime)
        val now = Time.now()
        if (l.isNullOrEmpty()) {
            // no guide: one "no information" cell per hour
            val h = floorHour(focusTime)
            if (forward) {
                if (h + HOUR > now + App.prefs.epgDays * 86_400_000L) return true
                focusTime = h + HOUR
                if (focusTime > viewStart + span * 3 / 4) viewStart = floor30(focusTime) - 1_800_000L
            } else {
                if (h <= now && !(allowPast && c.hasCatchup && h > now - c.catchupDays * 86_400_000L)) return if (allowPast) true else onLeftEdge?.invoke() ?: false
                focusTime = h - HOUR
                if (focusTime < viewStart) viewStart = if (focusTime + HOUR > now) minOf(viewStart, floor30(now)) else floor30(focusTime)
                focusTime = maxOf(focusTime, viewStart)
            }
            invalidate(); notifyFocus()
            return true
        }
        val i = Epg.index(l, focusTime)
        val half = 1_800_000L
        if (forward) {
            val cur = l.getOrNull(i)
            if (cur != null && focusTime + HOUR < cur.stop) {
                // a long programme is walked through one hour at a time
                focusTime += HOUR
            } else {
                val next = if (i >= 0) l.getOrNull(i + 1) else l.firstOrNull { it.start > focusTime }
                next ?: return true
                focusTime = next.start
            }
            // the grid follows by half hours until the focus time is within 15 minutes of its left edge
            while (focusTime - viewStart > half / 2) viewStart += half
        } else {
            val cur = l.getOrNull(i)
            // a long programme walked into is walked back one hour at a time, down to its start (the reference)
            if (cur != null && focusTime - HOUR >= cur.start && (allowPast || focusTime - HOUR >= floor30(now))) {
                focusTime -= HOUR
            } else {
                val prev = if (i > 0) l[i - 1] else if (i < 0) l.lastOrNull { it.stop <= focusTime } else null
                // TV-guide habit: Left on the airing programme opens the groups, unless catch-up lets you go back
                val limit = now - c.catchupDays * 86_400_000L
                val canGoBack = prev != null && (prev.stop > now || allowPast && prev.stop > limit - 86_400_000L)
                if (!canGoBack) return if (allowPast) true else onLeftEdge?.invoke() ?: false
                prev!!
                focusTime = maxOf(prev.start, focusTime - HOUR)
                if (prev.stop > now && !allowPast) focusTime = maxOf(focusTime, minOf(viewStart, floor30(now)))
                if (focusTime >= prev.stop) focusTime = prev.start
            }
            while (focusTime < viewStart) viewStart -= half
        }
        invalidate(); notifyFocus()
        return true
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> { if (focusRow > 0) moveRow(focusRow - 1) else moveRow(channels.size - 1); return true }
            KeyEvent.KEYCODE_DPAD_DOWN -> { if (focusRow < channels.size - 1) moveRow(focusRow + 1) else moveRow(0); return true }
            KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_CHANNEL_UP -> { page(-1); return true }
            KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> { page(1); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> return holdDay(event, 1) || moveTime(true)
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                // short Left: groups (handled on key up); long Left: earlier programmes (catch-up)
                if (event.repeatCount == 0) {
                    if (wouldEnterPast()) { leftPending = true; return true }
                    return moveTime(false)
                }
                leftPending = false
                return holdDay(event, -1) || moveTime(false, allowPast = true)
            }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { moveDay(1); return true }
            KeyEvent.KEYCODE_MEDIA_REWIND -> { moveDay(-1); return true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (event.repeatCount == 0) { longFired = false; pressed = true }
                else if (pressed && !longFired && ListPane.heldLong(event)) {
                    longFired = true
                    channels.getOrNull(focusRow)?.let { onLongClick?.invoke(it, focusedProgram()) }
                }
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private var dayAt = 0L

    /** Left or Right held (the reference 6.0): programme after programme at first, then a day at a time. */
    private fun holdDay(e: KeyEvent, dir: Int): Boolean {
        if (e.repeatCount == 0) { dayAt = 0L; return false }
        if (e.eventTime - e.downTime < DAY_HOLD) return false
        if (dayAt == 0L || e.eventTime - dayAt >= DAY_EVERY) { dayAt = e.eventTime; moveDay(dir) }
        return true
    }

    /** Fast-forward / Rewind: a day on or back, no further than the guide goes; the focus moves by as much as the grid. */
    internal fun moveDay(dir: Int) {
        val from = viewStart
        viewStart += dir * 86_400_000L; clampTime(); viewStart = floor30(viewStart)
        focusTime += viewStart - from
        invalidate(); notifyFocus()
    }

    private var longFired = false
    private var pressed = false

    private var leftPending = false

    /** True when Left would move from the airing programme into the past. */
    private fun wouldEnterPast(): Boolean {
        val c = channels.getOrNull(focusRow) ?: return true
        val l = Epg.of(c, focusTime)
        val now = Time.now()
        if (l.isNullOrEmpty()) return floorHour(focusTime) <= now
        val i = Epg.index(l, focusTime)
        val prev = if (i > 0) l[i - 1] else if (i < 0) l.lastOrNull { it.stop <= focusTime } else null
        return prev == null || prev.stop <= now
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT && leftPending) { leftPending = false; onLeftEdge?.invoke(); return true }
        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            if (pressed && !longFired && !event.isCanceled) channels.getOrNull(focusRow)?.let {
                // no repeats from the remote while the key was held: the duration tells a long press
                if (ListPane.heldLong(event) && onLongClick != null) onLongClick?.invoke(it, focusedProgram()) else onClick?.invoke(it, focusedProgram())
            }
            pressed = false
            longFired = false
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    // ---- drawing

    private fun x(t: Long) = gridLeft + (t - viewStart) / msPerPx

    /** [text] cut to [maxW] with the two dots of the reference guide. */
    private fun cut(text: String, p: TextPaint, maxW: Float): String {
        if (maxW <= 0) return ""
        if (p.measureText(text) <= maxW) return text
        val n = p.breakText(text, true, (maxW - p.measureText("..")).coerceAtLeast(0f), null)
        return text.substring(0, n).trimEnd() + ".."
    }

    private fun Canvas.text(t: String, x: Float, cy: Float, p: TextPaint) = this.line(if (Rtl.flipped) Rtl.words(t) else t, x, cy - (p.descent() + p.ascent()) / 2, p)

    private val fadeP = TextPaint(Paint.ANTI_ALIAS_FLAG)
    /**
     * The fade of the titles, one per text colour, made once over 0..12 dp: the canvas is moved to where the fade
     * starts instead of making a new gradient for every cut title of every frame.
     */
    private val fades = android.util.SparseArray<android.graphics.LinearGradient>()
    /** the same towards the left, for a title that reads from right to left */
    private val fadesRtl by lazy { android.util.SparseArray<android.graphics.LinearGradient>() }

    /**
     * A programme title in [maxW]: drawn whole when it fits; otherwise clipped there with its last 12 dp fading out,
     * as the reference draws it. "On two lines" (Appearance > TV guide) wraps first and fades the second line.
     * [rtl]: it ends on the left of its place.
     */
    private fun fadeText(c: Canvas, t: String, x: Float, cy: Float, p: TextPaint, maxW: Float, rtl: Boolean = false) {
        if (p.measureText(t) <= maxW) { c.text(t, x, cy, p); return }
        // a right-to-left interface (util/Rtl.kt): the place turned back as a whole, the title fades on the side where it ends
        if (Rtl.flipped) { c.upright(x, x + maxW) { fadeText(c, t, x, cy, p, maxW, Rtl.reads(t)) }; return }
        var first: String? = null
        var rest = t
        if (twoLineTitles) {
            var n = p.breakText(t, true, maxW, null)
            val sp = t.lastIndexOf(' ', n)
            if (sp > 0) n = sp
            first = t.substring(0, n).trimEnd(); rest = t.substring(n).trimStart()
        }
        val lh = (p.descent() - p.ascent()) / 2
        if (first != null) c.text(first, if (rtl) x + maxW - p.measureText(first) else x, cy - lh, p)
        val y = if (first != null) cy + lh else cy
        fadeP.set(p)
        if (rtl) {
            val w = p.measureText(rest); val fw = dpf(12f)
            val from = x - dpf(2.25f)
            val col = p.color
            if (w > maxW) fadeP.shader = fadesRtl.get(col) ?: android.graphics.LinearGradient(0f, 0f, fw, 0f, col and 0x00FFFFFF, col, android.graphics.Shader.TileMode.CLAMP).also { fadesRtl.put(col, it) }
            c.save(); c.clipRect(x, y - lh * 2, x + maxW + dpf(4f), y + lh * 2)
            c.translate(from, 0f)
            c.text(rest, x + maxW - w - from, y, fadeP)
            c.restore()
            fadeP.shader = null
            return
        }
        // where the fade starts: the canvas is moved there and the text drawn back by as much, so the cached
        // gradient (0..fw) falls where a new one from start to start + fw would have
        var sx = 0f
        if (p.measureText(rest) > maxW) {
            val fw = dpf(12f)
            sx = x + maxW + dpf(2.25f) - fw
            val col = p.color
            fadeP.shader = fades.get(col) ?: android.graphics.LinearGradient(0f, 0f, fw, 0f, col, col and 0x00FFFFFF, android.graphics.Shader.TileMode.CLAMP).also { fades.put(col, it) }
        }
        c.save(); c.clipRect(x - dpf(4f), y - lh * 2, x + maxW, y + lh * 2)
        c.translate(sx, 0f)
        c.text(rest, x - sx, y, fadeP)
        c.restore()
        fadeP.shader = null
    }

    /**
     * Appearance > TV guide "on two lines": a text too long for [maxW] wraps at a word (or wherever it must),
     * the second line is cut with "..", both lines centred on cy together. Fits on one line = drawn as before.
     */
    private fun Canvas.text2(t: String, x: Float, cy: Float, p: TextPaint, maxW: Float, twoLines: Boolean) {
        if (!twoLines || maxW <= 0 || p.measureText(t) <= maxW) { text(cut(t, p, maxW), x, cy, p); return }
        var n = p.breakText(t, true, maxW, null)
        val sp = t.lastIndexOf(' ', n)
        if (sp > 0) n = sp
        val lh = (p.descent() - p.ascent()) / 2
        text(t.substring(0, n).trimEnd(), x, cy - lh, p)
        text(cut(t.substring(n).trimStart(), p, maxW), x, cy + lh, p)
    }

    private var marqueeKey: String? = null
    private var marqueeStart = 0L

    /** Android's marquee: still for 1.2 s, then 30 dp/s to the left, the text repeated a third of its width later. */
    private fun marquee(c: Canvas, ch: Channel, x: Float, cy: Float, p: TextPaint, maxW: Float) {
        // in a mirrored grid it goes to the right, but for a name in Latin letters
        if (Rtl.flipped && !Rtl.reads(ch.name)) { c.upright(x, x + maxW) { marquee(c, ch, x, cy, p, maxW) }; return }
        val now = android.os.SystemClock.uptimeMillis()
        if (marqueeKey != ch.key) { marqueeKey = ch.key; marqueeStart = now }
        val tw = p.measureText(ch.name)
        val loop = tw + tw / 3
        val t = now - marqueeStart - 1200
        val off = if (t <= 0) 0f else (t / 1000f * dpf(30f)) % loop
        c.save(); c.clipRect(x, cy - dpf(20f), x + maxW, cy + dpf(20f))
        c.text(ch.name, x - off, cy, p); if (off > 0) c.text(ch.name, x - off + loop, cy, p)
        c.restore()
        postInvalidateOnAnimation()
    }

    /**
     * The scrolling name of [marquee] in its own little view, laid by the screen just above the grid in the same parent
     * (only the cards, menus and panels the screen lays after the grid come over it). The grid redrawn at every frame
     * for one name was the whole guide (rows, cells, texts) at 60 fps while nothing else moved; now only this redraws.
     * The grid places it over the name's box each time it draws and leaves that name out; it falls back to [marquee]
     * when nothing draws over it but the grid itself would not be the same picture (dimmed, outlined: a menu is open)
     * or when the screen did not lay it.
     */
    @android.annotation.SuppressLint("ViewConstructor")
    inner class NameTicker : DrawnView(this@EpgGrid.context) {
        private var on = false
        private var name = ""
        private var paint: TextPaint? = null
        // in this view, which the grid moves so that its x is the grid's and its 0 is 20 dp over the name's middle
        private var nx = 0f
        private var maxW = 0f
        private var cy = 0f
        private var clipT = 0f
        private var clipB = 0f
        /** the settings the name's box was measured with: changed under the grid (a settings panel), it is drawn again */
        private var prefsKey = 0

        init { isFocusable = false; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }

        // as wide as what it is given (the grid's width), as high as the marquee's clip
        override fun onMeasure(ws: Int, hs: Int) = setMeasuredDimension(View.MeasureSpec.getSize(ws), dp(41))

        /** From the grid's onDraw: the name scrolls at [x], [cy] in [maxW] (grid coordinates), shown between [top] and [bottom]. */
        internal fun show(t: String, p: TextPaint, x: Float, cyGrid: Float, w: Float, top: Float, bottom: Float, key: Int) {
            val g = this@EpgGrid
            val ty = cyGrid - dpf(20f)
            translationX = g.left + g.translationX - left
            translationY = g.top + g.translationY - this.top + ty
            on = true; name = t; paint = p; nx = x; maxW = w; cy = cyGrid - ty; clipT = top - ty; clipB = bottom - ty; prefsKey = key
            invalidate()
        }

        internal fun hide() { if (on) { on = false; paint = null; invalidate() } }

        override fun onDraw(c: Canvas) {
            if (!on) return
            val p = paint ?: return
            if (namePrefs() != prefsKey) this@EpgGrid.invalidate()
            if (Rtl.flipped && !Rtl.reads(name)) c.upright(nx, nx + maxW) { scroll(c, p) } else scroll(c, p)
        }

        private fun scroll(c: Canvas, p: TextPaint) {
            // the same as marquee(): still 1.2 s, then 30 dp/s, the copy a third of the width later
            val now = android.os.SystemClock.uptimeMillis()
            val tw = p.measureText(name)
            val loop = tw + tw / 3
            val t = now - marqueeStart - 1200
            val off = if (t <= 0) 0f else (t / 1000f * dpf(30f)) % loop
            c.save(); c.clipRect(nx, clipT, nx + maxW, clipB)
            c.text(name, nx - off, cy, p); if (off > 0) c.text(name, nx - off + loop, cy, p)
            c.restore()
            postInvalidateOnAnimation()
        }
    }

    val nameTicker = NameTicker()

    /** the settings that place the channel names (see [NameTicker.prefsKey]) */
    private fun namePrefs(): Int {
        val p = App.prefs
        return (if (p.showNumbers) 1 else 0) or (if (p.showLogos) 2 else 0) or (if (p.b("show_names", true)) 4 else 0) or
            (if (p.b("two_line_names", false)) 8 else 0) or (if (p.b("catchup_icon", true)) 16 else 0)
    }

    /** [marquee] handed to [nameTicker]: the same start (one per channel) and box. */
    private fun toTicker(ch: Channel, x: Float, cy: Float, p: TextPaint, maxW: Float, key: Int) {
        if (marqueeKey != ch.key) { marqueeKey = ch.key; marqueeStart = android.os.SystemClock.uptimeMillis() }
        // the rows are drawn inside (0, headerH, width, height): the box the marquee clipped to, cut by that
        nameTicker.show(ch.name, p, x, cy, maxW, maxOf(cy - dpf(20f), headerH.toFloat()), minOf(cy + dpf(20f), height.toFloat()), key)
    }

    /** One programme cell: [state] 0 other rows, 1 focused row, 2 focused cell; the part already aired is drawn in its own shade. */
    private var twoLineTitles = false

    private fun cell(c: Canvas, x1: Float, x2: Float, top0: Float, bot0: Float, state: Int, airing: Boolean, nowX: Float, hlNow: Boolean, hlProgress: Boolean, title: String, clipLeft: Float, none: Boolean = false, mark: Int = GuideMarks.NONE, past: Boolean = false, score: String? = null) {
        // the focused cell stands out a little from its row (it takes half of the gutter above and under it)
        val lift = if (state == 2 && !overlay) inset * 0.75f else 0f
        val top = top0 - lift; val bot = bot0 + lift
        val base = when (state) { 2 -> T.pill(0xFFDEE0E2.toInt()); 1 -> 0xFF424547.toInt(); else -> 0xFF1B1E21.toInt() }
        val aired = when (state) { 2 -> T.pill(0xFFD0D2D4.toInt()); 1 -> 0xFF494C4D.toInt(); else -> 0xFF232629.toInt() }
        val l = x1 + inset; val r = x2 - inset
        if (r <= l) return
        // over the video (player > guide) the reference only lightens the picture: white at 4 %, 20 % on the focused row
        if (overlay && state != 2) {
            cellP.color = 0xFFFFFFFF.toInt(); cellP.alpha = if (state == 1) 0x33 else 0x0A
            c.round(l, top, r, bot, radius, cellP)
        } else {
            cellP.color = if (airing && hlNow && !hlProgress) aired else base
            if (state != 2) cellP.alpha = cellAlpha
            c.round(l, top, r, bot, radius, cellP)
        }
        if (airing && hlNow && hlProgress && nowX > l && !(overlay && state != 2)) {
            c.save(); c.clipRect(l, top, minOf(nowX, r), bot)
            cellP.color = aired
            if (state != 2) cellP.alpha = cellAlpha
            c.round(l, top, r, bot, radius, cellP)
            c.restore()
        }
        val tx = maxOf(x1, clipLeft) + dpf(11.5f)
        // the reference clips the title 13 dp before the end of the cell and fades its last 12 dp out (no dots)
        // a reminder or a recording puts its mark at the end of the cell (centred 13.5 dp from its right end), the title stops before it
        var tw = r - tx - dpf(13f) - (if (mark != GuideMarks.NONE) dpf(16f) else 0f)
        // the score of the game it shows, at its end, when that leaves the title enough room
        if (score != null) {
            val sp = if (state == 2) tCellF else tScore
            val sw = sp.measureText(score)
            if (tw - sw > dpf(90f)) { c.text(score, tx + tw - sw, (top + bot) / 2 + dpf(0.5f), sp); tw -= sw + dpf(12f) }
        }
        val p = when (state) { 2 -> tCellF; 1 -> if (past) tCellRowPast else tCellRow; else -> if (none) tCellNone else if (past) tCellPast else tCell }
        if (tw > dpf(4f)) fadeText(c, title, tx, (top + bot) / 2 + dpf(0.5f), p, tw)
        // on air: how far it has gone, a 2.5 dp bar of the theme colour inside the bottom of the cell
        if (airing && !none && nowX > l) {
            liveBar.color = ACCENT
            val bh = dpf(2.5f); val m = dpf(6f)
            c.save(); c.clipRect(l, top, r, bot)
            c.round(l + m, bot - bh - dpf(3f), minOf(nowX, r - m).coerceAtLeast(l + m + bh), bot - dpf(3f), bh / 2, liveBar)
            c.restore()
        }
        if (mark != GuideMarks.NONE && r - l > dpf(26f)) GuideMarks.draw(c, mark, r - dpf(13.5f), (top + bot) / 2 + dpf(0.5f), state == 2 && !T.SEL_ACCENT, false)
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        c.drawRect(0f, 0f, w, height.toFloat(), bg)
        val now = Time.now()
        val kk = k
        // settings read once per frame, not once per row / cell
        val prefs = App.prefs
        val showNumbers = prefs.showNumbers
        val showLogos = prefs.showLogos
        val showNames = prefs.b("show_names", true)
        val catchupIcon = prefs.b("catchup_icon", true)
        val hlCurrent = prefs.b("hl_current_ch", true)
        val hlNow = prefs.b("hl_now", true)
        val hlProgress = prefs.b("hl_progress", true)
        val twoLineNames = prefs.b("two_line_names", false)
        // the scrolling name goes to its own view unless a dim or a frame is drawn over the rows (see NameTicker)
        val useTicker = !spotlight && outline == 0 && nameTicker.parent != null && nameTicker.parent === parent && nameTicker.isAttachedToWindow
        val namesKey = (if (showNumbers) 1 else 0) or (if (showLogos) 2 else 0) or (if (showNames) 4 else 0) or (if (twoLineNames) 8 else 0) or (if (catchupIcon) 16 else 0)
        var ticked = false
        twoLineTitles = prefs.b("two_line_titles", false)
        tNumA.color = ACCENT; tNameA.color = ACCENT; tScore.color = ACCENT_LIGHT; tDate.color = ACCENT_LIGHT; tDateOverlay.color = ACCENT_LIGHT

        // date and time over the channel column, half-hour marks (centred on their tick) over the grid
        val hy = dpf(14.5f) + topPad
        val dp0 = if (overlay) tDateOverlay else tDate
        // the narrow column of a phone: the time only (the day chips above the grid say the day)
        if (narrow) { val t = cut(Time.hm(now), tSmallA, chW - dpf(8f)); tSmallA.color = ACCENT_LIGHT; c.text(t, (chW - tSmallA.measureText(t)) / 2, hy + dpf(0.5f), tSmallA) }
        else c.text(cut(dateFormat.format(java.util.Date(now)) + ", " + Time.hm(now), dp0, chW - dpf(24f)), dpf(16f), if (overlay) hy else hy + dpf(0.5f), dp0)
        var t = floor30(viewStart)
        val viewEnd = viewStart + span + 1_800_000L
        c.save(); c.clipRect(gridLeft - dpf(40f), 0f, w, headerH.toFloat())
        while (t < viewEnd) {
            val label = Time.hm(t)
            val lx = x(t) - tTick.measureText(label) / 2
            // the narrow column has no room for the mark of the grid's first half hour: it goes, the column keeps the time
            if (!narrow || lx >= gridLeft) c.text(label, lx, hy, tTick)
            t += 1_800_000L
        }
        c.restore()
        c.drawRect(dpf(16f), ruleY, w, ruleY + dpf(1f), line)

        val first = (rowScroll / step).toInt()
        val last = minOf(channels.size - 1, ((rowScroll + height - headerH) / step).toInt())
        if (overlay) { cellAlpha = T.ui(0xD9000000.toInt()) ushr 24 }
        // an empty group: its text in the middle of the rows area, no time line (the reference)
        if (channels.isEmpty()) c.text(emptyText, w / 2 - tEmpty.measureText(emptyText) / 2, (headerH + height) / 2f, tEmpty)
        val nowX = x(now)
        val marks = marks
        // not by identity: the channel objects are rebuilt when the lists are
        val playing = playing
        c.save()
        c.clipRect(0f, headerH.toFloat(), w, height.toFloat())
        for (r in first..last) {
            val ch = channels[r]
            val rowTop = headerH + r * step - rowScroll + (if (r > focusRow) extra else 0)
            val top = rowTop + inset
            val bot = rowTop + step - inset
            val cy = rowTop + step / 2f
            val isRow = r == focusRow
            val lit = isRow && focusShown
            // channel column: number, logo, name, play / catch-up marks
            val isPlaying = ch.same(playing)
            // on the guide screen the reference only marks the playing channel with its icon; the colour is for the guide over the video
            val hlPlaying = isPlaying && hlCurrent && overlay
            if (narrow) narrowChannel(c, ch, rowTop, lit, isPlaying, showNumbers, showLogos, showNames)
            else if (showNumbers) {
                val n = (r + 1).toString()
                val p = if (lit || hlPlaying) tNumA else tNum
                c.text(n, dpf(30f) * kk - p.measureText(n) / 2, cy + dpf(0.75f), p)
            }
            var nameX = if (showNumbers) dpf(52f) * kk else dpf(16f)
            if (showLogos && !narrow) { if (!(overlay && isRow)) drawLogo(c, ch, nameX, cy - dpf(15f) * kk, dpf(45f) * kk, dpf(30f) * kk); nameX += dpf(55f) * kk }
            if (overlay && isRow) details(c, ch, rowTop + step, now)
            var right = chW - dpf(8f)
            // (the narrow column has no room for the marks: its playing channel has its bar)
            val mark = if (narrow) null else marks?.invoke(ch)
            if (mark != null) { right -= dpf(18f); c.drawIcon(mark, right, cy - dpf(9f), dpf(18f), markTint?.invoke(ch) ?: 0xFFA1A2A3.toInt()); right -= dpf(2f) }
            if (ch.hasCatchup && catchupIcon && !narrow) { right -= dpf(16f); c.drawIcon(icCatchup, right, cy - dpf(8f), dpf(16f), 0xFFA1A2A3.toInt()); right -= dpf(4f) }
            // the reference's mark is a little larger (19.5 dp box) and closer to the catch-up icon
            if (isPlaying && !narrow) { right -= dpf(15.5f); c.drawIcon(icPlay, right, cy - dpf(9.75f), dpf(19.5f), ACCENT); right -= dpf(4.5f) }
            if (showNames && !narrow) {
                val p = if (lit || hlPlaying) tNameA else tName
                val nw = right - dpf(4f) - nameX
                // the focused channel's name scrolls when it does not fit (a marquee, as on the reference)
                if (lit && !twoLineNames && p.measureText(ch.name) > nw) {
                    if (useTicker) { toTicker(ch, nameX, cy + dpf(0.5f), p, nw, namesKey); ticked = true } else marquee(c, ch, nameX, cy + dpf(0.5f), p, nw)
                }
                else c.text2(ch.name, nameX, cy + dpf(0.5f), p, nw, twoLineNames)
            }

            // programmes
            c.save()
            c.clipRect(gridLeft.toFloat(), rowTop, w, rowTop + step)
            // the programmes around what the grid shows (the guide cache keeps about a day of each row)
            val list = Epg.of(ch, viewStart)
            val gl = gridLeft.toFloat()
            if (list.isNullOrEmpty()) {
                // no guide: one "no information" cell per hour
                var h = floorHour(viewStart)
                while (h < viewEnd) {
                    val f = lit && focusTime >= h && focusTime < h + HOUR
                    cell(c, x(h), x(h + HOUR), top, bot, if (f) 2 else if (isRow) 1 else 0, h <= now && now < h + HOUR, nowX, hlNow, hlProgress, noInfo, gl, none = true)
                    h += HOUR
                }
            } else {
                var i = Epg.index(list, viewStart).let { if (it < 0) list.indexOfFirst { p -> p.stop > viewStart }.coerceAtLeast(0) else it }
                while (i < list.size) {
                    val p = list[i++]
                    if (p.start >= viewEnd) break
                    if (p.stop <= viewStart) continue
                    val f = lit && focusTime >= p.start && focusTime < p.stop
                    cell(c, x(p.start), x(p.stop), top, bot, if (f) 2 else if (isRow) 1 else 0, p.start <= now && now < p.stop, nowX, hlNow, hlProgress, p.title, gl, mark = GuideMarks.of(ch,p.start, p.stop), past = p.stop <= now,
                        score = if (p.start <= now && now < p.stop) SportScores.guideScore(ch, p) else null)
                }
            }
            c.restore()
        }
        c.restore()
        if (!ticked) nameTicker.hide()
        // now line, with its dot on the rule under the time marks
        if (nowX >= gridLeft && nowX <= w && prefs.b("now_line", true) && channels.isNotEmpty()) {
            nowP.color = (ACCENT_LIGHT and 0xFFFFFF) or 0x8C000000.toInt(); nowDot.color = ACCENT_LIGHT
            c.drawRect(nowX - dpf(0.75f), ruleY + dpf(0.5f), nowX + dpf(0.75f), height.toFloat(), nowP)
            c.drawCircle(nowX, ruleY + dpf(0.5f), dpf(4f), nowDot)
        }
        // away from now (the now line off the grid): a pill on the time line, on the side of now, says Back returns there
        // (the narrow grid of a phone has its "Now" chip above it, and no room for the pill)
        if (channels.isNotEmpty() && focusShown && !narrow) {
            val side = GuideTime.nowSide(viewStart, span, now)
            if (side != 0) liveHint(c, side, hy, w)
        }
        val rowTop = headerH + focusRow * step - rowScroll
        if (spotlight && spotlightRow && channels.isNotEmpty()) {
            c.drawRect(0f, 0f, w, rowTop.coerceAtLeast(0f), dim)
            c.drawRect(0f, rowTop + step, w, height.toFloat(), dim)
        } else if (spotlight) c.drawRect(0f, 0f, w, height.toFloat(), dim)
        if (outline != 0 && channels.isNotEmpty()) {
            outlineP.color = outline
            val o = dpf(0.5f)
            c.drawRoundRect(dpf(8f) + o, rowTop + o, w + dpf(8f), rowTop + step - o, dpf(4f), dpf(4f), outlineP)
        }
        if (onView != null && viewStart != toldStart) { toldStart = viewStart; post { onView?.invoke() } }
        nodes.drawn()
    }

    /**
     * The guide for a screen reader: each channel, then its programmes on screen. An id is the row and the minute of the
     * week the programme starts at (0: the channel itself), the same as long as the cell shows.
     */
    private val nodes = DrawnNodes(this, object : DrawnItems {
        private val week = 7 * 24 * 60
        private val slots = week + 1
        private fun idOf(r: Int, start: Long) = r * slots + 1 + Math.floorMod(start / 60_000L, week.toLong()).toInt()
        private fun rowTop(r: Int) = headerH + r * step - rowScroll + (if (r > focusRow) extra else 0)
        private fun rowOf(id: Int) = id / slots

        /** start, end and programme (null: "no information") of each cell of row [r] on screen */
        private fun cells(r: Int): List<Triple<Long, Long, Program?>> {
            val ch = channels.getOrNull(r) ?: return emptyList()
            val end = viewStart + span
            val l = Epg.of(ch, viewStart)
            if (l.isNullOrEmpty()) return generateSequence(floorHour(viewStart)) { it + HOUR }.takeWhile { it < end }.map { Triple(it, it + HOUR, null) }.toList()
            return l.filter { it.stop > viewStart && it.start < end }.map { Triple(it.start, it.stop, it) }
        }
        private fun cell(id: Int) = if (id % slots == 0) null else cells(rowOf(id)).firstOrNull { idOf(rowOf(id), it.first) == id }

        override fun ids(): List<Int> {
            val first = (rowScroll / step).toInt()
            val last = minOf(channels.size - 1, ((rowScroll + height - headerH) / step).toInt())
            return (first..last).filter { rowTop(it) < height && rowTop(it) + step > headerH }
                .flatMap { r -> listOf(r * slots) + cells(r).map { idOf(r, it.first) } }
        }
        override fun box(id: Int, out: RectF): Boolean {
            if (id < 0 || rowOf(id) >= channels.size) return false
            val top = rowTop(rowOf(id))
            if (id % slots == 0) out.set(0f, top, chW.toFloat(), top + step)
            else { val (a, b) = cell(id) ?: return false; out.set(maxOf(x(a), gridLeft.toFloat()), top, minOf(x(b), width.toFloat()), top + step) }
            out.top = maxOf(out.top, headerH.toFloat())
            return out.bottom > out.top && out.top < height && out.right > out.left
        }
        override fun label(id: Int): String {
            val ch = channels.getOrNull(rowOf(id)) ?: return ""
            if (id % slots == 0) return ch.name
            val (a, b, p) = cell(id) ?: return ""
            return ch.name + ", " + (p?.title ?: noInfo) + ", " + Time.range(a, b)
        }
        override fun state(id: Int): String? {
            val ch = channels.getOrNull(rowOf(id)) ?: return null
            return if (id % slots == 0) channelState(context, ch) else cell(id)?.third?.let { programState(context, ch, it) }
        }
        override val current: Int get() =
            if (channels.isEmpty() || !focusShown) -1 else idOf(focusRow, focusedProgram()?.start ?: floorHour(focusTime))
        override fun canLongClick(id: Int) = onLongClick != null
        override fun click(id: Int, long: Boolean) {
            val ch = channels.getOrNull(rowOf(id)) ?: return
            if (id % slots == 0) { pickChannel(rowOf(id), ch, long); return }
            val (a, _, p) = cell(id) ?: return
            focusRow = rowOf(id); focusTime = maxOf(a, viewStart)
            invalidate(); notifyFocus()
            if (long) onLongClick?.invoke(ch, p) else onClick?.invoke(ch, p)
        }
        override fun scroll(dir: Int): Boolean {
            val before = rowScroll
            rowAnim?.cancel()
            rowScroll += dir * visibleRows() * step; clampRows(); invalidate()
            return rowScroll != before
        }
    })

    /** the time last told to [onView] */
    private var toldStart = 0L
    private val tSmall = tp(11.5f, 0xFFFFFFFF.toInt())
    private val tSmallA = tp(11.5f, ACCENT, true)
    private val playBar = fill(ACCENT)

    /**
     * A channel of the [narrow] column: its logo, and under it its number or, without numbers,
     * the start of its name; without logos the number and the name on two lines. The playing channel has a bar of the
     * theme colour at its left and its words in that colour, as the focused row.
     */
    private fun narrowChannel(c: Canvas, ch: Channel, rowTop: Float, lit: Boolean, playing: Boolean, numbers: Boolean, logos: Boolean, names: Boolean) {
        val cw = chW.toFloat()
        val tw = cw - dpf(10f)
        tSmallA.color = ACCENT
        val p = if (lit || playing) tSmallA else tSmall
        if (playing) { playBar.color = ACCENT; c.round(dpf(2f), rowTop + dpf(10f), dpf(5f), rowTop + step - dpf(10f), dpf(1.5f), playBar) }
        // the channel's own number, as the list of channels beside the guide shows it
        val word = if (numbers) ch.num.toString() else if (names) ch.name else null
        if (logos) {
            val lh = minOf(dpf(30f), step - dpf(26f)); val lw = lh * 1.5f
            val top = rowTop + (step - lh - (if (word != null) dpf(16f) else 0f)) / 2
            drawLogo(c, ch, (cw - lw) / 2, top, lw, lh)
            if (word != null) { val t = cut(word, p, tw); c.text(t, (cw - p.measureText(t)) / 2, top + lh + dpf(9f), p) }
        } else {
            val lines = listOfNotNull(if (numbers) ch.num.toString() else null, if (names) ch.name else null)
            val lh = dpf(15f)
            var y = rowTop + step / 2f - (lines.size - 1) * lh / 2
            for (l in lines) { val t = cut(l, p, tw); c.text(t, (cw - p.measureText(t)) / 2, y, p); y += lh }
        }
    }

    private var cellAlpha = 0xFF
    private val liveText = ctx.getString(R.string.g_back_live)
    private val tLive = tp(13f, ACCENT_LIGHT)
    private val livePill = fill(0xFF272A2D.toInt())
    private val icLeft = ctx.getDrawable(R.drawable.ic_chevron_left)
    private val icRight = ctx.getDrawable(R.drawable.ic_chevron_right)

    /** "Back to live" over the half-hour marks, at the left edge of the grid ([side] -1: now is earlier) or its right edge (1). */
    private fun liveHint(c: Canvas, side: Int, cy: Float, w: Float) {
        tLive.color = ACCENT_LIGHT
        val ic = dpf(16f); val pad = dpf(8f); val ph = dpf(20f)
        val tw = tLive.measureText(liveText)
        val pw = pad / 2 + ic + dpf(2f) + tw + pad
        val l = if (side < 0) gridLeft + dpf(4f) else w - dpf(8f) - pw
        c.round(l, cy - ph / 2, l + pw, cy + ph / 2, ph / 2, livePill)
        if (side < 0) {
            c.drawIcon(icLeft, l + pad / 2, cy - ic / 2, ic, ACCENT_LIGHT)
            c.text(liveText, l + pad / 2 + ic + dpf(2f), cy, tLive)
        } else {
            c.text(liveText, l + pad, cy, tLive)
            c.drawIcon(icRight, l + pad + tw + dpf(2f), cy - ic / 2, ic, ACCENT_LIGHT)
        }
    }
    private val tDTitle = tp(16f, 0xFFFFFFFF.toInt())
    private val tDTime = tp(13f, GREY)
    private val tDGroup = tp(13f, 0xFFFFFFFF.toInt())
    private val dBar = fill(0xFFBABABC.toInt())
    private val dBarBg = fill(0xFF45474A.toInt())
    private val icStar = ctx.getDrawable(R.drawable.ic_star)
    private val icStarOff = ctx.getDrawable(R.drawable.ic_star_border)

    /** Overlay: under the focused row, the logo of the channel (108x72 dp) and the programme under the focus. */
    private fun details(c: Canvas, ch: Channel, top: Float, now: Long) {
        val b = App.images.get(ch.logo, dp(108), dp(72), this)
        if (b != null) {
            val lw = dpf(108f); val lh = dpf(72f)
            val s = minOf(lw / b.width, lh / b.height)
            val bw = b.width * s; val bh = b.height * s
            val lx = dpf(20.5f); val ly = top + dpf(14.5f)
            dst.set((lx + (lw - bw) / 2).toInt(), (ly + (lh - bh) / 2).toInt(), (lx + (lw + bw) / 2).toInt(), (ly + (lh + bh) / 2).toInt())
            c.picture(b, null, dst, bmpPaint)
        }
        val x = gridLeft + dpf(12f)
        val right = width - dpf(12f)
        val p = focusedProgram()
        val slot = focusedHour()
        val start = p?.start ?: slot.first
        val stop = p?.stop ?: (slot.last + 1)
        c.text(cut(p?.title ?: noInfo, tDTitle, right - x - dpf(36f)), x, top + dpf(17.75f), tDTitle)
        c.drawIcon(if (ch.fav) icStar else icStarOff, width - dpf(30f), top + dpf(7f), dpf(20f), 0xFFA1A2A3.toInt())
        val y = top + dpf(41.5f)
        val t = Time.hm(start) + " — " + Time.hm(stop)
        c.text(t, x, y, tDTime)
        var tx = x + tDTime.measureText(t) + dpf(12f)
        if (start <= now && now < stop) {
            c.round(tx, y - dpf(1.5f), tx + dpf(40f), y + dpf(1.5f), dpf(1.5f), dBarBg)
            c.round(tx, y - dpf(1.5f), tx + dpf(40f) * ((now - start).toFloat() / (stop - start).coerceAtLeast(1)).coerceIn(0f, 1f), y + dpf(1.5f), dpf(1.5f), dBar)
            tx += dpf(52f)
            c.text(context.getString(R.string.minutes, Time.minutes(stop - now)), tx, y, tDTime)
        }
        c.text(detailGroup, right - tDGroup.measureText(detailGroup), y, tDGroup)
        val d = detailDesc
        if (p != null && !d.isNullOrBlank()) {
            val tw = (right - x).toInt().coerceAtLeast(1)
            val l = descLayout?.takeIf { it.width == tw } ?: StaticLayout.Builder.obtain(d, 0, d.length, tDTime, tw).setMaxLines(2).setEllipsize(android.text.TextUtils.TruncateAt.END).build().also { descLayout = it }
            c.save(); c.translate(x, top + dpf(54f)); l.drawUpright(c); c.restore()
        }
    }

    /** Left edge of the focused cell and bottom of its row, in this view (where the menu of a coming programme opens). */
    fun focusedCell(): Pair<Float, Float> {
        val p = focusedProgram()
        val l = maxOf(x(p?.start ?: focusedHour().first), gridLeft.toFloat())
        return l to (headerH + (focusRow + 1) * step - rowScroll)
    }

    private val phBox = fill(0xFF424547.toInt())
    private val phText = tp(15f, BG, true)

    private fun drawLogo(c: Canvas, ch: Channel, l: Float, t: Float, w: Float, h: Float) {
        val b: Bitmap? = App.images.get(ch.logo, w.toInt(), h.toInt(), this)
        if (b == null) {
            // no logo: grey "TV" tile, like the reference guide
            if (App.images.missing(ch.logo, w.toInt())) {
                val s = h
                val x = l + (w - s) / 2
                c.round(x, t, x + s, t + s, dpf(2f), phBox)
                val tw = phText.measureText("TV")
                c.line("TV", x + (s - tw) / 2, t + s / 2 - (phText.descent() + phText.ascent()) / 2, phText, tw)
            }
            return
        }
        val s = minOf(w / b.width, h / b.height)
        val bw = b.width * s; val bh = b.height * s
        dst.set((l + (w - bw) / 2).toInt(), (t + (h - bh) / 2).toInt(), (l + (w + bw) / 2).toInt(), (t + (h + bh) / 2).toInt())
        c.picture(b, null, dst, bmpPaint)
    }

    // ---- touch

    private val scroller = OverScroller(ctx)
    private var flingBase = 0L
    private var flingRowBase = 0f
    private val gestures = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean { scroller.forceFinished(true); return true }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            viewStart += (dx * msPerPx).toLong()
            clampTime()
            rowScroll += dy; clampRows(); invalidate()
            parent?.requestDisallowInterceptTouchEvent(true)
            return true
        }
        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            flingBase = viewStart; flingRowBase = rowScroll
            scroller.fling(0, 0, -vx.toInt(), -vy.toInt(), -100_000, 100_000, -100_000, 100_000)
            postInvalidateOnAnimation(); return true
        }
        override fun onSingleTapUp(e: MotionEvent): Boolean { tap(e, false); return true }
        override fun onLongPress(e: MotionEvent) { if (e.y >= headerH) Haptics.long(this@EpgGrid); tap(e, true) }
    })

    private fun clampTime() {
        val now = Time.now()
        viewStart = viewStart.coerceIn(now - maxOf(7, App.prefs.epgPastDays) * 86_400_000L, now + App.prefs.epgDays * 86_400_000L)
    }

    /** A tap on the channel [ch] of row [r], or a long one. */
    private fun pickChannel(r: Int, ch: Channel, long: Boolean) {
        focusRow = r; focusTime = Time.now(); invalidate(); notifyFocus()
        if (long) onLongClick?.invoke(ch, focusedProgram()) else onChannelClick?.invoke(ch) ?: onClick?.invoke(ch, Epg.now(ch))
    }

    private fun tap(e: MotionEvent, long: Boolean) {
        if (e.y < headerH) return
        val r = ((e.y - headerH + rowScroll) / step).toInt()
        val ch = channels.getOrNull(r) ?: return
        if (e.x < chW) { pickChannel(r, ch, long); return }
        val t = viewStart + ((e.x - gridLeft) * msPerPx).toLong()
        val same = r == focusRow && focusedProgram().let { p -> p != null && t >= p.start && t < p.stop || p == null && floorHour(t) == floorHour(focusTime) }
        focusRow = r; focusTime = t
        invalidate(); notifyFocus()
        if (long) onLongClick?.invoke(ch, focusedProgram())
        else if (same || tapOpens) onClick?.invoke(ch, focusedProgram())
    }

    override fun onTouchEvent(e: MotionEvent): Boolean = gestures.onTouchEvent(e) || super.onTouchEvent(e)

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            viewStart = flingBase + (scroller.currX * msPerPx).toLong(); clampTime()
            rowScroll = flingRowBase + scroller.currY; clampRows()
            postInvalidateOnAnimation()
        }
    }
}
