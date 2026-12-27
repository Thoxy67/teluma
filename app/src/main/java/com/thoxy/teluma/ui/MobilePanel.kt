package com.thoxy.teluma.ui

import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import com.thoxy.teluma.R
import com.thoxy.teluma.util.T
import com.thoxy.teluma.util.Scheme
import com.thoxy.teluma.util.density
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.dpf
import com.thoxy.teluma.util.drawIcon
import com.thoxy.teluma.util.drawUpright
import com.thoxy.teluma.util.fill
import com.thoxy.teluma.util.textAt
import com.thoxy.teluma.util.tp

// How a SidePanel looks on phones and tablets (docs/mobile.md, "Menus"): the TV's rows are measured on the reference, these
// are Material 3 lists. The panel itself, its items and its life are the same.

/**
 * The rows of a panel: each on its own segment of a rounded group, a pictogram in a tonal disc, the value under the label,
 * a radio button with the whole row filled for the choice in use, the Material switch. [page]: a page of the settings,
 * whose rows that open something end with a chevron.
 */
internal class TouchRows(private val act: MainActivity, private val list: ListPane, private val page: Boolean, private val items: () -> List<MenuItem>, private val width: () -> Int) {
    private val medium = M.medium
    private val tLabel = tp(16f, M.TEXT); private val tValue = tp(13.5f, M.TEXT2)
    private val tLabelSel = tp(16f, M.ON_SEL).apply { typeface = medium }; private val tValueSel = tp(13.5f, M.ON_SEL2)
    private val dimmed = Scheme.blend(M.RAISED, M.TEXT, 0.42f)
    private val tOff = tp(16f, dimmed); private val tValueOff = tp(13.5f, dimmed)
    private val tHead = tp(14f, M.PRIMARY).apply { typeface = medium }
    private val tNote = tp(13f, M.TEXT2)
    private val tInfo = tp(15f, M.TEXT).apply { typeface = medium }
    private val icons = HashMap<Int, Drawable?>()
    private val disc = fill(0)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dpf(2f) }
    private val lines = HashMap<String, StaticLayout>()

    private fun icon(id: Int) = icons.getOrPut(id) { act.getDrawable(id)?.mutate() }
    private fun wrap(t: String, p: TextPaint, w: Float, max: Int) = lines.getOrPut("$t|${w.toInt()}|${p.color}|${p.textSize}|${p.typeface == medium}") {
        StaticLayout.Builder.obtain(t, 0, t.length, p, w.toInt().coerceAtLeast(1)).setMaxLines(max).setEllipsize(TextUtils.TruncateAt.END).setIncludePad(false).build()
    }

    private fun isNote(it: MenuItem) = !it.enabled && !it.header && it.value == null && it.switch == null && !it.row && !it.info
    private fun opens(it: MenuItem) = page && it.keepOpen && it.enabled && it.switch == null && it.checked == null && it.swatch == null
    private fun lead(it: MenuItem) = if (it.icon != 0) 56f else if (it.checked != null || it.swatch != null) 40f else 0f
    private fun trail(it: MenuItem) = if (it.switch != null) 64f else if (opens(it)) 28f else 0f
    private fun textW(it: MenuItem) = (width() - dp(24)) - dpf(32f + lead(it) + trail(it))

    private fun labelH(it: MenuItem) = wrap(it.label, if (it.info) tInfo else tLabel, textW(it), 3).height.toFloat()
    private fun valueH(it: MenuItem) = it.value?.takeIf { v -> v.isNotEmpty() }?.let { v -> dpf(2f) + wrap(v, tValue, textW(it), if (it.oneLine) 1 else 3).height } ?: 0f

    fun install() {
        list.rowH = dp(56); list.gap = 0
        list.padH = dp(12); list.padV = dp(4); list.padBottom = dp(16)
        list.radius = dpf(16f); list.segments = true; list.segmentRadius = dpf(20f)
        list.cardColor = M.RAISED
        list.focusPillColor = M.SEL
        list.checkedPillColor = M.SEL
        list.fadeInto = SidePanel.BODY
        list.centerFocus = false
        list.inCard = { i -> items().getOrNull(i)?.let { !it.header && !isNote(it) && !it.info } == true }
        list.heightOf = { i ->
            val it = items()[i]
            when {
                it.header -> dp(if (it.label.isEmpty()) 12 else if (i == 0) 36 else 48)
                isNote(it) -> wrap(it.label, tNote, textW(it), 12).height + dp(24)
                it.info -> (labelH(it) + valueH(it) + dpf(20f)).toInt()
                // 2 dp more than what shows: the space to the next segment
                else -> maxOf(dpf(58f), labelH(it) + valueH(it) + dpf(26f)).toInt()
            }
        }
        list.binder = { c, i, r, f -> items().getOrNull(i)?.let { row(c, it, r, f, i == list.checked) } }
        mark()
    }

    /** the choice in use has its row filled (a list of switches or of several choices has none) */
    fun mark() {
        val l = items()
        list.checked = if (l.count { it.checked == true } == 1) l.indexOfFirst { it.checked == true } else -1
    }

    private fun Canvas.block(l: StaticLayout, x: Float, y: Float) { save(); translate(x, y); l.drawUpright(this); restore() }

    private fun row(c: Canvas, it: MenuItem, r: RectF, f: Boolean, on: Boolean) {
        var x = r.left + dpf(16f)
        val right = r.right - dpf(16f)
        if (it.header) { c.textAt(it.label, x, r.bottom - dpf(16f), tHead, right - x); return }
        if (isNote(it)) { wrap(it.label, tNote, textW(it), 12).let { l -> c.block(l, x, r.centerY() - l.height / 2f) }; return }
        val sel = f || on
        val cy = r.centerY() - if (it.info) 0f else dpf(1f)
        if (it.icon != 0) {
            // done and playing marks keep the accent, the others the quieter tone
            if (it.enabled && !sel) { disc.color = M.TINT; c.drawCircle(x + dpf(20f), cy, dpf(20f), disc) }
            c.drawIcon(icon(it.icon), x + dpf(9f), cy - dpf(11f), dpf(22f), if (!it.enabled) dimmed else if (sel) M.ON_SEL else M.ON_TINT)
            x += dpf(56f)
        } else if (it.swatch != null) {
            disc.color = it.swatch; c.drawCircle(x + dpf(12f), cy, dpf(12f), disc)
            ring.color = M.OUTLINE; ring.strokeWidth = dpf(1f); c.drawCircle(x + dpf(12f), cy, dpf(12f), ring)
            if (it.checked == true) c.drawIcon(icon(R.drawable.ic_check), x + dpf(4f), cy - dpf(8f), dpf(16f), if (Scheme.contrast(it.swatch or (0xFF shl 24), 0xFFFFFFFF.toInt()) >= 3) 0xFFFFFFFF.toInt() else 0xFF000000.toInt())
            x += dpf(40f)
        } else it.checked?.let { ch ->
            ring.strokeWidth = dpf(2f)
            ring.color = if (sel) M.ON_SEL else if (ch) M.PRIMARY else M.TEXT2
            c.drawCircle(x + dpf(12f), cy, dpf(9f), ring)
            if (ch) { disc.color = ring.color; c.drawCircle(x + dpf(12f), cy, dpf(5f), disc) }
            x += dpf(40f)
        }
        it.switch?.let { s -> switch(c, right, cy, s, it.enabled) }
        if (opens(it)) c.drawIcon(icon(R.drawable.ic_chevron_right), right - dpf(18f), cy - dpf(11f), dpf(22f), if (sel) M.ON_SEL else M.TEXT3)
        val label = wrap(it.label, if (it.info) tInfo else if (!it.enabled) tOff else if (sel) tLabelSel else tLabel, textW(it), 3)
        val value = it.value?.takeIf { v -> v.isNotEmpty() }?.let { v -> wrap(v, if (!it.enabled && !it.info) tValueOff else if (sel) tValueSel else tValue, textW(it), if (it.oneLine) 1 else 3) }
        val top = cy - (label.height + (value?.let { v -> v.height + dpf(2f) } ?: 0f)) / 2f
        c.block(label, x, top)
        value?.let { v -> c.block(v, x, top + label.height + dpf(2f)) }
    }

    /** Material 3: 52 x 32 dp; on, a large thumb with a check; off, a small one in an outline */
    private fun switch(c: Canvas, right: Float, cy: Float, on: Boolean, enabled: Boolean) {
        val l = right - dpf(52f); val k = dpf(16f)
        disc.color = if (!enabled) Scheme.blend(M.RAISED, M.TEXT, 0.12f) else if (on) M.PRIMARY else M.HIGHEST
        c.drawRoundRect(l, cy - k, right, cy + k, k, k, disc)
        if (!on) { ring.strokeWidth = dpf(2f); ring.color = if (enabled) M.OUTLINE else dimmed; c.drawRoundRect(l + dpf(1f), cy - k + dpf(1f), right - dpf(1f), cy + k - dpf(1f), k, k, ring) }
        disc.color = if (!enabled) dimmed else if (on) M.ON_PRIMARY else M.OUTLINE
        if (on) {
            c.drawCircle(right - k, cy, dpf(12f), disc)
            c.drawIcon(icon(R.drawable.ic_check), right - k - dpf(8f), cy - dpf(8f), dpf(16f), if (enabled) M.PRIMARY else M.RAISED)
        } else c.drawCircle(l + k, cy, dpf(8f), disc)
    }
}

