package com.thoxy.teluma.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.RectF
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.widget.OverScroller
import com.thoxy.teluma.util.T
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.dpf
import com.thoxy.teluma.util.fill
import com.thoxy.teluma.util.round

/**
 * A list drawn in one view: no item views, no adapter, any number of rows.
 * D-pad moves the focus pill (the list scrolls to keep it inside), touch scrolls and flings.
 * With [anchor] set the pill stays where it is and the rows scroll under it (guided-step lists).
 */
open class ListPane(ctx: Context) : com.thoxy.teluma.util.DrawnView(ctx) {
    companion object {
        /** A key held for the system long-press time (the event says so, or its duration does). */
        fun heldLong(e: KeyEvent) = e.isLongPress || e.eventTime - e.downTime >= android.view.ViewConfiguration.getLongPressTimeout()
    }

    var count = 0
        set(v) { field = v; offs = null; if (focus >= v) focus = (v - 1).coerceAtLeast(0); if (anchor >= 0) ensureVisible(); clampScroll(); invalidate() }
    /** Per-row height (px); null = every row is [rowH]. Call [relayoutRows] when heights change. */
    var heightOf: ((Int) -> Int)? = null
        set(v) { field = v; offs = null; invalidate() }
    /** Rows that can't take the focus (section headers, notes): the D-pad skips them. */
    var focusable: ((Int) -> Boolean)? = null
    var focusPillColor: Int? = null
    /** colour of the pill of the [checked] row and of the focus pill of a pane without focus (null = the default) */
    var checkedPillColor: Int? = null
    private var offs: IntArray? = null
    /** Keys seen before the list's own handling (true = consumed): the reorder lists move rows with them. */
    var keyFilter: ((KeyEvent) -> Boolean)? = null
    /**
     * Reorder lists: rows for which this returns a colour (row, focused) get a frame of it instead of the focus pill,
     * and are drawn unfocused; 0 = the usual drawing.
     */
    var outlineOf: ((Int, Boolean) -> Int)? = null
    /** Rows drawn on a card, one card for each run of them (the menus and settings); null = no cards. */
    var inCard: ((Int) -> Boolean)? = null
    var cardColor = 0
        set(v) { field = v; cardPaint.color = v; invalidate() }
    private val cardPaint = fill(0)
    /** The rows fade out at the edge they scroll under, into this colour (the panel's own); 0 = cut off. */
    var fadeInto = 0
        set(v) { field = v; isVerticalFadingEdgeEnabled = v != 0; setFadingEdgeLength(dp(24)); invalidate() }
    override fun getSolidColor() = fadeInto
    override fun getTopFadingEdgeStrength() = if (fadeInto == 0) 0f else (scrollPos / dpf(24f)).coerceIn(0f, 1f)
    override fun getBottomFadingEdgeStrength() = if (fadeInto == 0) 0f else ((maxScroll() - scrollPos) / dpf(24f)).coerceIn(0f, 1f)

    // ---- touch interface only (docs/mobile.md): the press, the ends of the list, a card for each row
    private val ink = if (T.touch != null) PressInk(this) else null
    private val over = if (T.touch != null) Overscroll(this) else null
    private val segment = if (T.touch != null) SegmentShape() else null
    /** each row of [inCard] on a card of its own, close to the next, instead of one card for the run */
    var segments = false
    /** the corners at the ends of a run of [segments] */
    var segmentRadius = dpf(20f)
    /** pixels scrolled, told after the frame that shows them */
    var onScrolled: ((Int) -> Unit)? = null
    private var told = 0

    /** a sheet: the list at its top is pulled down (the distance, NaN while it moves, then the speed in pixels a second) */
    var onPullDown: ((Float, Float) -> Unit)? = null
    private var pullFrom = Float.NaN
    private var pullAt = 0f; private var pullTime = 0L; private var pullSpeed = 0f

