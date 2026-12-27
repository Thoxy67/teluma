package com.thoxy.teluma.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.util.DrawnView
import com.thoxy.teluma.util.Rtl
import com.thoxy.teluma.util.T
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.dpf
import com.thoxy.teluma.util.drawIcon
import com.thoxy.teluma.util.drawUpright
import com.thoxy.teluma.util.fill
import com.thoxy.teluma.util.picture
import com.thoxy.teluma.util.round
import com.thoxy.teluma.util.textAt
import com.thoxy.teluma.util.tp

// The pieces of the player, measured on the reference at 1920x1080 (1 dp = 2 px).

private const val WHITE = 0xFFFFFFFF.toInt()
private const val GREY = 0xFFA7A8A9.toInt()
private const val PILL = 0xFFE0E2E4.toInt()
/** a greyed menu button (the reference's disabled grey) */
private const val DIM_OFF = 0xFF5D5F61.toInt()
/** record dot: red in the controls, and the "recording" dot of the info panel */
const val REC_RED = 0xFFE53935.toInt()
private const val REC_RED_OFF = 0xFF6B2A2A.toInt()
private fun isOk(k: Int) = k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER || k == KeyEvent.KEYCODE_NUMPAD_ENTER

/**
 * The menu of the player (Menu key, or Down from the cards): round icons with their label or current value underneath, as
 * far apart as their words need (the reference 6.0), in the middle of the screen. The focused one says above it what its
 * value is about. A row too long for the screen scrolls around the focused button; the row wraps.
 */
class MenuBar(ctx: Context) : DrawnView(ctx) {
    /** [enabled] false: greyed and inert (Picture-in-picture on a device without it) */
    class Btn(val icon: Int, val label: String, /** what [label] is the value of ("Subtitles" for "Off"); empty: it says it itself */ val name: String = "", val action: () -> Unit) { var enabled = true }

    var buttons: List<Btn> = emptyList()
        set(v) { field = v; focus = focus.coerceIn(0, (v.size - 1).coerceAtLeast(0)); layouts.clear(); cells = FloatArray(v.size) { cell(v[it]) }; invalidate() }
    var focus = 0
        set(v) { field = v; invalidate() }
    var onActivity: (() -> Unit)? = null
    /** the width of each button */
    private var cells = FloatArray(0)
    private val icons = HashMap<Int, Drawable?>()
    private val layouts = HashMap<String, StaticLayout>()
    private val white = fill(T.pill(PILL))
    /** the disc of the other buttons (the reference 6.0) */
    private val rest = fill(0x1FFFFFFF)
    private val tF = tp(12f, WHITE)
    private val t = tp(12f, GREY)
    private val tOff = tp(12f, DIM_OFF)
    private val tName = tp(14f, WHITE).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL); setShadowLayer(dpf(3f), 0f, 0f, 0xC0000000.toInt()) }
    private var pressed = false

    init { isFocusable = true; isClickable = true; defaultFocusHighlightEnabled = false }

    /** as wide as its longest word, which is never cut in two */
    private fun cell(b: Btn): Float = ((b.label.split(' ').maxOfOrNull { t.measureText(it) } ?: 0f) + dpf(14f)).coerceIn(dpf(68f), dpf(106f))

    /** how many of [l] fit in [room] pixels, the last place left to [more] */
    fun fitting(l: List<Btn>, more: Btn, room: Float): Int {
        val free = room - dpf(40f)
        if (l.sumOf { cell(it).toDouble() } <= free) return l.size
        var x = cell(more); var n = 0
        while (n < l.size && x + cell(l[n]) <= free) x += cell(l[n++])
        return n
    }

    /** the middle of button [i] before the row scrolls */
    private fun mid(i: Int): Float { var x = 0f; for (j in 0 until i) x += cells[j]; return x + cells[i] / 2 }

    /** what is taken off [mid] to have a button on the screen: the row in the middle, or scrolled for the focused one */
    private fun scroll(): Float {
        val total = cells.sum()
        if (total <= width - dpf(40f) || cells.isEmpty()) return (total - width) / 2
        return (mid(focus) - width / 2f).coerceIn(-dpf(20f), total + dpf(20f) - width)
    }

    private fun label(text: String, f: Boolean, on: Boolean, w: Int): StaticLayout = layouts.getOrPut((if (!on) "2" else if (f) "1" else "0") + w + text) {
        // two lines at most, the second cut with an ellipsis ("Anglais" / "Son surround 5..."), as the reference does
        StaticLayout.Builder.obtain(text, 0, text.length, if (!on) tOff else if (f) tF else t, w).setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setMaxLines(2).setEllipsize(android.text.TextUtils.TruncateAt.END).build()
    }

    override fun onDraw(c: Canvas) {
        val sx = scroll()
        val cy = height - dpf(68f)
        for ((i, b) in buttons.withIndex()) {
            val cx = mid(i) - sx
            if (cx < -dpf(60f) || cx > width + dpf(60f)) continue
            val f = i == focus && hasFocus()
            c.drawCircle(cx, cy, dpf(18f), if (f) white else rest)
            c.drawIcon(icons.getOrPut(b.icon) { context.getDrawable(b.icon) }, cx - dpf(10f), cy - dpf(10f), dpf(20f),
                if (!b.enabled) DIM_OFF else if (f) T.onPill(0xFF000000.toInt()) else GREY)
            label(b.label, f, b.enabled, (cells[i] - dpf(6f)).toInt()).let { l -> c.save(); c.translate(cx - l.width / 2f, height - dpf(44f)); l.drawUpright(c); c.restore() }
            if (f && b.name.isNotEmpty()) tName.measureText(b.name).let { w -> c.textAt(b.name, (cx - w / 2).coerceIn(dpf(20f), (width - dpf(20f) - w).coerceAtLeast(dpf(20f))), cy - dpf(32f), tName, w + 2) }
        }
        nodes.drawn()
    }

    private val nodes = DrawnNodes(this, object : DrawnItems {
        override fun ids() = buttons.indices.filter { box(it, spokenBox) }
        override fun box(id: Int, out: RectF): Boolean {
            if (id !in buttons.indices) return false
            val cx = mid(id) - this@MenuBar.scroll()
            out.set(cx - cells[id] / 2, height - dpf(92f), cx + cells[id] / 2, height.toFloat())
            return out.right > 0 && out.left < width
        }
        override fun label(id: Int) = buttons.getOrNull(id)?.let { if (it.name.isEmpty()) it.label else spoken(it.name, it.label) } ?: ""
        override val current get() = focus
        override fun enabled(id: Int) = buttons.getOrNull(id)?.enabled == true
        override fun click(id: Int, long: Boolean) { buttons.getOrNull(id)?.let { focus = id; if (it.enabled) it.action() } }
    })
    private val spokenBox = RectF()

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        onActivity?.invoke()
        val n = buttons.size
        if (n == 0) return super.onKeyDown(keyCode, event)
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> { focus = (focus + n - 1) % n; return true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { focus = (focus + 1) % n; return true }
        }
        if (isOk(keyCode)) { if (event.repeatCount == 0) pressed = true; return true }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (isOk(keyCode)) { if (pressed) buttons.getOrNull(focus)?.takeIf { it.enabled }?.action?.invoke(); pressed = false; return true }
        return super.onKeyUp(keyCode, event)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
        if (e.action == android.view.MotionEvent.ACTION_UP) {
            val x = e.x + scroll()
            val i = buttons.indices.firstOrNull { x >= mid(it) - cells[it] / 2 && x < mid(it) + cells[it] / 2 } ?: -1
            buttons.getOrNull(i)?.let { focus = i; if (it.enabled) it.action() }
        }
        return true
    }

    override fun onFocusChanged(g: Boolean, d: Int, r: Rect?) { super.onFocusChanged(g, d, r); pressed = false; invalidate() }
}

