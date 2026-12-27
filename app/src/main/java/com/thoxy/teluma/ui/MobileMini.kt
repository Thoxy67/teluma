package com.thoxy.teluma.ui

import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Epg
import com.thoxy.teluma.player.Playing
import com.thoxy.teluma.util.Time
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.dpf
import com.thoxy.teluma.util.fill
import com.thoxy.teluma.util.visible
import kotlin.math.abs

/**
 * The frame of the screens of the touch interface: it can leave a box of its own uncovered ([hole]), where the
 * video, which lies under the screens, shows through (the mini player).
 */
class ScreensFrame(ctx: android.content.Context) : FrameLayout(ctx) {
    /** in this view's coordinates; empty = none */
    val hole = Rect()
    private val path = Path()

    override fun dispatchDraw(c: Canvas) {
        if (hole.isEmpty) { super.dispatchDraw(c); return }
        c.save()
        path.rewind(); path.addRoundRect(RectF(hole), MiniPlayer.RADIUS, MiniPlayer.RADIUS, Path.Direction.CW)
        c.clipOutPath(path)
        super.dispatchDraw(c)
        c.restore()
    }
}

/** The column of the screens and what goes under them, clear of the system bars; behind the status bar, [strip]. */
@SuppressLint("ViewConstructor")
class BarsColumn(ctx: android.content.Context) : LinearLayout(ctx) {
    private val p = fill(M.BG)
    var strip: Int
        get() = p.color
        set(v) { if (p.color != v) { p.color = v; invalidate() } }

    init { orientation = VERTICAL; setWillNotDraw(false) }
    override fun onDraw(c: Canvas) { c.drawRect(0f, 0f, width.toFloat(), paddingTop.toFloat(), p) }
}

/**
 * The mini player of the touch interface (docs/mobile.md): a channel playing on TV keeps playing while another section is
 * shown (Search, Sport, Movies...). On a phone held upright it is a bar over the navigation (the video, what is on, pause
 * and the cross), which covers nothing of the page and goes away with a swipe to the side; elsewhere a small box in the
 * corner. Tap: back to TV (to the player when TV has no room for the video); the cross stops playback. Pages without the
 * navigation (a film's page, the player) do not have it: the channel is suspended there as before and comes back with
 * the section.
 */
@SuppressLint("ViewConstructor")
class MiniPlayer(private val act: MainActivity, private val screens: ScreensFrame) {
    companion object { val RADIUS get() = dpf(16f) }

    val view = FrameLayout(act).apply {
        visibility = View.GONE
        isClickable = true
        contentDescription = act.getString(R.string.tv)
        setOnClickListener { open() }
    }
    private val close = act.iconButton(R.drawable.ic_cancel, act.getString(R.string.km_a_stop), 0xFFFFFFFF.toInt()) { act.stopMini() }.apply {
        background = M.ripple(M.round(0x80000000.toInt(), 24f), 24f)
    }
    private val rect = Rect()

    // ---- the bar

    private val title = act.text(null, 14.5f, M.TEXT).apply { typeface = M.medium }
    private val sub = act.text(null, 12.5f, M.TEXT2)
    private val line = ProgressLine(act)
    private val pause = act.iconButton(R.drawable.ic_pause, act.getString(R.string.ctl_pause)) { toggle() }
    private val stop = act.iconButton(R.drawable.ic_cancel, act.getString(R.string.km_a_stop), M.TEXT2) { act.stopMini() }
    /** the place of the video in the bar */
    private val box = View(act)
    val bar = Bar()

