package com.thoxy.teluma.ui

import android.annotation.SuppressLint
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.thoxy.teluma.App
import com.thoxy.teluma.util.DrawnView
import com.thoxy.teluma.util.Rtl
import com.thoxy.teluma.util.T
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.dpf
import com.thoxy.teluma.util.fill
import com.thoxy.teluma.util.picture
import com.thoxy.teluma.util.style

// The building blocks of the phone and tablet interface (see docs/mobile.md): the TV look (dark surfaces of the
// theme, highlight colour, light pill for what is selected) at touch sizes (48 dp targets).

/** phones and tablets: every screen of the touch interface */
val MainActivity.isMobile get() = !isTv
/** the device is held sideways */
val MainActivity.landscape get() = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
/** tablets (smallest width 600 dp and more) */
val MainActivity.isTablet get() = !isTv && !isPhone
/** a navigation rail on the left instead of the bottom bar: tablets, and phones held sideways */
val MainActivity.railNav get() = isTablet || landscape

object M {
    /** the smallest touch target */
    const val TOUCH = 48
    val BG get() = T.SURFACE_DARK
    val SURFACE get() = T.SURFACE
    val RAISED get() = T.SURFACE_LIGHT
    /** selected chip, tab, navigation item: the focus pill of the TV interface */
    val SEL get() = T.pill(T.FOCUS)
    val ON_SEL get() = T.onPill(T.FOCUS_TEXT)
    val ON_SEL2 get() = T.onPill2(T.FOCUS_TEXT2)
    const val TEXT = T.TEXT
    const val TEXT2 = T.TEXT2
    const val TEXT3 = T.TEXT3
    val medium: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    fun round(color: Int, radiusDp: Float) = GradientDrawable().apply { setColor(color); cornerRadius = dpf(radiusDp) }

    /** a touch ripple over [base] (null: borderless, for icon buttons) */
    fun ripple(base: Drawable?, radiusDp: Float = 8f): Drawable =
        RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), base, base ?: round(0xFFFFFFFF.toInt(), radiusDp))

    /**
     * a chip: [color] drawn 36 dp high in the middle of its 48 dp touch target ([inset] dp clear above and below), with
     * the touch ripple on that pill
     */
    fun chip(color: Int, inset: Int = 6): Drawable = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), Pill(color, inset), Pill(0xFFFFFFFF.toInt(), inset))

    /** as a background it leaves the view its own padding (an inset drawable would replace it with its insets) */
    private class Pill(color: Int, inset: Int) : android.graphics.drawable.InsetDrawable(round(color, 24f - inset), 0, dp(inset), 0, dp(inset)) {
        override fun getPadding(padding: Rect): Boolean { padding.set(0, 0, 0, 0); return false }
    }
}

fun MainActivity.text(t: CharSequence? = null, size: Float = 14f, color: Int = M.TEXT, bold: Boolean = false, lines: Int = 1): TextView =
    TextView(this).apply {
        text = t; style(size, color, bold)
        if (lines > 0) { maxLines = lines; ellipsize = TextUtils.TruncateAt.END }
        includeFontPadding = true
    }

/** 48 dp round icon button with its description for screen readers. */
fun MainActivity.iconButton(icon: Int, description: String, tint: Int = M.TEXT, size: Int = M.TOUCH, click: () -> Unit): ImageView =
    ImageView(this).apply {
        setImageDrawable(getDrawable(icon)?.mutate()?.apply { setTint(tint) })
        scaleType = ImageView.ScaleType.CENTER
        contentDescription = description
        tooltipText = description
        background = android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), null, null)
        isClickable = true; isFocusable = true
        minimumWidth = dp(size); minimumHeight = dp(size)
        layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
        setOnClickListener { Haptics.tap(this); click() }
    }

/**
 * A rounded button 48 dp high: [primary] is the light pill of the TV interface (Watch, Resume...), the others the
 * raised surface.
 */