/**
 * A row of cards 118x90 dp, 126 dp apart: the first row of the player panel (TV guide, History, the recent channels, Clear)
 * and the channels offered while a number is typed, or the episodes of the season. The focused card has a light outline (the
 * reference 6.0), is drawn a little larger and stays at the left.
 */
class CardStrip(ctx: Context) : DrawnView(ctx) {
    /** [icon] + [label]: a button; [name] set: a channel with its programme [sub]; else a recent channel ([logo], [sub]). */
    class Item(val icon: Int = 0, val label: String = "", val logo: String? = null, val name: String? = null, val sub: String? = null,
               val progress: Float = -1f, val tag: Any? = null,
               /** [sub] says there is no programme information: grey, not the highlight blue of a title */
               val noInfo: Boolean = false,
               /** [logo] is a picture: it fills the top of the card */
               val picture: Boolean = false, val action: () -> Unit)

    private companion object { /** the focused card, and what it takes on each side */ const val BIG = 1.05f; const val GROW = (BIG - 1f) / 2 }

    var items: List<Item> = emptyList()
        set(v) { field = v; focus = focus.coerceIn(0, (v.size - 1).coerceAtLeast(0)); invalidate() }
    var focus = 0
        set(v) { field = v; invalidate(); onFocusChange?.invoke() }
    var onActivity: (() -> Unit)? = null
    var onFocusChange: (() -> Unit)? = null
    /**
     * false: the focused card stays at the left (the player's strips); true: the cards stay in place until the focused one
     * reaches the middle of the screen, which then keeps it there (the reference's search results)
     */
    var centred = false
    private val loc = IntArray(2)
    private val icons = HashMap<Int, Drawable?>()
    private val bg = fill(T.ui(0xD91B1E21.toInt()))
    private val bgF = fill(0xF2303336.toInt())
    private val barBg = fill(0x59FFFFFF)
    private val barFg = fill(0xFFE0E2E4.toInt())
    private val tLabel = tp(16f, WHITE)
    private val tName = tp(14f, WHITE, true)
    private val tSub = tp(14f, 0xFF90CAF9.toInt()).apply { typeface = Typeface.create("sans-serif-condensed", Typeface.NORMAL) }
    private val tSubDim = tp(14f, 0xFF757575.toInt()).apply { typeface = Typeface.create("sans-serif-condensed", Typeface.NORMAL) }
    private val nameMq = com.thoxy.teluma.util.Marquee(this)
    private val subMq = com.thoxy.teluma.util.Marquee(this)
    private val bmp = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dst = Rect()
    private val src = Rect()
    private val shape = android.graphics.Path()
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = 0xFFE0E2E4.toInt(); strokeWidth = dpf(1.5f) }
    private val pitch get() = dpf(126f)

    /** the picture of an episode, cut to the shape of its place */
    private fun cover(c: Canvas, url: String?, l: Float, t: Float, w: Float, h: Float) {
        val b = App.images.get(url, w.toInt(), h.toInt(), this) ?: return
        val s = maxOf(w / b.width, h / b.height)
        val cw = (w / s).toInt(); val ch = (h / s).toInt()
        src.set((b.width - cw) / 2, (b.height - ch) / 2, (b.width + cw) / 2, (b.height + ch) / 2)
        dst.set(l.toInt(), t.toInt(), (l + w).toInt(), (t + h).toInt())
        c.picture(b, src, dst, bmp)
    }
    private var pressed = false

    init { isFocusable = true; isClickable = true; defaultFocusHighlightEnabled = false }

    private fun logo(c: Canvas, url: String?, l: Float, t: Float, w: Float, h: Float) {
        val b = App.images.get(url, w.toInt(), h.toInt(), this)
            ?: run { if (url.isNullOrBlank() || App.images.missing(url, w.toInt())) LogoPlaceholder.draw(c, l, t, w, h); return }
        val s = minOf(w / b.width, h / b.height)
        val bw = b.width * s; val bh = b.height * s
        dst.set((l + (w - bw) / 2).toInt(), (t + (h - bh) / 2).toInt(), (l + (w + bw) / 2).toInt(), (t + (h + bh) / 2).toInt())
        c.picture(b, null, dst, bmp)
    }

    override fun onDraw(c: Canvas) {
        val top = dpf(8f)
        val w = dpf(118f); val h = dpf(90f)
        val active = hasFocus() || looksFocused
        // the focused card grows a little: its neighbours move aside so the 8 dp gap stays
        // (the reference leaves them in place, almost touching it: a deviation asked for)
        val grow = if (active) w * GROW else 0f
        val scroll = scrolled()
        for ((i, it) in items.withIndex()) {
            val x = dpf(40f) + i * pitch - scroll + (if (i > focus) grow else if (i < focus) -grow else 0f)
            if (x + w < -dpf(20f) || x > width) continue
            val f = i == focus && active
            c.save()
            if (f) c.scale(BIG, BIG, x + w / 2, top + h / 2)
            c.save()
            shape.rewind(); shape.addRoundRect(x, top, x + w, top + h, dpf(T.R_ROW), dpf(T.R_ROW), android.graphics.Path.Direction.CW)
            c.clipPath(shape)
            c.drawRect(x, top, x + w, top + h, if (f) bgF else bg)
            if (it.icon != 0) {
                c.drawIcon(icons.getOrPut(it.icon) { context.getDrawable(it.icon) }, x + dpf(37f), top + dpf(12.5f), dpf(44f), WHITE)
                val tw = tLabel.measureText(it.label).coerceAtMost(w - dpf(12f))
                c.textAt(it.label, x + (w - tw) / 2, top + dpf(67f), tLabel, w - dpf(12f))
            } else {
                // the focused card scrolls the texts that do not fit, as the reference does
                if (it.name != null) {
                    if (it.picture) cover(c, it.logo, x, top, w, dpf(48f)) else logo(c, it.logo, x + dpf(12f), top + dpf(6f), dpf(94f), dpf(40f))
                    nameMq.draw(c, it.name, x + dpf(8f), top + dpf(57.5f), tName, w - dpf(16f), if (f) (it.tag ?: it.logo to it.sub) else null)
                } else logo(c, it.logo, x + dpf(12f), top + dpf(12f), dpf(94f), dpf(47f))
                subMq.draw(c, it.sub, x + dpf(8f), top + dpf(76.5f), if (it.noInfo) tSubDim else tSub, w - dpf(16f), if (f) (it.tag ?: it.logo to it.sub) else null)
                if (it.progress >= 0f) {
                    c.drawRect(x, top + dpf(88f), x + w, top + h, barBg)
                    c.drawRect(x, top + dpf(88f), x + w * it.progress.coerceIn(0f, 1f), top + h, barFg)
                }
            }
            c.restore()
            if (f) c.drawRoundRect(x, top, x + w, top + h, dpf(T.R_ROW), dpf(T.R_ROW), outline)
            c.restore()
        }
        nodes.drawn()
    }

    private val nodes = DrawnNodes(this, object : DrawnItems {
        override fun ids() = items.indices.filter { box(it, spokenBox) }
        override fun box(id: Int, out: RectF): Boolean {
            if (id !in items.indices) return false
            val x = if (id == focus) focusedLeft() else dpf(40f) + id * pitch - scrolled()
            out.set(x, dpf(8f), x + dpf(118f), dpf(98f))
            return out.right > 0 && out.left < width
        }
        // a recent channel shows its logo only
        override fun label(id: Int) = items.getOrNull(id)?.let { if (it.icon != 0) it.label else spoken(it.name ?: (it.tag as? Channel)?.name, it.sub) } ?: ""
        override val current get() = focus
        override fun canLongClick(id: Int) = onMenu != null
        override fun click(id: Int, long: Boolean) { items.getOrNull(id)?.let { focus = id; if (long) onMenu?.invoke() else it.action() } }
    })
    private val spokenBox = RectF()

    /** how far the row is scrolled for the focused card */
    private fun scrolled(): Float {
        if (!centred) return focus * pitch
        getLocationOnScreen(loc)
        // how far the row starts from the start of the screen (Android gives the right corner of a mirrored view)
        val from = Rtl.mirror(loc[0], rootView.width, mirrored)
        // at the end of the row the last card stops at the right edge (36 px from it, reference) instead of the middle
        val end = (from + dpf(40f) + (items.size - 1) * pitch + dpf(118f) * (1f + GROW) - (rootView.width - rpf(36f))).coerceAtLeast(0f)
        return (dpf(40f) + focus * pitch + dpf(118f) / 2 - (rootView.width / 2f - from)).coerceIn(0f, end)
    }

    /** drawn as focused while a menu of the focused card has the keys */
    var looksFocused = false
        set(v) { field = v; invalidate() }
    /** long OK or Menu on a card (the search results' channel menu); null: a long OK is an OK */
    var onMenu: (() -> Unit)? = null
    private var longFired = false

    /** left edge of the focused card as drawn (it is drawn 12.7 % larger), in this view's pixels */
    fun focusedLeft(): Float {
        val w = dpf(118f)
        if (!hasFocus() && !looksFocused) return dpf(40f) + focus * pitch
        return dpf(40f) + focus * pitch - scrolled() - w * GROW
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        onActivity?.invoke()
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> { if (focus > 0) focus--; return true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { if (focus < items.size - 1) focus++; return true }
            KeyEvent.KEYCODE_MENU -> if (onMenu != null && items.isNotEmpty()) { if (event.repeatCount == 0) onMenu?.invoke(); return true }
        }
        if (isOk(keyCode)) {
            if (event.repeatCount == 0) { pressed = true; longFired = false }
            else if (pressed && !longFired && onMenu != null && ListPane.heldLong(event)) { longFired = true; onMenu?.invoke() }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (isOk(keyCode)) { if (pressed && !longFired) items.getOrNull(focus)?.action?.invoke(); pressed = false; longFired = false; return true }
        return super.onKeyUp(keyCode, event)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
        if (e.action == android.view.MotionEvent.ACTION_UP) {
            val i = focus + Math.floorDiv((e.x - dpf(40f)).toInt(), pitch.toInt())
            items.getOrNull(i)?.let { focus = i; it.action() }
        }
        return true
    }

    override fun onFocusChanged(g: Boolean, d: Int, r: Rect?) { super.onFocusChanged(g, d, r); pressed = false; nameMq.reset(); subMq.reset(); invalidate() }
}

