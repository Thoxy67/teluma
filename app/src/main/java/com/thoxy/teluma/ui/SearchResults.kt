package com.thoxy.teluma.ui

import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Program
import com.thoxy.teluma.util.DrawnView
import com.thoxy.teluma.util.Rtl
import com.thoxy.teluma.util.Time
import com.thoxy.teluma.util.drawIcon
import com.thoxy.teluma.util.fill
import com.thoxy.teluma.util.fromStart
import com.thoxy.teluma.util.picture
import com.thoxy.teluma.util.round
import com.thoxy.teluma.util.textAt
import com.thoxy.teluma.util.tp

private fun ok(k: Int) = k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER || k == KeyEvent.KEYCODE_NUMPAD_ENTER

/**
 * Search history as the reference shows it: round chips (32 dp high) in two columns 308 dp apart from x = 180 dp;
 * dark chips with white text while the history has the focus, dimmed otherwise, the focused one light with black
 * text. Left / Right / Up / Down move in the grid; Up from the first line reaches the bin.
 */
@SuppressLint("ViewConstructor")
class SearchChips(act: MainActivity) : DrawnView(act) {
    var items: List<String> = emptyList()
        set(v) { field = v; focus = focus.coerceIn(0, (v.size - 1).coerceAtLeast(0)); invalidate() }
    var focus = 0; private set
    /** the history line has the focus (the chips are lit even while the bin has it) */
    var active = false
        set(v) { field = v; invalidate() }
    var onClick: ((Int) -> Unit)? = null
    var onUp: (() -> Unit)? = null
    private val chip = fill(com.thoxy.teluma.util.T.GROUP); private val chipDim = fill(REST_DISC); private val chipF = fill(Tm.FOCUS)
    private val t = tp(16f, Tm.WHITE); private val tDim = tp(16f, Tm.FAINT); private val tF = tp(16f, Tm.BLACK)
    private var scroll = 0f
    private var pressed = false
    private val cols = 2
    private val pitchX get() = rpf(616f)
    private val pitchY get() = rpf(80f)

    init { isFocusable = true; defaultFocusHighlightEnabled = false }

    override fun onDraw(c: Canvas) {
        val h = rpf(64f)
        // the line of the focused chip stays in view
        val fy = (focus / cols) * pitchY
        if (fy - scroll + pitchY > height) scroll = fy + pitchY - height
        if (fy < scroll) scroll = fy
        for (i in items.indices) {
            val x = rpf(360f) + (i % cols) * pitchX
            val top = rpf(32f) + (i / cols) * pitchY - scroll
            if (top + h < 0 || top > height) continue
            val cw = (t.measureText(items[i]) + rpf(48f)).coerceAtMost(pitchX - rpf(16f))
            val f = isFocused && i == focus
            c.round(x, top, x + cw, top + h, h / 2, if (f) chipF else if (active || isFocused) chip else chipDim)
            c.textAt(items[i], x + rpf(24f), top + h / 2, if (f) tF else if (active || isFocused) t else tDim, cw - rpf(48f))
        }
        nodes.drawn()
    }

    private val nodes = DrawnNodes(this, object : DrawnItems {
        private val tmp = RectF()
        override fun ids() = items.indices.filter { box(it, tmp) }
        override fun box(id: Int, out: RectF): Boolean {
            if (id !in items.indices) return false
            val x = rpf(360f) + (id % cols) * pitchX
            val top = rpf(32f) + (id / cols) * pitchY - scroll
            out.set(x, top, x + (t.measureText(items[id]) + rpf(48f)).coerceAtMost(pitchX - rpf(16f)), top + rpf(64f))
            return out.bottom > 0 && out.top < height
        }
        override fun label(id: Int) = items.getOrNull(id) ?: ""
        override val current get() = focus
        override fun click(id: Int, long: Boolean) { go(id); onClick?.invoke(id) }
    })

    override fun onFocusChanged(gain: Boolean, direction: Int, r: Rect?) { super.onFocusChanged(gain, direction, r); invalidate() }

