package com.thoxy.teluma.ui

import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Db
import com.thoxy.teluma.util.DrawnView
import com.thoxy.teluma.util.T
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.dpf
import com.thoxy.teluma.util.drawIcon
import com.thoxy.teluma.util.fill
import com.thoxy.teluma.util.fromStart
import com.thoxy.teluma.util.place
import com.thoxy.teluma.util.textAt
import com.thoxy.teluma.util.tp

/**
 * "Assign EPG" of the guide menu, laid out as the reference at 1920x1080: a panel 360 dp wide on the right, without
 * a title; the guide channels of the playlist's EPG sources by name (radio, name, source), the one in use checked and
 * focused; beside them a column of four buttons: search (a field over the list), only the channels not assigned yet,
 * full scan, unassign. Right goes to the buttons (they wrap), Left / Back come back or close.
 */
@SuppressLint("ViewConstructor")
class AssignEpgPanel(private val act: MainActivity) : FrameLayout(act) {
    private val list = ListPane(act)
    private val buttons = Buttons()
    private val search = EditText(act)
    private var all: List<Db.EpgChannel> = emptyList()
    private var shown: List<Db.EpgChannel> = emptyList()
    private var current: String? = null
    private var used: Set<String> = emptySet()
    private var unassignedOnly = false
    private var searching = false
    var onPick: ((String) -> Unit)? = null
    var onUnassign: (() -> Unit)? = null
    var onFullScan: (() -> Unit)? = null
    var onClose: (() -> Unit)? = null
    val isOpen get() = visibility == VISIBLE

    private val divider = fill(0xFF313436.toInt())