/**
 * Playback controls under the seek bar (catch-up, time-shift, pause, movies): position / duration on the left,
 * previous · rewind · play/pause · forward · next in the middle, watch from start · live · record on the right.
 * The buttons sit on discs, those that cannot be used in a ring, play / pause larger and the ones on the right on one bar (the
 * reference 6.0). The buttons on the right say what they do when they have the focus.
 * Not a DrawnView: transport buttons and the times beside the seek bar are the same way round in every language (util/Rtl.kt).
 */
class PlayControls(ctx: Context) : View(ctx) {
    companion object { const val PREV = 0; const val RW = 1; const val PLAY = 2; const val FF = 3; const val NEXT = 4; const val RESTART = 5; const val LIVE = 6; const val REC = 7 }

    var paused = false
        set(v) { if (field != v) { field = v; invalidate() } }
    var position = ""
    var total = ""
    /** what the seek keys asked for, after the times ("[+01:00]") */
    var shift = ""
        set(v) { if (field != v) { field = v; invalidate() } }
    /** the picture is at the live edge: the live button is lit */
    var live = false
        set(v) { if (field != v) { field = v; invalidate() } }
    /** when a movie will be over, after its times ("Ends at 22:40") */
    var ends = ""
    /** a movie: watch from the beginning sits at the right edge (no live / record buttons there) */
    var restartRight = false
    /** which buttons exist / can be used now */
    var shown: (Int) -> Boolean = { true }
    var enabled: (Int) -> Boolean = { true }
    var labels: (Int) -> String? = { null }
    /** a recording of this channel runs: the record button is red */
    var recording = false
        set(v) { if (field != v) { field = v; invalidate() } }
    var onAction: ((Int) -> Unit)? = null
    var onActivity: (() -> Unit)? = null
    var focus = PLAY
        set(v) { field = v; invalidate() }
    private val white = fill(T.pill(PILL))
    private val tPos = tp(16f, WHITE)
    private val tTot = tp(16f, GREY)
    private val tEnds = tp(13f, GREY)
    private val tLabel = tp(12f, WHITE)
    private val tLive = tp(9f, WHITE, true)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dpf(1.5f) }
    private val dot = fill(WHITE)
    private val disc = fill(0x26FFFFFF)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dpf(1f); color = 0x33FFFFFF }
    private val ic = intArrayOf(com.thoxy.teluma.R.drawable.ic_prev, com.thoxy.teluma.R.drawable.ic_rewind, com.thoxy.teluma.R.drawable.ic_play,
        com.thoxy.teluma.R.drawable.ic_forward, com.thoxy.teluma.R.drawable.ic_next, com.thoxy.teluma.R.drawable.ic_replay).map { ctx.getDrawable(it) }
    private val icPause = ctx.getDrawable(com.thoxy.teluma.R.drawable.ic_pause)
    private var pressed = false

    init { isFocusable = true; isClickable = true; defaultFocusHighlightEnabled = false }

    private fun cx(i: Int) = if (i <= NEXT) width / 2f + (i - 2) * dpf(50f) else if (restartRight) width - dpf(57f) else width - dpf(134f) + (i - RESTART) * dpf(38f)

    private fun radius(i: Int) = dpf(if (i == PLAY) 22f else 17f)

    override fun onDraw(c: Canvas) {
        val cy = dpf(26f)
        c.textAt(position, dpf(40f), cy - dpf(0.5f), tPos, dpf(140f))
        if (total.isNotEmpty()) c.textAt(" / $total", dpf(40f) + tPos.measureText(position), cy - dpf(0.5f), tTot, dpf(160f))
        if (ends.isNotEmpty() && shift.isEmpty()) c.textAt(ends, dpf(40f) + tPos.measureText(position) + tTot.measureText(" / $total") + dpf(16f), cy - dpf(0.5f), tEnds, dpf(140f))
        if (shift.isNotEmpty()) c.textAt(shift, dpf(40f) + tPos.measureText(position) + tTot.measureText(" / $total") + dpf(9f), cy - dpf(0.5f), tPos, dpf(160f))
        if (!restartRight) (RESTART..REC).filter { shown(it) }.let { r ->
            if (r.isNotEmpty()) c.round(cx(r.first()) - dpf(19f), cy - dpf(19f), cx(r.last()) + dpf(19f), cy + dpf(19f), dpf(19f), disc)
        }
        for (i in PREV..REC) {
            if (!shown(i)) continue
            val x = cx(i)
            val f = i == focus && hasFocus()
            val on = enabled(i)
            if (f) c.drawCircle(x, cy, radius(i), white)
            else if (i <= NEXT || restartRight) { if (on) c.drawCircle(x, cy, radius(i), disc) else c.drawCircle(x, cy, radius(i) - dpf(0.5f), ring) }
            val col = if (f) T.onPill(0xFF000000.toInt()) else if (on) 0xFFC4C5C6.toInt() else 0xFF5C5E60.toInt()
            when (i) {
                LIVE -> {
                    val lc = if (live && !f) 0xFF90CAF9.toInt() else col
                    stroke.color = lc; tLive.color = lc
                    c.drawRoundRect(x - dpf(13f), cy - dpf(8f), x + dpf(13f), cy + dpf(8f), dpf(2.5f), dpf(2.5f), stroke)
                    c.textAt("LIVE", x - tLive.measureText("LIVE") / 2, cy, tLive, dpf(40f))
                }
                // the dot of the record button is red (the reference draws it grey: a deviation asked for), dimmed when it cannot be used
                REC -> { dot.color = if (on) REC_RED else REC_RED_OFF; c.drawCircle(x, cy, dpf(7f), dot) }
                else -> dpf(if (i == PLAY) 28f else 20f).let { z -> c.drawIcon(if (i == PLAY && !paused) icPause else ic[i], x - z / 2, cy - z / 2, z, col) }
            }
            if (f) labels(i)?.let { l ->
                val tw = tLabel.measureText(l)
                // reference: the label's text starts 8 dp under the circle, clear of the cards row that peeks below
                c.textAt(l, (x - tw / 2).coerceIn(dpf(16f), width - dpf(40f) - tw), dpf(56f), tLabel, tw + 2)
            }
        }
        nodes.drawn()
    }

    private val nodes = DrawnNodes(this, object : DrawnItems {
        override fun ids() = (PREV..REC).filter { shown(it) }
        override fun box(id: Int, out: RectF): Boolean {
            if (id !in PREV..REC || !shown(id)) return false
            out.set(cx(id) - radius(id), dpf(4f), cx(id) + radius(id), dpf(48f))
            return true
        }
        // the buttons of the middle show no label
        override fun label(id: Int): String = labels(id) ?: when (id) {
            PREV -> context.getString(R.string.wz_back)
            RW -> context.getString(R.string.m_rewind, App.prefs.seekBackSec)
            FF -> context.getString(R.string.m_forward, App.prefs.seekFwdSec)
            NEXT -> context.getString(R.string.m_next)
            PLAY -> context.getString(if (paused) R.string.ctl_play else R.string.ctl_pause)
            else -> ""
        }
        override val current get() = focus
        override fun enabled(id: Int) = this@PlayControls.enabled(id)
        override fun state(id: Int) = if (id == REC && recording) context.getString(R.string.recording_running) else null
        override fun click(id: Int, long: Boolean) { focus = id; onAction?.invoke(id) }
    })

    private fun move(d: Int): Boolean {
        var i = focus + d
        while (i in PREV..REC) { if (shown(i) && enabled(i)) { focus = i; return true }; i += d }
        return true
    }

    /** Puts the focus on play / pause, or on the nearest usable button. */
    fun focusDefault() { focus = PLAY; if (!(shown(PLAY) && enabled(PLAY))) move(1) }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        onActivity?.invoke()
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> return move(-1)
            KeyEvent.KEYCODE_DPAD_RIGHT -> return move(1)
        }
        if (isOk(keyCode)) {
            // rewind / forward repeat while OK is held
            if (event.repeatCount == 0) pressed = true
            if (pressed && (focus == RW || focus == FF) && enabled(focus)) onAction?.invoke(focus)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (isOk(keyCode)) {
            if (pressed && focus != RW && focus != FF && enabled(focus)) onAction?.invoke(focus)
            pressed = false; return true
        }
        return super.onKeyUp(keyCode, event)
    }

    override fun onFocusChanged(g: Boolean, d: Int, r: Rect?) { super.onFocusChanged(g, d, r); pressed = false; invalidate() }
}