/**
 * The first actions of a sheet ([MenuItem.quick]: watch, favourite, record...) side by side above its rows, each a tonal
 * button with its word under it: what is done most is the nearest to the thumb and needs no reading down a list.
 */
@SuppressLint("ViewConstructor")
internal class QuickActions(private val act: MainActivity, private val pick: (MenuItem) -> Unit) : LinearLayout(act) {
    private val row = LinearLayout(act).apply { orientation = HORIZONTAL; gravity = Gravity.TOP }
    /** what the sheet is about (the programme on now), between the title and the buttons */
    private val about = act.text(null, 14f, M.TEXT2, lines = 2).apply { setPadding(dp(16), 0, dp(16), dp(12)) }

    init { orientation = VERTICAL; setPadding(dp(8), 0, dp(8), dp(8)); addView(about); addView(row, LayoutParams(-1, -2)) }

    fun set(items: List<MenuItem>, info: MenuItem?) {
        row.removeAllViews()
        about.text = info?.let { listOfNotNull(it.label, it.value).joinToString("  ·  ") }
        about.visibility = if (info == null) GONE else VISIBLE
        visibility = if (items.isEmpty()) GONE else VISIBLE
        items.forEachIndexed { i, it ->
            val on = it.checked == true || i == 0 && it.icon == R.drawable.ic_play_arrow
            val box = LinearLayout(act).apply {
                orientation = VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
                isClickable = true; isFocusable = true
                contentDescription = listOfNotNull(it.label, it.value).joinToString(", ")
                if (it.checked != null) isSelected = it.checked
                isEnabled = it.enabled; alpha = if (it.enabled) 1f else 0.45f
                background = M.ripple(null, 20f)
                setPadding(0, dp(4), 0, dp(6))
                setOnClickListener { _ -> Haptics.tap(this); pick(it) }
            }
            box.addView(ImageView(act).apply {
                setImageDrawable(act.getDrawable(it.icon)?.mutate()?.apply { setTint(if (on) M.ON_PRIMARY else M.ON_TONAL) })
                scaleType = ImageView.ScaleType.CENTER
                background = M.round(if (on) M.PRIMARY else M.TONAL, 20f)
            }, LayoutParams(-1, dp(56)).apply { marginStart = dp(4); marginEnd = dp(4) })
            box.addView(act.text(it.short ?: it.label, 12.5f, M.TEXT, lines = 2).apply { gravity = Gravity.CENTER_HORIZONTAL; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO },
                LayoutParams(-1, -2).apply { topMargin = dp(6); marginStart = dp(2); marginEnd = dp(2) })
            row.addView(box, LayoutParams(0, -2, 1f))
        }
    }

