package com.thoxy.teluma.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.view.KeyEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.OverScroller
import android.widget.TextView
import com.thoxy.teluma.App
import com.thoxy.teluma.util.Ambient
import com.thoxy.teluma.util.DrawnView
import com.thoxy.teluma.util.drawIcon
import com.thoxy.teluma.util.fill
import com.thoxy.teluma.util.line
import com.thoxy.teluma.util.picture
import com.thoxy.teluma.util.style
import com.thoxy.teluma.util.textAt
import com.thoxy.teluma.util.textRight
import com.thoxy.teluma.util.tp
import com.thoxy.teluma.util.visible

/** A poster or a thumbnail with its name underneath. */
/** [fit]: the picture is a logo, shown whole in the middle instead of filling the card. */
/** [progress]: how far an episode was watched (bar at the bottom of the picture), -1 for none. */
/** [corner]: a light tag at the top left of the picture ("New episodes" on a series, Teluma addition), null for none. */
/** [seen]: watched to the end, a tick at the top left of the picture. */
class Card(val title: String, val img: String?, val badge: String? = null, val tag: Any? = null, val fit: Boolean = false, val progress: Float = -1f,
           val corner: String? = null, val seen: Boolean = false) {
    /** what a screen reader says of it */
    val spoken get() = listOfNotNull(title, badge, corner).joinToString(", ")
}

/**
 * The cards of a long list ("All movies": tens of thousands), each made by [make] when it is first shown or looked at.
 * The last [KEPT] stay as they are: the lift and the scrolling name of the focused card know it by its object.
 * For the UI thread only.
 */
class LazyCards<T : Any>(override val size: Int, private val make: (Int) -> T) : AbstractList<T>() {
    private val made = object : LinkedHashMap<Int, T>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, T>?) = size > KEPT
    }

    override fun get(index: Int): T {
        if (index !in 0 until size) throw IndexOutOfBoundsException("$index of $size")
        return made.getOrPut(index) { make(index) }
    }

    companion object { const val KEPT = 200 }
}

/**
 * Draws the cards of the grids and rows, as the reference 6.0: picture, then its name in 26 dp; the focused card gets a
 * 2 dp light frame and a light strip with black text. The rating is a dark chip at the top right of the picture (the
 * reference has it at the bottom left, over the title most posters carry there).
 */
class CardPainter(private val host: View) {
    /** the name of the focused card scrolls when it is too long (reference) */
    val marquee = com.thoxy.teluma.util.Marquee(host)
    /** no picture, or what shows through one that is not opaque */
    private val ph = fill(0xFF333539.toInt())
    private val light = fill(Tm.FOCUS)
    private val badge = fill(0xD9101417.toInt())
    private val icSeen = host.context.getDrawable(com.thoxy.teluma.R.drawable.ic_check)?.mutate()
    private val track = fill(0xFFB8B8B8.toInt())
    private val done = fill(0xFF2196F3.toInt())
    private val tT = tp(13f, Tm.WHITE)
    private val tTF = tp(13f, Tm.BLACK)
    private val tB = tp(12f, 0xFF90CAF9.toInt()).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
    private val tC = tp(10.5f, Tm.BLACK, true)
    private val bmp = Paint(Paint.FILTER_BITMAP_FLAG)
    private val src = Rect()
    private val dst = RectF()
    private val clip = Path()

    /** the focused card grows by [LIFT] over [LIFT_MS] once it takes the focus (eased), as the TV launchers do */
    private var liftCard: Card? = null
    private var liftAt = 0L
    private var pending: Card? = null
    private val pendingAt = FloatArray(4)

    /**
     * With [defer], a focused card is kept and drawn by [flush] once the others are: it grows over its neighbours,
     * which would otherwise be drawn over its edge.
     */
    fun draw(c: Canvas, card: Card, left: Float, top: Float, w: Float, imgH: Float, focused: Boolean, defer: Boolean = false) {
        if (focused && defer) { pending = card; pendingAt[0] = left; pendingAt[1] = top; pendingAt[2] = w; pendingAt[3] = imgH; return }
        if (!focused) { paint(c, card, left, top, w, imgH, false); return }
        if (liftCard !== card) { liftCard = card; liftAt = android.os.SystemClock.uptimeMillis() }
        val t = ((android.os.SystemClock.uptimeMillis() - liftAt) / LIFT_MS.toFloat()).coerceIn(0f, 1f)
        val k = 1f + LIFT * (1f - (1f - t) * (1f - t) * (1f - t))
        if (t < 1f) host.postInvalidateOnAnimation()
        c.save()
        c.scale(k, k, left + w / 2, top + (imgH + rpf(52f)) / 2)
        paint(c, card, left, top, w, imgH, true)
        c.restore()
    }

    /** draws the focused card [draw] kept back */
    fun flush(c: Canvas) {
        val card = pending ?: return
        pending = null
        draw(c, card, pendingAt[0], pendingAt[1], pendingAt[2], pendingAt[3], true)
    }

    private companion object { const val LIFT = 0.06f; const val LIFT_MS = 160L }

