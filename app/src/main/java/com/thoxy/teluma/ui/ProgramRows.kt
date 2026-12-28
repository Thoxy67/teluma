package com.thoxy.teluma.ui

import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.view.KeyEvent
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Program
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.util.DrawnView
import com.thoxy.teluma.util.Time
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.dpf
import com.thoxy.teluma.util.drawIcon
import com.thoxy.teluma.util.fill
import com.thoxy.teluma.util.picture
import com.thoxy.teluma.util.round
import com.thoxy.teluma.util.textAt
import com.thoxy.teluma.util.textRight
import com.thoxy.teluma.util.tp

/**
 * Programmes by day as the reference lists them in My list and in Recordings (1920x1080, 1 dp = 2 px): rows
 * 548x55.5 dp from x = 24 dp, 59.5 dp apart, the focused one always 242.5 dp from the top under the name of its day;
 * title, times and what follows them (progress, minutes left, a mark), the channel; the focused row may carry a
 * round button at its right end. The description of the focused programme is a card at the top right and the group
 * of its channel sits at the bottom right. Right walks row -> its button -> [onRight]; Left gives [onLeft].
 */
@SuppressLint("ViewConstructor")
class ProgramRows(private val act: MainActivity) : DrawnView(act) {
    class Item(
        val title: String, val start: Long, val stop: Long, val ch: String, val chName: String,
        /** day the row is filed under */
        val day: Long,
        /** text of the second line (the times) */
        val line: String,
        /** 0..1 draws the progress line after the times, anything below 0 leaves it out */
        val progress: Float = -1f,
        /** text after the progress line */
        val left: String = "",
        val mark: Int = NONE,
        /** icon of the button of the focused row, 0 for none */
        val action: Int = 0,
        val airing: Boolean = false,
        val tag: Any? = null,
        /** times of the programme on the description card (a recording shows the programme it belongs to) */
        val cardStart: Long = start, val cardStop: Long = stop,
        /** what keeps the focus on the same row when the list is set again */
        val key: Any? = tag,
        /** playlist of the channel [ch], 0 when it is not known */
        val pl: Long = 0,
        /** what stands in place of the day over the rows of the same [day] (the downloads: a series) */
        val head: String? = null,
        /** a title that is no channel's: its picture, and what its card says in place of the times */
        val img: String? = null, val note: String? = null,
    ) {
        /** the channel, while its playlist is on */
        val channel get() = Repo.channel(pl, ch)
    }

    companion object {
        /** the card of each row, light enough for the plain background and for the video (History) */
        const val ROW = 0x0FFFFFFF
        const val NONE = 0; const val CATCHUP = 1; const val REC_RUNNING = 2; const val REC_SCHEDULED = 3; const val DOT = -1
    }

    private class Line(val day: String? = null, val item: Item? = null)

    var items: List<Item> = emptyList()
        set(v) {
            val keep = focused()?.key
            field = v
            val l = ArrayList<Line>()
            var day = Long.MIN_VALUE
            for (it in v) {
                if (it.day != day) { day = it.day; l += Line(day = it.head ?: Time.day(it.day).replaceFirstChar { c -> c.uppercase() }) }
                l += Line(item = it)
            }
            lines = l
            focus = l.indexOfFirst { it.item != null && keep != null && it.item.key == keep }.takeIf { it >= 0 } ?: l.indexOfFirst { it.item != null }
            // (set again every second while a download comes: the button keeps the focus)
            if (keep == null || focused()?.let { it.key == keep && it.action != 0 } != true) part = 0
            showDesc(); invalidate()
        }
    private var lines: List<Line> = emptyList()
    private var focus = -1
    /** 0 the row, 1 its button */
    private var part = 0
    val desc = GuideDescCard(act, 340, rows = true)
    var onClick: ((Item) -> Unit)? = null
    var onAction: ((Item) -> Unit)? = null
    var onLeft: (() -> Unit)? = null
    var onRight: (() -> Unit)? = null
    /** Up while the list is empty */
    var onUpEmpty: (() -> Unit)? = null
    /** long OK on a row (on its button it does nothing) */
    var onLongClick: ((Item) -> Unit)? = null
    /** drawn as focused while a menu of the focused row has the keys (reference) */
    var looksFocused = false
        set(v) { field = v; invalidate() }
    /** bottom of the focused row, from the top of the view */
    val focusedBottom get() = pin + dpf(55.5f)