    /** its height [w] wide, before it is laid out */
    fun heightIn(w: Int): Int {
        if (visibility == GONE) return 0
        measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        return measuredHeight
    }
}

/**
 * A question of the touch interface: the title, the message, the answers at the end of the last line, the one that acts
 * in the filled button. [no] null: a notice, one answer. A tap outside or Back is no answer ([android.app.Dialog]'s cancel).
 */
internal fun MainActivity.touchDialog(title: String, message: String?, yes: String, no: String?, onNo: () -> Unit, ok: () -> Unit): android.app.Dialog {
    val d = android.app.Dialog(this)
    d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
    val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = M.round(M.RAISED, 28f); setPadding(dp(24), dp(24), dp(24), dp(20)) }
    if (title.isNotEmpty()) box.addView(text(title, 22f, M.TEXT, lines = 5).apply { typeface = M.medium; if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true })
    // a long message scrolls, the answers stay
    if (!message.isNullOrBlank()) box.addView(android.widget.ScrollView(this).apply { addView(text(message, 15f, M.TEXT2, lines = 0).apply { setLineSpacing(0f, 1.15f) }) },
        LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(if (title.isEmpty()) 0 else 14) })
    val answers = AnswerRow(this)
    if (no != null) answers.addView(flatButton(no) { d.dismiss(); onNo() }, LinearLayout.LayoutParams(-2, -2))
    answers.addView(pillButton(yes, primary = true) { d.dismiss(); ok() }.apply { maxLines = 2 }, LinearLayout.LayoutParams(-2, -2))
    box.addView(answers, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(20) })
    d.setContentView(box)
    d.window?.apply {
        setBackgroundDrawable(android.graphics.drawable.ColorDrawable(0))
        setLayout(minOf(dp(440), resources.displayMetrics.widthPixels - dp(40)), android.view.WindowManager.LayoutParams.WRAP_CONTENT)
        setDimAmount(0.55f)
    }
    d.show()
    return d
}

/** The answers of a dialog at the end of a line, one over the other when their words are too long for it. */
@SuppressLint("ViewConstructor")
private class AnswerRow(act: MainActivity) : LinearLayout(act) {
    init { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
    override fun onMeasure(ws: Int, hs: Int) {
        val any = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        var w = 0
        for (i in 0 until childCount) { getChildAt(i).measure(any, any); w += getChildAt(i).measuredWidth }
        val tall = w > MeasureSpec.getSize(ws)
        orientation = if (tall) VERTICAL else HORIZONTAL
        for (i in 0 until childCount) (getChildAt(i).layoutParams as LayoutParams).topMargin = if (tall && i > 0) dp(8) else 0
        super.onMeasure(ws, hs)
    }
}
