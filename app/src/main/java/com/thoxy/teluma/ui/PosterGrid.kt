package com.thoxy.teluma.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.widget.OverScroller
import com.thoxy.teluma.App
import com.thoxy.teluma.util.DrawnView
import com.thoxy.teluma.util.T
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.dpf
import com.thoxy.teluma.util.fill
import com.thoxy.teluma.util.picture
import com.thoxy.teluma.util.round
import com.thoxy.teluma.util.textAt
import com.thoxy.teluma.util.tp

/** Poster wall for movies and series, drawn in one view (thousands of items scroll smoothly). */
class PosterGrid(ctx: Context) : DrawnView(ctx) {
    class Item(val title: String, val img: String?, val sub: String? = null, val progress: Float = 0f, val tag: Any? = null,
               /** a word on the poster ("New episodes") */
               val badge: String? = null)

    var items: List<Item> = emptyList()
        set(v) { field = v; focus = focus.coerceIn(0, (v.size - 1).coerceAtLeast(0)); if (v.isEmpty()) scrollPos = 0f; clamp(); invalidate() }
    var focus = 0; private set
    var onClick: ((Int) -> Unit)? = null
    var onLongClick: ((Int) -> Unit)? = null
    var onLeft: (() -> Boolean)? = null
    var onFocusChange: ((Int) -> Unit)? = null
    var emptyText = ""

    private val pad = dp(12)
    private val gapX = dp(14)
    private val gapY = dp(16)
    private val textH = dp(44)
    /** as many columns as the width holds: about 110 dp a poster on phones, 140 dp on wider screens */
    private val cols get() = (width / dp(if (width > dp(900)) 150 else if (width > dp(450)) 128 else 110)).coerceIn(3, 10)
    private val itemW get() = (width - pad * 2 - gapX * (cols - 1)) / cols
    private val posterH get() = (itemW * 1.5f).toInt()
    private val stepY get() = posterH + textH + gapY
    private var scrollPos = 0f
    private val scroller = OverScroller(ctx)