    private val pill = fill(Tm.FOCUS)
    private val card = fill(ROW)
    private val tTitle = tp(16f, 0xFFFFFFFF.toInt()); private val tTitleNow = tp(16f, 0xFF90CAF9.toInt()); private val tTitleF = tp(16f, 0xFF000000.toInt())
    private val tTime = tp(13f, EpgGrid.GREY); private val tTimeF = tp(13f, 0xFF3A3D40.toInt())
    private val tName = tp(14f, 0xFFFFFFFF.toInt(), true); private val tNameF = tp(14f, 0xFF000000.toInt(), true)
    private val tDay = tp(14f, 0xFFD0D1D2.toInt(), true)
    private val tGroup = tp(16f, 0xFFFFFFFF.toInt())
    private val bar = fill(0xFFBFBFC0.toInt()); private val barBg = fill(0xFF45474A.toInt()); private val barF = fill(0xFF3A3D40.toInt()); private val barBgF = fill(0x33000000)
    private val red = fill(0xFFE53935.toInt())
    private val black = fill(0xFF000000.toInt())
    private val icCu = act.getDrawable(R.drawable.ic_history)
    private val icRec = act.getDrawable(R.drawable.ic_record)
    private val bmp = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dst = Rect()
    private val pin = dpf(242.5f)

    init { isFocusable = true; defaultFocusHighlightEnabled = false }

    fun focused(): Item? = lines.getOrNull(focus)?.item

    private fun hOf(l: Line) = if (l.day != null) dpf(62f) else dpf(59.5f)
    private fun topOf(i: Int): Float { var y = 0f; for (j in 0 until i) y += hOf(lines[j]); return y }

    private fun showDesc() {
        val e = focused()
        if (e == null) { desc.hide(); return }
        if (e.note != null) { desc.show(e.title, e.chName, e.progress, "", e.note, focus = false); return }
        val now = Time.now()
        val a = e.cardStart; val b = e.cardStop
        val airing = a <= now && now < b
        fun show(d: String?) {
            if (focused() !== e) return
            desc.show(e.title, Time.hm(a) + " — " + Time.hm(b), if (airing) ((now - a).toFloat() / (b - a).coerceAtLeast(1)) else -1f,
                if (airing) act.getString(R.string.minutes, Time.minutes(b - now)) else "", d, focus = false, archive = e.mark == CATCHUP && !airing)
        }
        show(null)
        e.channel?.let { c -> com.thoxy.teluma.data.Epg.description(c, Program(a, b, e.title)) { show(it) } }
    }

    private val titleMq = com.thoxy.teluma.util.Marquee(this)
    private val nameMq = com.thoxy.teluma.util.Marquee(this)