    /** measured on the screen: the list moves with its sheet under the finger */
    private fun pulled(e: MotionEvent, dy: Float): Boolean {
        val l = onPullDown ?: return false
        if (pullFrom.isNaN()) { if (scrollPos > 0f || dy >= 0f) return false; pullFrom = e.rawY; pullAt = e.rawY; pullTime = e.eventTime; pullSpeed = 0f }
        if (e.eventTime > pullTime) { pullSpeed = (e.rawY - pullAt) * 1000f / (e.eventTime - pullTime); pullAt = e.rawY; pullTime = e.eventTime }
        l((e.rawY - pullFrom).coerceAtLeast(0f), Float.NaN)
        return true
    }
    private fun pullEnd(e: MotionEvent) {
        if (pullFrom.isNaN()) return
        val d = (e.rawY - pullFrom).coerceAtLeast(0f); pullFrom = Float.NaN
        onPullDown?.invoke(d, if (e.actionMasked == MotionEvent.ACTION_UP) pullSpeed else 0f)
    }

    private fun first(i: Int) = i == 0 || inCard?.invoke(i - 1) != true
    private fun last(i: Int) = i == count - 1 || inCard?.invoke(i + 1) != true
    /** what lies behind row [i] ([rect]) in its own shape */
    private fun back(c: Canvas, i: Int, p: android.graphics.Paint) {
        val s = segment
        if (s != null && segments && inCard?.invoke(i) == true) s.draw(c, rect, first(i), last(i), segmentRadius, p)
        else c.round(rect.left, rect.top, rect.right, rect.bottom, radius, p)
    }

    private val outlinePaint by lazy { android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { style = android.graphics.Paint.Style.STROKE; strokeWidth = dpf(1.5f) } }

    fun relayoutRows() { offs = null; if (anchor >= 0) ensureVisible(); clampScroll(); invalidate() }

    private fun h(i: Int) = heightOf?.invoke(i) ?: rowH

    /** top of row i (without padding), total = offsets()[count] */
    private fun offsets(): IntArray {
        offs?.let { return it }
        val o = IntArray(count + 1)
        for (i in 0 until count) o[i + 1] = o[i] + h(i) + gap
        offs = o
        return o
    }
    private fun topOf(i: Int) = offsets()[i]
    var rowH = dp(52)
        set(v) { if (field != v) { field = v; offs = null; invalidate() } }
    var gap = dp(2)
    var padH = dp(8)
    var padV = dp(8)
    /** room under the last row once scrolled to the end; -1 = [padV] */
    var padBottom = -1
    private val padB get() = if (padBottom >= 0) padBottom else padV
    var radius = dpf(8f)
    var focus = 0
        private set
    /** Row shown as "current" (e.g. the group being displayed) even when the list has no focus. */
    var checked = -1
        set(v) { field = v; invalidate() }
    /** Draw the focus pill even without view focus (touch mode / inactive panes show a dim pill). */
    var showFocusAlways = false

    var binder: (c: Canvas, i: Int, r: RectF, focused: Boolean) -> Unit = { _, _, _, _ -> }
    var onClick: ((Int) -> Unit)? = null
    var onLongClick: ((Int) -> Unit)? = null
    var onFocusChange: ((Int) -> Unit)? = null
    /** Return true to consume (e.g. open the panel to the left). */
    var onLeft: (() -> Boolean)? = null
    var onRight: (() -> Boolean)? = null
    var onMenu: (() -> Unit)? = null
    var wrap = false
    /** CH+/- and Page up/down move by one page (channel lists); off where the reference ignores them (settings, forms). */
    var pageKeys = true
    /** Top of the focused row, in px from the top of the view: the list scrolls so that it never moves (-1 = off). */
    var anchor = -1
        set(v) { if (field != v) { field = v; ensureVisible(); invalidate() } }
    /** With [anchor]: the anchor of each focused row instead (rows of different heights keep their label on one line). */
    var anchorOf: ((Int) -> Int)? = null
    /**
     * Side panels of the reference (leanback lists): the focused row is kept in the middle of the list, the list
     * stopping at both ends.
     */
    var centerFocus = false

    private var scrollPos = 0f
    /** pixels scrolled, for what is laid over a row */
    val scrolled get() = scrollPos.toInt()
    private val scroller = OverScroller(ctx)
    private val focusPaint = fill(T.pill(T.FOCUS))
    private val dimPaint = fill(T.SELECTED)
    private val rect = RectF()
    private var longFired = false
    private var pressed = false

