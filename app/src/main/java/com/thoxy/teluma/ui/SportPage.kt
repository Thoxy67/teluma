package com.thoxy.teluma.ui

import android.annotation.SuppressLint
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Typeface
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.feature.BoardGame
import com.thoxy.teluma.feature.SportPrefs
import com.thoxy.teluma.util.DrawnView
import com.thoxy.teluma.util.T
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.dpf
import com.thoxy.teluma.util.fill
import com.thoxy.teluma.util.round
import com.thoxy.teluma.util.style
import com.thoxy.teluma.util.textAt
import com.thoxy.teluma.util.tp

private const val EVERY = 60_000L

/** What a line does when it is picked; [part] shows a part of the page. */
private fun pick(act: MainActivity, m: SportModel, l: SportLine, from: View, part: (String) -> Unit) {
    when (l) {
        is SportLine.Watch -> m.head?.let { act.watchFor(it, l.on) }
        is SportLine.Act -> { if (!act.isTv) Haptics.tap(from); l.go() }
        is SportLine.Part -> part(l.id)
        is SportLine.Card -> act.openGame(l.card)
        is SportLine.Place -> m.tableOf?.let { m.place(l, it) }
        else -> {}
    }
}

/** A channel held: it becomes the one of the competition, or stops being it. */
private fun hold(act: MainActivity, m: SportModel, l: SportLine) {
    val c = (l as? SportLine.Watch)?.on?.channel ?: return
    val league = m.head?.league ?: return
    val was = SportPrefs.isUsual(league.id, c)
    SportPrefs.setUsual(league.id, if (was) null else c)
    act.toast(act.getString(if (was) R.string.sp_usual_forgotten else R.string.sp_usual_set, c.name, leagueName(act, league)))
    m.changed()
}

/**
 * A page of Sport on TV: the game or the name at the top, on the left what can be done (the channels first) and the
 * parts of the page, on the right the part the focus is on. Right goes into it to read on, Left and Back come back.
 */
class TvSportPage(act: MainActivity, private val m: SportModel) : Screen(act) {
    private val root = FrameLayout(act).apply { setBackgroundColor(Tm.BG) }
    override val view: View get() = root
    private val head = GameHeadView(act)
    private val left = SportList(act, quiet = false)
    private val right = SportList(act, quiet = true)
    /** the part on the right, and whether the viewer went to it: until then the first there is */
    private var part: String? = null
    private var chosen = false
    /** the lines are being set: a focus that moves with them picks nothing */
    private var filling = false
    private val tick = object : Runnable { override fun run() { m.load(part); App.main.postDelayed(this, EVERY) } }

    init {
        val top = if (m.head != null) {
            root.addView(head, at(56, 40, -1, 264).apply { marginEnd = rp(56) })
            320
        } else {
            root.addView(TextView(act).apply {
                text = m.title; style(28f, Tm.WHITE); typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            }, at(if (m.badge != null) 168 else 80, 48, -1, 80).apply { marginEnd = rp(56) })
            m.badge?.let { url -> root.addView(BadgeView(act, url, m.title), at(80, 48, 72, 72)) }
            152
        }
        root.addView(left, at(56, top, 640, -1))
        root.addView(right, at(736, top, 1128, -1))
        left.padBottom = dp(24); right.padBottom = dp(24)
        left.checkedPillColor = Tm.BUTTON
        left.onFocusChange = { i -> if (!filling) (left.lines.getOrNull(i) as? SportLine.Part)?.let { show(it.id) } }
        left.onRight = { if (right.count > 0) right.requestFocus(); true }
        left.onLeft = { true }
        right.onLeft = { left.requestFocus(); true }
        right.onRight = { true }
        left.onLine = { pick(act, m, it, left) { id -> show(id); if (right.count > 0) right.requestFocus() } }
        left.onLineLong = { hold(act, m, it) }
        right.onLine = { pick(act, m, it, right) {} }
        m.changed = { fill() }
        fill()
        left.setFocus(0)
    }

    override fun onShow() {
        App.main.removeCallbacks(tick)
        tick.run()
        if (!right.isFocused) left.requestFocus()
    }
    override fun onHide() { App.main.removeCallbacks(tick) }
    override fun onStop() { App.main.removeCallbacks(tick) }
    override fun onStart() { if (act.top === this) { App.main.removeCallbacks(tick); tick.run() } }
    override fun onDestroy() { App.main.removeCallbacks(tick); m.changed = {} }

    override fun onBack(): Boolean { if (right.isFocused) { left.requestFocus(); return true }; return false }

    private fun show(id: String) {
        chosen = true
        if (part == id) return
        part = id
        right.lines = m.lines(id); right.setFocus(0)
        mark()
        m.load(id)
    }

