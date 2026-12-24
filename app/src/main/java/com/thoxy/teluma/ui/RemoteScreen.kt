package com.thoxy.teluma.ui

import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.feature.link.Link
import com.thoxy.teluma.util.T
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.dpf
import com.thoxy.teluma.util.fill

/**
 * A phone or tablet as the remote of a TV of the group (feature/link: its presses travel as `key` messages, straight over
 * the local network when the TV is on it): the D-pad and OK (held: long OK; a held arrow repeats), Back, Guide, Menu,
 * playback, channels, the TV's volume, digits, and text typed on the phone for the field the TV has focused.
 */
class RemoteScreen(act: MainActivity, private val tvId: String) : Screen(act) {
    private val root = FrameLayout(act).apply { setBackgroundColor(M.BG) }
    override val view: View get() = root
    private val tv get() = Link.peers[tvId]
    private val status = act.text(null, 13.5f, M.TEXT2, lines = 2).apply { gravity = Gravity.CENTER }
    private var digits = false
    private val listener: () -> Unit = { bindStatus() }

    /** "Watch here": shown while the TV plays something it can serve, on this network */
    private val watchHere = act.pillButton(act.getString(R.string.remote_watch_here), R.drawable.ic_cast, primary = true) {
        val p = tv ?: return@pillButton
        p.holds.firstOrNull { Link.relayable(it) }?.let { act.watchThrough(p, it) }
    }

    init {
        Link.listeners += listener
        build()
    }

    override fun onDestroy() { Link.listeners -= listener }
    override fun onConfig() = build()

    /** a request for the remote right is out (one at a time) */
    private var asking = false

    /** a key for the TV: sent when this device may be its remote; else the right is asked for first (its user answers there) */
    private fun press(k: String, long: Boolean = false) {
        val p = tv ?: return
        if (Link.mayDo(p, com.thoxy.teluma.feature.link.Right.REMOTE) == com.thoxy.teluma.feature.link.Choice.ALLOW) { Link.remoteKey(p, k, long); return }
        if (asking) return
        asking = true
        act.needRight(p, com.thoxy.teluma.feature.link.Right.REMOTE, done = { asking = false }) { Link.remoteKey(p, k, long) }
    }

    private fun bindStatus() {
        val p = tv
        watchHere.visibility = if (p != null && p.online && p.onLan && p.holds.any { Link.relayable(it) }) View.VISIBLE else View.GONE
        status.text = when {
            p == null || !p.online -> act.getString(R.string.link_offline)
            else -> listOfNotNull(act.getString(if (p.onLan) R.string.link_home else R.string.link_away),
                p.holds.firstOrNull()?.title?.ifBlank { null }?.let { act.getString(R.string.link_watching, it) }).joinToString(" · ")
        }
    }

