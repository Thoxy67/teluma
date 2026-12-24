package com.thoxy.teluma.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Connections
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.feature.link.Link
import com.thoxy.teluma.player.Engine
import com.thoxy.teluma.player.ExoEngine
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.dpf
import com.thoxy.teluma.util.style

/**
 * Multi-view as the reference lays it out (1920x1080 reference, 1 dp = 2 px), up to nine screens:
 * one screen 960x540 in the middle; two side by side; three or four in 960x540 cells; five to nine in 640x360 cells
 * (an incomplete last row centred); "enlarged": the chosen screen 1431x810 at the top, the others in a row under it.
 * Every picture is fitted 16:9 in its cell less 2 px; the focused one has a white frame (60 %) and the sound.
 * OK opens the menu at the right (the other screens dim); Back twice leaves for the full screen player on the focused channel.
 */
class MultiviewScreen(act: MainActivity, first: Channel?) : Screen(act) {
    private class Tile(ctx: Context, val engine: Engine,
        /** its name among this device's streams (feature/link/Link.acquire) */
        val id: String) {
        var channel: Channel? = null
        var paused = false
        val box = FrameLayout(ctx)
    }

    private val tiles = ArrayList<Tile>()
    private var focus = 0
    /** the screen shown big ("Enlarge screen"), null in the grid layouts */
    private var big: Tile? = null
    private val menu = GuidePopup(act, compact = true)
    private val list = PlayerList(act, onPlay = { closePicker() }, onClose = { closePicker() })
    private var lastBack = 0L

