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
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Connections
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.feature.link.Link
import com.thoxy.teluma.player.Engine
import com.thoxy.teluma.player.ExoEngine
import com.thoxy.teluma.player.Playing
import com.thoxy.teluma.player.Retry
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.dpf
import com.thoxy.teluma.util.style

/**
 * Multi-view as the reference lays it out (1920x1080 reference, 1 dp = 2 px), up to nine screens:
 * one screen 960x540 in the middle; two side by side; three or four in 960x540 cells; five to nine in 640x360 cells
 * (an incomplete last row centred); "enlarged": the chosen screen 1431x810 at the top, the others in a row under it.
 * Every picture is fitted 16:9 in its cell less 2 px; the focused one has a white frame (60 %) and the sound.
 * OK opens the menu at the right (the other screens dim); Back twice leaves for the full screen player on the focused channel.
 *
 * On phones and tablets (Teluma addition) the same picture is held sideways, fitted in whatever shape the screen has: a
 * tap gives a screen the sound, a tap on that one opens its menu.
 */
class MultiviewScreen(act: MainActivity, first: Channel?, more: List<Channel> = emptyList()) : Screen(act) {
    private class Tile(ctx: Context, val engine: Engine,
        /** its name among this device's streams (feature/link/Link.acquire) */
        val id: String) {
        var channel: Channel? = null
        var paused = false
        /** nothing plays in it: let go for a while ([suspend]), given up after its attempts, or refused its place */
        var off = false
        /** attempts in a row at a stream that fails (as the player: Retry.ATTEMPTS), and ends of it ([Retry.endDelayMs]) */
        var attempt = 0
        var ends = 0
        /** its next attempt, and the end of the wait after which it is taken as playing well */
        var retry: Runnable? = null
        var well: Runnable? = null
        val box = FrameLayout(ctx)
        val note = TextView(ctx).apply {
            style(13f, 0xFFFFFFFF.toInt()); gravity = Gravity.CENTER; setPadding(dp(8), dp(6), dp(8), dp(6)); setBackgroundColor(0x99000000.toInt()); visibility = View.GONE
        }
    }