    private fun paint(c: Canvas, card: Card, left: Float, top: Float, w: Float, imgH: Float, focused: Boolean) {
        val bottom = top + imgH + rpf(52f)
        val rad = rpf(16f)
        if (focused) { dst.set(left - rpf(4f), top - rpf(4f), left + w + rpf(4f), bottom + rpf(4f)); c.drawRoundRect(dst, rpf(24f), rpf(24f), light) }
        c.save()
        clip.rewind(); dst.set(left, top, left + w, if (focused) bottom else top + imgH); clip.addRoundRect(dst, rad, rad, Path.Direction.CW)
        c.clipPath(clip)
        c.drawRect(left, top, left + w, top + imgH, ph)
        val b = App.images.get(card.img, w.toInt(), imgH.toInt(), host)
        if (b != null) {
            if (card.fit) {
                // a logo keeps clear of the line written above it and of the bar under it
                val y0 = top + rpf(58f); val h = imgH - rpf(58f + 38f)
                val s = minOf((w - rpf(96f)) / b.width, h / b.height)
                dst.set(left + (w - b.width * s) / 2, y0 + (h - b.height * s) / 2, left + (w + b.width * s) / 2, y0 + (h + b.height * s) / 2)
                c.picture(b, null, dst, bmp)
            } else {
                val s = maxOf(w / b.width, imgH / b.height)
                val sw = (w / s).toInt(); val sh = (imgH / s).toInt()
                src.set((b.width - sw) / 2, (b.height - sh) / 2, (b.width + sw) / 2, (b.height + sh) / 2)
                dst.set(left, top, left + w, top + imgH)
                c.picture(b, src, dst, bmp)
            }
        }
        if (focused) c.drawRect(left, top + imgH, left + w, bottom, light)
        c.restore()
        if (card.progress >= 0f) {
            // reference: 3 dp bar, 10 dp from the sides, 8.5 dp above the name strip
            val l = left + rpf(20f); val r = left + w - rpf(20f); val y = top + imgH - rpf(23f)
            dst.set(l, y, r, y + rpf(6f)); c.drawRoundRect(dst, rpf(3f), rpf(3f), track)
            dst.set(l, y, l + (r - l) * card.progress, y + rpf(6f)); c.drawRoundRect(dst, rpf(3f), rpf(3f), done)
        }
        if (card.badge != null) {
            val bw = tB.measureText(card.badge) + rpf(16f)
            dst.set(left + w - rpf(12f) - bw, top + rpf(12f), left + w - rpf(12f), top + rpf(47f))
            c.drawRoundRect(dst, rpf(8f), rpf(8f), badge)
            c.textAt(card.badge, dst.left + rpf(8f), dst.centerY(), tB, bw)
        }
        if (card.corner != null) {
            val cw = minOf(tC.measureText(card.corner) + rpf(16f), w - rpf(24f))
            dst.set(left + rpf(12f), top + rpf(12f), left + rpf(12f) + cw, top + rpf(44f))
            c.drawRoundRect(dst, rpf(6f), rpf(6f), light)
            c.textAt(card.corner, dst.left + rpf(8f), dst.centerY(), tC, cw - rpf(16f))
        }
        if (card.seen) {
            c.drawCircle(left + rpf(34f), top + rpf(34f), rpf(22f), done)
            c.drawIcon(icSeen, left + rpf(20f), top + rpf(20f), rpf(28f), Tm.WHITE)
        }
        marquee.draw(c, card.title, left + rpf(12f), top + imgH + rpf(27f), if (focused) tTF else tT, w - rpf(24f), if (focused) card else null)
    }
}

/**
 * Poster wall: 7 columns of 123 x 184.5 dp posters, 131 dp apart, rows 218.5 dp apart.
 * The focused row is always the first one shown: the wall scrolls under it.
 */
class CardGrid(ctx: Context) : DrawnView(ctx) {
    var items: List<Card> = emptyList()
        set(v) { field = v; focus = focus.coerceIn(0, (v.size - 1).coerceAtLeast(0)); scroller.forceFinished(true); scrollPos = target(); invalidate() }
    var focus = 0; private set
    var onClick: ((Int) -> Unit)? = null
    var onFocusChange: ((Int) -> Unit)? = null
    var onLeft: (() -> Unit)? = null
    var onUp: (() -> Unit)? = null
    val cols = 7

    private val painter = CardPainter(this)
    private val x0 get() = rpf(52f)
    private val pitch get() = rpf(262f)
    private val cardW get() = rpf(246f)
    private val imgH get() = rpf(369f)
    private val rowPitch get() = rpf(437f)
    private val y0 get() = rpf(18f)
    private var scrollPos = 0f
    private val scroller = OverScroller(ctx)

    init { isFocusable = true; defaultFocusHighlightEnabled = false }

    private fun target() = (focus / cols) * rowPitch

    fun setFocus(i: Int, animate: Boolean = false) {
        if (items.isEmpty()) return
        val n = i.coerceIn(0, items.size - 1)
        val ch = n != focus
        focus = n
        scroller.forceFinished(true)
        if (animate && isShown) scroller.startScroll(0, scrollPos.toInt(), 0, (target() - scrollPos).toInt(), 150) else scrollPos = target()
        invalidate()
        if (ch) onFocusChange?.invoke(n)
    }

    override fun onDraw(c: Canvas) {
        if (items.isEmpty()) return
        val f = isFocused
        val first = ((scrollPos - imgH - rpf(60f)) / rowPitch).toInt().coerceAtLeast(0)
        var i = first * cols
        while (i < items.size) {
            val top = y0 + (i / cols) * rowPitch - scrollPos
            if (top > height) break
            // the rows that wait are dimmed to a fifth
            val dim = i / cols != focus / cols
            if (dim && i % cols == 0) c.saveLayerAlpha(0f, top - rpf(4f), width.toFloat(), top + imgH + rpf(56f), 51)
            painter.draw(c, items[i], x0 + (i % cols) * pitch, top, cardW, imgH, f && i == focus, defer = true)
            if (dim && (i % cols == cols - 1 || i == items.size - 1)) c.restore()
            i++
        }
        painter.flush(c)
        nodes.drawn()
    }

    /** the posters for a screen reader: an id is the place in [items] */
    private val nodes = DrawnNodes(this, object : DrawnItems {
        override fun ids() = ((scrollPos / rowPitch).toInt().coerceAtLeast(0) * cols until items.size).takeWhile { y0 + (it / cols) * rowPitch - scrollPos < height }
        override fun box(id: Int, out: RectF): Boolean {
            if (id !in items.indices) return false
            val left = x0 + (id % cols) * pitch; val top = y0 + (id / cols) * rowPitch - scrollPos
            out.set(left, top, left + cardW, top + imgH + rpf(52f))
            return out.bottom > 0 && out.top < height
        }
        override fun label(id: Int) = items.getOrNull(id)?.spoken ?: ""
        override val current get() = if (items.isEmpty()) -1 else focus
        override fun click(id: Int, long: Boolean) { setFocus(id); onClick?.invoke(id) }
        override fun scroll(dir: Int): Boolean {
            val i = focus + dir * cols
            if (i < 0 || i / cols > (items.size - 1) / cols) return false
            setFocus(i, true); return true
        }
    })

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) { scrollPos = if (scroller.isFinished) target() else scroller.currY.toFloat(); postInvalidateOnAnimation() }
    }

    override fun onFocusChanged(gain: Boolean, direction: Int, r: Rect?) { super.onFocusChanged(gain, direction, r); painter.marquee.reset(); invalidate() }

    private var pressed = false

    override fun onKeyDown(k: Int, e: KeyEvent): Boolean {
        when (k) {
            KeyEvent.KEYCODE_DPAD_LEFT -> { if (items.isEmpty() || focus % cols == 0) onLeft?.invoke() else setFocus(focus - 1); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { if (focus % cols < cols - 1 && focus < items.size - 1) setFocus(focus + 1); return true }
            KeyEvent.KEYCODE_DPAD_UP -> { if (items.isEmpty() || focus < cols) onUp?.invoke() else setFocus(focus - cols, true); return true }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (focus + cols < items.size) setFocus(focus + cols, true) else if (focus / cols < (items.size - 1) / cols) setFocus(items.size - 1, true)
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> { if (e.repeatCount == 0) pressed = true; return true }
        }
        return super.onKeyDown(k, e)
    }

    override fun onKeyUp(k: Int, e: KeyEvent): Boolean {
        if (k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER || k == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            // a short and a long press open the same page
            if (pressed && items.isNotEmpty() && !e.isCanceled) onClick?.invoke(focus)
            pressed = false
            return true
        }
        return super.onKeyUp(k, e)
    }
}