fun MainActivity.pillButton(label: String, icon: Int = 0, primary: Boolean = false, click: () -> Unit): TextView =
    TextView(this).apply {
        text = label; style(15f, if (primary) M.ON_SEL else M.TEXT); typeface = M.medium
        maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.CENTER
        minHeight = dp(M.TOUCH)
        setPaddingRelative(dp(if (icon != 0) 14 else 20), 0, dp(20), 0)
        if (icon != 0) {
            setCompoundDrawablesRelativeWithIntrinsicBounds(getDrawable(icon)?.mutate()?.apply { setTint(if (primary) M.ON_SEL else M.TEXT) }, null, null, null)
            compoundDrawablePadding = dp(8)
        }
        background = M.ripple(M.round(if (primary) M.SEL else M.RAISED, 24f), 24f)
        isClickable = true; isFocusable = true
        contentDescription = label
        tooltipText = label
        tag = PillInfo(label, icon, primary)
        setOnClickListener { Haptics.tap(this); click() }
    }

private class PillInfo(val label: String, val icon: Int, val primary: Boolean)

/**
 * A row of [pillButton]s that never runs out of the screen: with too little width the buttons lose their words
 * (the first, main one last) and keep their icon, the word staying as description and tooltip (long press).
 */
class ActionRow(private val act: MainActivity) : LinearLayout(act) {
    init { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }

    /** [long]: a long press on the button (Watch: the choice of the player for that play) */
    fun add(label: String, icon: Int, primary: Boolean = false, long: (() -> Unit)? = null, go: () -> Unit) =
        addView(act.pillButton(label, icon, primary, go).apply {
            if (long != null) setOnLongClickListener { long(); true }
        }, LayoutParams(-2, -2).apply { marginStart = dp(4); marginEnd = dp(4) })

    /** 0: every word; 1: the main button's word only; 2: icons only */
    private fun apply(level: Int) {
        for (i in 0 until childCount) {
            val v = getChildAt(i) as? TextView ?: continue
            val info = v.tag as? PillInfo ?: continue
            val words = info.icon == 0 || level == 0 || level == 1 && info.primary
            val t = if (words) info.label else ""
            if (v.text.toString() != t) v.text = t
            v.compoundDrawablePadding = if (words) dp(8) else 0
            v.setPaddingRelative(dp(if (info.icon != 0) (if (words) 14 else 12) else 20), 0, dp(if (words) 20 else 12), 0)
        }
    }

    /**
     * A phone held upright: the main button takes the width the others leave (one wide, obvious target for the
     * thumb), the others keep their icon only.
     */
    var stretchPrimary = false
        set(v) { if (field != v) { field = v; requestLayout() } }

    override fun onMeasure(ws: Int, hs: Int) {
        val avail = MeasureSpec.getSize(ws)
        for (i in 0 until childCount) {
            val c = getChildAt(i); val lp = c.layoutParams as LayoutParams
            val wide = stretchPrimary && (c.tag as? PillInfo)?.primary == true
            lp.width = if (wide) 0 else -2; lp.weight = if (wide) 1f else 0f
        }
        if (stretchPrimary) {
            apply(1); super.onMeasure(ws, hs)
            // the wide button: its icon and word together in its middle (a start drawable would stay at its edge)
            for (i in 0 until childCount) {
                val v = getChildAt(i) as? TextView ?: continue
                if ((v.tag as? PillInfo)?.primary != true) continue
                val icon = v.compoundDrawablesRelative[0]?.intrinsicWidth ?: 0
                val content = icon + (if (icon > 0) v.compoundDrawablePadding else 0) + v.paint.measureText(v.text.toString()).toInt()
                val side = ((v.measuredWidth - content) / 2).coerceAtLeast(dp(12))
                if (v.paddingStart != side) {
                    v.setPaddingRelative(side, 0, side, 0)
                    v.measure(MeasureSpec.makeMeasureSpec(v.measuredWidth, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(v.measuredHeight, MeasureSpec.EXACTLY))
                }
                v.gravity = Gravity.CENTER_VERTICAL or Gravity.START
            }
            return
        }
        if (MeasureSpec.getMode(ws) != MeasureSpec.UNSPECIFIED) for (level in 0..2) {
            apply(level)
            var w = paddingLeft + paddingRight
            val any = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            for (i in 0 until childCount) {
                val c = getChildAt(i); if (c.visibility == GONE) continue
                c.measure(any, any)
                val lp = c.layoutParams as LayoutParams
                w += c.measuredWidth + lp.marginStart + lp.marginEnd
            }
            if (w <= avail) break
        }
        super.onMeasure(ws, hs)
    }
}

/** Top bar of a page: optional back arrow, title, then [actions] (icon buttons) on the right. */
fun MainActivity.topBar(title: String, back: (() -> Unit)? = null, vararg actions: View, remote: Boolean = true): LinearLayout =
    LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(56)
        setPaddingRelative(dp(if (back != null) 4 else 16), 0, dp(4), 0)
        if (back != null) addView(iconButton(com.thoxy.teluma.R.drawable.ic_back, getString(com.thoxy.teluma.R.string.km_k_back)) { back() })
        addView(text(title, 22f, M.TEXT, bold = true).apply { setPaddingRelative(dp(if (back != null) 8 else 0), 0, dp(8), 0) },
            LinearLayout.LayoutParams(0, -2, 1f))
        // remote mode (what is picked plays on a TV): said in every page's bar, a tap away from the remote
        if (remote) addView(RemoteChip(this@topBar), LinearLayout.LayoutParams(-2, dp(32)).apply { marginEnd = dp(4) })
        for (a in actions) addView(a)
    }