    private fun go(i: Int) { if (i in items.indices) { focus = i; invalidate() } }

    override fun onKeyDown(k: Int, e: KeyEvent): Boolean {
        when (k) {
            KeyEvent.KEYCODE_DPAD_LEFT -> { if (focus % cols > 0) go(focus - 1); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { if (focus % cols < cols - 1) go(focus + 1); return true }
            KeyEvent.KEYCODE_DPAD_UP -> { if (focus < cols) onUp?.invoke() else go(focus - cols); return true }
            KeyEvent.KEYCODE_DPAD_DOWN -> { go(minOf(focus + cols, items.size - 1).takeIf { it / cols > focus / cols } ?: focus); return true }
        }
        if (ok(k)) { if (e.repeatCount == 0) pressed = true; return true }
        return super.onKeyDown(k, e)
    }

    override fun onKeyUp(k: Int, e: KeyEvent): Boolean {
        if (ok(k)) { if (pressed && items.isNotEmpty()) onClick?.invoke(focus); pressed = false; return true }
        return super.onKeyUp(k, e)
    }
}

/**
 * The programmes found, as the reference lays them out (1920x1080 reference px): the channels that have some in a
 * column at the left (cells 240x206, the chosen one outlined, light while the column has the focus), the programmes
 * of the chosen channel in the middle (rows 824x111, 119 apart: title, day and times, the catch-up mark) and the
 * description of the focused programme at the right. Left reaches the column, Right the description.
 */
@SuppressLint("ViewConstructor")
class ProgramsBlock(private val act: MainActivity) : DrawnView(act) {
    class Entry(val channel: Channel, val programs: List<Program>)

    var entries: List<Entry> = emptyList()
        set(v) { field = v; whenCache.clear(); ch = 0; pi = 0; part = LIST; chScroll = 0f; pScroll = 0f; invalidate() }
    private var ch = 0
    private var pi = 0
    var part = LIST; private set
    var onUp: (() -> Unit)? = null
    var onDown: (() -> Unit)? = null
    var onPlay: ((Channel, Program?) -> Unit)? = null
    /** the focused programme changed (the description follows it) */
    var onFocusChange: (() -> Unit)? = null
    val focusedChannel get() = entries.getOrNull(ch)?.channel
    val focusedProgram get() = entries.getOrNull(ch)?.programs?.getOrNull(pi)

    private val pill = fill(Tm.FOCUS)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = 0xFF6C6E70.toInt(); strokeWidth = rpf(2f) }
    private val tTitle = tp(16f, Tm.WHITE); private val tTitleF = tp(16f, Tm.BLACK)
    private val tTime = tp(13f, Tm.GREY); private val tTimeF = tp(13f, 0xFF3A3D40.toInt())
    private val tName = tp(14f, Tm.WHITE, true); private val tNameF = tp(14f, Tm.BLACK, true)
    private val tNow = tp(13f, com.thoxy.teluma.util.T.ACCENT_LIGHT)
    private val partNames = SearchQuery.PARTS.map { act.getString(it) }
    private val icCu = act.getDrawable(R.drawable.ic_history)
    private val bmp = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dst = Rect()
    private var chScroll = 0f
    private var pScroll = 0f
    private var pressed = false

    init { isFocusable = true; defaultFocusHighlightEnabled = false }

    companion object { const val LIST = 0; const val CHANNELS = 1 }

    /**
     * [when_] of the programmes shown, per instance: each visible row asked for it on every frame while a title
     * scrolls (2 to 4 date formats each). Emptied with [entries], at midnight ("today" has the times alone) and when
     * the clock switches between 12 and 24 hours.
     */
    private val whenCache = java.util.IdentityHashMap<Program, String>()
    private var whenUntil = 0L
    private var whenH24 = Time.h24