/**
 * Rows of cards under a heading (the seasons of a series, the kinds of search results). The focused row is the
 * first one shown and its focused card the first of the row; the heading of that row carries "3 / 12".
 * Thumbnails are 200 x 112.5 dp, 208 dp apart; posters as in [CardGrid].
 */
class CardRows(ctx: Context) : DrawnView(ctx) {
    class Row(val label: String, val cards: List<Card>, val poster: Boolean = false) { var focus = 0 }

    var rows: List<Row> = emptyList()
        set(v) { field = v; row = row.coerceIn(0, (v.size - 1).coerceAtLeast(0)); invalidate() }
    var row = 0; private set
    var onClick: ((Row, Int) -> Unit)? = null
    var onLongClick: ((Row, Int) -> Unit)? = null
    var onUp: (() -> Unit)? = null
    var onLeft: (() -> Unit)? = null
    /** Down on the last row */
    var onDown: (() -> Unit)? = null
    var onFocusChange: (() -> Unit)? = null
    /** false: the names of the rows are not written (the season is on its chip, over the row) */
    var headings = true
    /** from the top of a row to its cards (reference px): 55 on the page of a series, 82.5 in the search results */
    var cardsTop = 55f
    /** false: the rows keep their colours while the focus is elsewhere (movies of a playlist heading) */
    var dimWhenAway = true
    /** opacity of the dimmed cards: a fifth on the pages, 40 % in the search results (reference) */
    var dimAlpha = 51
    /** extra space under each row (reference px): 64 in the search results, whose next heading is 582 px below */
    var rowGap = 0f
    /** the cards stay in place until the focused one reaches the middle of the screen, which then keeps it (search results) */
    var centred = false
    /** long OK or Menu on a card (the search results' menu); null: a long OK is a click */
    var onMenu: ((Row, Int) -> Unit)? = null
    /** left edge of the focused card of the focused row, in this view's pixels */
    fun focusedLeft(): Float = rows.getOrNull(row)?.let { r -> rpf(52f) + r.focus * pitch(r) - scrollOf(r) } ?: 0f
    /** bottom of the focused row's cards, in this view's pixels */
    fun focusedBottom(): Float = rows.getOrNull(row)?.let { rpf(1f) + rpf(cardsTop) + imgH(it) + rpf(56f) } ?: 0f

    private fun scrollOf(r: Row): Float =
        if (!centred) maxOf(0, r.focus - 1) * pitch(r) + (if (r.focus > 0) pitch(r) else 0f)
        else (rpf(52f) + r.focus * pitch(r) + cardW(r) / 2 - width / 2f)
            .coerceIn(0f, (rpf(52f) + (r.cards.size - 1) * pitch(r) + cardW(r) + rpf(52f) - width).coerceAtLeast(0f))
    /** Left on the first card goes to the last one and Right on the last to the first (episodes of a series) */
    var wrap = false
    /** "3 / 12" at the right of the focused row's heading (the search results have none: reference) */
    var counter = true
    /** drawn as focused while a menu of the focused card has the keys (reference) */
    var looksFocused = false
        set(v) { field = v; invalidate() }

    private val painter = CardPainter(this)
    private val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val tH = tp(16f, Tm.WHITE).apply { typeface = medium }
    private val tHD = tp(16f, Tm.DIM).apply { typeface = medium }
    private val tN = tp(16f, Tm.WHITE)
    private val tOf = tp(16f, Tm.GREY)
    private val tND = tp(16f, Tm.DIM)
    private val tOfD = tp(16f, Tm.FAINT)

    init { isFocusable = true; defaultFocusHighlightEnabled = false }

    private fun imgH(r: Row) = rpf(if (r.poster) 369f else 225f)
    private fun cardW(r: Row) = rpf(if (r.poster) 246f else 400f)
    private fun pitch(r: Row) = rpf(if (r.poster) 262f else 416f)
    private fun rowH(r: Row) = imgH(r) + rpf(122f + cardsTop - 55f + rowGap)

    fun focusRow(i: Int) { if (rows.isNotEmpty()) { row = i.coerceIn(0, rows.size - 1); invalidate(); onFocusChange?.invoke() } }
    val focused: Pair<Row, Int>? get() = rows.getOrNull(row)?.let { it to it.focus }