/**
 * A row of chips that scrolls sideways (groups, categories, seasons). The selected chip is the light pill; headers
 * (multi-playlist sections) are plain coloured words between the chips. When they do not all fit, the row fades out
 * at its ends (it scrolls) and a button at the right lists them all in a sheet: no chip is left cut by the screen edge
 * without a way to reach it.
 */
@SuppressLint("ViewConstructor")
class Chips(private val act: MainActivity) : LinearLayout(act) {
    class Chip(val label: String, val header: Boolean = false, val tag: Any? = null)

    private val scroll = HorizontalScrollView(act).apply {
        isHorizontalScrollBarEnabled = false
        isFillViewport = false
        isHorizontalFadingEdgeEnabled = true
        setFadingEdgeLength(dp(32))
    }
    private val row = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPaddingRelative(dp(12), 0, dp(4), 0) }
    private val more = act.iconButton(com.thoxy.teluma.R.drawable.ic_expand_more, act.getString(com.thoxy.teluma.R.string.m_more)) { sheet() }.apply { visibility = GONE }
    var chips: List<Chip> = emptyList(); private set
    var selected = -1; private set
    var onPick: ((Int) -> Unit)? = null
    var onLongPick: ((Int) -> Unit)? = null

    init {
        orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        scroll.addView(row, ViewGroup.LayoutParams(-2, dp(M.TOUCH + 4)))
        addView(scroll, LayoutParams(0, -2, 1f))
        addView(more, LayoutParams(dp(M.TOUCH), dp(M.TOUCH)).apply { marginEnd = dp(4) })
    }

    override fun onMeasure(ws: Int, hs: Int) {
        // the button shows only when the chips are wider than the whole row
        val w = MeasureSpec.getSize(ws)
        if (MeasureSpec.getMode(ws) != MeasureSpec.UNSPECIFIED && w > 0) {
            row.measure(MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED), MeasureSpec.makeMeasureSpec(dp(M.TOUCH + 4), MeasureSpec.EXACTLY))
            val over = row.measuredWidth > w
            more.visibility = if (over) VISIBLE else GONE
        }
        super.onMeasure(ws, hs)
    }

    /** every chip in a sheet (a dialog on tablets), the selected one checked */
    private fun sheet() {
        val items = chips.mapIndexed { i, c ->
            if (c.header) MenuItem(c.label, enabled = false, header = true)
            else MenuItem(c.label, checked = i == selected) { select(i, true) }
        }
        SidePanel(act, act.getString(com.thoxy.teluma.R.string.m_more), items).show()
    }

    fun set(list: List<Chip>, sel: Int) {
        chips = list
        row.removeAllViews()
        list.forEachIndexed { i, c ->
            val v = TextView(act).apply {
                text = c.label; maxLines = 1
                gravity = Gravity.CENTER
                if (c.header) {
                    style(13f, T.ACCENT_LIGHT); typeface = M.medium
                    setPaddingRelative(dp(10), 0, dp(6), 0)
                } else {
                    style(14f, M.TEXT)
                    setPadding(dp(16), 0, dp(16), 0)
                    isClickable = true; isFocusable = true
                    setOnClickListener { if (selected != i) Haptics.pick(this); select(i, true) }
                    setOnLongClickListener { onLongPick?.let { l -> l(i); true } ?: false }
                }
            }
            row.addView(v, LinearLayout.LayoutParams(-2, dp(M.TOUCH)).apply { marginEnd = dp(8) })
        }
        selected = -1
        requestLayout()
        select(sel, false)
    }

    fun select(i: Int, user: Boolean) {
        if (i !in chips.indices || chips[i].header) return
        selected = i
        for (j in chips.indices) {
            if (chips[j].header) continue
            val v = row.getChildAt(j) as TextView
            val on = j == i
            v.setTextColor(if (on) M.ON_SEL else M.TEXT)
            v.typeface = if (on) M.medium else Typeface.DEFAULT
            v.background = M.chip(if (on) M.SEL else M.RAISED)
            v.isSelected = on
        }
        post { row.getChildAt(i)?.let { c -> if (c.left < scroll.scrollX || c.right > scroll.scrollX + scroll.width) 
            // the chip comes to the start of the row, 24 dp in
            scroll.smoothScrollTo((if (Rtl.on) c.right + dp(24) - scroll.width else c.left - dp(24)).coerceAtLeast(0), 0) } }
        if (user) onPick?.invoke(i)
    }
}