    /** "Sun, 29 Nov, 08:00 — 09:30" */
    fun when_(p: Program): String {
        val now = Time.now()
        if (now >= whenUntil || whenH24 != Time.h24) {
            whenCache.clear(); whenH24 = Time.h24
            // the next midnight (a day and a half on, back to its start: right across a change of summer time too)
            whenUntil = Time.startOfDay(Time.startOfDay(now) + 36 * 3_600_000L)
        }
        return whenCache.getOrPut(p) { whenText(p, now) }
    }

    private fun whenText(p: Program, now: Long): String {
        val d = java.util.Date(p.start)
        // today's programmes with their times alone, as the reference lists them
        val today = android.text.format.DateFormat.format("yyyyMMdd", d) == android.text.format.DateFormat.format("yyyyMMdd", java.util.Date(now))
        val day = if (today) "" else android.text.format.DateFormat.format("EEE", d).toString() + ", " + android.text.format.DateFormat.format("d MMM", d) + ", "
        return day + Time.hm(p.start) + " — " + Time.hm(p.stop)
    }

    private fun catchup(c: Channel, p: Program, now: Long) = c.hasCatchup && p.start < now && p.stop > now - c.catchupDays * 86_400_000L

    override fun onDraw(c: Canvas) { paint(c); nodes.drawn() }

    /** For a screen reader: the channels, then the programmes of the chosen one. */
    private val nodes = DrawnNodes(this, object : DrawnItems {
        /** the first programme: the ids before it are the channels */
        private val first = 100_000
        private val tmp = RectF()
        private fun program(id: Int) = entries.getOrNull(ch)?.programs?.getOrNull(id - first)
        override fun ids() = entries.indices.filter { box(it, tmp) } +
            (entries.getOrNull(ch)?.programs?.indices?.map { first + it }?.filter { box(it, tmp) } ?: emptyList())
        override fun box(id: Int, out: RectF): Boolean {
            if (id < first) {
                if (id !in entries.indices) return false
                val y = id * rpf(206f) - chScroll
                out.set(rpf(48f), y, rpf(288f), y + rpf(206f))
            } else {
                if (program(id) == null) return false
                val y = (id - first) * rpf(119f) - pScroll
                out.set(rpf(336f), y, rpf(1160f), y + rpf(111f))
            }
            return out.bottom > 0 && out.top < height
        }
        override fun label(id: Int) = if (id < first) entries.getOrNull(id)?.channel?.name ?: "" else program(id)?.let { spoken(it.title, when_(it)) } ?: ""
        override fun state(id: Int) = if (id < first) entries.getOrNull(id)?.channel?.let { channelState(act, it) }
            else program(id)?.let { p -> focusedChannel?.let { programState(act, it, p) } }
        override fun selected(id: Int) = id == ch
        override val current get() = if (part == CHANNELS) ch else first + pi
        override fun canLongClick(id: Int) = id >= first && onMenu != null
        override fun actions(id: Int): List<Pair<String, () -> Unit>> =
            if (id < first && id != ch) listOf(act.getString(R.string.v_programs) to { choose(id) }) else emptyList()
        private fun choose(i: Int) { ch = i; pi = 0; pScroll = 0f; invalidate(); onFocusChange?.invoke() }
        override fun click(id: Int, long: Boolean) {
            if (id < first) { if (id != ch) choose(id); focusedChannel?.let { onPlay?.invoke(it, null) }; return }
            val p = program(id) ?: return
            part = LIST; pi = id - first; invalidate(); onFocusChange?.invoke()
            if (long) onMenu?.invoke() else focusedChannel?.let { onPlay?.invoke(it, p) }
        }
    })