    override fun onDraw(c: Canvas) {
        val f = isFocused || looksFocused
        var y = rpf(1f)
        for (i in row until rows.size) {
            if (y > height) break
            val r = rows[i]
            val cur = i == row
            if (headings) c.textAt(r.label, rpf(56f), y + rpf(22.5f), if (cur && (f || !dimWhenAway)) tH else tHD, width - rpf(300f))
            if (cur && counter && r.cards.isNotEmpty()) {
                // a mirrored view reads "3 / 12" from the right: the slash stays between the two numbers
                val of = (if (mirrored) "\u200F" else "") + " / " + r.cards.size
                val right = width - rpf(56f)
                c.textRight(of, right, y + rpf(22.5f), if (f) tOf else tOfD)
                c.textRight((r.focus + 1).toString(), right - tOf.measureText(of), y + rpf(22.5f), if (f) tN else tND)
            }
            val top = y + rpf(cardsTop)
            // every row starts at its focused card; the end of the card before it shows at the left edge (reference);
            // in the search results the cards stay in place until the focused one reaches the middle
            var j = if (centred) 0 else (r.focus - 1).coerceAtLeast(0)
            var x = if (centred) rpf(52f) - scrollOf(r) else rpf(52f) - (r.focus - j) * pitch(r)
            if (centred) while (j < r.cards.size - 1 && x + pitch(r) < 0) { x += pitch(r); j++ }
            // while the focus is elsewhere (the buttons of the page) the cards are dimmed to a fifth
            // the search results dim every row but the focused one (reference)
            val dimmed = if (centred) !f || !cur else !f && (dimWhenAway || !cur)
            if (dimmed) c.saveLayerAlpha(0f, top - rpf(4f), width.toFloat(), top + imgH(r) + rpf(56f), dimAlpha)
            while (j < r.cards.size && x < width) {
                painter.draw(c, r.cards[j], x, top, cardW(r), imgH(r), f && cur && j == r.focus, defer = true)
                x += pitch(r); j++
            }
            painter.flush(c)
            if (dimmed) c.restore()
            y += rowH(r)
        }
        nodes.drawn()
    }

    /** the cards for a screen reader: an id is the row and the place in it */
    private val nodes = DrawnNodes(this, object : DrawnItems {
        private val perRow = 100_000
        override fun ids(): List<Int> {
            val out = ArrayList<Int>()
            val b = RectF()
            for (i in row until rows.size) {
                if (top(i) > height) break
                for (j in rows[i].cards.indices) { val id = i * perRow + j; if (box(id, b)) out += id else if (b.left >= width) break }
            }
            return out
        }
        private fun top(i: Int): Float { var y = rpf(1f); for (k in row until i) y += rowH(rows[k]); return y }
        override fun box(id: Int, out: RectF): Boolean {
            val i = id / perRow; val j = id % perRow
            val r = rows.getOrNull(i) ?: return false
            if (id < 0 || i < row || j >= r.cards.size) return false
            val x = rpf(52f) - (if (centred) scrollOf(r) else r.focus * pitch(r)) + j * pitch(r)
            val y = top(i) + rpf(cardsTop)
            out.set(x, y, x + cardW(r), y + imgH(r) + rpf(52f))
            return out.right > 0 && out.left < width && out.top < height
        }
        override fun label(id: Int): String {
            val r = rows.getOrNull(id / perRow) ?: return ""
            return listOfNotNull(r.cards.getOrNull(id % perRow)?.spoken, r.label.takeIf { it.isNotBlank() }).joinToString(", ")
        }
        override val current: Int get() = rows.getOrNull(row)?.takeIf { it.cards.isNotEmpty() }?.let { row * perRow + it.focus } ?: -1
        override fun canLongClick(id: Int) = onMenu != null || onLongClick != null
        override fun click(id: Int, long: Boolean) {
            val r = rows.getOrNull(id / perRow) ?: return
            r.focus = id % perRow
            focusRow(id / perRow)
            if (!long) onClick?.invoke(r, r.focus) else (onMenu ?: onLongClick)?.invoke(r, r.focus)
        }
        override fun scroll(dir: Int): Boolean {
            if (row + dir !in rows.indices) return false
            focusRow(row + dir); return true
        }
    })

    override fun onFocusChanged(gain: Boolean, direction: Int, r: Rect?) { super.onFocusChanged(gain, direction, r); painter.marquee.reset(); invalidate() }

    private var pressed = false
    private var longFired = false

    override fun onKeyDown(k: Int, e: KeyEvent): Boolean {
        val r = rows.getOrNull(row)
        when (k) {
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (r != null && r.focus == 0 && wrap && r.cards.size > 1) { r.focus = r.cards.size - 1; invalidate(); onFocusChange?.invoke() }
                else if (r == null || r.focus == 0) onLeft?.invoke() else { r.focus--; invalidate(); onFocusChange?.invoke() }
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (r != null && r.focus < r.cards.size - 1) { r.focus++; invalidate(); onFocusChange?.invoke() }
                else if (r != null && wrap && r.cards.size > 1) { r.focus = 0; invalidate(); onFocusChange?.invoke() }
                return true
            }
            KeyEvent.KEYCODE_DPAD_UP -> { if (row == 0) onUp?.invoke() else focusRow(row - 1); return true }
            KeyEvent.KEYCODE_DPAD_DOWN -> { if (row < rows.size - 1) focusRow(row + 1) else onDown?.invoke(); return true }
            KeyEvent.KEYCODE_MENU -> if (onMenu != null && r != null && r.cards.isNotEmpty()) { if (e.repeatCount == 0) onMenu?.invoke(r, r.focus); return true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (e.repeatCount == 0) { pressed = true; longFired = false }
                else if (pressed && !longFired && onMenu != null && ListPane.heldLong(e) && r != null && r.cards.isNotEmpty()) { longFired = true; onMenu?.invoke(r, r.focus) }
                else if (pressed && !longFired && onLongClick != null && ListPane.heldLong(e) && r != null && r.cards.isNotEmpty()) { longFired = true; onLongClick?.invoke(r, r.focus) }
                return true
            }
        }
        return super.onKeyDown(k, e)
    }

    override fun onKeyUp(k: Int, e: KeyEvent): Boolean {
        if (k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER || k == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            val r = rows.getOrNull(row)
            if (pressed && !longFired && r != null && r.cards.isNotEmpty() && !e.isCanceled) {
                if (onLongClick != null && ListPane.heldLong(e)) onLongClick?.invoke(r, r.focus) else onClick?.invoke(r, r.focus)
            }
            pressed = false; longFired = false
            return true
        }
        return super.onKeyUp(k, e)
    }
}

/**
 * Row of buttons of a movie or series page, as the reference 6.0: 36 dp high, 12 dp apart; what plays has its label
 * beside its icon, the others are round and say what they do under them while focused. The focused one is light with a
 * black icon. Right on the last one goes back to the first.
 */
class ButtonBar(ctx: Context) : DrawnView(ctx) {
    /** [long]: what a long press does (the button then acts when it is let go); [round]: the icon alone, its label under it */
    class Btn(val icon: Int, val label: String, val long: (() -> Unit)? = null, val round: Boolean = false, val action: () -> Unit)