    override fun onFocusChanged(gain: Boolean, direction: Int, r: Rect?) { super.onFocusChanged(gain, direction, r); if (!gain) part = 0; titleMq.reset(); nameMq.reset(); invalidate() }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        if (lines.isEmpty() || focus < 0) return
        val lit = isFocused || looksFocused
        var y = pin - topOf(focus)
        for ((i, l) in lines.withIndex()) {
            val rh = hOf(l)
            if (y + rh > 0 && y < h) {
                if (l.day != null) c.textAt(l.day, dpf(36f), y + dpf(40.5f), tDay, dpf(400f))
                else l.item?.let { e ->
                    // reference: with the focus on the row's button the row loses its light pill, the button gets it
                    val sel = lit && i == focus
                    val f = sel && part != 1
                    c.round(dpf(24f), y, dpf(572f), y + dpf(55.5f), dpf(8f), if (f) pill else card)
                    titleMq.draw(c, e.title, dpf(36f), y + dpf(18.75f), if (f) tTitleF else if (e.airing) tTitleNow else tTitle, dpf(304f), if (f) e.key else null)
                    val tt = if (f) tTimeF else tTime
                    c.textAt(e.line, dpf(36f), y + dpf(38.5f), tt, dpf(200f))
                    var x = dpf(36f) + tt.measureText(e.line) + dpf(12f)
                    if (e.progress >= 0f) {
                        c.round(x, y + dpf(37f), x + dpf(40f), y + dpf(40f), dpf(1.5f), if (f) barBgF else barBg)
                        c.round(x, y + dpf(37f), x + dpf(40f) * e.progress.coerceIn(0f, 1f), y + dpf(40f), dpf(1.5f), if (f) barF else bar)
                        x += dpf(52f)
                        if (e.left.isNotEmpty()) { c.textAt(e.left, x, y + dpf(38.5f), tt, dpf(80f)); x += tt.measureText(e.left) + dpf(12f) }
                    }
                    when (e.mark) {
                        CATCHUP -> c.drawIcon(icCu, x, y + dpf(31.5f), dpf(14f), if (f) 0xFF3A3D40.toInt() else 0xFFA1A2A3.toInt())
                        REC_SCHEDULED -> c.drawIcon(icRec, x, y + dpf(31.5f), dpf(14f), if (f) 0xFF3A3D40.toInt() else 0xFFA1A2A3.toInt())
                        REC_RUNNING -> c.drawCircle(x + dpf(7f), y + dpf(38.5f), dpf(5.5f), red)
                    }
                    val ch = e.channel
                    val logo = ch?.logo ?: e.img
                    if (logo == null) LogoPlaceholder.draw(c, dpf(364f), y + dpf(11.5f), dpf(49.5f), dpf(33f))
                    else App.images.get(logo, dp(50), dp(33), this)?.let { b ->
                        val lw = dpf(49.5f); val lh = dpf(33f)
                        val s = minOf(lw / b.width, lh / b.height)
                        val bw = b.width * s; val bh = b.height * s
                        val lx = dpf(364f); val ly = y + dpf(11.5f)
                        dst.set((lx + (lw - bw) / 2).toInt(), (ly + (lh - bh) / 2).toInt(), (lx + (lw + bw) / 2).toInt(), (ly + (lh + bh) / 2).toInt())
                        c.picture(b, null, dst, bmp)
                    }
                    nameMq.draw(c, ch?.name ?: e.chName, dpf(425.5f), y + dpf(28f), if (f) tNameF else tName, dpf(96f), if (f) e.key else null)
                    if (sel && e.action != 0) {
                        val on = part == 1
                        if (on) c.drawCircle(dpf(546f), y + dpf(28f), dpf(18f), pill)
                        if (e.action == DOT) c.drawCircle(dpf(546f), y + dpf(28f), dpf(6f), black)
                        else c.drawIcon(act.getDrawable(e.action), dpf(534f), y + dpf(16f), dpf(24f), 0xFF000000.toInt())
                    }
                }
            }
            y += rh
        }
        focused()?.let { e -> e.channel?.let { ch -> c.textRight(Repo.groupLabel(Repo.groupOf(ch)), w - dpf(24f), dpf(518.25f), tGroup) } }
        nodes.drawn()
    }

    /** the rows for a screen reader: an id is the place in [lines] (the days are read, not pressed) */
    private val nodes = DrawnNodes(this, object : DrawnItems {
        /** the button of the focused row, an item of its own for the D-pad */
        private val bin = 1_000_000
        private fun binWord(e: Item) = act.getString(when (e.action) { DOT -> R.string.v_stop_recording; R.drawable.ic_cancel -> R.string.v_cancel_recording; else -> R.string.delete })
        override fun ids(): List<Int> {
            val b = android.graphics.RectF()
            return lines.indices.filter { box(it, b) }.flatMap { if (it == focus && box(bin, b)) listOf(it, bin) else listOf(it) }
        }
        override fun box(id: Int, out: android.graphics.RectF): Boolean {
            if (id == bin) { out.set(dpf(522f), pin + dpf(4f), dpf(570f), pin + dpf(52f)); return (focused()?.action ?: 0) != 0 }
            val l = lines.getOrNull(id) ?: return false
            if (focus < 0) return false
            val y = pin - topOf(focus) + topOf(id)
            out.set(dpf(24f), y, dpf(572f), y + hOf(l) - dpf(4f))
            return out.bottom > 0 && out.top < height
        }
        override fun label(id: Int): String {
            if (id == bin) return focused()?.let { binWord(it) } ?: ""
            val l = lines.getOrNull(id) ?: return ""
            val e = l.item ?: return l.day ?: ""
            return listOf(e.title, e.line, e.left, e.channel?.name ?: e.chName).filter { it.isNotBlank() }.joinToString(", ")
        }
        override val current get() = if (part == 1) bin else focus
        override fun canClick(id: Int) = id == bin || lines.getOrNull(id)?.item != null
        override fun canLongClick(id: Int) = onLongClick != null && id != bin
        override fun state(id: Int) = lines.getOrNull(id)?.item?.let { e -> when {
            e.mark == REC_RUNNING -> act.getString(R.string.recording_running)
            e.mark == REC_SCHEDULED -> act.getString(R.string.recording_scheduled)
            e.airing -> act.getString(R.string.ctl_live)
            e.mark == CATCHUP -> act.getString(R.string.catchup)
            else -> null
        } }
        override fun heading(id: Int) = lines.getOrNull(id)?.day != null
        // the button of the row, which the D-pad reaches with Right
        override fun actions(id: Int): List<Pair<String, () -> Unit>> {
            val e = lines.getOrNull(id)?.item ?: return emptyList()
            val go = onAction ?: return emptyList()
            if (e.action == 0) return emptyList()
            return listOf(binWord(e) to { go(e) })
        }
        override fun click(id: Int, long: Boolean) {
            if (id == bin) { focused()?.let { onAction?.invoke(it) }; return }
            val e = lines.getOrNull(id)?.item ?: return
            if (id != focus) { focus = id; part = 0; showDesc(); invalidate() }
            if (long) onLongClick?.invoke(e) else onClick?.invoke(e)
        }
        override fun scroll(dir: Int): Boolean {
            // the focused row never moves: the focus does, without going round
            val i = (if (dir > 0) focus + 1 until lines.size else focus - 1 downTo 0).firstOrNull { lines[it].item != null } ?: return false
            focus = i; part = 0; showDesc(); invalidate(); return true
        }
    })

    /** Up on the first row goes to the last one and Down on the last to the first (reference) */
    private fun move(d: Int) {
        var i = focus + d
        while (i in lines.indices && lines[i].item == null) i += d
        if (i !in lines.indices) {
            i = if (d > 0) 0 else lines.size - 1
            while (i in lines.indices && lines[i].item == null) i += d
        }
        if (i in lines.indices && i != focus) { focus = i; part = 0; showDesc(); invalidate() }
    }

    private var pressed = false
    private var longFired = false

    override fun onKeyDown(k: Int, e: KeyEvent): Boolean {
        when (k) {
            KeyEvent.KEYCODE_DPAD_UP -> { if (focused() == null) onUpEmpty?.invoke() else move(-1); return true }
            KeyEvent.KEYCODE_DPAD_DOWN -> { move(1); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { if (part == 0 && (focused()?.action ?: 0) != 0) { part = 1; invalidate() } else onRight?.invoke(); return true }
            KeyEvent.KEYCODE_DPAD_LEFT -> { if (part > 0) { part = 0; invalidate() } else onLeft?.invoke(); return true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (e.repeatCount == 0) { pressed = true; longFired = false }
                else if (pressed && !longFired && part == 0 && onLongClick != null && ListPane.heldLong(e)) { longFired = true; pressed = false; focused()?.let { onLongClick?.invoke(it) } }
                return true
            }
        }
        return super.onKeyDown(k, e)
    }

    override fun onKeyUp(k: Int, e: KeyEvent): Boolean {
        if (k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER || k == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            if (!pressed) return true
            pressed = false
            focused()?.let { if (part == 1) onAction?.invoke(it) else onClick?.invoke(it) }
            return true
        }
        return super.onKeyUp(k, e)
    }
}