    private val ph = fill(T.CELL)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = T.FOCUS; style = Paint.Style.STROKE; strokeWidth = dpf(3f) }
    private val bar = fill(T.ACCENT)
    private val barBg = fill(0x66000000)
    private val tTitle = tp(13f, T.TEXT)
    private val tTitleF = tp(13f, T.FOCUS, true)
    private val tSub = tp(11f, T.TEXT3)
    private val tPh = tp(13f, T.TEXT3)
    private val tEmpty = tp(16f, T.TEXT2)
    private val tBadge = tp(11f, T.onPill(T.FOCUS_TEXT)).apply { typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL) }
    private val badgeBg = fill(T.pill(T.FOCUS))
    private val bmp = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dst = Rect()
    private val r = RectF()

    init { isFocusable = true; isClickable = true; defaultFocusHighlightEnabled = false }

    fun setFocus(i: Int) {
        if (items.isEmpty()) return
        val n = i.coerceIn(0, items.size - 1)
        val ch = n != focus
        focus = n
        val row = n / cols
        val top = pad + row * stepY.toFloat()
        if (top - dpf(8f) < scrollPos) scrollPos = top - dpf(8f)
        if (top + stepY > scrollPos + height) scrollPos = top + stepY - height + dpf(8f)
        clamp(); invalidate()
        if (ch) onFocusChange?.invoke(n)
    }

    private fun maxScroll(): Float {
        val rows = (items.size + cols - 1) / cols
        return (pad * 2 + rows * stepY - height).toFloat().coerceAtLeast(0f)
    }

    private fun clamp() { if (width > 0) scrollPos = scrollPos.coerceIn(0f, maxScroll()) }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { setFocus(focus) }

    override fun onDraw(c: Canvas) {
        if (items.isEmpty()) {
            c.textAt(emptyText, pad * 2f, height / 3f, tEmpty, width - pad * 4f); return
        }
        val n = cols; val iw = itemW; val pH = posterH; val sy = stepY
        val firstRow = ((scrollPos - pad) / sy).toInt().coerceAtLeast(0)
        val f = hasFocus()
        var i = firstRow * n
        while (i < items.size) {
            val row = i / n; val col = i % n
            val top = pad + row * sy - scrollPos
            if (top > height) break
            val left = (pad + col * (iw + gapX)).toFloat()
            val it = items[i]
            c.round(left, top, left + iw, top + pH, dpf(8f), ph)
            val b = App.images.get(it.img, iw, pH, this, opaque = true)
            if (b != null) {
                // center-crop into the poster box
                val s = maxOf(iw.toFloat() / b.width, pH.toFloat() / b.height)
                val sw = (iw / s).toInt(); val sh = (pH / s).toInt()
                val sx = (b.width - sw) / 2; val sy0 = (b.height - sh) / 2
                dst.set(sx, sy0, sx + sw, sy0 + sh)
                r.set(left, top, left + iw, top + pH)
                c.save(); c.clipRect(r)
                c.picture(b, dst, r, bmp)
                c.restore()
            } else {
                c.textAt(it.title, left + dpf(8f), top + pH / 2f, tPh, iw - dpf(16f))
            }
            it.badge?.let { b ->
                val bw = tBadge.measureText(b) + dpf(12f)
                r.set(left + dpf(6f), top + dpf(6f), (left + dpf(6f) + bw).coerceAtMost(left + iw - dpf(6f)), top + dpf(26f))
                c.drawRoundRect(r, dpf(10f), dpf(10f), badgeBg)
                c.textAt(b, r.left + dpf(6f), r.centerY(), tBadge, r.width() - dpf(12f))
            }
            if (it.progress > 0f) {
                c.drawRect(left, top + pH - dpf(4f), left + iw, top + pH, barBg)
                c.drawRect(left, top + pH - dpf(4f), left + iw * it.progress, top + pH, bar)
            }
            val focused = i == focus && f
            if (focused) c.drawRoundRect(left - dpf(3f), top - dpf(3f), left + iw + dpf(3f), top + pH + dpf(3f), dpf(10f), dpf(10f), ring)
            c.textAt(it.title, left, top + pH + dpf(14f), if (focused) tTitleF else tTitle, iw.toFloat())
            c.textAt(it.sub, left, top + pH + dpf(32f), tSub, iw.toFloat())
            i++
        }
        nodes.drawn()
    }

    /** the posters for a screen reader: an id is the place in [items] */
    private val nodes = DrawnNodes(this, object : DrawnItems {
        override fun ids(): List<Int> {
            val first = ((scrollPos - pad) / stepY).toInt().coerceAtLeast(0) * cols
            return (first until items.size).takeWhile { pad + (it / cols) * stepY - scrollPos < height }
        }
        override fun box(id: Int, out: RectF): Boolean {
            if (id !in items.indices) return false
            val left = (pad + (id % cols) * (itemW + gapX)).toFloat(); val top = pad + (id / cols) * stepY - scrollPos
            out.set(left, top, left + itemW, top + posterH + textH)
            return out.bottom > 0 && out.top < height
        }
        override fun label(id: Int) = items.getOrNull(id)?.let { listOfNotNull(it.title, it.sub?.takeIf { s -> s.isNotBlank() }, it.badge).joinToString(", ") } ?: ""
        override val current get() = if (items.isEmpty()) -1 else focus
        override fun canLongClick(id: Int) = onLongClick != null
        override fun click(id: Int, long: Boolean) {
            focus = id; invalidate()
            if (long) onLongClick?.invoke(id) else onClick?.invoke(id)
        }
        override fun scroll(dir: Int): Boolean {
            val before = scrollPos
            scroller.forceFinished(true)
            scrollPos += dir * (height - stepY).coerceAtLeast(stepY); clamp(); invalidate()
            return scrollPos != before
        }
    })

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (items.isEmpty()) return if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) onLeft?.invoke() ?: false else super.onKeyDown(keyCode, event)
        val n = cols
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> { if (focus % n == 0) return onLeft?.invoke() ?: false; setFocus(focus - 1); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { if (focus % n < n - 1 && focus < items.size - 1) setFocus(focus + 1); return true }
            KeyEvent.KEYCODE_DPAD_UP -> { if (focus >= n) { setFocus(focus - n); return true }; return false }
            KeyEvent.KEYCODE_DPAD_DOWN -> { if (focus + n < items.size) setFocus(focus + n) else if (focus / n < (items.size - 1) / n) setFocus(items.size - 1); return true }
            KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> { setFocus(focus + n * 3); return true }
            KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_CHANNEL_UP -> { setFocus(focus - n * 3); return true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (event.repeatCount == 0) { longFired = false; pressed = true }
                else if (pressed && !longFired && onLongClick != null && ListPane.heldLong(event)) { longFired = true; onLongClick?.invoke(focus) }
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private var longFired = false
    private var pressed = false

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            if (pressed && !longFired && items.isNotEmpty() && !event.isCanceled) {
                if (onLongClick != null && ListPane.heldLong(event)) onLongClick?.invoke(focus) else onClick?.invoke(focus)
            }
            pressed = false
            longFired = false
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    private val gestures = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean { scroller.forceFinished(true); return true }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean { scrollPos += dy; clamp(); invalidate(); return true }
        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            scroller.fling(0, scrollPos.toInt(), 0, -vy.toInt(), 0, 0, 0, maxScroll().toInt()); postInvalidateOnAnimation(); return true
        }
        override fun onSingleTapUp(e: MotionEvent): Boolean { val i = at(e); if (i >= 0) { focus = i; invalidate(); onClick?.invoke(i) }; return true }
        override fun onLongPress(e: MotionEvent) {
            val i = at(e); if (i < 0) return
            focus = i; invalidate()
            if (onLongClick != null) Haptics.long(this@PosterGrid)
            onLongClick?.invoke(i)
        }
    })

    private fun at(e: MotionEvent): Int {
        val row = ((e.y + scrollPos - pad) / stepY).toInt()
        val col = ((e.x - pad) / (itemW + gapX)).toInt()
        if (col !in 0 until cols) return -1
        val i = row * cols + col
        return if (i in items.indices) i else -1
    }

    override fun onTouchEvent(e: MotionEvent): Boolean = gestures.onTouchEvent(e) || super.onTouchEvent(e)

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) { scrollPos = scroller.currY.toFloat(); clamp(); postInvalidateOnAnimation() }
    }
}
