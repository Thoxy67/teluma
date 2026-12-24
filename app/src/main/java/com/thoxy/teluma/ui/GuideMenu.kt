package com.thoxy.teluma.ui

import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.Layout
import android.text.StaticLayout
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import com.thoxy.teluma.R
import com.thoxy.teluma.util.DrawnView
import com.thoxy.teluma.util.T
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.dpf
import com.thoxy.teluma.util.drawIcon
import com.thoxy.teluma.util.drawUpright
import com.thoxy.teluma.util.fill
import com.thoxy.teluma.util.round
import com.thoxy.teluma.util.textAt
import com.thoxy.teluma.util.tp

/**
 * The menu of the TV guide (long OK / Menu): a card at the top right, measured on the reference at 1920x1080:
 * 248 dp wide, 16 dp from the edges, rows 232x40 dp, the two first ones with an icon and a 16 dp label,
 * the others 14 dp; sections open with a rule and a blue title (49 dp, not focusable). The list wraps.
 */
/** [selection]: the card of the selection options of the copy mode (4 dp around its entries) */
class GuidePopup(private val act: MainActivity, private val compact: Boolean = false, private val selection: Boolean = false) {
    class Entry(val label: String, val icon: Int = 0, val header: Boolean = false, val action: (() -> Unit)? = null)

    private val list = ListPane(act)
    val view: FrameLayout = FrameLayout(act).apply {
        background = GradientDrawable().apply { setColor(CARD); cornerRadius = dpf(8f) }
        clipToOutline = true
        visibility = View.GONE
        addView(list, FrameLayout.LayoutParams(-1, -1))
    }
    private var entries: List<Entry> = emptyList()
    val isOpen get() = view.visibility == View.VISIBLE
    /** Runs before the action of the chosen entry, and when Menu is pressed again. */
    var onClose: (() -> Unit)? = null

    companion object {
        val CARD get() = com.thoxy.teluma.util.T.SURFACE
        const val W = 248
        /** the selection options of the copy mode */
        const val W_SELECTION = 188
        /** the small menu of OK on a coming programme */
        const val W_COMPACT = 191
    }

    init {
        val tBig = tp(16f, 0xFFFFFFFF.toInt()); val tBigF = tp(16f, T.onPill(0xFF000000.toInt()))
        val t = tp(14f, 0xFFFFFFFF.toInt()); val tF = tp(14f, T.onPill(0xFF000000.toInt()))
        val tHead = tp(12f, 0xFF2196F3.toInt()).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
        val rule = fill(0xFF313436.toInt())
        val icons = HashMap<Int, Drawable?>()
        list.rowH = dp(40); list.gap = 0
        list.padH = dp(if (compact || selection) 4 else 8); list.padV = if (compact) 0 else if (selection) dp(4) else dp(8)
        list.radius = dpf(4f)
        list.focusPillColor = T.pill(0xFFE0E2E4.toInt())
        list.wrap = true
        list.pageKeys = false
        // like the reference's lists, the focused entry stays in the middle once the menu scrolls
        list.centerFocus = true
        list.heightOf = { i -> if (entries.getOrNull(i)?.header == true) dp(49) else dp(40) }
        list.focusable = { i -> entries.getOrNull(i)?.header != true }
        list.headingOf = { i -> entries.getOrNull(i)?.header == true }
        list.binder = { c: Canvas, i: Int, r: RectF, f: Boolean ->
            val e = entries[i]
            val x = r.left + dpf(12f)
            if (e.header) {
                c.drawRect(x, r.top + dpf(8f), r.right - dpf(12f), r.top + dpf(9f), rule)
                c.textAt(e.label, x, r.top + dpf(29f), tHead, r.width() - dpf(24f))
            } else if (e.icon != 0) {
                c.drawIcon(icons.getOrPut(e.icon) { act.getDrawable(e.icon) }, x, r.centerY() - dpf(10f), dpf(20f), if (f) T.onPill(0xFF000000.toInt()) else 0xFFFFFFFF.toInt())
                c.textAt(e.label, r.left + dpf(44f), r.centerY() - dpf(0.5f), if (f) tBigF else tBig, r.width() - dpf(56f))
            } else c.textAt(e.label, x, r.centerY() - dpf(0.5f), if (f) tF else t, r.width() - dpf(24f))
        }
        // the focus stays in the card
        list.onLeft = { true }
        list.onRight = { true }
        list.onMenu = { onClose?.invoke() }
        list.onClick = { i -> val e = entries.getOrNull(i); onClose?.invoke(); e?.action?.invoke() }
    }

    fun open(items: List<Entry>) {
        entries = items
        list.count = items.size
        list.relayoutRows()
        list.setFocus(0)
        view.visibility = View.VISIBLE
        list.requestFocus()
    }

    fun close() { view.visibility = View.GONE }
    fun focus() { list.requestFocus() }
    /** height of the entries, for the menus that are as tall as their content */
    val contentHeight get() = entries.sumOf { if (it.header) dp(49) else dp(40) } + (if (compact) 0 else if (selection) dp(8) else dp(16))
}

/**
 * Programme description of the TV guide (Info / Play): a card at the top right (360 dp wide, 24 dp from the edges)
 * with the title, the times, the progress of an airing programme and the description.
 */
@SuppressLint("ViewConstructor")
/**
 * [tight]: the guide's card (measured there: title 2 dp, time 3.5 dp, description 6.5 dp higher than the lists' card);
 * [rows]: the card of My list, Reminders and Recordings (measured there: title 2 dp, time 6 dp, description 12 dp
 * higher, the card 16 dp shorter)
 */