    private fun paint(c: Canvas) {
        val f = isFocused || looksFocused
        val h = height.toFloat()
        val cellH = rpf(206f)
        // the chosen channel stays in view
        val ct = ch * cellH
        if (ct - chScroll < 0) chScroll = ct
        if (ct + cellH - chScroll > h) chScroll = ct + cellH - h
        val now = Time.now()
        for ((i, e) in entries.withIndex()) {
            val y = i * cellH - chScroll
            if (y + cellH < 0 || y > h) continue
            val sel = i == ch
            val lit = f && sel && part == CHANNELS
            if (lit) c.round(rpf(48f), y, rpf(288f), y + cellH, rpf(12f), pill)
            else if (sel) c.drawRoundRect(rpf(49f), y + rpf(1f), rpf(287f), y + cellH - rpf(1f), rpf(12f), rpf(12f), ring)
            if (App.images.get(e.channel.logo, rp(144), rp(96), this) == null && (e.channel.logo.isNullOrBlank() || App.images.missing(e.channel.logo, rp(144))))
                LogoPlaceholder.draw(c, rpf(96f), y + rpf(32f), rpf(144f), rpf(96f))
            App.images.get(e.channel.logo, rp(144), rp(96), this)?.let { b ->
                val lw = rpf(144f); val lh = rpf(96f)
                val s = minOf(lw / b.width, lh / b.height)
                val bw = b.width * s; val bh = b.height * s
                val lx = rpf(96f); val ly = y + rpf(32f)
                dst.set((lx + (lw - bw) / 2).toInt(), (ly + (lh - bh) / 2).toInt(), (lx + (lw + bw) / 2).toInt(), (ly + (lh + bh) / 2).toInt())
                c.picture(b, null, dst, bmp)
            }
            val tn = if (lit) tNameF else tName
            val nw = tn.measureText(e.channel.name).coerceAtMost(rpf(220f))
            c.textAt(e.channel.name, rpf(168f) - nw / 2, y + rpf(155f), tn, rpf(220f))
        }
        val e = entries.getOrNull(ch) ?: return
        val rowH = rpf(119f)
        val pt = pi * rowH
        if (pt - pScroll < 0) pScroll = pt
        if (pt + rowH - pScroll > h) pScroll = pt + rowH - h
        for ((j, p) in e.programs.withIndex()) {
            val y = j * rowH - pScroll
            if (y + rowH < 0 || y > h) continue
            val lit = f && j == pi && part == LIST
            if (lit) c.round(rpf(336f), y, rpf(1160f), y + rpf(111f), rpf(12f), pill)
            titleMq.draw(c, p.title, rpf(360f), y + rpf(37.5f), if (lit) tTitleF else tTitle, rpf(776f), if (lit) p else null)
            val tt = if (lit) tTimeF else tTime
            val s = when_(p)
            c.textAt(s, rpf(360f), y + rpf(77f), tt, rpf(560f))
            // the section it is in, at the end of the line (a past one that cannot be played has none)
            SearchQuery.part(p, now).takeIf { it != SearchQuery.PAST || catchup(e.channel, p, now) }?.let { k ->
                val w = tt.measureText(partNames[k]).coerceAtMost(rpf(200f))
                c.textAt(partNames[k], rpf(1136f) - w, y + rpf(77f), if (lit || k != SearchQuery.NOW) tt else tNow, rpf(200f))
            }
            if (catchup(e.channel, p, now)) c.drawIcon(icCu, rpf(360f) + tt.measureText(s) + rpf(24f), y + rpf(63f), rpf(28f), if (lit) 0xFF3A3D40.toInt() else Tm.ICON)
        }
    }

    private val titleMq = com.thoxy.teluma.util.Marquee(this)

    override fun onFocusChanged(gain: Boolean, direction: Int, r: Rect?) { super.onFocusChanged(gain, direction, r); if (gain) part = LIST; titleMq.reset(); invalidate() }

    /** Back on the list from the description card. */
    fun toList() { part = LIST; invalidate() }

    var onRight: (() -> Unit)? = null
    /** long OK or Menu on a programme of the list (its menu, reference) */
    var onMenu: (() -> Unit)? = null
    private var longFired = false
    /** drawn as focused while the menu of the focused programme has the keys */
    var looksFocused = false
        set(v) { field = v; invalidate() }
    /** bottom of the focused programme's pill, in this view's pixels */
    fun focusedBottom(): Float = pi * rpf(119f) - pScroll + rpf(111f)