    init {
        isFocusable = true
        isFocusableInTouchMode = false
        isClickable = true
        // the rows draw their own focus; without this Android lays a grey veil over the whole focused view
        defaultFocusHighlightEnabled = false
    }

    private val step get() = rowH + gap

    private fun canFocus(i: Int) = focusable?.invoke(i) ?: true

    /** next focusable row from i in direction d, or -1 */
    private fun nextFocusable(i: Int, d: Int): Int {
        var j = i
        while (j in 0 until count) { if (canFocus(j)) return j; j += d }
        return -1
    }

    fun setFocus(i: Int, center: Boolean = false) {
        if (count == 0) return
        var n = i.coerceIn(0, count - 1)
        if (!canFocus(n)) n = nextFocusable(n, 1).takeIf { it >= 0 } ?: nextFocusable(n, -1).takeIf { it >= 0 } ?: n
        val changed = n != focus
        focus = n
        if (center && !centerFocus) scrollPos = (topOf(n) - (height - h(n)) / 2f) else ensureVisible()
        clampScroll()
        invalidate()
        if (changed) onFocusChange?.invoke(n)
    }

    private fun ensureVisible() {
        if (anchor >= 0) { if (count > 0) { scroller.forceFinished(true); scrollPos = anchorScroll() }; return }
        if (height == 0 || count == 0) return
        val top = topOf(focus).toFloat()
        val hh = h(focus)
        if (centerFocus) { scrollPos = (padV + top + hh / 2f - height / 2f).coerceIn(0f, maxScroll()); return }
        // keep one row of context above and below the focus, like TV lists do
        val above = if (focus > 0) (h(focus - 1) + gap).toFloat() else 0f
        val below = if (focus < count - 1) (h(focus + 1) + gap).toFloat() else 0f
        if (top - above < scrollPos) scrollPos = top - above
        if (top + hh + below > scrollPos + height - padV - padB) scrollPos = top + hh + below - height + padV + padB
    }

    private fun anchorScroll() = focus.coerceIn(0, count - 1).let { f -> (padV + topOf(f) - (anchorOf?.invoke(f) ?: anchor)).toFloat() }

    private fun maxScroll() = (offsets()[count] - gap + padV + padB - height).toFloat().coerceAtLeast(0f)
    private fun clampScroll() { if (anchor < 0) scrollPos = scrollPos.coerceIn(0f, maxScroll()) }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { ensureVisible(); clampScroll() }

    override fun onDraw(c: Canvas) {
        if (count == 0) return
        val o = offsets()
        var first = 0
        while (first < count - 1 && padV + o[first + 1] - scrollPos < 0) first++
        val active = hasFocus() || showFocusAlways
        focusPillColor?.let { focusPaint.color = it }
        checkedPillColor?.let { dimPaint.color = it }
        if (!segments) inCard?.let { cards(c, o, first, it) }
        var i = first
        while (i < count) {
            val top = padV + o[i] - scrollPos
            if (top > height) break
            // row height from the cached offsets: heightOf may measure text, not something to redo for every frame
            rect.set(padH.toFloat(), top, (width - padH).toFloat(), top + (o[i + 1] - o[i] - gap))
            val f = i == focus && active
            val outline = outlineOf
            if (outline != null) {
                val col = outline(i, f && hasFocus())
                if (col != 0) {
                    outlinePaint.color = col
                    val in2 = outlinePaint.strokeWidth / 2
                    c.drawRoundRect(rect.left + in2, rect.top + in2, rect.right - in2, rect.bottom - in2, radius, radius, outlinePaint)
                    binder(c, i, rect, false)
                    i++; continue
                }
            }
            if (f) back(c, i, if (hasFocus()) focusPaint else dimPaint)
            else if (i == checked) back(c, i, dimPaint)
            else if (segments && inCard?.invoke(i) == true) back(c, i, cardPaint)
            ink?.over(i)?.let { p -> back(c, i, p) }
            binder(c, i, rect, f && hasFocus())
            i++
        }
        over?.glow(c)
        onScrolled?.let { l -> if (told != scrolled) { told = scrolled; post { l(told) } } }
        nodes.drawn()
    }