    var buttons: List<Btn> = emptyList()
        set(v) { field = v; icons.clear(); setFocus(focus) }
    var focus = 0; private set
    var onDown: (() -> Unit)? = null
    private val icons = HashMap<Int, android.graphics.drawable.Drawable?>()
    private val bg = fill(Tm.BUTTON)
    private val light = fill(Tm.FOCUS)
    private val t = tp(14f, Tm.WHITE)
    private val tF = tp(14f, Tm.BLACK)
    private val tUnder = tp(13f, Tm.WHITE)
    private val r = RectF()
    /** from the top of the view to the buttons (reference px); their labels are written in what is left under them */
    private val top get() = rpf(12f)

    init { isFocusable = true; defaultFocusHighlightEnabled = false }

    /** how far the row is pushed left: the reference scrolls it to its end when the focus would pass 56 dp from the edge */
    private var scroll = 0f

    private fun widthOf(b: Btn) = if (b.round) rpf(72f) else rpf(76f) + t.measureText(b.label) + rpf(32f)

    fun setFocus(i: Int) {
        focus = i.coerceIn(0, (buttons.size - 1).coerceAtLeast(0))
        var x = rpf(48f); var l = 0f; var r = 0f
        for ((j, b) in buttons.withIndex()) { val w = widthOf(b); if (j == focus) { l = x; r = x + w }; x += w + rpf(24f) }
        val end = x - rpf(24f)
        val limit = width - rpf(56f)
        if (width > 0) {
            if (r - scroll > limit) scroll = (end - limit).coerceAtLeast(0f)
            else if (l - scroll < rpf(48f)) scroll = 0f
        }
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { super.onSizeChanged(w, h, ow, oh); setFocus(focus) }

    override fun onDraw(c: Canvas) {
        var x = rpf(48f) - scroll
        for ((i, b) in buttons.withIndex()) {
            val w = widthOf(b)
            val f = isFocused && i == focus
            r.set(x, top, x + w, top + rpf(72f))
            c.drawRoundRect(r, rpf(36f), rpf(36f), if (f) light else bg)
            c.drawIcon(icons.getOrPut(b.icon) { context.getDrawable(b.icon)?.mutate() }, x + rpf(if (b.round) 16f else 24f), top + rpf(16f), rpf(40f), if (f) Tm.BLACK else Tm.WHITE)
            if (!b.round) c.textAt(b.label, x + rpf(76f), r.centerY(), if (f) tF else t, w)
            else if (f) {
                val lw = tUnder.measureText(b.label)
                c.textAt(b.label, (x + (w - lw) / 2).coerceIn(rpf(56f), maxOf(rpf(56f), width - rpf(56f) - lw)), top + rpf(96f), tUnder, lw + 1f)
            }
            x += w + rpf(24f)
        }
        nodes.drawn()
    }

    private val nodes = DrawnNodes(this, object : DrawnItems {
        override fun ids() = buttons.indices.toList()
        override fun box(id: Int, out: RectF): Boolean {
            if (id !in buttons.indices) return false
            var x = rpf(48f) - scroll
            for (i in 0 until id) x += widthOf(buttons[i]) + rpf(24f)
            out.set(x, top, x + widthOf(buttons[id]), top + rpf(72f))
            return true
        }
        override fun label(id: Int) = buttons.getOrNull(id)?.label ?: ""
        override val current get() = if (buttons.isEmpty()) -1 else focus
        override fun canLongClick(id: Int) = buttons.getOrNull(id)?.long != null
        override fun click(id: Int, long: Boolean) {
            val b = buttons.getOrNull(id) ?: return
            setFocus(id)
            if (long) b.long?.invoke() else b.action()
        }
    })

    override fun onFocusChanged(gain: Boolean, direction: Int, r: Rect?) { super.onFocusChanged(gain, direction, r); invalidate() }

    override fun onKeyDown(k: Int, e: KeyEvent): Boolean {
        when (k) {
            KeyEvent.KEYCODE_DPAD_LEFT -> { if (buttons.isNotEmpty()) setFocus((focus + buttons.size - 1) % buttons.size); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { if (buttons.isNotEmpty()) setFocus((focus + 1) % buttons.size); return true }
            KeyEvent.KEYCODE_DPAD_UP -> return true
            KeyEvent.KEYCODE_DPAD_DOWN -> { onDown?.invoke(); return true }
            KeyEvent.KEYCODE_MENU -> return true
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                val b = buttons.getOrNull(focus) ?: return true
                if (b.long == null) { if (e.repeatCount == 0) b.action(); return true }
                if (e.repeatCount == 0) { held = b; longFired = false }
                else if (held === b && !longFired && ListPane.heldLong(e)) { longFired = true; b.long.invoke() }
                return true
            }
        }
        return super.onKeyDown(k, e)
    }

    private var held: Btn? = null
    private var longFired = false

    override fun onKeyUp(k: Int, e: KeyEvent): Boolean {
        if (k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER || k == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            val b = held; held = null
            if (b != null && !longFired && !e.isCanceled) { if (ListPane.heldLong(e)) b.long?.invoke() else b.action() }
            longFired = false
            return true
        }
        return super.onKeyUp(k, e)
    }
}

/**
 * The seasons of a series, as the reference 6.0: chips 32 dp high over the row of episodes; Left and Right show another
 * season at once. The chip of the season shown stays marked while the focus is elsewhere.
 */
class SeasonChips(ctx: Context) : DrawnView(ctx) {
    var labels: List<String> = emptyList()
        set(v) { field = v; current = current.coerceIn(0, (v.size - 1).coerceAtLeast(0)); invalidate() }
    var current = 0
        set(v) { field = v; invalidate() }
    var onPick: ((Int) -> Unit)? = null
    var onUp: (() -> Unit)? = null
    var onDown: (() -> Unit)? = null
    private val light = fill(Tm.FOCUS); private val on = fill(0x33FFFFFF); private val off = fill(0x12FFFFFF)
    private val t = tp(15f, Tm.WHITE); private val tOff = tp(15f, Tm.GREY); private val tF = tp(15f, Tm.BLACK)

    init { isFocusable = true; defaultFocusHighlightEnabled = false }