    override fun onKeyDown(k: Int, e: KeyEvent): Boolean {
        val cur = entries.getOrNull(ch)
        when (k) {
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (part == CHANNELS) { if (ch > 0) { ch--; pi = 0; pScroll = 0f; invalidate(); onFocusChange?.invoke() } else onUp?.invoke() }
                else if (pi > 0) { pi--; invalidate(); onFocusChange?.invoke() } else onUp?.invoke()
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (part == CHANNELS) { if (ch < entries.size - 1) { ch++; pi = 0; pScroll = 0f; invalidate(); onFocusChange?.invoke() } else onDown?.invoke() }
                else if (cur != null && pi < cur.programs.size - 1) { pi++; invalidate(); onFocusChange?.invoke() } else onDown?.invoke()
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> { if (part == LIST) { part = CHANNELS; invalidate() }; return true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { if (part == CHANNELS) { part = LIST; invalidate() } else onRight?.invoke(); return true }
        }
        if (k == KeyEvent.KEYCODE_MENU && part == LIST && onMenu != null && focusedProgram != null) { if (e.repeatCount == 0) onMenu?.invoke(); return true }
        if (ok(k)) {
            if (e.repeatCount == 0) { pressed = true; longFired = false }
            else if (pressed && !longFired && part == LIST && onMenu != null && focusedProgram != null && ListPane.heldLong(e)) { longFired = true; onMenu?.invoke() }
            return true
        }
        return super.onKeyDown(k, e)
    }

    override fun onKeyUp(k: Int, e: KeyEvent): Boolean {
        if (ok(k)) {
            if (longFired) { pressed = false; longFired = false; return true }
            if (pressed) entries.getOrNull(ch)?.let { en -> onPlay?.invoke(en.channel, if (part == LIST) en.programs.getOrNull(pi) else null) }
            pressed = false; return true
        }
        return super.onKeyUp(k, e)
    }
}

/**
 * The results of a search, one section under the other: Channels (cards as in the player), Programmes
 * ([ProgramsBlock] and its description), then the movies and series ([CardRows]). The focused section moves up under
 * the search bar, the heading of the one before it staying just above; the sections that follow peek underneath.
 */
@SuppressLint("ViewConstructor")
class SearchResults(act: MainActivity) : FrameLayout(act) {
    val channels = CardStrip(act).apply { centred = true }
    val programs = ProgramsBlock(act)
    val desc = GuideDescCard(act, 332, rows = true)
    val vod = CardRows(act).apply { counter = false; rowGap = 64f; dimAlpha = 102; centred = true }
    private val labels = arrayOf(act.getString(R.string.v_channels), act.getString(R.string.v_programs))
    private val tOn = tp(16f, Tm.WHITE).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
    private val tOff = tp(16f, Tm.DIM).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
    /** index into [present] of the section that has (or last had) the focus */
    var current = 0; private set
    private var present: List<Int> = emptyList()
    var onUp: (() -> Unit)? = null

    init {
        setWillNotDraw(false)
        clipChildren = true
        addView(channels, LayoutParams(-1, rp(260)))
        addView(programs, LayoutParams(-1, -1))
        addView(desc, LayoutParams(-2, -2))
        addView(vod, LayoutParams(-1, -1))
        desc.outline = true
        channels.onFocusChange = { }
        programs.onUp = { go(current - 1) }
        programs.onDown = { go(current + 1) }
        programs.onRight = { if (desc.isOpen) desc.requestFocus() }
        desc.onDir = { d -> when (d) { KeyEvent.KEYCODE_DPAD_LEFT -> { programs.toList(); programs.requestFocus() }; KeyEvent.KEYCODE_DPAD_UP -> go(current - 1); KeyEvent.KEYCODE_DPAD_DOWN -> go(current + 1) } }
        vod.onUp = { go(current - 1) }
        // the series below the movies: the movies' heading collapses above them, as the sections do (reference)
        var vodRow = 0
        vod.onFocusChange = { if (vod.row != vodRow) { vodRow = vod.row; place() } }
    }