    /** The cards behind the rows on screen; one that goes on above or below is drawn past the edge, its corners out of sight. */
    private fun cards(c: Canvas, o: IntArray, first: Int, inCard: (Int) -> Boolean) {
        var i = first
        while (i < count && padV + o[i] - scrollPos <= height) {
            if (!inCard(i)) { i++; continue }
            var top = padV + o[i] - scrollPos
            if (i == first && i > 0 && inCard(i - 1)) top -= radius * 2
            while (i < count && inCard(i) && padV + o[i] - scrollPos <= height + radius * 2) i++
            c.round(padH.toFloat(), top, (width - padH).toFloat(), padV + o[i] - gap - scrollPos, radius, cardPaint)
        }
    }

    /** What a screen reader says of a row; null = the words its [binder] draws. */
    var labelOf: ((Int) -> String?)? = null
    /** Rows with a switch or a choice: whether it is on, null for the others. */
    var checkedOf: ((Int) -> Boolean?)? = null
    /** The row in use, where it is not the [checked] one (the play mark of the channel lists). */
    var selectedOf: ((Int) -> Boolean)? = null
    /** Titles of the rows under them. */
    var headingOf: ((Int) -> Boolean)? = null
    /** Greyed rows: false. */
    var enabledOf: ((Int) -> Boolean)? = null
    /** What the icons of a row say (favourite, locked, recorded). */
    var stateOf: ((Int) -> String?)? = null
    private val spoken by lazy { com.thoxy.teluma.util.SpokenCanvas() }
    private val spokenRect = RectF()

    private val nodes = DrawnNodes(this, object : DrawnItems {
        override fun ids(): List<Int> {
            val o = offsets()
            return (0 until count).filter { labelOf?.invoke(it) != "" && padV + o[it + 1] - gap - scrollPos > 0 && padV + o[it] - scrollPos < height }
        }
        override fun box(id: Int, out: RectF): Boolean {
            if (id !in 0 until count) return false
            val o = offsets()
            val top = padV + o[id] - scrollPos
            out.set(padH.toFloat(), top, (width - padH).toFloat(), top + (o[id + 1] - o[id] - gap))
            return out.bottom > 0 && out.top < height
        }
        override fun label(id: Int): String {
            labelOf?.invoke(id)?.let { return it }
            if (!box(id, spokenRect)) return ""
            binder(spoken, id, spokenRect, false)
            return spoken.take()
        }
        override val current get() = if (count > 0) focus else -1
        override fun canClick(id: Int) = onClick != null && canFocus(id)
        override fun canLongClick(id: Int) = onLongClick != null
        override fun checked(id: Int) = checkedOf?.invoke(id)
        override fun selected(id: Int) = selectedOf?.invoke(id) ?: (id == checked)
        override fun heading(id: Int) = headingOf?.invoke(id) == true
        override fun enabled(id: Int) = enabledOf?.invoke(id) != false
        override fun state(id: Int) = stateOf?.invoke(id)
        override fun click(id: Int, long: Boolean) = pick(id, long)
        override fun scroll(dir: Int): Boolean {
            val before = scrollPos
            // the pill of an anchored list never moves: the focus does
            if (anchor >= 0) setFocus(focus + dir * (height / step - 1).coerceAtLeast(1))
            else { scroller.forceFinished(true); scrollPos += dir * (height - rowH).coerceAtLeast(rowH); clampScroll(); invalidate() }
            return scrollPos != before
        }
    })