    private fun widthOf(s: String) = t.measureText(s) + rpf(48f)
    /** where chip [i] starts, the row pushed left just enough to show the chip of the season */
    private fun left(i: Int): Float {
        fun x(n: Int): Float { var x = rpf(52f); for (k in 0 until n) x += widthOf(labels[k]) + rpf(20f); return x }
        val end = labels.getOrNull(current)?.let { x(current) + widthOf(it) } ?: 0f
        return x(i) - (end + rpf(120f) - width).coerceAtLeast(0f)
    }

    override fun onDraw(c: Canvas) {
        for ((i, s) in labels.withIndex()) {
            val x = left(i); val w = widthOf(s)
            if (x + w < 0 || x > width) continue
            val f = isFocused && i == current
            c.drawRoundRect(x, 0f, x + w, height.toFloat(), height / 2f, height / 2f, if (f) light else if (i == current) on else off)
            c.textAt(s, x + rpf(24f), height / 2f, if (f) tF else if (i == current) t else tOff, w)
        }
        nodes.drawn()
    }

    private val nodes = DrawnNodes(this, object : DrawnItems {
        override fun ids() = labels.indices.toList()
        override fun box(id: Int, out: RectF): Boolean {
            val s = labels.getOrNull(id) ?: return false
            val x = left(id)
            out.set(x, 0f, x + widthOf(s), height.toFloat())
            return out.right > 0 && out.left < width
        }
        override fun label(id: Int) = labels.getOrNull(id) ?: ""
        override val current get() = if (labels.isEmpty()) -1 else this@SeasonChips.current
        override fun click(id: Int, long: Boolean) = go(id)
    })

    private fun go(i: Int) { if (i in labels.indices && i != current) { current = i; onPick?.invoke(i) } }

    override fun onFocusChanged(gain: Boolean, direction: Int, r: Rect?) { super.onFocusChanged(gain, direction, r); invalidate() }

    override fun onKeyDown(k: Int, e: KeyEvent): Boolean {
        when (k) {
            KeyEvent.KEYCODE_DPAD_LEFT -> go(current - 1)
            KeyEvent.KEYCODE_DPAD_RIGHT -> go(current + 1)
            KeyEvent.KEYCODE_DPAD_UP -> onUp?.invoke()
            KeyEvent.KEYCODE_DPAD_DOWN -> onDown?.invoke()
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> if (e.repeatCount == 0) onDown?.invoke()
            else -> return super.onKeyDown(k, e)
        }
        return true
    }
}

/** Backdrop of the focused title: at the right, 672 x 378 dp from the top, dim and faded into the background. */
@SuppressLint("ViewConstructor")
class Backdrop(act: MainActivity) : DrawnView(act) {
    var url: String? = null
        set(v) { if (field != v) { field = v; invalidate() } }
    private val p = Paint(Paint.FILTER_BITMAP_FLAG).apply { alpha = 150 }
    private val src = Rect()
    private val dst = RectF()
    private val fadeH = Paint()
    private val fadeV = Paint()

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        fadeH.shader = LinearGradient(w * 0.04f, 0f, w * 0.82f, 0f, Tm.BG, Tm.BG and 0x00FFFFFF, Shader.TileMode.CLAMP)
        fadeV.shader = LinearGradient(0f, h * 0.55f, 0f, h.toFloat(), Tm.BG and 0x00FFFFFF, Tm.BG, Shader.TileMode.CLAMP)
    }

    override fun onDraw(c: Canvas) {
        // a title without a backdrop: its poster as a blurred wash of its colours (Ambient)
        val b = App.images.get(url, width, height, this)?.let { if (Ambient.isPoster(it)) Ambient.of(it) else it } ?: return
        val s = maxOf(width.toFloat() / b.width, height.toFloat() / b.height)
        val sw = (width / s).toInt(); val sh = (height / s).toInt()
        src.set((b.width - sw) / 2, (b.height - sh) / 2, (b.width + sw) / 2, (b.height + sh) / 2)
        dst.set(0f, 0f, width.toFloat(), height.toFloat())
        c.picture(b, src, dst, p)
        c.drawRect(dst, fadeH); c.drawRect(dst, fadeV)
    }
}

/**
 * What is known about the focused title: name (38 dp line), rating in a grey box, "2026  •  1h 30m  •  genre",
 * cast and director (label column in darker grey), then the plot down to [plotBottom] (reference px from the top).
 */