/**
 * A switch of two or three choices side by side ("Channels | Guide"), each an icon and a word: a raised track, the
 * choice in use on the light pill, which slides from one to the other. Each choice is a 48 dp touch target.
 */
@SuppressLint("ViewConstructor")
class Segmented(private val act: MainActivity, choices: List<Pair<String, Int>>, private val onPick: (Int) -> Unit) : LinearLayout(act) {
    private val items = choices.mapIndexed { i, (label, icon) ->
        TextView(act).apply {
            text = label; style(14f, M.TEXT2); typeface = M.medium; maxLines = 1
            gravity = Gravity.CENTER
            act.getDrawable(icon)?.mutate()?.let { d -> d.setBounds(0, 0, dp(18), dp(18)); setCompoundDrawablesRelative(d, null, null, null) }
            compoundDrawablePadding = dp(6)
            setPaddingRelative(dp(12), 0, dp(14), 0)
            background = M.chip(0, inset = 7)
            isClickable = true; isFocusable = true
            setOnClickListener { if (selected != i) { Haptics.pick(this); select(i, animate = true); onPick(i) } }
        }
    }
    var selected = -1; private set
    /** where the pill is: the index of the choice it covers, between two while it slides */
    private var at = 0f
    private var anim: android.animation.ValueAnimator? = null
    private val track = fill(M.RAISED)
    private val pill = fill(M.SEL)
    private val r = RectF()

    init {
        orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        setWillNotDraw(false)
        setPadding(dp(3), 0, dp(3), 0)
        for (v in items) addView(v, LayoutParams(-2, dp(M.TOUCH)))
    }