    @SuppressLint("ViewConstructor")
    private val marks = object : View(act) {
        private val frame = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dpf(2f); color = 0x99FFFFFF.toInt() }
        private val dim = Paint().apply { color = 0x99000000.toInt() }
        private val black = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF000000.toInt() }
        private val r = RectF()
        private val corners = Path()
        private val round = Path()
        override fun onDraw(c: Canvas) {
            val rad = dpf(4f)
            for ((i, t) in tiles.withIndex()) {
                val v = t.box
                if (v.width == 0) continue
                r.set(v.left.toFloat(), v.top.toFloat(), v.right.toFloat(), v.bottom.toFloat())
                // rounded corners: the picture is a surface under this view, its corners are covered
                corners.rewind(); corners.addRect(r, Path.Direction.CW)
                round.rewind(); round.addRoundRect(r, rad, rad, Path.Direction.CW)
                corners.op(round, Path.Op.DIFFERENCE)
                c.drawPath(corners, black)
                if (menu.isOpen && i != focus) c.drawRoundRect(r, rad, rad, dim)
                if (i == focus) { r.inset(dpf(1f), dpf(1f)); c.drawRoundRect(r, rad, rad, frame) }
            }
        }
    }

    private val hints = LinearLayout(act).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
        addView(TextView(act).apply { style(16f, 0xFFA0A0A0.toInt()); text = act.getString(R.string.mv_hint); gravity = Gravity.CENTER })
        addView(TextView(act).apply { style(14f, 0xFFA0A0A0.toInt()); text = act.getString(R.string.mv_limit); gravity = Gravity.CENTER })
    }

    private val root = object : FrameLayout(act) {
        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            super.onLayout(changed, l, t, r, b)
            val k = (r - l) / 1920f
            val cells = cells()
            for ((i, tile) in tiles.withIndex()) {
                val c = cells.getOrNull(i) ?: continue
                // the picture, 16:9, fitted in the cell less 2 px on every side
                // (a screen alone fills its cell)
                val m = if (tiles.size == 1) 0f else 2f
                val cw = (c.width() - 2 * m) * k; val ch = (c.height() - 2 * m) * k
                val w = minOf(cw, ch * 16f / 9f); val h = w * 9f / 16f
                val x = c.left * k + m * k + (cw - w) / 2; val y = c.top * k + m * k + (ch - h) / 2
                val wi = w.toInt(); val hi = h.toInt()
                tile.box.measure(MeasureSpec.makeMeasureSpec(wi, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(hi, MeasureSpec.EXACTLY))
                tile.box.layout(x.toInt(), y.toInt(), x.toInt() + wi, y.toInt() + hi)
            }
            marks.invalidate()
        }
        override fun focusSearch(focused: View?, direction: Int): View? = focused
    }
    override val view: View get() = root

    init {
        root.setBackgroundColor(0xFF000000.toInt())
        root.isFocusable = true; root.defaultFocusHighlightEnabled = false
        root.addView(marks, FrameLayout.LayoutParams(-1, -1))
        root.addView(hints, FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply { topMargin = dpf(448.5f).toInt() })
        root.addView(menu.view, FrameLayout.LayoutParams(dp(208), dp(128), Gravity.CENTER_VERTICAL or Gravity.START).apply { leftMargin = dp(736) })
        menu.view.setPadding(0, dp(4), 0, dp(4))
        menu.onClose = { menu.close(); hints.alpha = 1f; marks.invalidate(); root.requestFocus() }
        root.addView(list, FrameLayout.LayoutParams(-1, -1))
        list.visibility = View.GONE
        // the stream of the player moves into the first screen
        act.stopPlayback()
        if (first != null) add(first)
        refresh()
    }

    /** Cells of the layout, in reference pixels. */
    private fun cells(): List<RectF> {
        val n = tiles.size
        val b = big?.takeIf { it in tiles && n > 1 }
        if (b != null) {
            val others = n - 1
            val sw = minOf(477f, 1920f / others)
            val x0 = (1920f - others * sw) / 2
            var j = 0
            return tiles.map { t ->
                if (t === b) RectF(244.5f, 0f, 1675.5f, 810f)
                else RectF(x0 + j * sw, 810f, x0 + (j + 1) * sw, 1080f).also { j++ }
            }
        }
        if (n <= 1) return listOf(RectF(480f, 270f, 1440f, 810f))
        val cols = if (n <= 4) 2 else 3
        val cw = 1920f / cols; val chh = cw * 9f / 16f
        val rows = (n + cols - 1) / cols
        val y0 = (1080f - rows * chh) / 2
        return List(n) { i ->
            val row = i / cols
            val inRow = if (row == rows - 1) n - row * cols else cols
            val x0 = (1920f - inRow * cw) / 2
            val col = i - row * cols
            RectF(x0 + col * cw, y0 + row * chh, x0 + (col + 1) * cw, y0 + (row + 1) * chh)
        }
    }

    /**
     * Teluma addition: each screen is a stream of its own, which takes its place among its account's streams before it
     * opens (this device's and the linked devices': feature/link/Link.acquire); an account that allows no more
     * refuses the screen with a message, instead of the provider cutting another one. [then] runs once the place is given.
     */
    private fun place(id: String, c: Channel, then: () -> Unit) {
        val pl = Repo.playlistOf(c)
        Link.acquire(id, pl, c.key, c.name, lost = { by -> lost(id, by) }) { g ->
            if (dead) { Link.release(id); return@acquire }
            when (g) {
                Link.Grant.OK -> then()
                Link.Grant.FULL -> act.toast(Connections.refusal(pl?.let { Link.limitOf(Link.acct(it), it) } ?: 0))
                Link.Grant.UNREACHABLE -> act.toast(act.getString(R.string.link_unreachable))
            }
        }
    }

    /** the screen [id] lost its place (another device took it over, or the group cannot be reached): it closes */
    private fun lost(id: String, by: String?) {
        val i = tiles.indexOfFirst { it.id == id }
        if (i < 0) return
        remove(i)
        if (by != null) act.toast(act.getString(R.string.link_taken, by))
    }

    private var dead = false
    private var nextTile = 0

    private fun play(t: Tile, c: Channel) = place(t.id, c) {
        if (t !in tiles) { Link.release(t.id); return@place }
        start(t, c)
    }

    private fun start(t: Tile, c: Channel) {
        t.channel = c; t.paused = false
        // a portal channel keeps its box marked as on while the tile plays it, the main player stopped or not
        Repo.playing(t.id, Repo.liveUrl(c), Repo.playlistOf(c))
        Repo.resolve(Repo.liveUrl(c), 0, Repo.playlistOf(c)) { url, _ -> if (url != null && t.channel === c && t in tiles) t.engine.play(url, c.opts) }
    }

    private fun add(c: Channel) {
        if (tiles.size >= MAX) return
        val id = "mv:" + nextTile++
        place(id, c) {
            if (tiles.size >= MAX) { Link.release(id); return@place }
            val e = ExoEngine(act)
            val t = Tile(act, e, id)
            t.box.addView(e.view, FrameLayout.LayoutParams(-1, -1))
            (e.view as? android.view.SurfaceView)?.setZOrderMediaOverlay(false)
            root.addView(t.box, 0, FrameLayout.LayoutParams(0, 0))
            tiles += t
            focus = tiles.size - 1
            start(t, c)
            refresh()
        }
    }

    private fun remove(i: Int) {
        val t = tiles.getOrNull(i) ?: return
        tiles.removeAt(i)
        if (big === t) big = null
        root.removeView(t.box); t.engine.release(); Link.release(t.id); Repo.playing(t.id, null, null)
        focus = focus.coerceAtMost(tiles.size - 1).coerceAtLeast(0)
        refresh()
    }

    private fun refresh() {
        tiles.forEachIndexed { i, t -> t.engine.volume = if (i == focus) 1f else 0f }
        hints.visibility = if (tiles.size <= 1) View.VISIBLE else View.GONE
        root.requestLayout()
        marks.invalidate()
    }

    private fun openMenu() {
        val t = tiles.getOrNull(focus)
        val n = tiles.size
        fun e(id: Int, a: () -> Unit) = GuidePopup.Entry(act.getString(id), action = a)
        val items = ArrayList<GuidePopup.Entry>()
        if (n < MAX) {
            items += e(R.string.mv_add) { pickChannel(null) }
            items += e(R.string.mv_search_add) { searchAndAdd() }
        }
        items += e(R.string.mv_change) { pickChannel(t) }
        if (n > 1 && t != null) {
            items += e(if (t.paused) R.string.mv_play else R.string.mv_pause) { t.paused = !t.paused; if (t.paused) t.engine.pause() else t.engine.resume() }
            items += e(if (big === t) R.string.mv_reduce else R.string.mv_enlarge) { big = if (big === t) null else t; refresh() }
            items += e(R.string.mv_fullscreen) { toFullScreen() }
            items += e(R.string.mv_remove) { remove(focus) }
        }
        hints.alpha = 0.4f
        menu.view.layoutParams = (menu.view.layoutParams as FrameLayout.LayoutParams).apply { height = items.size * dp(40) + dp(8) }
        menu.open(items)
        marks.invalidate()
    }

    /** The channel list of the player, laid over the screens: OK takes the channel for a new screen or for [into]. */
    private fun pickChannel(into: Tile?) {
        list.pick = { c -> closePicker(); if (into != null && into in tiles) { play(into, c); refresh() } else add(c) }
        list.pickKey = (into ?: tiles.getOrNull(focus))?.channel?.key
        list.preview = false
        list.open(false)
    }

    private fun closePicker() { list.close(); list.pick = null; root.requestFocus() }

    private fun searchAndAdd() {
        val s = SearchScreen(act)
        (s as? TvSearchScreen)?.pickChannel = { c -> add(c) }
        act.push(s)
    }

    /** Full screen on the focused channel (Back twice, "Full screen"). */
    private fun toFullScreen() {
        val c = tiles.getOrNull(focus)?.channel
        act.pop()
        if (c != null) { act.playChannel(c, null); act.push(act.player()) }
    }

    private fun move(dx: Int, dy: Int) {
        val cells = cells()
        val cur = cells.getOrNull(focus) ?: return
        var best = -1; var bestD = Float.MAX_VALUE
        for ((i, c) in cells.withIndex()) {
            if (i == focus) continue
            val ddx = c.centerX() - cur.centerX(); val ddy = c.centerY() - cur.centerY()
            val along = ddx * dx + ddy * dy
            if (along <= 1f) continue
            val across = kotlin.math.abs(ddx * dy) + kotlin.math.abs(ddy * dx)
            val d = along + across * 2
            if (d < bestD) { bestD = d; best = i }
        }
        if (best >= 0) { focus = best; refresh() }
    }

    override fun onKey(e: KeyEvent): Boolean {
        if (list.isOpen) return list.key(e)
        if (menu.isOpen) return false
        when (e.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> move(-1, 0)
            KeyEvent.KEYCODE_DPAD_RIGHT -> move(1, 0)
            KeyEvent.KEYCODE_DPAD_UP -> move(0, -1)
            KeyEvent.KEYCODE_DPAD_DOWN -> move(0, 1)
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_MENU -> { if (e.repeatCount == 0) openMenu() }
            else -> return false
        }
        return true
    }

    override fun onBack(): Boolean {
        if (list.isOpen) { if (!list.back()) closePicker(); return true }
        if (menu.isOpen) { menu.onClose?.invoke(); return true }
        val now = System.currentTimeMillis()
        if (now - lastBack > 2000) { lastBack = now; act.toast(act.getString(R.string.mv_exit)); return true }
        toFullScreen()
        return true
    }

    override fun onShow() { if (menu.isOpen) menu.focus() else if (!list.isOpen) root.requestFocus() }
    override fun onDestroy() {
        dead = true
        list.close(); tiles.forEach { it.engine.release(); Link.release(it.id); Repo.playing(it.id, null, null) }; tiles.clear()
        // a screen still waiting for its place
        for (n in 0 until nextTile) Link.release("mv:$n")
    }

    companion object { private const val MAX = 9 }
}