@SuppressLint("ViewConstructor")
class VodHeader(private val act: MainActivity, plotBottom: Int) : LinearLayout(act) {
    private val title = TextView(act).apply { style(28f, Tm.WHITE); typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL); maxLines = 1; ellipsize = TextUtils.TruncateAt.END; gravity = android.view.Gravity.CENTER_VERTICAL }
    private val badge = TextView(act).apply {
        style(12f, 0xFF131619.toInt()); gravity = android.view.Gravity.CENTER; includeFontPadding = false
        background = GradientDrawable().apply { setColor(Tm.GREY); cornerRadius = rpf(6f) }
    }
    private val meta = line(Tm.GREY)
    private val metaRow = LinearLayout(act).apply { orientation = HORIZONTAL; isBaselineAligned = false }
    private val castL = line(Tm.LABEL); private val cast = line(Tm.GREY)
    private val dirL = line(Tm.LABEL); private val dir = line(Tm.GREY)
    private val castRow = LinearLayout(act).apply { orientation = HORIZONTAL }
    private val dirRow = LinearLayout(act).apply { orientation = HORIZONTAL }
    private val audL = line(Tm.LABEL); private val aud = line(Tm.GREY)
    private val subL = line(Tm.LABEL); private val sub = line(Tm.GREY)
    private val audRow = LinearLayout(act).apply { orientation = HORIZONTAL }
    private val subRow = LinearLayout(act).apply { orientation = HORIZONTAL }
    private val plot = TextView(act).apply {
        style(14f, Tm.GREY); ellipsize = TextUtils.TruncateAt.END; includeFontPadding = false
        // 19 dp lines
        if (android.os.Build.VERSION.SDK_INT >= 28) lineHeight = rp(38) else setLineSpacing(rp(38) - paint.getFontMetricsInt(null).toFloat(), 1f)
    }
    var plotBottom = plotBottom
        set(v) { field = v; fitPlot() }

    private fun line(color: Int) = TextView(act).apply { style(14f, color); maxLines = 1; ellipsize = TextUtils.TruncateAt.END; gravity = android.view.Gravity.CENTER_VERTICAL }

    init {
        orientation = VERTICAL
        addView(title, LayoutParams(-1, rp(76)))
        metaRow.addView(badge, LayoutParams(rp(48), rp(35)).apply { topMargin = rp(2); marginEnd = rp(32) })
        metaRow.addView(meta, LayoutParams(-2, rp(38)))
        addView(metaRow, LayoutParams(rp(864), rp(38)).apply { topMargin = rp(16) })
        castL.text = act.getString(com.thoxy.teluma.R.string.v_actors); dirL.text = act.getString(com.thoxy.teluma.R.string.v_director)
        audL.text = act.getString(com.thoxy.teluma.R.string.v_audio); subL.text = act.getString(com.thoxy.teluma.R.string.v_subs)
        // one column for the labels: as wide as the longest, 6 dp before the values
        val lw = listOf(castL, dirL, audL, subL).maxOf { it.paint.measureText(it.text.toString()) }.toInt() + rp(12)
        castRow.addView(castL, LayoutParams(lw, rp(38))); castRow.addView(cast, LayoutParams(-1, rp(38)))
        dirRow.addView(dirL, LayoutParams(lw, rp(38))); dirRow.addView(dir, LayoutParams(-1, rp(38)))
        audRow.addView(audL, LayoutParams(lw, rp(38))); audRow.addView(aud, LayoutParams(-1, rp(38)))
        subRow.addView(subL, LayoutParams(lw, rp(38))); subRow.addView(sub, LayoutParams(-1, rp(38)))
        addView(castRow, LayoutParams(rp(864), rp(38)).apply { topMargin = rp(16) })
        addView(dirRow, LayoutParams(rp(864), rp(38)))
        addView(audRow, LayoutParams(rp(864), rp(38)))
        addView(subRow, LayoutParams(rp(864), rp(38)))
        addView(plot, LayoutParams(rp(864), -2).apply { topMargin = rp(20) })
        show(null, null, null, null, null, null)
    }

    /** [audio], [subs]: languages of the tracks, when the source tells them (Jellyfin) */
    fun show(name: String?, rating: String?, info: String?, actors: String?, director: String?, text: String?, audio: String? = null, subs: String? = null) {
        title.text = name ?: ""
        badge.text = rating ?: ""; badge.visible(!rating.isNullOrBlank())
        meta.text = info ?: ""
        metaRow.visible(!rating.isNullOrBlank() || !info.isNullOrBlank())
        cast.text = actors ?: ""; castRow.visible(!actors.isNullOrBlank())
        dir.text = director ?: ""; dirRow.visible(!director.isNullOrBlank())
        // the director alone follows the meta line at the usual distance
        (dirRow.layoutParams as LayoutParams).topMargin = if (actors.isNullOrBlank()) rp(16) else 0
        aud.text = audio ?: ""; audRow.visible(!audio.isNullOrBlank())
        sub.text = subs ?: ""; subRow.visible(!subs.isNullOrBlank())
        // the first of the label rows follows the meta line at the usual distance
        (audRow.layoutParams as LayoutParams).topMargin = if (actors.isNullOrBlank() && director.isNullOrBlank()) rp(16) else 0
        (subRow.layoutParams as LayoutParams).topMargin = if (actors.isNullOrBlank() && director.isNullOrBlank() && audio.isNullOrBlank()) rp(16) else 0
        story = text
        plot.text = text ?: ""
        fitPlot()
    }

    private var story: String? = null

    /** What happens in the focused episode in place of the story of the series; null: the story again. */
    fun episode(text: String?) { plot.text = text?.takeIf { it.isNotBlank() } ?: story ?: "" }

    private fun fitPlot() {
        var top = 40 + 76
        if (metaRow.visibility == VISIBLE) top += 16 + 38
        if (castRow.visibility == VISIBLE) top += 16 + 38
        if (dirRow.visibility == VISIBLE) top += (if (castRow.visibility == VISIBLE) 0 else 16) + 38
        var rowsAbove = castRow.visibility == VISIBLE || dirRow.visibility == VISIBLE
        if (audRow.visibility == VISIBLE) { top += (if (rowsAbove) 0 else 16) + 38; rowsAbove = true }
        if (subRow.visibility == VISIBLE) top += (if (rowsAbove) 0 else 16) + 38
        top += 16
        plot.maxLines = ((plotBottom - top) / 38).coerceAtLeast(1)
    }

    companion object {
        /** "1.0" from "1", "7.4" from "7.40"; null when there is no rating. */
        fun rating(r: String?): String? {
            val v = r?.trim()?.replace(',', '.')?.toFloatOrNull() ?: return null
            if (v <= 0f) return null
            // one per poster, thousands for a big category: tenths by integer arithmetic instead of a Formatter. The
            // float is widened first (exact, as the Formatter does) so that 7.45f, really 7.4499998, still gives "7.4";
            // NaN, infinity and huge values keep the Formatter.
            if (!v.isFinite() || v >= 1e9f) return String.format(java.util.Locale.US, "%.1f", v)
            val t = Math.round(v.toDouble() * 10)
            return "${t / 10}.${t % 10}"
        }

        fun meta(vararg parts: String?) = parts.filter { !it.isNullOrBlank() }.joinToString("  •  ")

        /**
         * "1h 30m" (also "0h 45m") from the length the server gives in seconds, as the reference shows it: the text
         * duration is not used, a value up to 300 is taken as minutes, a larger one as seconds (whole minutes, cut);
         * null when the length is unknown.
         */
        fun duration(act: MainActivity, secs: Int): String? {
            if (secs <= 0) return null
            val m = if (secs <= 300) secs else secs / 60
            return act.getString(com.thoxy.teluma.R.string.v_hm, m / 60, m % 60)
        }
    }
}

/** A channel without a usable logo: the reference's grey "TV" tile, [s] square, centred in the box (l, t, w, h). */
object LogoPlaceholder {
    private val box = com.thoxy.teluma.util.fill(0xFF424547.toInt())
    private val text = tp(15f, Tm.BG, true)
    fun draw(c: Canvas, l: Float, t: Float, w: Float, h: Float, s: Float = h) {
        val x = l + (w - s) / 2; val y = t + (h - s) / 2
        c.drawRoundRect(x, y, x + s, y + s, s * 0.12f, s * 0.12f, box)
        text.textSize = s * 0.5f
        val tw = text.measureText("TV")
        c.line("TV", x + (s - tw) / 2, y + s / 2 - (text.descent() + text.ascent()) / 2, text, tw)
    }
}