    /** A tap on row [i], or a long one. */
    private fun pick(i: Int, long: Boolean) {
        val changed = i != focus
        focus = i; invalidate()
        if (long) { onLongClick?.invoke(i); return }
        if (changed) onFocusChange?.invoke(i)
        onClick?.invoke(i)
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        invalidate()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyFilter?.invoke(event) == true) return true
        if (count == 0 && keyCode != KeyEvent.KEYCODE_DPAD_LEFT && keyCode != KeyEvent.KEYCODE_DPAD_RIGHT) return super.onKeyDown(keyCode, event)
        val page = (height / step - 1).coerceAtLeast(1)
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> {
                val n = nextFocusable(focus - 1, -1)
                if (n >= 0) setFocusExact(n) else if (wrap) setFocus(nextFocusable(count - 1, -1)) else return false; return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                val n = nextFocusable(focus + 1, 1)
                if (n >= 0) setFocusExact(n) else if (wrap) setFocus(nextFocusable(0, 1)) else return false; return true
            }
            KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_CHANNEL_UP -> { if (!pageKeys) return false; setFocus(focus - page); return true }
            KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> { if (!pageKeys) return false; setFocus(focus + page); return true }
            KeyEvent.KEYCODE_MOVE_HOME -> { setFocus(0); return true }
            KeyEvent.KEYCODE_MOVE_END -> { setFocus(count - 1); return true }
            KeyEvent.KEYCODE_MENU -> { val m = onMenu ?: return super.onKeyDown(keyCode, event); if (event.repeatCount == 0) m(); return true }
            KeyEvent.KEYCODE_DPAD_LEFT -> return onLeft?.invoke() ?: false
            KeyEvent.KEYCODE_DPAD_RIGHT -> return onRight?.invoke() ?: false
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_BUTTON_A -> {
                if (event.repeatCount == 0) { longFired = false; pressed = true }
                else if (pressed && !longFired && onLongClick != null && heldLong(event)) { longFired = true; onLongClick?.invoke(focus) }
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_BUTTON_A -> {
                if (pressed && !longFired && count > 0 && !event.isCanceled) {
                    // remotes that send no repeats while a key is held: judge the press by its duration
                    if (onLongClick != null && heldLong(event)) onLongClick?.invoke(focus) else onClick?.invoke(focus)
                }
                pressed = false
                longFired = false
                return true
            }
        }
        return super.onKeyUp(keyCode, event)
    }

    // ---- touch

    private val gestures = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean { scroller.forceFinished(true); return true }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            ink?.release()
            if (pulled(e2, dy)) return true
            scrollPos += dy
            over?.let { o -> val m = maxScroll(); if (m > 0f) if (scrollPos < 0) o.pull(scrollPos, e2) else if (scrollPos > m) o.pull(scrollPos - m, e2) }
            clampScroll(); invalidate(); parent?.requestDisallowInterceptTouchEvent(true); return true
        }
        override fun onShowPress(e: MotionEvent) { val i = rowAt(e.y); if (i >= 0 && onClick != null) ink?.press(i) }
        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (!pullFrom.isNaN()) return true
            scroller.fling(0, scrollPos.toInt(), 0, -vy.toInt(), 0, 0, 0, maxScroll().toInt()); postInvalidateOnAnimation(); return true
        }
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            val i = rowAt(e.y); if (i < 0) return false
            ink?.release(i); pick(i, false); return true
        }
        override fun onLongPress(e: MotionEvent) {
            val i = rowAt(e.y); if (i < 0) return
            if (onLongClick != null) Haptics.long(this@ListPane)
            pick(i, true)
        }
    })

    fun rowAt(y: Float): Int {
        val v = y + scrollPos - padV
        if (v < 0) return -1
        val o = offsets()
        for (i in 0 until count) if (v < o[i + 1]) return if (canFocus(i)) i else -1
        return -1
    }

    private fun setFocusExact(n: Int) {
        val changed = n != focus
        focus = n
        if (anchor >= 0 && isShown) {
            // the rows slide under the pill
            scroller.forceFinished(true)
            scroller.startScroll(0, scrollPos.toInt(), 0, (anchorScroll() - scrollPos).toInt(), 150)
        } else ensureVisible()
        clampScroll(); invalidate()
        if (changed) onFocusChange?.invoke(n)
    }

    /** Touches seen before the list's own handling (true = consumed): the reorder lists drag rows with them. */
    var touchFilter: ((MotionEvent) -> Boolean)? = null

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val done = touchFilter?.invoke(e) == true || gestures.onTouchEvent(e) || super.onTouchEvent(e)
        if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) { ink?.release(); over?.release(); pullEnd(e) }
        return done
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            scrollPos = scroller.currY.toFloat()
            if (anchor >= 0 && scroller.isFinished && count > 0) scrollPos = anchorScroll()
            // a fling that ends against the edge
            over?.let { o -> val m = maxScroll(); if (m > 0f && (scroller.finalY <= 0 && scrollPos <= 0f || scroller.finalY >= m && scrollPos >= m)) o.hit(scroller.currVelocity, scrollPos <= 0f) }
            clampScroll(); postInvalidateOnAnimation()
        }
    }
}