    @SuppressLint("ViewConstructor")
    inner class Bar : LinearLayout(act) {
        private val bg = fill(M.RAISED)
        private val path = Path()
        private val r = RectF()
        private val slop = ViewConfiguration.get(act).scaledTouchSlop
        private var x0 = 0f
        private var y0 = 0f
        private var dragging = false

        init {
            visibility = View.GONE
            orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setWillNotDraw(false)
            setPaddingRelative(dp(6), dp(6), dp(4), dp(6))
            isClickable = true
            addView(box, LayoutParams(dp(107), dp(60)))
            addView(LinearLayout(act).apply {
                orientation = VERTICAL
                addView(title); addView(sub, LayoutParams(-1, -2).apply { topMargin = dp(1) })
                addView(line, LayoutParams(-1, dp(3)).apply { topMargin = dp(6) })
            }, LayoutParams(0, -2, 1f).apply { marginStart = dp(12); marginEnd = dp(4) })
            addView(pause); addView(stop)
            setOnClickListener { open() }
        }

        fun paint() { bg.color = M.RAISED; invalidate() }

        // the video lies under the bar: its box is left uncovered, its corners rounded by what is around it
        override fun onDraw(c: Canvas) {
            path.rewind(); path.fillType = Path.FillType.EVEN_ODD
            r.set(0f, 0f, width.toFloat(), height.toFloat()); path.addRoundRect(r, dpf(20f), dpf(20f), Path.Direction.CW)
            r.set(box.left.toFloat(), box.top.toFloat(), box.right.toFloat(), box.bottom.toFloat()); path.addRoundRect(r, dpf(14f), dpf(14f), Path.Direction.CW)
            c.drawPath(path, bg)
        }

        override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { x0 = e.rawX; y0 = e.rawY; dragging = false }
                MotionEvent.ACTION_MOVE -> if (abs(e.rawX - x0) > slop && abs(e.rawX - x0) > abs(e.rawY - y0) * 1.5f) dragging = true
            }
            return dragging
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            onInterceptTouchEvent(e)
            if (!dragging) return super.onTouchEvent(e)
            isPressed = false; cancelLongPress()
            val dx = e.rawX - x0
            when (e.actionMasked) {
                MotionEvent.ACTION_MOVE -> move(dx)
                MotionEvent.ACTION_UP -> { dragging = false; if (abs(dx) > width * 0.35f) { Haptics.gesture(this); move(0f); act.stopMini() } else back() }
                MotionEvent.ACTION_CANCEL -> { dragging = false; back() }
            }
            return true
        }
        private fun move(dx: Float) { translationX = dx; act.video.translationX = dx }
        private fun back() { for (v in arrayOf(this, act.video)) v.animate().translationX(0f).setInterpolator(Motion.enter).setDuration(Motion.SHORT).start() }
    }

    init {
        view.addView(close, FrameLayout.LayoutParams(dp(M.TOUCH), dp(M.TOUCH), Gravity.TOP or Gravity.END).apply { topMargin = dp(4); marginEnd = dp(4) })
        paint()
    }

    /** the colours, set again when they change */
    fun paint() {
        title.setTextColor(M.TEXT); sub.setTextColor(M.TEXT2); bar.paint()
        view.foreground = GradientDrawable().apply { setColor(0); setStroke(dp(1), M.OUTLINE); cornerRadius = RADIUS }
    }

    /** the screen on top is a section of the navigation other than TV (or a page of TV: a channel's schedule), while a channel plays */
    fun wanted(s: Screen?, playing: Playing?): Boolean =
        !act.isTv && s != null && s.navSection != Section.NONE && (s.navSection != Section.TV || s is ChannelSchedule) && !act.isInPictureInPictureMode &&
            (playing == null || playing.kind != Playing.VOD)

    /** shown when [wanted] and something plays; [out] gets its box in the root's coordinates (empty when hidden) */
    fun sync(on: Boolean, out: Rect) {
        out.setEmpty()
        if (!on || screens.width == 0) { hide(); return }
        if (act.isPhone && !act.landscape) {
            if (!screens.hole.isEmpty) { screens.hole.setEmpty(); screens.invalidate() }
            view.visible(false)
            (act.top as? MobilePage)?.footer = 0
            // placed once it is laid out (the activity places the video again after each layout)
            if (bar.visibility != View.VISIBLE) { bar.visible(true); bind(); return }
            if (box.width == 0) return
            out.set(0, 0, box.width, box.height)
            act.root.offsetDescendantRectToMyCoords(box, out)
            return
        }
        bar.visible(false)
        val m = dp(16)
        // tablet Settings show their pages on the right: the box goes to the left, over the list (mirrored right to left)
        val dock = (act.top as? DockHost)?.dock?.takeIf { it.isShown }
        val left = dock != null
        val w = minOf(dp(if (act.isTablet) 320 else 208), (screens.width * 0.55f).toInt(), if (dock != null) screens.width - dock.width - 3 * m else Int.MAX_VALUE).coerceAtLeast(dp(160))
        val h = w * 9 / 16
        (act.top as? MobilePage)?.footer = h + m
        val x = if (left != com.thoxy.teluma.util.Rtl.on) m else screens.width - w - m
        rect.set(x, screens.height - h - m, x + w, screens.height - m)
        if (screens.hole != rect) { screens.hole.set(rect); screens.invalidate() }
        out.set(rect)
        act.root.offsetDescendantRectToMyCoords(screens, out)
        val lp = view.layoutParams as FrameLayout.LayoutParams
        if (lp.width != out.width() || lp.height != out.height() || lp.leftMargin != out.left || lp.topMargin != out.top) {
            lp.width = out.width(); lp.height = out.height(); lp.leftMargin = out.left; lp.topMargin = out.top
            // a place on the screen, already on its side
            //noinspection RtlHardcoded
            lp.gravity = Gravity.TOP or Gravity.LEFT
            view.layoutParams = lp
        }
        view.visible(true)
    }

    fun hide() {
        (act.top as? MobilePage)?.footer = 0
        if (!screens.hole.isEmpty) { screens.hole.setEmpty(); screens.invalidate() }
        view.visible(false)
        bar.visible(false)
        bar.removeCallbacks(tick)
    }

    private val tick = Runnable { bind() }

    /** what the bar says of what plays */
    fun bind() {
        if (bar.visibility != View.VISIBLE) return
        val p = act.playing ?: return
        val c = p.channel
        val prog = if (p.kind == Playing.CATCHUP) p.program else c?.let { Epg.now(it) }
        title.text = c?.name ?: p.title
        sub.text = prog?.title ?: ""
        sub.visible(prog != null)
        line.visible(prog != null && p.kind == Playing.LIVE)
        if (prog != null) line.value = prog.progress(Time.now())
        bar.contentDescription = listOfNotNull(act.getString(R.string.tv), title.text, prog?.title).joinToString(", ")
        val on = act.engine?.isPlaying != false
        pause.setImageDrawable(act.getDrawable(if (on) R.drawable.ic_pause else R.drawable.ic_play)?.mutate()?.apply { setTint(M.TEXT) })
        pause.contentDescription = act.getString(if (on) R.string.ctl_pause else R.string.ctl_play)
        // again in a while: how far the programme is, and the next one
        bar.removeCallbacks(tick); bar.postDelayed(tick, 30_000)
    }

    private fun toggle() {
        if (act.engine?.isPlaying == true) act.pausePlayback() else act.resumePlayback()
        bar.post { bind() }
    }

    private fun open() {
        val was = act.playing
        act.openSection(Section.TV)
        // a phone held sideways has no room for the video on TV: the player (the channel suspended meanwhile comes back)
        if (act.top?.video == Screen.VIDEO_NONE && was != null) act.push(act.player())
    }
}