    private fun build() {
        root.removeAllViews()
        // the views kept across builds leave the layout they were in (the screen turned): one parent at a time
        for (v in listOf(status, watchHere)) (v.parent as? android.view.ViewGroup)?.removeView(v)
        val col = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        val kb = act.iconButton(R.drawable.ic_keyboard, act.getString(R.string.remote_type)) { typeText() }
        col.addView(act.topBar(tv?.name?.ifBlank { null } ?: act.getString(R.string.remote_title), { act.goBack() }, kb, remote = false))
        col.addView(status, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(16), 0, dp(16), dp(8)) })
        bindStatus()
        // pick here, play there: the channels, films and series of this device, each choice sent to the TV (remote mode)
        col.addView(LinearLayout(act).apply {
            gravity = Gravity.CENTER
            fun pick(label: Int, icon: Int, section: Int) = act.pillButton(act.getString(label), icon) {
                RemoteMode.set(tvId); act.openSection(section)
            }
            addView(pick(R.string.tv, R.drawable.ic_tv, Section.TV), LinearLayout.LayoutParams(-2, -2).apply { setMargins(dp(4), 0, dp(4), 0) })
            addView(pick(R.string.movies, R.drawable.ic_movie, Section.MOVIES), LinearLayout.LayoutParams(-2, -2).apply { setMargins(dp(4), 0, dp(4), 0) })
            addView(pick(R.string.series, R.drawable.ic_series, Section.SERIES), LinearLayout.LayoutParams(-2, -2).apply { setMargins(dp(4), 0, dp(4), 0) })
        }, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(8), 0, dp(8), dp(8)) })
        col.addView(act.text(act.getString(R.string.remote_browse_sub, tv?.name ?: ""), 12.5f, M.TEXT3, lines = 2).apply { gravity = Gravity.CENTER },
            LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(16), 0, dp(16), dp(4)) })
        // remote mode ends here (the pill over the screens has no cross: it only leads back to this remote)
        if (RemoteMode.target == tvId) col.addView(act.pillButton(act.getString(R.string.remote_mode_off), R.drawable.ic_cancel) { RemoteMode.set(null); build() },
            LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.CENTER_HORIZONTAL; setMargins(dp(8), 0, dp(8), dp(4)) })
        // what the TV plays, watched here too through its relay (no stream of its own: the TV's is shared)
        col.addView(watchHere, LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.CENTER_HORIZONTAL; setMargins(dp(8), dp(4), dp(8), dp(8)) })
        val body = LinearLayout(act).apply {
            orientation = if (act.landscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        val padSize = minOf(dp(300), (minOf(act.resources.displayMetrics.widthPixels, act.resources.displayMetrics.heightPixels) * 0.7f).toInt())
        body.addView(Pad(), LinearLayout.LayoutParams(padSize, padSize).apply { setMargins(dp(16), dp(8), dp(16), dp(8)) })
        body.addView(if (digits) digitPad() else keys(), LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.CENTER })
        col.addView(android.widget.ScrollView(act).apply { isFillViewport = true; addView(body, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER)) },
            LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(col, FrameLayout.LayoutParams(-1, -1))
    }

    // ---- the buttons

    private fun round(icon: Int, label: Int, k: String, big: Boolean = false) =
        act.iconButton(icon, act.getString(label), size = if (big) 64 else 56) { press(k) }.apply {
            background = M.ripple(M.round(M.RAISED, if (big) 32f else 28f), if (big) 32f else 28f)
            setOnLongClickListener { press(k, long = true); true }
        }

    /** a pill with two halves (+ / −): channels, volume */
    private fun rocker(label: String, up: String, down: String, upDesc: Int, downDesc: Int): View = LinearLayout(act).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
        background = M.round(M.RAISED, 28f)
        fun half(t: String, k: String, d: Int) = act.text(t, 22f, M.TEXT, bold = true).apply {
            gravity = Gravity.CENTER; contentDescription = act.getString(d)
            background = M.ripple(null, 28f); isClickable = true
            setOnClickListener { Haptics.key(this); press(k) }
        }
        addView(half("+", up, upDesc), LinearLayout.LayoutParams(dp(56), dp(52)))
        addView(act.text(label, 11.5f, M.TEXT3).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(dp(56), -2))
        addView(half("−", down, downDesc), LinearLayout.LayoutParams(dp(56), dp(52)))
    }

    private fun row(vararg v: View) = LinearLayout(act).apply {
        gravity = Gravity.CENTER
        for (x in v) addView(x, LinearLayout.LayoutParams(-2, -2).apply { setMargins(dp(10), dp(6), dp(10), dp(6)) })
    }

    // the keys keep the places they have on a remote, in every language
    private fun keys(): View = LinearLayout(act).apply {
        layoutDirection = View.LAYOUT_DIRECTION_LTR
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
        addView(row(round(R.drawable.ic_back, R.string.km_k_back, "back"), round(R.drawable.ic_calendar, R.string.km_k_guide, "guide"),
            round(R.drawable.ic_more, R.string.km_k_menu, "menu")))
        addView(row(round(R.drawable.ic_rewind, R.string.km_k_rw, "rew"), round(R.drawable.ic_play_arrow, R.string.km_k_play, "play", big = true),
            round(R.drawable.ic_forward, R.string.km_k_ff, "ff")))
        addView(row(rocker("CH", "chup", "chdown", R.string.km_k_ch_up, R.string.km_k_ch_down),
            LinearLayout(act).apply {
                orientation = LinearLayout.VERTICAL
                addView(round(R.drawable.ic_info, R.string.km_k_info, "info"), LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(12) })
                addView(act.text("123", 16f, M.TEXT, bold = true).apply {
                    gravity = Gravity.CENTER; background = M.ripple(M.round(M.RAISED, 28f), 28f); isClickable = true
                    contentDescription = "0-9"
                    setOnClickListener { digits = true; build() }
                }, LinearLayout.LayoutParams(dp(56), dp(56)))
            },
            LinearLayout(act).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
                addView(rocker("VOL", "volup", "voldown", R.string.km_k_vol_up, R.string.km_k_vol_down))
                addView(round(R.drawable.ic_volume_off, R.string.km_k_mute, "mute"), LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(10) })
            }))
    }

    private fun digitPad(): View = LinearLayout(act).apply {
        layoutDirection = View.LAYOUT_DIRECTION_LTR
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
        fun d(c: String) = act.text(c, 22f, M.TEXT, bold = true).apply {
            gravity = Gravity.CENTER; background = M.ripple(M.round(M.RAISED, 28f), 28f); isClickable = true
            setOnClickListener { Haptics.key(this); press(c) }
        }
        fun r(vararg c: View) = LinearLayout(act).apply { gravity = Gravity.CENTER; for (x in c) addView(x, LinearLayout.LayoutParams(dp(64), dp(56)).apply { setMargins(dp(8), dp(5), dp(8), dp(5)) }) }
        addView(r(d("1"), d("2"), d("3"))); addView(r(d("4"), d("5"), d("6"))); addView(r(d("7"), d("8"), d("9")))
        addView(r(act.iconButton(R.drawable.ic_back, act.getString(R.string.remote_title)) { digits = false; build() }.apply { background = M.ripple(M.round(M.SURFACE, 28f), 28f) },
            d("0"), round(R.drawable.ic_check, R.string.km_k_ok, "ok")))
    }

    /** Text for the field the TV has focused (search, a name...), typed on this device's keyboard. */
    private fun typeText() = act.editText(act.getString(R.string.remote_type), "") { t ->
        val p = tv
        if (t.isNotEmpty() && p != null) act.needRight(p, com.thoxy.teluma.feature.link.Right.REMOTE) { Link.remoteText(p, t) }
    }

    // ---- the D-pad

    /** A ring with four arrows around OK: a tap presses, a held arrow repeats, a held OK is a long OK. */
    @SuppressLint("ViewConstructor")
    private inner class Pad : View(act) {
        private val ring = fill(M.SURFACE)
        private val center = fill(M.RAISED)
        private val lit = fill(0x26FFFFFF)
        private val arrow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = M.TEXT; style = Paint.Style.STROKE; strokeWidth = dpf(3f); strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
        private val okText = com.thoxy.teluma.util.tp(18f, M.TEXT, true)
        private var zone: String? = null
        private var longDone = false
        private val path = Path()

        init { contentDescription = act.getString(R.string.remote_title); isClickable = true }

        private fun zoneAt(x: Float, y: Float): String? {
            val cx = width / 2f; val cy = height / 2f; val r = minOf(width, height) / 2f
            val dx = x - cx; val dy = y - cy
            val d = kotlin.math.hypot(dx, dy)
            if (d > r) return null
            if (d < r * 0.38f) return "ok"
            return if (kotlin.math.abs(dx) > kotlin.math.abs(dy)) (if (dx > 0) "right" else "left") else (if (dy > 0) "down" else "up")
        }

        private val repeat = object : Runnable {
            override fun run() {
                val z = zone ?: return
                if (z == "ok") { longDone = true; Haptics.long(this@Pad); press("ok", long = true); return }
                longDone = true
                Haptics.key(this@Pad); press(z)
                App.main.postDelayed(this, 160)
            }
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    zone = zoneAt(e.x, e.y) ?: return false
                    longDone = false
                    Haptics.key(this)
                    App.main.postDelayed(repeat, 450)
                    invalidate()
                }
                MotionEvent.ACTION_UP -> {
                    App.main.removeCallbacks(repeat)
                    val z = zone
                    if (z != null && !longDone) press(z)
                    zone = null; invalidate()
                    performClick()
                }
                MotionEvent.ACTION_CANCEL -> { App.main.removeCallbacks(repeat); zone = null; invalidate() }
            }
            return true
        }

        override fun performClick(): Boolean { super.performClick(); return true }

        /** The five keys for a screen reader, each a button. */
        private val nodes = DrawnNodes(this, object : DrawnItems {
            private val keys = listOf("up" to R.string.km_k_up, "left" to R.string.km_k_left, "ok" to R.string.km_k_ok, "right" to R.string.km_k_right, "down" to R.string.km_k_down)
            override fun ids() = keys.indices.toList()
            override fun box(id: Int, out: android.graphics.RectF): Boolean {
                val cx = width / 2f; val cy = height / 2f; val r = minOf(width, height) / 2f; val s = r * 0.38f
                when (keys.getOrNull(id)?.first ?: return false) {
                    "up" -> out.set(cx - s, cy - r, cx + s, cy - s)
                    "down" -> out.set(cx - s, cy + s, cx + s, cy + r)
                    "left" -> out.set(cx - r, cy - s, cx - s, cy + s)
                    "right" -> out.set(cx + s, cy - s, cx + r, cy + s)
                    else -> out.set(cx - s, cy - s, cx + s, cy + s)
                }
                return r > 0
            }
            override fun label(id: Int) = keys.getOrNull(id)?.let { act.getString(it.second) } ?: ""
            override val current get() = -1
            override fun canLongClick(id: Int) = keys.getOrNull(id)?.first == "ok"
            override val longLabel get() = R.string.km_k_long_ok
            override fun click(id: Int, long: Boolean) { keys.getOrNull(id)?.let { press(it.first, long) } }
        })

        override fun onDraw(c: Canvas) {
            val cx = width / 2f; val cy = height / 2f; val r = minOf(width, height) / 2f
            c.drawCircle(cx, cy, r, ring)
            when (val z = zone) {
                null, "ok" -> {}
                else -> {
                    val start = when (z) { "right" -> -45f; "down" -> 45f; "left" -> 135f; else -> 225f }
                    c.drawArc(cx - r, cy - r, cx + r, cy + r, start, 90f, true, lit)
                }
            }
            center.color = if (zone == "ok") T.pill(T.FOCUS) else M.RAISED
            c.drawCircle(cx, cy, r * 0.36f, center)
            okText.color = if (zone == "ok") T.onPill(T.FOCUS_TEXT) else M.TEXT
            val ok = act.getString(R.string.km_k_ok)
            c.drawText(ok, cx - okText.measureText(ok) / 2, cy - (okText.descent() + okText.ascent()) / 2, okText)
            // the four chevrons, two thirds of the way out
            val a = r * 0.68f; val s = r * 0.09f
            fun chevron(x: Float, y: Float, dx: Float, dy: Float) {
                path.rewind()
                path.moveTo(x - dy * s - dx * s, y + dx * s - dy * s); path.lineTo(x, y); path.lineTo(x + dy * s - dx * s, y - dx * s - dy * s)
                c.drawPath(path, arrow)
            }
            chevron(cx, cy - a, 0f, -1f); chevron(cx, cy + a, 0f, 1f); chevron(cx - a, cy, -1f, 0f); chevron(cx + a, cy, 1f, 0f)
        }
    }
}