    fun select(i: Int, animate: Boolean = false) {
        if (i !in items.indices) return
        selected = i
        items.forEachIndexed { j, v ->
            val c = if (j == i) M.ON_SEL else M.TEXT2
            v.setTextColor(c); v.compoundDrawablesRelative[0]?.setTint(c)
            v.isSelected = j == i
        }
        anim?.cancel()
        if (!animate || !isLaidOut || !App.prefs.b("anim_scroll", true)) { at = i.toFloat(); invalidate(); return }
        anim = android.animation.ValueAnimator.ofFloat(at, i.toFloat()).apply {
            duration = 180; interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener { at = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    override fun onDraw(c: Canvas) {
        // the track 40 dp high in the middle, the pill 3 dp inside it, over the choice [at] (between two while it moves)
        val h = dpf(40f)
        val top = (height - h) / 2f
        r.set(0f, top, width.toFloat(), top + h)
        c.drawRoundRect(r, h / 2, h / 2, track)
        if (items.isEmpty()) return
        val a = items[at.toInt().coerceIn(0, items.size - 1)]
        val b = items[kotlin.math.ceil(at).toInt().coerceIn(0, items.size - 1)]
        val f = at - at.toInt()
        val ph = h - dpf(6f)
        r.set(a.left + (b.left - a.left) * f, top + dpf(3f), a.right + (b.right - a.right) * f, top + dpf(3f) + ph)
        c.drawRoundRect(r, ph / 2, ph / 2, pill)
    }
}

/**
 * Holds a list or a poster wall that scrolls up and down: a clear sideways fling on it goes to the next or the previous
 * group ([onSwipe] with 1 / -1, after [canSwipe] said there is one that way), the content sliding out and back in.
 * The frame only watches the touches, the list keeps them, until the finger has gone clearly more sideways than up
 * or down: then the list gets a cancel and the gesture is the frame's. A vertical scroll never turns into a swipe.
 */
class SwipeFrame(ctx: android.content.Context) : FrameLayout(ctx) {
    var canSwipe: ((Int) -> Boolean)? = null
    var onSwipe: ((Int) -> Unit)? = null
    private val slop = android.view.ViewConfiguration.get(ctx).scaledTouchSlop
    private var x0 = 0f
    private var y0 = 0f
    private var watching = false
    private var taken = false
    /** the finger is past the point where letting go changes the group (felt once each time it gets there) */
    private var past = false
    private var vt: android.view.VelocityTracker? = null

    override fun dispatchTouchEvent(e: android.view.MotionEvent): Boolean {
        val content = getChildAt(0)
        if (canSwipe == null || content == null) return super.dispatchTouchEvent(e)
        when (e.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                x0 = e.x; y0 = e.y; watching = true; taken = false; past = false
                vt?.recycle(); vt = android.view.VelocityTracker.obtain()
            }
            // a second finger (a pinch...) is not a swipe
            android.view.MotionEvent.ACTION_POINTER_DOWN -> if (!taken) watching = false
            android.view.MotionEvent.ACTION_MOVE -> if (watching && !taken) {
                val dx = e.x - x0; val dy = e.y - y0
                if (kotlin.math.abs(dx) > slop * 2 && kotlin.math.abs(dx) > kotlin.math.abs(dy) * 2) {
                    taken = true
                    val c = android.view.MotionEvent.obtain(e).apply { action = android.view.MotionEvent.ACTION_CANCEL }
                    super.dispatchTouchEvent(c); c.recycle()
                } else if (kotlin.math.abs(dy) > slop * 2) watching = false
            }
        }
        vt?.addMovement(e)
        if (!taken) {
            if (e.actionMasked == android.view.MotionEvent.ACTION_UP || e.actionMasked == android.view.MotionEvent.ACTION_CANCEL) { vt?.recycle(); vt = null }
            return super.dispatchTouchEvent(e)
        }
        val dx = e.x - x0
        when (e.actionMasked) {
            android.view.MotionEvent.ACTION_MOVE -> {
                // the content follows the finger, held back: a hint of the slide to come
                content.translationX = dx * 0.4f
                val far = kotlin.math.abs(dx) > width * 0.25f
                if (far && !past && canSwipe?.invoke(dirOf(dx)) == true) Haptics.gesture(this)
                past = far
                content.alpha = 1f - (kotlin.math.abs(dx) / width.coerceAtLeast(1)).coerceAtMost(0.5f)
            }
            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                val v = vt?.let { it.computeCurrentVelocity(1000); it.xVelocity } ?: 0f
                vt?.recycle(); vt = null
                taken = false; watching = false
                val far = kotlin.math.abs(dx) > width * 0.25f
                val fast = kotlin.math.abs(v) > dp(600) && v * dx > 0
                // a fling to the left brings the next group (the one at the right in the bar); mirrored right to left
                val dir = dirOf(dx)
                if (e.actionMasked == android.view.MotionEvent.ACTION_UP && (far || fast) && canSwipe?.invoke(dir) == true) {
                    if (!far) Haptics.gesture(this)
                    slide(content, dir, if (dx < 0) -1f else 1f)
                }
                else content.animate().translationX(0f).alpha(1f).setDuration(150).start()
            }
        }
        return true
    }

    private fun dirOf(dx: Float) = (if (dx < 0) 1 else -1) * (if (layoutDirection == LAYOUT_DIRECTION_RTL) -1 else 1)

    /** out to the side of the fling, the new group in from the other side */
    private fun slide(content: View, dir: Int, side: Float) {
        val d = width * 0.3f
        content.animate().translationX(side * d).alpha(0f).setDuration(110).withEndAction {
            onSwipe?.invoke(dir)
            content.translationX = -side * d
            content.animate().translationX(0f).alpha(1f).setDuration(170).start()
        }.start()
    }
}

/** A thin progress line (programme on now, resume point). */
class ProgressLine(ctx: android.content.Context) : DrawnView(ctx) {
    var value = 0f
        set(v) { field = v; invalidate() }
    private val bg = fill(0x33FFFFFF)
    private val fg = fill(T.ACCENT)
    override fun onDraw(c: Canvas) {
        val r = height / 2f
        c.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), r, r, bg)
        if (value > 0f) c.drawRoundRect(0f, 0f, width * value.coerceIn(0f, 1f), height.toFloat(), r, r, fg)
    }
}

