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
 * the local network when the TV is on it): what the TV plays, the favourite and last channels (a tap plays one there),
 * the D-pad and OK (held: long OK) or a surface to slide on, Back, Guide, Menu, playback, channels, the TV's volume (the
 * phone's volume keys too), digits, and text typed on the phone for the field the TV has focused. What can be held
 * (arrows, channels, volume) is sent as the finger lands and repeats.
 */
class RemoteScreen(act: MainActivity, private val tvId: String) : Screen(act) {
    private val root = FrameLayout(act).apply { setBackgroundColor(M.BG) }
    override val view: View get() = root
    private val tv get() = Link.peers[tvId]
    private val status = act.text(null, 13.5f, M.TEXT2, lines = 2).apply { gravity = Gravity.CENTER }
    private var digits = false
    private val listener: () -> Unit = { bindStatus() }
    /** the programme's progress moves on */
    private val tick = object : Runnable { override fun run() { now.bind(); App.main.postDelayed(this, 20_000) } }
    /** a surface to slide on instead of the arrows */
    private var touch: Boolean
        get() = App.prefs.b("remote_touch", false)
        set(v) = App.prefs.setB("remote_touch", v)

    /** "Watch here", in the card of what the TV plays (through its relay, no stream of its own): while the TV can serve it, on this network */
    private val watchHere = act.iconButton(R.drawable.ic_cast, act.getString(R.string.remote_watch_here), tint = M.ON_SEL) {
        val p = tv ?: return@iconButton
        p.holds.firstOrNull { Link.relayable(it) }?.let { act.watchThrough(p, it) }
    }.apply { background = M.ripple(M.round(M.SEL, 24f), 24f) }

    private val now = NowCard()

    init {
        Link.listeners += listener
        build()
        tv?.let { Link.nearer(it) }
        App.main.postDelayed(tick, 20_000)
    }

    override fun onDestroy() { Link.listeners -= listener; App.main.removeCallbacks(tick) }