/** "3" in white then " / 200" in grey, as the reference counts the cards of a wall. */
fun counterText(n: Int, of: Int): CharSequence {
    val s = SpannableString("$n / $of")
    s.setSpan(ForegroundColorSpan(Tm.WHITE), 0, n.toString().length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    return s
}

/**
 * Menu of an episode card or of a done recording (Menu, or long OK): one entry, "Open in external player", in a card
 * laid just above the focused card (under the focused row), measured on the reference: 396 x 96 px #232629, 16 px corners, the entry a 380 x 80 px light pill
 * 8 px inside, its 16 dp label 28 px in (it scrolls when too long). Left, Menu and Back close it; OK runs the entry.
 */
@android.annotation.SuppressLint("ViewConstructor")
class CardMenu(act: MainActivity, private val label: String) : DrawnView(act) {
    var onClose: (() -> Unit)? = null
    var onPick: (() -> Unit)? = null
    private val card = com.thoxy.teluma.util.fill(Tm.CARD)
    private val pill = com.thoxy.teluma.util.fill(0xFFE4E5E7.toInt())
    private val text = com.thoxy.teluma.util.tp(16f, Tm.BLACK)
    private val marquee = com.thoxy.teluma.util.Marquee(this)
    private val r = android.graphics.RectF()
    private var pressed = false

    init {
        isFocusable = true; defaultFocusHighlightEnabled = false; visibility = GONE
        // for a screen reader (and a mouse)
        contentDescription = label
        setOnClickListener { onPick?.invoke() }
    }

    val isOpen get() = visibility == VISIBLE
    fun open() { marquee.reset(); visibility = VISIBLE; requestFocus(); invalidate() }
    fun close() { visibility = GONE; pressed = false }

    override fun onDraw(c: android.graphics.Canvas) {
        r.set(0f, 0f, width.toFloat(), height.toFloat()); c.drawRoundRect(r, rpf(16f), rpf(16f), card)
        r.set(rpf(8f), rpf(8f), width - rpf(8f), height - rpf(8f)); c.drawRoundRect(r, rpf(8f), rpf(8f), pill)
        marquee.draw(c, label, rpf(36f), height / 2f, text, width - rpf(36f) - rpf(23f), this)
    }

    override fun onKeyDown(k: Int, e: KeyEvent): Boolean = when (k) {
        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MENU -> { if (e.repeatCount == 0) onClose?.invoke(); true }
        KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> true
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> { if (e.repeatCount == 0) pressed = true; true }
        else -> super.onKeyDown(k, e)
    }

    override fun onKeyUp(k: Int, e: KeyEvent): Boolean = when (k) {
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> { if (pressed) { pressed = false; onPick?.invoke() }; true }
        else -> super.onKeyUp(k, e)
    }
}

/**
 * The reference's menu under a channel of the search results (long OK or Menu): a card 396 x 176 px with rows of 80 px,
 * the focused one a light pill inset 8 px, labels 14 dp 33 px from the left. Up / Down move, OK picks, Left, Menu or Back close.
 */
class OptionsMenu(act: MainActivity) : DrawnView(act) {
    var labels: List<String> = emptyList()
    var onClose: (() -> Unit)? = null
    var onPick: ((Int) -> Unit)? = null
    var focus = 0
    private val card = com.thoxy.teluma.util.fill(Tm.CARD)
    private val pill = com.thoxy.teluma.util.fill(0xFFE4E5E7.toInt())
    private val dark = com.thoxy.teluma.util.tp(14f, Tm.BLACK)
    private val light = com.thoxy.teluma.util.tp(14f, Tm.WHITE)
    private val r = android.graphics.RectF()
    private var pressed = false

    init { isFocusable = true; defaultFocusHighlightEnabled = false; visibility = GONE }

    val isOpen get() = visibility == VISIBLE
    fun open() { focus = 0; visibility = VISIBLE; requestFocus(); invalidate() }
    fun close() { visibility = GONE; pressed = false }

    override fun onDraw(c: android.graphics.Canvas) {
        r.set(0f, 0f, width.toFloat(), height.toFloat()); c.drawRoundRect(r, rpf(16f), rpf(16f), card)
        for ((i, l) in labels.withIndex()) {
            val top = rpf(8f) + i * rpf(80f)
            if (i == focus) { r.set(rpf(8f), top, width - rpf(8f), top + rpf(78f)); c.drawRoundRect(r, rpf(8f), rpf(8f), pill) }
            c.textAt(l, rpf(33f), top + rpf(39f), if (i == focus) dark else light, width - rpf(33f) - rpf(20f))
        }
        nodes.drawn()
    }

    private val nodes = DrawnNodes(this, object : DrawnItems {
        override fun ids() = labels.indices.toList()
        override fun box(id: Int, out: RectF): Boolean {
            val top = rpf(8f) + id * rpf(80f)
            out.set(rpf(8f), top, width - rpf(8f), top + rpf(78f))
            return id in labels.indices
        }
        override fun label(id: Int) = labels.getOrNull(id) ?: ""
        override val current get() = focus
        override fun click(id: Int, long: Boolean) { focus = id; invalidate(); onPick?.invoke(id) }
    })

    override fun onKeyDown(k: Int, e: KeyEvent): Boolean = when (k) {
        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_BACK -> { if (e.repeatCount == 0) onClose?.invoke(); true }
        KeyEvent.KEYCODE_DPAD_UP -> { if (focus > 0) { focus--; invalidate() }; true }
        KeyEvent.KEYCODE_DPAD_DOWN -> { if (focus < labels.size - 1) { focus++; invalidate() }; true }
        KeyEvent.KEYCODE_DPAD_RIGHT -> true
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> { if (e.repeatCount == 0) pressed = true; true }
        else -> super.onKeyDown(k, e)
    }

    override fun onKeyUp(k: Int, e: KeyEvent): Boolean = when (k) {
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> { if (pressed) { pressed = false; onPick?.invoke(focus) }; true }
        KeyEvent.KEYCODE_BACK -> true
        else -> super.onKeyUp(k, e)
    }
}