    private fun mark() { left.checked = left.lines.indexOfFirst { it is SportLine.Part && it.id == part } }

    private fun key(l: SportLine?): Any? = when (l) {
        is SportLine.Watch -> l.on.channel; is SportLine.Act -> l.label; is SportLine.Part -> "part " + l.id; else -> null
    }

    /** Everything again after an answer, the focus where it was. */
    private fun fill() {
        filling = true
        head.card = m.head
        val at = key(left.lines.getOrNull(left.focus))
        val parts = m.parts()
        if (part == null || !chosen || parts.none { it.id == part }) part = parts.firstOrNull()?.id
        val side = m.side()
        left.lines = side + (if (side.isNotEmpty() && m.head != null) listOf(SportLine.Head(act.getString(R.string.sp_game))) else emptyList()) + parts.map { SportLine.Part(it.id, it.label) }
        val i = if (at == null) -1 else left.lines.indexOfFirst { key(it) == at }
        if (i >= 0 && i != left.focus) left.setFocus(i)
        right.lines = part?.let { m.lines(it) } ?: listOf(SportLine.Note(act.getString(R.string.sp_no_table)))
        mark()
        filling = false
    }
}

/** The badge of a team beside its name. */
@SuppressLint("ViewConstructor")
private class BadgeView(act: MainActivity, private val url: String, private val name: String) : DrawnView(act) {
    private val badges = Badges(this)
    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
    override fun onDraw(c: Canvas) { badges.draw(c, url, name, 0f, 0f, minOf(width, height).toFloat()) }
}

/** A page of Sport on phones and tablets: its parts as chips, the first one with what can be done, then their lines. */
class MobileSportPage(act: MainActivity, private val m: SportModel) : MobilePage(act, m.title) {
    private val chips = Chips(act)
    private val list = SportList(act, quiet = true)
    private var parts: List<SportModel.Part> = emptyList()
    private var part: String? = null
    private var chosen = false
    private val tick = object : Runnable { override fun run() { m.load(part); App.main.postDelayed(this, EVERY) } }

    init {
        addChips(chips)
        val body = FrameLayout(act)
        body.addView(list, FrameLayout.LayoutParams(-1, -1))
        root.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        // a tablet: lines of a readable length, in the middle
        body.addOnLayoutChangeListener { _, l, _, r, _, ol, _, or, _ -> if (r - l != or - ol) body.post { list.inset(maxOf(dp(8), (r - l - dp(720)) / 2)) } }
        chips.onPick = { i -> parts.getOrNull(i)?.let { chosen = true; part = it.id; fill(); list.setFocus(0); m.load(it.id) } }
        list.onLine = { pick(act, m, it, list) {} }
        list.onLineLong = { hold(act, m, it) }
        m.changed = { fill() }
        fill()
    }

    override fun onShow() { App.main.removeCallbacks(tick); tick.run() }
    override fun onHide() { App.main.removeCallbacks(tick) }
    override fun onStop() { App.main.removeCallbacks(tick) }
    override fun onStart() { if (act.top === this) { App.main.removeCallbacks(tick); tick.run() } }
    override fun onDestroy() { App.main.removeCallbacks(tick); m.changed = {} }

    private fun fill() {
        // the game's own part, with its channels, comes first here: nothing stands beside the others
        val l = m.parts().let { p -> if (m.head != null) p.sortedBy { it.id != GameModel.ABOUT } else p }
        if (part == null || !chosen || l.none { it.id == part }) part = l.firstOrNull()?.id
        val i = l.indexOfFirst { it.id == part }
        if (l.map { it.id } != parts.map { it.id }) { parts = l; chips.set(l.map { Chips.Chip(it.label) }, i) } else if (chips.selected != i) chips.select(i, false)
        val card = m.head
        val out = ArrayList<SportLine>()
        if (card != null) out += SportLine.Score(card)
        if (card == null || part == GameModel.ABOUT) out += m.side()
        out += part?.let { m.lines(it) } ?: listOf(SportLine.Note(act.getString(R.string.sp_no_table)))
        list.lines = out
    }
}

/**
 * A word over whatever is on screen, at the top on the end side: a followed team's game starts, or it has scored. It
 * leaves by itself. A tap goes to the channel that shows it (to the game's page when none surely does); on TV, OK does
 * while the player shows nothing else that waits for a key. Either way the channel opens as any other: its PIN, its
 * place among the provider's connections.
 */
object SportBanner {
    const val STAYS = 9_000L
    /** an OK already on its way when the banner appears is not for it */
    private const val DEAF = 700L
    private var view: BannerView? = null
    private var since = 0L
    private var down = false
    private val leave = Runnable { hide() }