/**
 * Cards of the player at the bottom right (tracks, audio offset, subtitles, display mode, sleep timer):
 * 320 dp wide, at the bottom right, 16 dp from the edges and as tall as its rows (the reference 6.0): a title in 64 dp, then
 * rows of 40 dp on cards, a note or a space between two cards.
 */
class PlayerPopup(private val act: MainActivity) {
    class Row(val kind: Int, val label: String = "", val checked: Boolean = false, val h: Int = 40,
              val value: (() -> String)? = null, val on: (() -> Boolean)? = null, val step: ((Int) -> Unit)? = null, val icon: Int = 0, val action: (() -> Unit)? = null)

    companion object {
        const val RADIO = 0; const val TEXT = 1; const val NOTE = 2; const val SWITCH = 3; const val STEPPER = 4; const val SPACE = 5
        val CARD get() = T.ui((T.FLOAT and 0xFFFFFF) or 0xE0000000.toInt())
        const val W = 320
        private const val HEAD = 64f
    }

    private var rows: List<Row> = emptyList()
    private var title = ""
    val isOpen get() = view.visibility == View.VISIBLE
    var onClose: (() -> Unit)? = null
    /** rebuilt after a choice, so the radio buttons follow */
    private var builder: (() -> List<Row>)? = null

    private val list = object : DrawnView(act) {
        var focus = 0
        /** 0: the "less" button of a stepper, 1: "more" */
        var side = 0
        private var scroll = 0f
        private val pill = fill(T.pill(PILL))
        private val tTitle = tp(20f, WHITE).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
        private val t = tp(14f, WHITE); private val tF = tp(14f, T.onPill(0xFF000000.toInt()))
        private val tNote = tp(11f, GREY)
        private val tVal = tp(13f, GREY)
        private val icons = HashMap<Int, Drawable?>()
        private val card = fill(0x10FFFFFF)
        private val tValue = tp(20f, WHITE)
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dpf(2f) }
        private val dot = fill(WHITE)
        private val track = fill(0x4DFFFFFF); private val thumb = fill(0xFFBDBDBD.toInt())
        private val icL = act.getDrawable(com.thoxy.teluma.R.drawable.ic_chevron_left)
        private val icR = act.getDrawable(com.thoxy.teluma.R.drawable.ic_chevron_right)
        private val layouts = HashMap<String, StaticLayout>()
        private var pressed = false