    init {
        visibility = GONE
        background = android.graphics.drawable.GradientDrawable().apply { setColor(SidePanel.BODY); cornerRadius = dpf(T.R_FLOAT) }
        clipToOutline = true
        setWillNotDraw(false)
        addView(list); addView(buttons); addView(search)
        val tName = tp(14f, SidePanel.LABEL); val tNameF = tp(14f, T.onPill(0xFF000000.toInt()))
        val tSrc = tp(12f, SidePanel.VALUE); val tSrcF = tp(12f, T.onPill2(0xFF1E1F20.toInt()))
        val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dpf(2f) }
        val dot = Paint(Paint.ANTI_ALIAS_FLAG)
        list.rowH = dp(48); list.gap = 0; list.padH = dp(8); list.padV = dp(6); list.radius = dpf(T.R_ROW)
        list.focusPillColor = T.pill(SidePanel.PILL)
        list.pageKeys = true
        list.binder = { c: Canvas, i: Int, r: RectF, f: Boolean ->
            val e = shown[i]
            val on = e.id == current
            val cx = r.left + dpf(19.75f); val cy = r.top + dpf(23.75f)
            ring.color = if (f) T.onPill(0xFF000000.toInt()) else if (on) SidePanel.BLUE else SidePanel.RADIO
            c.drawCircle(cx, cy, dpf(9f), ring)
            if (on) { dot.color = ring.color; c.drawCircle(cx, cy, dpf(5f), dot) }
            val x = r.left + dpf(48f)
            c.textAt(e.name, x, r.top + dpf(16.5f), if (f) tNameF else tName, r.right - x - dpf(8f))
            if (e.src.isNotEmpty()) c.textAt(e.src, x, r.top + dpf(34f), if (f) tSrcF else tSrc, r.right - x - dpf(8f))
        }
        list.onClick = { i -> shown.getOrNull(i)?.let { onPick?.invoke(it.id) } }
        list.onRight = { buttons.focusAt(0); true }
        list.onLeft = { onClose?.invoke(); true }
        // Up on the first channel goes to the search field while it is shown
        list.keyFilter = { e ->
            if (searching && e.action == KeyEvent.ACTION_DOWN && e.keyCode == KeyEvent.KEYCODE_DPAD_UP && list.focus == 0) { search.requestFocus(); true } else false
        }
        search.apply {
            visibility = GONE
            setSingleLine(); hint = act.getString(R.string.g_search)
            setTextColor(SidePanel.LABEL); setHintTextColor(SidePanel.INFO)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dpf(15f) * com.thoxy.teluma.util.textScale)
            background = GradientDrawable().apply { setColor(0xFF333639.toInt()); cornerRadius = dpf(6f) }
            setPadding(dp(12), 0, dp(12), 0)
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) { filter(keepFocus = true) }
            })
            setOnEditorActionListener { _, _, _ -> list.requestFocus(); true }
            setOnKeyListener { _, k, e -> if (k == KeyEvent.KEYCODE_DPAD_DOWN && e.action == KeyEvent.ACTION_DOWN) { list.requestFocus(); true } else false }
        }
    }

    fun open(entries: List<Db.EpgChannel>, current: String?, used: Set<String>) {
        all = entries; this.current = current; this.used = used
        unassignedOnly = false; searching = false
        search.setText(""); search.visibility = GONE
        filter(keepFocus = false)
        visibility = VISIBLE
        requestLayout()
        list.requestFocus()
    }

    fun close() { visibility = GONE; act.getSystemService(android.view.inputmethod.InputMethodManager::class.java)?.hideSoftInputFromWindow(windowToken, 0) }

    /** Back: from the search field or the buttons to the list first. */
    fun back(): Boolean {
        if (search.hasFocus() || buttons.hasFocus()) { list.requestFocus(); return true }
        return false
    }

    private fun filter(keepFocus: Boolean) {
        val q = search.text.toString().trim()
        shown = all.filter { (!unassignedOnly || it.id !in used) && (q.isEmpty() || it.name.contains(q, true) || it.id.contains(q, true)) }
        list.count = shown.size
        list.relayoutRows()
        val i = shown.indexOfFirst { it.id == current }
        // the channel in use opens in the middle of the panel (the reference)
        if (i >= 0 && !keepFocus) { list.setFocus(i, center = true); list.post { list.setFocus(i, center = true) } } else list.setFocus(if (keepFocus) list.focus else 0)
        empty = shown.isEmpty()
        invalidate()
    }

    private var empty = false
    private val tEmpty = tp(16f, EpgGrid.GREY)
    private val emptyText = act.getString(R.string.g_no_channels)

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val w = r - l; val h = b - t
        val lw = dp(288)
        val top = if (searching) dpf(47.5f).toInt() else 0
        search.place(w, dp(16), dp(8), lw - dp(17), dpf(45.5f).toInt())
        list.place(w, 0, top, lw, h)
        buttons.place(w, lw, 0, w, h)
    }

    override fun onMeasure(ws: Int, hs: Int) {
        val w = MeasureSpec.getSize(ws); val h = MeasureSpec.getSize(hs)
        setMeasuredDimension(w, h)
        fun ex(v: Int) = MeasureSpec.makeMeasureSpec(v.coerceAtLeast(0), MeasureSpec.EXACTLY)
        list.measure(ex(dp(288)), ex(h))
        buttons.measure(ex(w - dp(288)), ex(h))
        search.measure(ex(dp(288) - dp(33)), ex(dpf(37.5f).toInt()))
    }

    override fun dispatchDraw(c: Canvas) {
        super.dispatchDraw(c)
        c.fromStart(width.toFloat()) {
            c.drawRect(dp(288) - dpf(0.5f), 0f, dp(288).toFloat(), height.toFloat(), divider)
            if (empty) c.textAt(emptyText, dp(144) - tEmpty.measureText(emptyText) / 2, height / 2f, tEmpty, dp(280).toFloat())
        }
    }

    /** The column of buttons: icon (focused: in a light 40 dp circle, its label under it). */
    private inner class Buttons : DrawnView(act) {
        private val icons = intArrayOf(R.drawable.ic_search, R.drawable.ic_filter_alt, R.drawable.ic_binoculars, R.drawable.ic_link_off).map { act.getDrawable(it) }
        /** icon centres, from the top (px measured on the reference: 104, 285, 494, 675) */
        private val cy = floatArrayOf(52f, 142.5f, 247f, 337.5f)
        private var focus = 0
        private val circle = fill(T.pill(SidePanel.PILL))
        private val tLabel = tp(12f, 0xFFFFFFFF.toInt())

        init { isFocusable = true; defaultFocusHighlightEnabled = false }

        fun focusAt(i: Int) { focus = i; requestFocus(); invalidate() }

        private fun label(i: Int) = act.getString(when (i) {
            0 -> R.string.g_search
            1 -> if (unassignedOnly) R.string.g_all_channels else R.string.g_unassigned
            2 -> R.string.g_full_scan
            else -> R.string.g_unassign
        })

        override fun onFocusChanged(gain: Boolean, d: Int, r: android.graphics.Rect?) { super.onFocusChanged(gain, d, r); invalidate() }

        override fun onDraw(c: Canvas) {
            val x = width / 2f
            for (i in icons.indices) {
                val y = dpf(cy[i])
                val f = isFocused && i == focus
                if (f) c.drawCircle(x, y, dpf(20f), circle)
                c.drawIcon(icons[i], x - dpf(12f), y - dpf(12f), dpf(24f), if (f) T.onPill(0xFF000000.toInt()) else EpgGrid.GREY)
                if (f) {
                    // the label under the circle, on two lines when it needs them (68 dp wide)
                    val t = label(i)
                    val lw = dpf(66f)
                    val lines = if (tLabel.measureText(t) <= lw) listOf(t) else {
                        var n = tLabel.breakText(t, true, lw, null)
                        t.lastIndexOf(' ', n).takeIf { it > 0 }?.let { n = it }
                        listOf(t.substring(0, n).trimEnd(), t.substring(n).trimStart())
                    }
                    lines.forEachIndexed { k, s -> c.textAt(s, x - minOf(tLabel.measureText(s), lw) / 2, y + dpf(32.5f) + k * dpf(16f), tLabel, lw) }
                }
            }
        }

        override fun onKeyDown(k: Int, e: KeyEvent): Boolean {
            when (k) {
                KeyEvent.KEYCODE_DPAD_UP -> focus = (focus + icons.size - 1) % icons.size
                KeyEvent.KEYCODE_DPAD_DOWN -> focus = (focus + 1) % icons.size
                KeyEvent.KEYCODE_DPAD_LEFT -> { list.requestFocus(); return true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> return true
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> { press(focus); return true }
                else -> return super.onKeyDown(k, e)
            }
            invalidate(); return true
        }

        private fun press(i: Int) {
            when (i) {
                0 -> {
                    searching = true; search.visibility = VISIBLE; this@AssignEpgPanel.requestLayout()
                    search.requestFocus()
                    act.getSystemService(android.view.inputmethod.InputMethodManager::class.java)?.showSoftInput(search, 0)
                }
                1 -> { unassignedOnly = !unassignedOnly; filter(keepFocus = false); invalidate() }
                2 -> onFullScan?.invoke()
                else -> onUnassign?.invoke()
            }
        }
    }
}