    // (before the init block, which adds the first screen)
    private var dead = false
    private var nextTile = 0
    /** the streams were let go: the app left the screen, or the player asked for one (a reminder, a linked device) */
    private var suspended = false
    private val tiles = ArrayList<Tile>()
    private var focus = 0
    /** the screen shown big ("Enlarge screen"), null in the grid layouts */
    private var big: Tile? = null
    /** [big] fills the screen, the others lie over it in a corner */
    private var corner = false
    /** the screen that keeps the sound wherever the focus goes; null: the focused one has it */
    private var sound: Tile? = null
    private val menu = GuidePopup(act, compact = true)
    private val list = PlayerList(act, onPlay = { closePicker() }, onClose = { closePicker() })
    private var lastBack = 0L
    override val orientation get() = if (act.isTv) super.orientation else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE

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
                if (!corner || big == null) c.drawPath(corners, black)
                if (menu.isOpen && i != focus) c.drawRoundRect(r, rad, rad, dim)
                if (i == focus) { r.inset(dpf(1f), dpf(1f)); c.drawRoundRect(r, rad, rad, frame) }
            }
            nodes.drawn()
        }

        /** The screens for a screen reader: the one that has the sound is the selected one, OK opens its menu. */
        private val nodes = DrawnNodes(this, object : DrawnItems {
            override fun ids() = tiles.indices.filter { tiles[it].box.width > 0 }
            override fun box(id: Int, out: RectF): Boolean {
                val b = tiles.getOrNull(id)?.box ?: return false
                out.set(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat())
                return b.width > 0
            }
            override fun label(id: Int) = tiles.getOrNull(id)?.channel?.name ?: ""
            // what is written over it: an error, a new attempt
            override fun state(id: Int) = tiles.getOrNull(id)?.note?.takeIf { it.visibility == View.VISIBLE }?.text?.toString()
            override fun selected(id: Int) = id == focus
            override val current get() = focus
            // the screen under this view has the focus, not the view
            override val hasKeys: Boolean get() = this@MultiviewScreen.view.isFocused && !menu.isOpen && !list.isOpen
            override fun click(id: Int, long: Boolean) { focus = id; refresh(); openMenu() }
        })
    }

    private val hints = LinearLayout(act).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
        addView(TextView(act).apply { style(16f, 0xFFA0A0A0.toInt()); text = act.getString(if (act.isTv) R.string.mv_hint else R.string.mv_touch_hint); gravity = Gravity.CENTER })
        addView(TextView(act).apply { style(14f, 0xFFA0A0A0.toInt()); text = act.getString(R.string.mv_limit); gravity = Gravity.CENTER })
    }

    private val root = object : FrameLayout(act) {
        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            super.onLayout(changed, l, t, r, b)
            // the 16:9 page of the reference, whole and in the middle of a screen of another shape
            val k = minOf((r - l) / 1920f, (b - t) / 1080f)
            val left = ((r - l) - 1920f * k) / 2; val top = ((b - t) - 1080f * k) / 2
            val cells = cells()
            for ((i, tile) in tiles.withIndex()) {
                val c = cells.getOrNull(i) ?: continue
                // the picture, 16:9, fitted in the cell less 2 px on every side
                // (a screen alone fills its cell)
                val m = if (tiles.size == 1) 0f else 2f
                val cw = (c.width() - 2 * m) * k; val ch = (c.height() - 2 * m) * k
                val w = minOf(cw, ch * 16f / 9f); val h = w * 9f / 16f
                val x = left + c.left * k + m * k + (cw - w) / 2; val y = top + c.top * k + m * k + (ch - h) / 2
                val wi = w.toInt(); val hi = h.toInt()
                tile.box.measure(MeasureSpec.makeMeasureSpec(wi, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(hi, MeasureSpec.EXACTLY))
                tile.box.layout(x.toInt(), y.toInt(), x.toInt() + wi, y.toInt() + hi)
            }
            marks.invalidate()
        }
        override fun focusSearch(focused: View?, direction: Int): View? = focused
        @SuppressLint("ClickableViewAccessibility") // a screen reader has the screens themselves (marks)
        override fun onTouchEvent(e: android.view.MotionEvent): Boolean { if (e.action == android.view.MotionEvent.ACTION_UP) tapped(e.x, e.y); return true }
    }
    override val view: View get() = root

    init {
        root.setBackgroundColor(0xFF000000.toInt())
        root.isFocusable = true; root.defaultFocusHighlightEnabled = false
        root.addView(marks, FrameLayout.LayoutParams(-1, -1))
        root.addView(hints, FrameLayout.LayoutParams(-1, -2, if (act.isTv) Gravity.TOP else Gravity.BOTTOM).apply { if (act.isTv) topMargin = dpf(448.5f).toInt() else bottomMargin = dp(8) })
        root.addView(menu.view, if (act.isTv) FrameLayout.LayoutParams(dp(264), dp(128), Gravity.CENTER_VERTICAL or Gravity.START).apply { marginStart = dp(680) }
            else FrameLayout.LayoutParams(dp(248), dp(128), Gravity.CENTER))
        menu.view.setPadding(0, dp(4), 0, dp(4))
        menu.onClose = { menu.close(); hints.alpha = 1f; marks.invalidate(); root.requestFocus() }
        root.addView(list, FrameLayout.LayoutParams(-1, -1))
        list.visibility = View.GONE
        // the stream of the player moves into the first screen
        act.stopPlayback()
        if (first != null) add(first)
        for (c in more) if (!c.same(first)) add(c)
        refresh()
    }

    /** Cells of the layout, in reference pixels. */
    private fun cells(): List<RectF> {
        val n = tiles.size
        val b = big?.takeIf { it in tiles && n > 1 }
        if (b != null && corner) {
            val others = n - 1
            val h = minOf(300f, 1000f / others); val w = h * 16f / 9f
            var j = 0
            return tiles.map { t ->
                if (t === b) RectF(0f, 0f, 1920f, 1080f)
                else RectF(1880f - w, 1040f - (j + 1) * h, 1880f, 1040f - j * h).also { j++ }
            }
        }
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
    private fun place(id: String, c: Channel, refused: (String) -> Unit = { act.toast(it) }, then: () -> Unit) {
        val pl = Repo.playlistOf(c)
        Link.acquire(id, pl, c.key, c.name, lost = { by -> lost(id, by) }) { g ->
            // the screen closed, or let its streams go, while the place was asked for
            if (dead || suspended) { Link.release(id); return@acquire }
            when (g) {
                Link.Grant.OK -> then()
                Link.Grant.FULL -> refused(Connections.refusal(pl?.let { Link.limitOf(Link.acct(it), it) } ?: 0))
                Link.Grant.UNREACHABLE -> refused(act.getString(R.string.link_unreachable))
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

    private fun play(t: Tile, c: Channel) = place(t.id, c, refused = { m -> act.toast(m); if (t.off) note(t, m) }) {
        if (t !in tiles) { Link.release(t.id); return@place }
        t.attempt = 0; t.ends = 0
        start(t, c)
    }

    private fun note(t: Tile, text: String?) { t.note.text = text; t.note.visibility = if (text == null) View.GONE else View.VISIBLE; marks.invalidate() }

    private fun calm(t: Tile) {
        t.retry?.let { App.main.removeCallbacks(it) }; t.retry = null
        t.well?.let { App.main.removeCallbacks(it) }; t.well = null
    }

    /** Nothing plays in [t] any more and its place is free; its channel stays, to be played again. */
    private fun quiet(t: Tile) {
        calm(t)
        t.off = true
        t.engine.stop(); Link.release(t.id); Repo.playing(t.id, null, null)
    }

    /** The stream of [t] failed: tried again a few times at the pace of the player, then given up, its place free again. */
    private fun failed(t: Tile, msg: String) {
        if (t.off || t !in tiles) return
        val c = t.channel ?: return
        calm(t)
        val code = t.engine.lastHttpCode
        val err = act.getString(R.string.p_error_code, act.getString(R.string.p_error), if (code > 0) act.getString(R.string.p_code, code) else msg)
        if (++t.attempt > Retry.ATTEMPTS) { quiet(t); note(t, err); return }
        note(t, act.getString(R.string.p_retrying, err, t.attempt, Retry.ATTEMPTS))
        // an account of one or two streams that does not answer is likely at its limit: given time, as in the player
        val busy = t.engine.scarce && code == 0 && msg.contains("timeout", true)
        again(t, c, Retry.delayMs(if (busy) 458 else code, t.attempt))
    }

    private fun again(t: Tile, c: Channel, wait: Long) {
        val r = Runnable { t.retry = null; if (!t.off && t in tiles && t.channel === c) start(t, c) }
        t.retry = r
        App.main.postDelayed(r, wait)
    }

    private fun listen(t: Tile) {
        t.engine.listener = object : Engine.Listener {
            override fun onBuffering(b: Boolean) {
                if (t.off) return
                t.well?.let { App.main.removeCallbacks(it) }; t.well = null
                if (b) return
                note(t, null)
                // it plays for a while: its next failure starts the count again
                t.well = Runnable { t.well = null; t.attempt = 0; t.ends = 0 }.also { App.main.postDelayed(it, WELL_MS) }
            }
            override fun onVideoSize(w: Int, h: Int) {}
            override fun onError(msg: String, format: Boolean) = failed(t, msg)
            override fun onUnplayable(msg: String) = failed(t, msg)
            override fun onCertificate() {
                if (t.off || t !in tiles) return
                quiet(t); note(t, act.getString(R.string.p_error_code, act.getString(R.string.p_error), act.getString(R.string.p_err_certificate)))
            }
            override fun onEnded() {
                val c = t.channel ?: return
                if (t.off || t !in tiles) return
                calm(t)
                val wait = Retry.endDelayMs(++t.ends, relay = false)
                if (wait == null) { quiet(t); note(t, act.getString(R.string.p_error)) } else again(t, c, wait)
            }
        }
    }

    override val ownStreams get() = true
    override fun yieldStreams() = suspend()
    override fun onStop() = suspend()
    override fun onStart() { if (act.top === this) resume() }

    private fun suspend() {
        if (dead) return
        suspended = true
        for (t in tiles) if (!t.off) { quiet(t); note(t, null) }
    }

    /** In front again: every screen asks for its place, and plays once it has it. */
    private fun resume() {
        if (!suspended || dead || !act.isStartedNow) return
        suspended = false
        // what the player was given meanwhile ends here, as when multiview opens
        if (act.playing != null) act.stopPlayback()
        for (t in tiles.toList()) t.channel?.let { play(t, it) }
        refresh()
    }

    private fun start(t: Tile, c: Channel) {
        calm(t)
        t.channel = c; t.paused = false; t.off = false
        val pl = Repo.playlistOf(c)
        // a portal channel keeps its box marked as on while the tile plays it, the main player stopped or not
        val link = Repo.liveUrl(c)
        Repo.playing(t.id, link, pl)
        Repo.resolve(link, 0, pl, t.id) { url, err ->
            if (t.channel !== c || t !in tiles || t.off) return@resolve
            if (url == null) { failed(t, err?.message ?: ""); return@resolve }
            val e = t.engine
            // as the player opens it: the user agent of the channel's own playlist, a portal's address used once, and
            // an account of one or two streams not hammered
            e.live = true
            e.singleUse = Repo.singleUse(link)
            e.scarce = pl?.let { Connections.limit(it) }?.let { it in 1..2 } == true
            e.play(com.thoxy.teluma.data.Servers.now(url), com.thoxy.teluma.player.Playback.optsFor(c.opts ?: com.thoxy.teluma.data.StreamOpts(), pl?.let { com.thoxy.teluma.util.Http.uaFor(it) }), 0)
        }
    }

    private fun add(c: Channel) {
        if (tiles.size >= MAX) return
        val id = "mv:" + nextTile++
        place(id, c) {
            if (tiles.size >= MAX) { Link.release(id); return@place }
            val e = ExoEngine(act, tile = true)
            val t = Tile(act, e, id)
            t.box.addView(e.view, FrameLayout.LayoutParams(-1, -1))
            t.box.addView(t.note, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            listen(t)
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
        if (sound === t) sound = null
        root.removeView(t.box); drop(t)
        if (big === t || corner && tiles.size < 2) { big = null; layered() }
        focus = focus.coerceAtMost(tiles.size - 1).coerceAtLeast(0)
        refresh()
    }

    /** [t] is closed: its stream and its place at once, its player (which takes a moment to let its decoder go) just after. */
    private fun drop(t: Tile) {
        quiet(t)
        t.engine.listener = null
        App.main.post { t.engine.release() }
    }

    /** The small screens of the corner layout are drawn over the large one: a surface takes its height when it is put in the window. */
    private fun layered() {
        if (big == null) corner = false
        for (t in tiles) {
            val v = t.engine.view as? android.view.SurfaceView ?: continue
            val over = corner && t !== big
            if ((v.tag == true) == over) continue
            v.tag = over
            t.box.removeView(v); v.setZOrderMediaOverlay(over); t.box.addView(v, 0, FrameLayout.LayoutParams(-1, -1))
        }
    }

    private fun enlarge(t: Tile?, inCorner: Boolean) { big = t; corner = t != null && inCorner; layered(); refresh() }

    /** the channels of the screens, for "Last screens" */
    private fun remember() {
        val l = tiles.mapNotNull { it.channel }
        if (l.size > 1) App.prefs.setSv("mv_last", l.joinToString("\n") { "${it.pl}/${it.key}" })
    }
    private fun lastOnes() = App.prefs.sv("mv_last")?.split('\n').orEmpty().mapNotNull { Repo.channel(it.substringBefore('/').toLongOrNull() ?: 0L, it.substringAfter('/')) }

    private fun refresh() {
        val heard = sound ?: tiles.getOrNull(focus)
        tiles.forEach { t -> t.engine.volume = if (t === heard) 1f else 0f }
        hints.visibility = if (tiles.size <= 1) View.VISIBLE else View.GONE
        root.requestLayout()
        marks.invalidate()
    }

    private fun tapped(x: Float, y: Float) {
        if (list.isOpen) { closePicker(); return }
        if (menu.isOpen) { menu.onClose?.invoke(); return }
        val i = tiles.indexOfFirst { val b = it.box; x >= b.left && x < b.right && y >= b.top && y < b.bottom }
        // beside the screens: the menu too, the only way to add one when there is none
        if (i < 0 || i == focus) { Haptics.tap(root); openMenu(); return }
        focus = i
        Haptics.tap(root)
        refresh()
    }

    private fun openMenu() {
        val t = tiles.getOrNull(focus)
        val n = tiles.size
        fun e(id: Int, a: () -> Unit) = GuidePopup.Entry(act.getString(id), action = a)
        val items = ArrayList<GuidePopup.Entry>()
        if (n < MAX) {
            items += e(R.string.mv_add) { pickChannel(null) }
            items += e(R.string.mv_search_add) { searchAndAdd() }
            if (n <= 1) lastOnes().takeIf { it.isNotEmpty() }?.let { l ->
                items += e(R.string.mv_last) { for (c in l) if (tiles.none { c.same(it.channel) }) gate(c) { add(c) } }
            }
        }
        items += e(R.string.mv_change) { pickChannel(t) }
        if (n > 1 && t != null) {
            items += e(if (t.paused || t.off) R.string.mv_play else R.string.mv_pause) {
                // given up after its attempts: played again from the start
                if (t.off) { t.channel?.let { c -> play(t, c) }; return@e }
                t.paused = !t.paused; if (t.paused) t.engine.pause() else t.engine.resume()
            }
            items += e(if (big === t && !corner) R.string.mv_reduce else R.string.mv_enlarge) { enlarge(if (big === t && !corner) null else t, false) }
            items += e(if (big === t && corner) R.string.mv_reduce else R.string.mv_corner) { enlarge(if (big === t && corner) null else t, true) }
            items += e(if (sound === t) R.string.mv_sound_follow else R.string.mv_sound_keep) { sound = if (sound === t) null else t; refresh() }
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
        list.pick = { c -> closePicker(); gate(c) { if (into != null && into in tiles) { play(into, c); refresh() } else add(c) } }
        list.pickKey = (into ?: tiles.getOrNull(focus))?.channel?.key
        list.preview = false
        list.open(false)
    }

    /** the PIN of a locked channel, unless one of the screens shows it already */
    private fun gate(c: Channel, go: () -> Unit) { if (tiles.any { c.same(it.channel) }) go() else act.watchGate(c, go) }

    private fun closePicker() { list.close(); list.pick = null; root.requestFocus() }

    private fun searchAndAdd() {
        val s = SearchScreen(act)
        val pick = { c: Channel -> gate(c) { add(c) } }
        (s as? TvSearchScreen)?.pickChannel = pick
        (s as? MobileSearchScreen)?.pickChannel = pick
        act.push(s)
    }

    /** Full screen on the focused channel (Back twice, "Full screen"). */
    private fun toFullScreen() {
        remember()
        val c = tiles.getOrNull(focus)?.channel ?: run { act.pop(); return }
        // the player takes this screen's place (its streams end with it): the guide underneath does not show, nor start
        // its own channel, in between. The PIN of a locked channel was given when it came here
        act.replace(act.player())
        act.play(Playing(Playing.LIVE, c.name, Repo.liveUrl(c), channel = c).also { it.admitted = true })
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
        // the pictures lie the same way round in every language: the arrow really pressed
        when (com.thoxy.teluma.util.Rtl.key(e.keyCode)) {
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

    override fun onShow() { resume(); if (menu.isOpen) menu.focus() else if (!list.isOpen) root.requestFocus() }
    override fun onDestroy() {
        dead = true
        remember()
        list.close(); tiles.forEach { drop(it) }; tiles.clear()
        // a screen still waiting for its place
        for (n in 0 until nextTile) Link.release("mv:$n")
    }

    companion object {
        private const val MAX = 9
        /** a screen that played this long without a break is well (as Playback's own) */
        private const val WELL_MS = 20_000L
    }
}