        init { isFocusable = true; defaultFocusHighlightEnabled = false }

        private fun focusable(r: Row) = r.kind != NOTE && r.kind != SPACE
        private fun topOf(i: Int): Float { var y = 0f; for (j in 0 until i) y += heightOf(rows[j]); return y }
        private fun wrapped(text: String, p: TextPaint, w: Int) = layouts.getOrPut("${System.identityHashCode(p)}|$w|$text") { StaticLayout.Builder.obtain(text, 0, text.length, p, w).setIncludePad(false).build() }
        /** a choice too long for one line goes on to the next ones and its row grows (the reference's long track names) */
        private fun radioText(r: Row, p: TextPaint) = wrapped(r.label, p, dp(W - 88))
        private fun switchText(r: Row, p: TextPaint) = wrapped(r.label, p, dp(W - 100))
        private fun noteText(r: Row) = wrapped(r.label, tNote, dp(W - 48))
        private fun inCard(r: Row) = r.kind != NOTE && r.kind != SPACE
        private fun heightOf(r: Row): Float = when (r.kind) {
            RADIO -> maxOf(dpf(40f), dpf(23.5f) + radioText(r, t).height)
            SWITCH -> maxOf(dpf(40f), dpf(23.5f) + switchText(r, t).height)
            NOTE -> dpf(24f) + noteText(r).height
            else -> dpf(r.h.toFloat())
        }