/** The box where the video of a screen is shown (the video itself lives under the screens, see MainActivity.placeVideo). */
class VideoHole(ctx: android.content.Context) : FrameLayout(ctx) {
    /** height / width: 16:9 by default, 0 = the height it is given */
    var ratio = 9f / 16f

    override fun onMeasure(ws: Int, hs: Int) {
        if (ratio > 0f && MeasureSpec.getMode(ws) == MeasureSpec.EXACTLY) {
            val w = MeasureSpec.getSize(ws)
            var h = (w * ratio).toInt()
            if (MeasureSpec.getMode(hs) != MeasureSpec.UNSPECIFIED) h = h.coerceAtMost(MeasureSpec.getSize(hs).takeIf { it > 0 } ?: h)
            super.onMeasure(ws, MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
        } else super.onMeasure(ws, hs)
    }
    /** the rect of this view in the coordinates of [ancestor] */
    fun rectIn(ancestor: View, out: Rect) {
        if (width == 0 || !isShown) { out.setEmpty(); return }
        out.set(0, 0, width, height)
        (ancestor as? ViewGroup)?.offsetDescendantRectToMyCoords(this, out)
    }
}

/** The logo of a channel on a rounded tile (lists, sheets, the player). */
fun Canvas.channelLogo(url: String?, l: Float, t: Float, w: Float, h: Float, host: View, bg: Paint, bmp: Paint, dst: Rect, rect: RectF) {
    rect.set(l, t, l + w, t + h)
    drawRoundRect(rect, dpf(8f), dpf(8f), bg)
    App.images.get(url, w.toInt(), h.toInt(), host)?.let { b ->
        val s = minOf((w - dpf(10f)) / b.width, (h - dpf(10f)) / b.height)
        dst.set((l + (w - b.width * s) / 2).toInt(), (t + (h - b.height * s) / 2).toInt(), (l + (w + b.width * s) / 2).toInt(), (t + (h + b.height * s) / 2).toInt())
        picture(b, null, dst, bmp)
    }
}

/** A section of the navigation: picked again while shown, it goes back to its start (top of its list...). */
interface MobileSection { fun reselected() }

/**
 * The background of a screen that shows the video in a box: the video lies under the screens (MainActivity), so the
 * background leaves the box of [hole] uncovered.
 */
class HoleBackground(private val color: Int, private val hole: (Rect) -> Unit) : Drawable() {
    private val p = fill(color)
    private val r = Rect()
    override fun draw(c: Canvas) {
        r.setEmpty(); hole(r)
        if (r.isEmpty) { c.drawRect(bounds, p); return }
        c.save()
        c.clipOutRect(r)
        c.drawRect(bounds, p)
        c.restore()
    }
    override fun setAlpha(a: Int) {}
    override fun setColorFilter(f: android.graphics.ColorFilter?) {}
    @Deprecated("Deprecated in Java") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}