    /** the focused section is the movies and series, on its second row (series) */
    private fun vodBelow() = present.getOrNull(current) == VOD && vod.row > 0

    val isEmpty get() = present.isEmpty()

    /** Which sections have results; the first one becomes current. */
    fun set(hasChannels: Boolean, hasPrograms: Boolean, hasVod: Boolean) {
        present = listOfNotNull(if (hasChannels) CH else null, if (hasPrograms) PR else null, if (hasVod) VOD else null)
        current = 0
        place()
    }

    fun focusCurrent() { focusSection(present.getOrNull(current) ?: return) }

    private fun focusSection(s: Int) {
        when (s) { CH -> channels.requestFocus(); PR -> programs.requestFocus(); else -> vod.requestFocus() }
    }

    private fun go(i: Int) {
        if (i < 0) { onUp?.invoke(); return }
        if (i >= present.size) return
        current = i
        place()
        focusSection(present[i])
    }

    /** Down from the channel cards */
    fun down() = go(current + 1)

    /** the view starts under the search bar (164 px); headings are 38 px high */
    private fun headY(): Float = if (current == 0 && !vodBelow()) rpf(68f) else rpf(90f)

    private fun place() {
        // the heading of the current section, then its content; those before it collapse into one heading above
        var y = headY()
        val gapOf = mapOf(CH to 62f, PR to 78f, VOD to 0f)
        val heights = mapOf(CH to 248f, PR to 0f, VOD to 0f)
        for (s in listOf(CH, PR, VOD)) {
            val v: View = when (s) { CH -> channels; PR -> programs; else -> vod }
            val idx = present.indexOf(s)
            v.visibility = if (idx < 0 || idx < current) View.GONE else View.VISIBLE
            if (s == PR) desc.visibility = if (idx < 0 || idx < current || programs.focusedProgram == null) View.GONE else View.VISIBLE
        }
        for (k in current until present.size) {
            val s = present[k]
            val top = y + rpf(gapOf[s]!!)
            when (s) {
                CH -> { channels.translationX = -rpf(32f) * Rtl.sign; channels.translationY = top; y = top + rpf(heights[CH]!!) + rpf(32f) }
                PR -> {
                    programs.translationY = top
                    desc.translationX = rpf(1208f) * Rtl.sign; desc.translationY = top
                    // the programmes fill what is left of the screen; the movies follow far below
                    y = top + rpf(760f)
                }
                VOD -> vod.translationY = (if (k == current) headY() else y) + rpf(19f) - rpf(23.5f)
            }
        }
        invalidate()
    }

    /** a heading, 24 dp from the start of the screen */
    private fun head(c: Canvas, text: String, cy: Float, p: android.text.TextPaint) =
        c.fromStart(width.toFloat()) { c.textAt(text, rpf(48f), cy, p, rpf(600f)) }

    override fun onDraw(c: Canvas) {
        // headings of the channels and the programmes (the movies and series have theirs in CardRows)
        if (vodBelow()) vod.rows.getOrNull(vod.row - 1)?.let { head(c, it.label, headY() - rpf(51f), tOff) }
        else if (current > 0) present.getOrNull(current - 1)?.let { s -> if (s != VOD) head(c, labels[s], headY() - rpf(51f), tOff) }
        var y = headY()
        for (k in current until present.size) {
            val s = present[k]
            if (s == VOD) break
            val on = k == current && (hasFocus() || programs.looksFocused || channels.looksFocused)
            head(c, labels[s], y + rpf(19f), if (on) tOn else tOff)
            y += if (s == CH) rpf(62f + 248f + 32f) else rpf(78f + 760f)
        }
    }

    companion object { const val CH = 0; const val PR = 1; const val VOD = 2 }
}