class GuideDescCard(act: MainActivity, var widthDp: Int = 360, private val tight: Boolean = false, private val rows: Boolean = false) : DrawnView(act) {
    private val card = fill(GuidePopup.CARD)
    /** laid over the video (player): the reference lets the picture show through the card (80 % opaque) */
    var overVideo = false
        set(v) { field = v; card.color = if (v) com.thoxy.teluma.util.T.ui(0xCC000000.toInt() or (GuidePopup.CARD and 0xFFFFFF)) else GuidePopup.CARD; invalidate() }
    private val tTitle = tp(18f, 0xFFFFFFFF.toInt()).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
    private val tTime = tp(14f, EpgGrid.GREY)
    private val tDesc = tp(14f, EpgGrid.GREY)
    private val bar = fill(0xFFBFBFC0.toInt())
    private val barBg = fill(0xFF45474A.toInt())
    private var title = ""
    private var time = ""
    private var progress = -1f
    private var left = ""
    private var archive = false
    private val icArchive = act.getDrawable(com.thoxy.teluma.R.drawable.ic_history)?.mutate()
    private var desc: StaticLayout? = null
    private var titleLayout: StaticLayout? = null
    private val pad = dp(16)

    init { isFocusable = true; defaultFocusHighlightEnabled = false; visibility = GONE }

    val isOpen get() = visibility == VISIBLE
    /** a light outline (1 dp, #E0E2E4, measured) while it has the focus (the lists of My list, Recordings and Search reach it with Right) */
    var outline = false
    /** arrows while focused; true when handled */
    var onDir: ((Int) -> Unit)? = null
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = 0xFFE0E2E4.toInt(); strokeWidth = dpf(1f) }

    override fun onFocusChanged(gain: Boolean, direction: Int, r: android.graphics.Rect?) { super.onFocusChanged(gain, direction, r); if (outline) invalidate() }

    /** [archive]: a programme of the past that can be watched again: the archive mark follows its times (reference) */
    fun show(title: String, time: String, progress: Float, left: String, description: String?, focus: Boolean = true, archive: Boolean = false) {
        this.title = title; this.time = time; this.progress = progress; this.left = left; this.archive = archive
        val w = dp(widthDp) - pad * 2
        titleLayout = StaticLayout.Builder.obtain(title, 0, title.length, tTitle, w).setMaxLines(2).setEllipsize(android.text.TextUtils.TruncateAt.END).build()
        desc = description?.takeIf { it.isNotBlank() }?.let {
            StaticLayout.Builder.obtain(it, 0, it.length, tDesc, w).setAlignment(Layout.Alignment.ALIGN_NORMAL).setMaxLines(14)
                .setEllipsize(android.text.TextUtils.TruncateAt.END).build()
        }
        contentDescription = spoken(title, time, left, if (archive) context.getString(R.string.catchup) else null, description)
        visibility = VISIBLE
        requestLayout(); invalidate()
        if (focus) requestFocus()
    }

    fun hide() { visibility = GONE }

    /** reference: 147 px for a one-line title and the time line; the description follows 12 dp lower */
    override fun onMeasure(ws: Int, hs: Int) {
        val th = titleLayout?.height ?: 0
        val h = pad + th + dp(10) + dp(19) + (desc?.let { dp(12) + it.height } ?: 0) + pad - dp(2) - (if (tight) dp(12) else if (rows) dp(16) else 0)
        setMeasuredDimension(dp(widthDp), h)
    }

    override fun onDraw(c: Canvas) {
        c.round(0f, 0f, width.toFloat(), height.toFloat(), dpf(8f), card)
        val x = pad.toFloat()
        var y = pad.toFloat() - dpf(if (tight || rows) 4f else 2f)
        titleLayout?.let { c.save(); c.translate(x, y); it.drawUpright(c); c.restore(); y += it.height }
        y += dpf(if (tight) 6.5f else if (rows) 6f else 10f) + dpf(9.5f)
        c.textAt(time, x, y, tTime, width - x * 2)
        var tx = x + tTime.measureText(time) + dpf(12f)
        if (progress >= 0f) {
            c.round(tx, y - dpf(1.5f), tx + dpf(40f), y + dpf(1.5f), dpf(1.5f), barBg)
            c.round(tx, y - dpf(1.5f), tx + dpf(40f) * progress, y + dpf(1.5f), dpf(1.5f), bar)
            tx += dpf(52f)
        }
        c.textAt(left, tx, y, tTime, width - tx - x)
        // reference: a 16 dp mark 11 dp after the times, in their grey
        if (archive && progress < 0f) c.drawIcon(icArchive, tx - dpf(1f), y - dpf(8f), dpf(16f), EpgGrid.GREY)
        desc?.let { c.save(); c.translate(x, y + dpf(9.5f) + dpf(if (tight) 5.5f else if (rows) 6f else 12f)); it.drawUpright(c); c.restore() }
        if (outline && isFocused) c.drawRoundRect(dpf(0.5f), dpf(0.5f), width - dpf(0.5f), height - dpf(0.5f), dpf(8f), dpf(8f), ring)
    }

    /** The card keeps the keys while it is shown (Back closes it, handled by the screen). */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> { onDir?.invoke(keyCode); true }
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> true
        else -> super.onKeyDown(keyCode, event)
    }
    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> true
        else -> super.onKeyUp(keyCode, event)
    }
}