        /** as tall as the rows, within the room there is */
        override fun onMeasure(ws: Int, hs: Int) {
            val h = (dpf(HEAD) + topOf(rows.size) + dpf(8f)).toInt()
            setMeasuredDimension(MeasureSpec.getSize(ws), if (MeasureSpec.getMode(hs) == MeasureSpec.UNSPECIFIED) h else h.coerceAtMost(MeasureSpec.getSize(hs)))
        }

        fun reset() {
            layouts.clear(); scroll = 0f; side = 0
            focus = rows.indexOfFirst { it.kind == RADIO && it.checked }.takeIf { it >= 0 } ?: rows.indexOfFirst { focusable(it) }.coerceAtLeast(0)
            invalidate()
        }

        fun keepFocus() { focus = focus.coerceIn(0, (rows.size - 1).coerceAtLeast(0)); layouts.clear(); invalidate() }

        override fun onDraw(c: Canvas) {
            c.textAt(title, dpf(24f), dpf(33f), tTitle, width - dpf(48f))
            val top0 = dpf(HEAD)
            // keep the focused row in view (long lists of tracks)
            val ft = topOf(focus); val fh = rows.getOrNull(focus)?.let { heightOf(it) } ?: 0f
            val room = height - top0 - dpf(8f)
            if (ft - scroll < 0) scroll = ft
            if (ft + fh - scroll > room) scroll = ft + fh - room
            c.save(); c.clipRect(0f, top0, width.toFloat(), height.toFloat())
            var y = top0 - scroll
            // a card behind each run of rows
            var j = 0
            while (j < rows.size) {
                if (!inCard(rows[j])) { j++; continue }
                val a = j
                while (j < rows.size && inCard(rows[j])) j++
                c.round(dpf(8f), y + topOf(a), width - dpf(8f), y + topOf(j), dpf(T.R_ROW), card)
            }
            for ((i, r) in rows.withIndex()) {
                val h = heightOf(r)
                val f = i == focus && hasFocus()
                val l = dpf(8f); val right = width - dpf(8f)
                val cy = y + h / 2
                if (y + h > top0 && y < height) when (r.kind) {
                    RADIO -> {
                        if (f) c.round(l, y, right, y + h, dpf(T.R_ROW), pill)
                        ring.color = if (f) T.onPill(0xFF000000.toInt()) else 0xFFCFD0D1.toInt(); dot.color = ring.color
                        c.drawCircle(dpf(36f), cy, dpf(9f), ring)
                        if (r.checked) c.drawCircle(dpf(36f), cy, dpf(5f), dot)
                        radioText(r, if (f) tF else t).let { sl -> c.save(); c.translate(dpf(64f), cy - dpf(0.5f) - sl.height / 2f); sl.drawUpright(c); c.restore() }
                    }
                    TEXT -> {
                        if (f) c.round(l, y, right, y + h, dpf(T.R_ROW), pill)
                        val x = if (r.icon != 0) dpf(56f) else dpf(24f)
                        if (r.icon != 0) c.drawIcon(icons.getOrPut(r.icon) { act.getDrawable(r.icon) }, dpf(24f), cy - dpf(10f), dpf(20f), if (f) T.onPill(0xFF000000.toInt()) else 0xFFC4C5C6.toInt())
                        // what it is set to, at the end of the row, in what the name leaves
                        val v = r.value?.invoke().orEmpty()
                        val room = right - dpf(16f) - x
                        val nw = minOf(t.measureText(r.label), if (v.isEmpty()) room else room * 0.65f)
                        c.textAt(r.label, x, cy - dpf(0.5f), if (f) tF else t, nw + 1)
                        if (v.isNotEmpty()) minOf(tVal.measureText(v), room - nw - dpf(12f)).let { vw -> tVal.color = if (f) T.onPill(0xFF3A3D40.toInt()) else GREY; c.textAt(v, right - dpf(16f) - vw, cy - dpf(0.5f), tVal, vw + 1) }
                    }
                    NOTE -> noteText(r).let { sl -> c.save(); c.translate(dpf(24f), cy - sl.height / 2f); sl.drawUpright(c); c.restore() }
                    SWITCH -> {
                        if (f) c.round(l, y, right, y + h, dpf(T.R_ROW), pill)
                        switchText(r, if (f) tF else t).let { sl -> c.save(); c.translate(dpf(24f), cy - sl.height / 2f); sl.drawUpright(c); c.restore() }
                        val on = r.on?.invoke() == true
                        // the switch of the settings panels
                        val sx = width - dpf(60f); val light = f && !T.SEL_ACCENT
                        track.color = if (on) T.ACCENT else if (light) 0xFFB7B8BA.toInt() else 0x52FFFFFF
                        thumb.color = if (on) WHITE else if (light) 0xFF707070.toInt() else 0xFFC0C0C0.toInt()
                        c.round(sx, cy - dpf(11f), sx + dpf(36f), cy + dpf(11f), dpf(11f), track)
                        if (on) c.drawCircle(sx + dpf(25f), cy, dpf(8f), thumb) else c.drawCircle(sx + dpf(11f), cy, dpf(6f), thumb)
                    }
                    STEPPER -> {
                        // the two buttons are 64 dp wide, 24 dp from the edges of the card
                        val bw = dpf(64f); val bl = dpf(24f); val br = width - dpf(24f)
                        if (f) { if (side == 0) c.round(bl, y, bl + bw, y + h, dpf(T.R_ROW), pill) else c.round(br - bw, y, br, y + h, dpf(T.R_ROW), pill) }
                        c.drawIcon(icL, bl + bw / 2 - dpf(12f), cy - dpf(12f), dpf(24f), if (f && side == 0) T.onPill(0xFF000000.toInt()) else WHITE)
                        c.drawIcon(icR, br - bw / 2 - dpf(12f), cy - dpf(12f), dpf(24f), if (f && side == 1) T.onPill(0xFF000000.toInt()) else WHITE)
                        val v = r.value?.invoke() ?: ""
                        c.textAt(v, (width - tValue.measureText(v)) / 2, cy, tValue, width.toFloat())
                    }
                }
                y += h
            }
            c.restore()
            nodes.drawn()
        }