    fun show(act: MainActivity, head: String, title: String, logo: String?, card: BoardGame, best: Channel?) {
        hide()
        val key = act.isTv && best != null && onPlayer(act)
        val sub = when { best == null -> null; key -> act.getString(R.string.sp_alert_ok, best.name); else -> act.getString(R.string.sp_watch_on, best.name) }
        val v = BannerView(act, head, title, logo, sub) { go(act, card, best) }
        val m = dp(if (act.isTv) 24 else 12)
        act.root.addView(v, FrameLayout.LayoutParams(minOf(dp(400), act.root.width - 2 * m), dp(if (sub != null) 84 else 64), Gravity.TOP or Gravity.END).apply {
            topMargin = m + if (act.isTv) 0 else statusBar(act)
            marginEnd = m
        })
        v.alpha = 0f; v.animate().alpha(1f).setDuration(200)
        view = v; since = SystemClock.uptimeMillis(); down = false
        this.act = if (key) act else null
        this.open = { go(act, card, best) }
        v.post { DrawnNodes.announce(v, spoken(head, title, sub)) }
        App.main.postDelayed(leave, STAYS)
    }

    /** the TV whose OK key is the banner's */
    @android.annotation.SuppressLint("StaticFieldLeak") // while the banner shows (hide)
    private var act: MainActivity? = null
    private var open: () -> Unit = {}

    private fun onPlayer(a: MainActivity) = (a.top as? PlayerScreen)?.overlayOpen == false

    private fun go(a: MainActivity, card: BoardGame, best: Channel?) {
        hide()
        if (best != null) a.watchChannel(best, Repo.groupOf(best)) else a.openGame(card)
    }

    fun hide() {
        App.main.removeCallbacks(leave)
        view?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) }
        view = null; act = null; open = {}
    }

    /** OK over the player while the banner offers a channel (MainActivity asks before the screen); true: it was for it. */
    fun onKey(a: MainActivity, e: KeyEvent): Boolean {
        if (e.keyCode != KeyEvent.KEYCODE_DPAD_CENTER && e.keyCode != KeyEvent.KEYCODE_ENTER && e.keyCode != KeyEvent.KEYCODE_NUMPAD_ENTER) return false
        if (e.action == KeyEvent.ACTION_DOWN) {
            if (down && e.repeatCount > 0) return true
            down = e.repeatCount == 0 && act === a && view != null && onPlayer(a) && SystemClock.uptimeMillis() - since > DEAF
            return down
        }
        if (!down) return false
        down = false
        if (!e.isCanceled) open()
        return true
    }

    @SuppressLint("ViewConstructor")
    private class BannerView(private val a: MainActivity, private val head: String, private val title: String, private val logo: String?, private val sub: String?, go: () -> Unit) : DrawnView(a) {
        private val bg = fill(0xF21B1F24.toInt()); private val edge = fill(T.ACCENT)
        private val badges = Badges(this)
        private val tHead = tp(12.5f, T.ACCENT_LIGHT); private val tSub = tp(12.5f, Tm.GREY)
        private val tTitle = tp(16f, Tm.WHITE).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }

        init {
            contentDescription = spoken(head, title, sub)
            // a TV keeps its focus where it was
            isFocusable = false
            if (!a.isTv) setOnClickListener { Haptics.tap(this); go() }
        }

        override fun onDraw(c: Canvas) {
            c.round(0f, 0f, width.toFloat(), height.toFloat(), dpf(12f), bg)
            c.round(0f, dpf(14f), dpf(4f), height - dpf(14f), dpf(2f), edge)
            badges.draw(c, logo, title, dpf(16f), height / 2f - dpf(18f), dpf(36f))
            val x = dpf(66f); val w = width - x - dpf(14f)
            val mid = height / 2f
            c.textAt(head, x, if (sub != null) mid - dpf(24f) else mid - dpf(12f), tHead, w)
            c.textAt(title, x, if (sub != null) mid else mid + dpf(10f), tTitle, w)
            c.textAt(sub, x, mid + dpf(24f), tSub, w)
        }

        /** no room for it in the small window */
        override fun onConfigurationChanged(c: Configuration) { super.onConfigurationChanged(c); if (a.isInPictureInPictureMode) post { hide() } }
    }
}

/** the height the status bar takes at the top of [act]'s window */
private fun statusBar(act: MainActivity): Int {
    val ins = act.root.rootWindowInsets ?: return 0
    if (android.os.Build.VERSION.SDK_INT >= 30) return ins.getInsets(android.view.WindowInsets.Type.statusBars() or android.view.WindowInsets.Type.displayCutout()).top
    @Suppress("DEPRECATION") // the only way before Android 11
    return ins.systemWindowInsetTop
}