    /** the phone's volume keys are the TV's while its remote shows and nothing plays here */
    override fun onKey(e: android.view.KeyEvent): Boolean {
        val k = when (e.keyCode) { android.view.KeyEvent.KEYCODE_VOLUME_UP -> "volup"; android.view.KeyEvent.KEYCODE_VOLUME_DOWN -> "voldown"; else -> return false }
        if (act.playing != null || tv?.online != true) return false
        val t = android.os.SystemClock.uptimeMillis()
        if (e.repeatCount == 0 || t - volumeAt >= REPEAT_MS) { volumeAt = t; Haptics.step(root); press(k) }
        return true
    }
    override fun onKeyUp(e: android.view.KeyEvent): Boolean =
        (e.keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP || e.keyCode == android.view.KeyEvent.KEYCODE_VOLUME_DOWN) && act.playing == null && tv?.online == true
    private var volumeAt = 0L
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
        watchHere.visibility = if (p != null && p.online && p.watchable && p.holds.any { Link.relayable(it) }) View.VISIBLE else View.GONE
        status.text = when {
            p == null || !p.online -> act.getString(R.string.link_offline)
            else -> act.getString(if (p.onLan) R.string.link_home else R.string.link_away)
        }
        now.bind()
    }

    // ---- what the TV plays

    /** The TV's channel or film: logo, programme, how far it is, what comes next (from this device's own guide). */
    @SuppressLint("ViewConstructor")
    private inner class NowCard : LinearLayout(act) {
        private var channel: com.thoxy.teluma.data.Channel? = null
        private var of: String? = null
        private var part = -1f
        private val logo = LogoTile { channel }
        private val title = act.text(null, 16f, M.TEXT, bold = true)
        private val prog = act.text(null, 13.5f, M.TEXT2)
        private val next = act.text(null, 12.5f, M.TEXT3)
        private val bar = object : View(act) {
            private val back = fill(M.RAISED); private val done = fill(T.ACCENT)
            override fun onDraw(c: Canvas) {
                val r = height / 2f; val w = width * part.coerceIn(0f, 1f)
                c.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), r, r, back)
                if (layoutDirection == LAYOUT_DIRECTION_RTL) c.drawRoundRect(width - w, 0f, width.toFloat(), height.toFloat(), r, r, done)
                else c.drawRoundRect(0f, 0f, w, height.toFloat(), r, r, done)
            }
        }

        init {
            gravity = Gravity.CENTER_VERTICAL
            background = M.round(M.SURFACE, 16f)
            setPaddingRelative(dp(12), dp(10), dp(16), dp(10))
            addView(logo, LayoutParams(dp(76), dp(52)))
            addView(LinearLayout(act).apply {
                orientation = VERTICAL
                addView(title); addView(prog)
                addView(bar, LayoutParams(-1, dp(4)).apply { setMargins(0, dp(6), 0, dp(4)) })
                addView(next)
            }, LayoutParams(0, -2, 1f).apply { marginStart = dp(12) })
            addView(watchHere, LayoutParams(dp(48), dp(48)).apply { marginStart = dp(12) })
        }

        fun bind() {
            val h = tv?.takeIf { it.online }?.holds?.firstOrNull { it.id == Link.PLAYER || it.id.isEmpty() }
            visibility = if (h == null || h.title.isBlank()) View.GONE else View.VISIBLE
            if (h == null) { of = null; channel = null; return }
            val key = "${h.acct}/${h.ch}/${h.title}"
            if (key != of || channel == null) { of = key; channel = if (h.vod) null else channelOf(h) }
            val c = channel
            title.text = c?.name ?: h.title
            logo.visibility = if (c == null) View.GONE else View.VISIBLE
            logo.invalidate()
            val t = System.currentTimeMillis()
            val p = c?.let { com.thoxy.teluma.data.Epg.now(it, t) }
            val n = c?.let { com.thoxy.teluma.data.Epg.next(it, t) }
            fun set(v: TextView, s: String?) { v.text = s; v.visibility = if (s.isNullOrBlank()) View.GONE else View.VISIBLE }
            set(prog, p?.title)
            set(next, n?.let { com.thoxy.teluma.util.Time.hm(it.start) + "  " + it.title })
            part = p?.progress(t) ?: -1f
            bar.visibility = if (p == null) View.GONE else View.VISIBLE
            bar.invalidate()
        }

        /** the TV's channel among this device's: the same account and key, else the same name */
        private fun channelOf(h: com.thoxy.teluma.feature.link.Slots.Hold): com.thoxy.teluma.data.Channel? {
            val R = com.thoxy.teluma.data.Repo
            h.ch?.let { k -> R.active.values.firstOrNull { Link.acct(it) == h.acct }?.let { pl -> R.channel(pl.id, k)?.let { return it } } }
            return R.channels.firstOrNull { it.name.equals(h.title, ignoreCase = true) }
        }
    }

    private inner class LogoTile(private val channel: () -> com.thoxy.teluma.data.Channel?) : View(act) {
        private val bg = fill(M.RAISED); private val bmp = Paint(Paint.FILTER_BITMAP_FLAG)
        private val dst = android.graphics.Rect(); private val rect = android.graphics.RectF()
        private val letter = com.thoxy.teluma.util.tp(20f, M.TEXT2, true)
        override fun onDraw(c: Canvas) {
            val ch = channel() ?: return
            c.channelLogo(ch.logo, 0f, 0f, width.toFloat(), height.toFloat(), this, bg, bmp, dst, rect)
            // no logo (or not here yet): how the name starts
            if (App.images.get(ch.logo, width, height, this) != null) return
            val t = ch.name.trim().take(2).uppercase()
            c.drawText(t, (width - letter.measureText(t)) / 2, height / 2f - (letter.descent() + letter.ascent()) / 2, letter)
        }
    }

    /** The favourite channels, then the last ones watched here: a tap plays one on the TV. Null: none of either. */
    private fun shortcuts(): View? {
        val groups = com.thoxy.teluma.data.Repo.groups
        fun of(s: Int) = groups.filter { it.special == s }.flatMap { it.channels }
        val l = (of(com.thoxy.teluma.data.Group.FAV) + of(com.thoxy.teluma.data.Group.RECENT)).distinctBy { "${it.pl}/${it.key}" }.take(24)
        if (l.isEmpty()) return null
        return android.widget.HorizontalScrollView(act).apply {
            isHorizontalScrollBarEnabled = false; clipToPadding = false
            setPadding(dp(12), 0, dp(12), 0)
            addView(LinearLayout(act).apply {
                for (ch in l) addView(LinearLayout(act).apply {
                    orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
                    background = M.ripple(null, 10f); isClickable = true; isFocusable = true
                    contentDescription = ch.name
                    setPadding(dp(4), dp(4), dp(4), dp(4))
                    addView(LogoTile { ch }, LinearLayout.LayoutParams(dp(72), dp(48)))
                    addView(act.text(ch.name, 11.5f, M.TEXT2).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(dp(72), -2).apply { topMargin = dp(4) })
                    setOnClickListener {
                        Haptics.tap(this)
                        tv?.let { p -> act.sendToTv(p, com.thoxy.teluma.player.Playing(com.thoxy.teluma.player.Playing.LIVE, ch.name, com.thoxy.teluma.data.Repo.liveUrl(ch), channel = ch)) }
                    }
                })
            })
        }
    }

    private fun build() {
        root.removeAllViews()
        // the views kept across builds leave the layout they were in (the screen turned): one parent at a time
        for (v in listOf(status, now)) (v.parent as? android.view.ViewGroup)?.removeView(v)
        val col = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        val kb = act.iconButton(R.drawable.ic_keyboard, act.getString(R.string.remote_type)) { typeText() }
        val slide = act.iconButton(R.drawable.ic_touch, act.getString(R.string.remote_touch), tint = if (touch) T.ACCENT else M.TEXT) { touch = !touch; build() }
            .apply { isSelected = touch }
        col.addView(act.topBar(tv?.name?.ifBlank { null } ?: act.getString(R.string.remote_title), { act.goBack() }, slide, kb, remote = false))
        col.addView(status, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(16), 0, dp(16), dp(8)) })
        val wide = minOf(act.resources.displayMetrics.widthPixels - dp(24), dp(560))
        col.addView(now, LinearLayout.LayoutParams(wide, -2).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(8) })
        bindStatus()
        shortcuts()?.let { col.addView(it, LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(8) }) }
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
        // (a phone held upright keeps that room for the keys)
        if (act.landscape || act.resources.configuration.smallestScreenWidthDp >= 600) col.addView(act.text(act.getString(R.string.remote_browse_sub, tv?.name ?: ""), 12.5f, M.TEXT3, lines = 2).apply { gravity = Gravity.CENTER },
            LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(16), 0, dp(16), dp(4)) })
        // remote mode ends here (the pill over the screens has no cross: it only leads back to this remote)
        if (RemoteMode.target == tvId) col.addView(act.pillButton(act.getString(R.string.remote_mode_off), R.drawable.ic_cancel) { RemoteMode.set(null); build() },
            LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.CENTER_HORIZONTAL; setMargins(dp(8), 0, dp(8), dp(4)) })
        val body = LinearLayout(act).apply {
            orientation = if (act.landscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        val padSize = minOf(dp(300), (minOf(act.resources.displayMetrics.widthPixels, act.resources.displayMetrics.heightPixels) * 0.62f).toInt())
        body.addView(Pad(touch), LinearLayout.LayoutParams(if (touch) minOf(wide, dp(420)) else padSize, padSize).apply { setMargins(dp(16), dp(8), dp(16), dp(8)) })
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
            holds(this, k)
        }
        addView(half("+", up, upDesc), LinearLayout.LayoutParams(dp(56), dp(52)))
        addView(act.text(label, 11.5f, M.TEXT3).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(dp(56), -2))
        addView(half("−", down, downDesc), LinearLayout.LayoutParams(dp(56), dp(52)))
    }

    /** [v] sends [k] as the finger lands, and again while it stays */
    @SuppressLint("ClickableViewAccessibility")
    private fun holds(v: View, k: String) {
        var down = false
        val again = object : Runnable { override fun run() { if (!down || !v.isAttachedToWindow) return; Haptics.step(v); press(k); App.main.postDelayed(this, REPEAT_MS) } }
        // a screen reader's or a keyboard's click: no finger lands
        v.setOnClickListener { Haptics.key(v); press(k) }
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    down = true; v.isPressed = true
                    // the page does not scroll from a key that was sent already
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    Haptics.key(v); press(k)
                    App.main.removeCallbacks(again); App.main.postDelayed(again, HOLD_MS)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { down = false; v.isPressed = false; App.main.removeCallbacks(again) }
            }
            true
        }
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

    /**
     * A ring with four arrows around OK: an arrow is sent as the finger lands and repeats while held, OK as it leaves (held:
     * a long OK). [slide]: a surface instead, an arrow per [STEP_DP] the finger goes, a tap for OK.
     */
    @SuppressLint("ViewConstructor")
    private inner class Pad(private val slide: Boolean) : View(act) {
        /** where the last arrow of a slide was sent, and the finger */
        private var fromX = 0f; private var fromY = 0f; private var atX = 0f; private var atY = 0f
        private var slid = false
        private val hint = com.thoxy.teluma.util.tp(13f, M.TEXT3)
        private val glow = fill(0x33FFFFFF)

        private fun slideTo(x: Float, y: Float) {
            atX = x; atY = y
            val step = dpf(STEP_DP)
            // several steps in one event of a quick finger, along the way it goes most
            while (true) {
                val dx = x - fromX; val dy = y - fromY
                val across = kotlin.math.abs(dx) > kotlin.math.abs(dy)
                if (maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) < step) break
                val k = if (across) (if (dx > 0) "right" else "left") else if (dy > 0) "down" else "up"
                if (across) { fromX += if (dx > 0) step else -step; fromY = y } else { fromY += if (dy > 0) step else -step; fromX = x }
                if (!slid) { slid = true; App.main.removeCallbacks(repeat) }
                zone = k
                Haptics.step(this); press(k)
            }
            invalidate()
        }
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
            if (slide) return "ok"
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
                Haptics.step(this@Pad); press(z)
                App.main.postDelayed(this, REPEAT_MS)
            }
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    zone = zoneAt(e.x, e.y) ?: return false
                    longDone = false; slid = false
                    fromX = e.x; fromY = e.y; atX = e.x; atY = e.y
                    parent?.requestDisallowInterceptTouchEvent(true)
                    Haptics.key(this)
                    if (zone != "ok") press(zone!!)
                    App.main.removeCallbacks(repeat); App.main.postDelayed(repeat, HOLD_MS)
                    invalidate()
                }
                MotionEvent.ACTION_MOVE -> if (slide && zone != null && !longDone) slideTo(e.x, e.y)
                MotionEvent.ACTION_UP -> {
                    App.main.removeCallbacks(repeat)
                    val z = zone
                    if (z == "ok" && !longDone && !slid) press(z)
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

        private fun drawSurface(c: Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            c.drawRoundRect(0f, 0f, w, h, dpf(28f), dpf(28f), ring)
            val t = android.text.TextUtils.ellipsize(act.getString(R.string.remote_touch_hint), hint, w - dpf(32f), android.text.TextUtils.TruncateAt.END).toString()
            c.drawText(t, (w - hint.measureText(t)) / 2, h - dpf(20f), hint)
            if (zone != null) c.drawCircle(atX.coerceIn(0f, w), atY.coerceIn(0f, h), dpf(34f), glow)
        }

        override fun onDraw(c: Canvas) {
            if (slide) { drawSurface(c); return }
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

    private companion object {
        /** a key held this long repeats (OK: becomes a long OK), then every [REPEAT_MS] */
        const val HOLD_MS = 420L
        const val REPEAT_MS = 130L
        /** the way of a finger that makes one arrow */
        const val STEP_DP = 40f
    }
}