        private val nodes: DrawnNodes = DrawnNodes(this, object : DrawnItems {
            override fun ids() = rows.indices.filter { rows[it].kind != SPACE && box(it, spokenBox) }
            override fun box(id: Int, out: RectF): Boolean {
                val r = rows.getOrNull(id) ?: return false
                val y = dpf(HEAD) - scroll + topOf(id)
                out.set(dpf(8f), y.coerceAtLeast(dpf(HEAD)), width - dpf(8f), y + heightOf(r))
                return out.bottom > dpf(HEAD) && out.top < height
            }
            // the steps have no words of their own: what they change is the title of the card
            override fun label(id: Int) = rows.getOrNull(id)?.let { if (it.kind == STEPPER) title else it.label } ?: ""
            override val current get() = focus
            override fun canClick(id: Int) = rows.getOrNull(id)?.let { focusable(it) } == true
            override fun checked(id: Int) = rows.getOrNull(id)?.let { when (it.kind) { RADIO -> it.checked; SWITCH -> it.on?.invoke() == true; else -> null } }
            override fun state(id: Int) = rows.getOrNull(id)?.value?.invoke()
            override fun range(id: Int) = if (rows.getOrNull(id)?.kind == STEPPER) Float.NaN else null
            override fun adjust(id: Int, dir: Int): Boolean { rows.getOrNull(id)?.step?.invoke(dir); invalidate(); return true }
            override fun click(id: Int, long: Boolean) {
                val r = rows.getOrNull(id) ?: return
                focus = id
                if (r.kind != STEPPER) pick(r) else { adjust(id, if (side == 0) -1 else 1); nodes.changed(id) }
            }
        })
        private val spokenBox = RectF()

        private fun pick(r: Row) {
            r.action?.invoke()
            builder?.let { b -> rows = b(); keepFocus(); requestLayout() }
        }

        private fun move(d: Int): Boolean {
            val n = rows.size
            if (n == 0) return true
            var i = focus
            for (k in 0 until n) { i = Math.floorMod(i + d, n); if (focusable(rows[i])) { focus = i; side = 0; invalidate(); return true } }
            return true
        }

        override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> return move(-1)
                KeyEvent.KEYCODE_DPAD_DOWN -> return move(1)
                KeyEvent.KEYCODE_DPAD_LEFT -> { if (rows.getOrNull(focus)?.kind == STEPPER) { side = 0; invalidate() }; return true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { if (rows.getOrNull(focus)?.kind == STEPPER) { side = 1; invalidate() }; return true }
            }
            if (isOk(keyCode)) {
                if (event.repeatCount == 0) pressed = true
                // the steps of the offset repeat while OK is held
                rows.getOrNull(focus)?.takeIf { pressed && it.kind == STEPPER }?.let { it.step?.invoke(if (side == 0) -1 else 1); invalidate(); nodes.changed(focus) }
                return true
            }
            return super.onKeyDown(keyCode, event)
        }

        override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
            if (isOk(keyCode)) {
                val r = rows.getOrNull(focus)
                if (pressed && r != null && r.kind != STEPPER) pick(r)
                pressed = false; return true
            }
            return super.onKeyUp(keyCode, event)
        }

        override fun onFocusChanged(g: Boolean, d: Int, r: Rect?) { super.onFocusChanged(g, d, r); pressed = false; invalidate() }
    }

    val view: FrameLayout = FrameLayout(act).apply {
        background = GradientDrawable().apply { setColor(CARD); cornerRadius = dpf(T.R_FLOAT) }
        clipToOutline = true
        visibility = View.GONE
        addView(list, FrameLayout.LayoutParams(-1, -2))
    }

    /** [build] gives the rows; it runs again after each choice. */
    fun open(title: String, build: () -> List<Row>) {
        this.title = title; builder = build; rows = build()
        // a screen reader says the title as the card opens
        if (android.os.Build.VERSION.SDK_INT >= 28) view.accessibilityPaneTitle = title
        list.reset(); list.requestLayout()
        view.visibility = View.VISIBLE
        list.requestFocus()
    }

    fun close() { if (!isOpen) return; view.visibility = View.GONE; builder = null; onClose?.invoke() }
    fun focus() { list.requestFocus() }
    /** The state behind the rows changed (the engine took the track that was picked): drawn again. */
    fun refresh() { builder?.let { b -> rows = b(); list.keepFocus(); list.requestLayout() } }
}
