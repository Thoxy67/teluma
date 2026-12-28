package com.thoxy.teluma.ui

import android.app.AlertDialog
import android.graphics.Canvas
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import com.thoxy.teluma.R
import com.thoxy.teluma.util.T
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.dpf
import com.thoxy.teluma.util.tp

/** Text input dialog (system keyboard / TV IME). */
fun MainActivity.ask(title: String, fields: List<Pair<String, String>>, password: Set<Int> = emptySet(), done: (List<String>) -> Unit) {
    val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0) }
    lateinit var d: AlertDialog
    val edits = fields.mapIndexed { i, (hint, value) ->
        EditText(this).apply {
            this.hint = hint; setText(value); setSingleLine()
            inputType = if (i in password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            val last = i == fields.size - 1
            imeOptions = (if (last) EditorInfo.IME_ACTION_DONE else EditorInfo.IME_ACTION_NEXT) or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setTextColor(T.TEXT); setHintTextColor(T.TEXT3)
            box.addView(this)
        }
    }
    edits.forEachIndexed { i, e ->
        e.setOnEditorActionListener { _, action, _ ->
            when {
                action == EditorInfo.IME_ACTION_NEXT && i + 1 < edits.size -> { edits[i + 1].requestFocus(); true }
                action == EditorInfo.IME_ACTION_DONE -> { d.getButton(AlertDialog.BUTTON_POSITIVE)?.requestFocus(); true }
                else -> false
            }
        }
    }
    // the fields scroll when the keyboard takes half of the screen, none of them gets cut off
    val scroll = ScrollView(this).apply { addView(box) }
    d = AlertDialog.Builder(this)
        .setTitle(title).setView(scroll)
        .setPositiveButton(android.R.string.ok) { _, _ -> done(edits.map { it.text.toString().trim() }) }
        .setNegativeButton(android.R.string.cancel, null)
        .create()
    d.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN)
    d.show()
    edits.firstOrNull()?.requestFocus()
}

/**
 * Confirmation card of the reference (measured at 1920x1080): 528 dp wide, #232629, corners 8 dp, title 20 dp medium,
 * message 16 dp grey (alone when there is no title), two plain text buttons 36 dp high in 14 dp at the bottom right
 * ("Cancel", then the action).
 */
fun MainActivity.confirm(title: String, message: String?, positive: String? = null, onCancel: (() -> Unit)? = null, negative: String? = null,
                         /** a notice: OK alone */ noCancel: Boolean = false, ok: () -> Unit): android.app.Dialog {
    if (!isTv) return touchDialog(title, message, positive ?: getString(android.R.string.ok), if (noCancel) null else negative ?: getString(android.R.string.cancel), { onCancel?.invoke() }, ok)
    val d = android.app.Dialog(this)
    d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
    val scale = com.thoxy.teluma.util.textScale
    fun text(t: String, size: Float, color: Int) = android.widget.TextView(this).apply {
        text = t; setTextColor(color); setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dpf(size) * scale)
    }
    fun button(t: String, run: () -> Unit) = text(t, 14f, 0xFFFFFFFF.toInt()).apply {
        isFocusable = true; isFocusableInTouchMode = true; isClickable = true
        gravity = android.view.Gravity.CENTER
        setPadding(dp(12), 0, dp(12), 0)
        setTextColor(android.content.res.ColorStateList(arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()), intArrayOf(T.onPill(0xFF000000.toInt()), 0xFFFFFFFF.toInt())))
        background = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), android.graphics.drawable.GradientDrawable().apply { setColor(T.pill(SidePanel.PILL)); cornerRadius = dpf(8f) })
        }
        setOnClickListener { d.dismiss(); run() }
    }
    val cancel = button(negative ?: getString(android.R.string.cancel)) { onCancel?.invoke() }
    val box = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = android.graphics.drawable.GradientDrawable().apply { setColor(SidePanel.BODY); cornerRadius = dpf(12f) }
        setPaddingRelative(dp(24), dp(18), dpf(15.5f).toInt(), dp(12))
        // a card without a title (the reference's "allow access to all files") shows the message alone
        if (title.isNotEmpty()) addView(text(title, 20f, 0xFFFFFFFF.toInt()).apply { typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL) })
        // under a title the message takes at least 48 dp (a one-line message leaves room, as on the reference)
        if (!message.isNullOrEmpty()) addView(text(message, 16f, 0xFFA7A8A9.toInt()).apply { if (title.isNotEmpty()) minHeight = dp(48) }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = if (title.isNotEmpty()) dp(8) else 0; marginEnd = dpf(8.5f).toInt() })
        addView(LinearLayout(this@confirm).apply {
            gravity = android.view.Gravity.END
            if (!noCancel) addView(cancel, LinearLayout.LayoutParams(-2, dialogButtonH(dp(36))))
            addView(button(positive ?: getString(android.R.string.ok), ok), LinearLayout.LayoutParams(-2, dialogButtonH(dp(36))).apply { marginStart =dp(8) })
        // under a message the buttons come 33 dp after the top of its last line (measured on the reference)
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = if (message.isNullOrEmpty()) dp(30) else dpf(3.5f).toInt() })
    }
    d.setContentView(box)
    d.window?.apply {
        setBackgroundDrawable(android.graphics.drawable.ColorDrawable(0))
        setLayout(dialogW(dp(528)), WindowManager.LayoutParams.WRAP_CONTENT)
        setDimAmount(0.6f)
    }
    // the reference opens with no button lit: the box holds the focus, the first arrow (or OK) lights "Cancel"
    box.isFocusable = true; box.defaultFocusHighlightEnabled = false
    box.setOnKeyListener { _, k, e ->
        if (e.action == KeyEvent.ACTION_DOWN && (k in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER)) { cancel.requestFocus(); true } else false
    }
    box.isFocusableInTouchMode = true
    d.show()
    box.requestFocus(); box.post { box.requestFocus() }
    return d
}

/** A dialog [w] wide on TV; on a phone never wider than the screen (16 dp clear on each side). */
fun MainActivity.dialogW(w: Int) = if (isTv) w else minOf(w, resources.displayMetrics.widthPixels - dp(32))
/** the answers of a dialog: their TV height, at least a touch target on touch screens */
fun MainActivity.dialogButtonH(h: Int) = if (isTv) h else maxOf(h, dp(48))

/**
 * The reference's progress card ("Creating backup…"): 528 x 84 dp, #232629, corners 8 dp, a 48 dp blue spinner 22 dp in,
 * the message 16 dp #BDBEBF from 97 dp. Back does not close it; dismiss it when the work is done.
 */
fun MainActivity.progress(message: String): android.app.Dialog {
    val d = android.app.Dialog(this)
    d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
    val box = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL
        background = android.graphics.drawable.GradientDrawable().apply { setColor(SidePanel.BODY); cornerRadius = dpf(if (isTv) 12f else 28f) }
        addView(android.widget.ProgressBar(this@progress).apply { indeterminateTintList = android.content.res.ColorStateList.valueOf(if (isTv) 0xFF2196F3.toInt() else T.ACCENT) },
            LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart =dp(22) })
        addView(android.widget.TextView(this@progress).apply {
            text = message; setTextColor(0xFFBDBEBF.toInt()); setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dpf(16f) * com.thoxy.teluma.util.textScale)
        }, LinearLayout.LayoutParams(-2, -2).apply { marginStart =dp(27) })
    }
    d.setContentView(box, android.view.ViewGroup.LayoutParams(dialogW(dp(528)), dp(84)))
    d.setCancelable(false)
    d.window?.apply {
        setBackgroundDrawable(android.graphics.drawable.ColorDrawable(0))
        setLayout(dialogW(dp(528)), dp(84))
        setDimAmount(0.6f)
    }
    d.show()
    return d
}

/** Text setting edited in a side panel: field underlined in blue, then Save / Cancel (reference layout). */
/** [go]: what the button says instead of Save, for a text that is used at once (a search): the keyboard's own key is then enough. */
fun MainActivity.editText(title: String, value: String, password: Boolean = false, hint: String = "", go: String? = null, done: (String) -> Unit) {
    val e = EditText(this).apply {
        setText(value); setSelection(value.length); setSingleLine(); this.hint = hint
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dpf(15f) * com.thoxy.teluma.util.textScale)
        setTextColor(SidePanel.LABEL); setHintTextColor(SidePanel.DIM)
        backgroundTintList = android.content.res.ColorStateList.valueOf(SidePanel.BLUE)
        inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
    }
    lateinit var panel: SidePanel
    panel = SidePanel(this, title, listOf(
        MenuItem(go ?: getString(R.string.save)) { done(e.text.toString().trim()) },
        MenuItem(getString(android.R.string.cancel)),
    ), topView = e)
    e.setOnEditorActionListener { _, _, _ ->
        getSystemService(android.view.inputmethod.InputMethodManager::class.java)?.hideSoftInputFromWindow(e.windowToken, 0)
        if (go != null && e.text.isNotBlank()) { panel.close(); done(e.text.toString().trim()) } else panel.focusList()
        true
    }
    panel.show()
}

/** h:min offset picker: two wheels (hours, minutes), Up/Down change, Left/Right switch wheel, OK saves. */
fun MainActivity.offsetPicker(title: String, minutes: Int, done: (Int) -> Unit) =
    wheels(title, minutes * 60, listOf(0, 15, 30, 45), seconds = false) { done(it / 60) }

/**
 * h:min:sec offset picker (Playlist > Replay > start time offset): the same wheels as [offsetPicker] with a third one
 * for the seconds; minutes and seconds turn one by one (0..59). [seconds] and the result are signed seconds.
 */
fun MainActivity.hmsPicker(title: String, seconds: Int, done: (Int) -> Unit) =
    // the reference's replay offset: hours -12..+12, minutes one by one, seconds ten by ten
    wheels(title, seconds, (0..59).toList(), seconds = true, maxH = 12, secStep = 10, done = done)

/**
 * Signed time wheels: hours -12..+14 (with -0 / +0, so a negative offset under an hour can be set), minutes from [mins],
 * seconds 0..59 when [seconds]. Up / Down turn the focused wheel, Left / Right change wheel, OK saves.
 */
private fun MainActivity.wheels(title: String, value: Int, mins: List<Int>, seconds: Boolean, maxH: Int = 14, secStep: Int = 1, done: (Int) -> Unit) {
    var neg = value < 0
    val abs = kotlin.math.abs(value)
    var h = (abs / 3600).coerceAtMost(if (neg) 12 else maxH)
    var m = mins.indexOf(abs / 60 % 60).let { if (it >= 0) it else mins.indexOfLast { v -> v <= abs / 60 % 60 }.coerceAtLeast(0) }
    var sec = if (seconds) abs % 60 / secStep * secStep else 0
    val cols = if (seconds) 3 else 2
    var col = 0
    lateinit var panel: SidePanel
    /** one step of the wheel in focus: 1 as Down, -1 as Up; false at its end */
    fun spin(d: Int): Boolean {
        val was = listOf(neg, h, m, sec)
        if (d < 0) when (col) {
            0 -> if (neg) { if (h < 12) h++ } else if (h == 0) neg = true else h--
            1 -> if (m > 0) m--
            else -> if (sec > 0) sec -= secStep
        } else when (col) {
            0 -> if (!neg) { if (h < maxH) h++ } else if (h == 0) neg = false else h--
            1 -> if (m < mins.size - 1) m++
            else -> if (sec + secStep < 60) sec += secStep
        }
        return was != listOf(neg, h, m, sec)
    }
    fun save() { val total = h * 3600 + mins[m] * 60 + sec; done(if (neg) -total else total); panel.close() }
    val v = object : View(this) {
        val tSel = tp(15f, SidePanel.LABEL); val tDim = tp(13f, 0xFF77797C.toInt())
        init { isFocusable = true; minimumHeight = dp(420); defaultFocusHighlightEnabled = false }
        val nodes = DrawnNodes(this, object : WheelItems(cols) {
            override val current get() = col
            override fun box(id: Int, out: android.graphics.RectF): Boolean {
                val x = width * 0.50f + dpf(44f) * (id - (cols - 1) / 2f)
                out.set(x - dpf(22f), dpf(176f), x + dpf(22f), dpf(240f))
                return id in 0 until cols
            }
            override fun label(id: Int) = title
            override fun state(id: Int) = when (id) {
                0 -> (if (neg) "-" else "+") + spokenUnit(h, 'h')
                1 -> spokenUnit(mins[m], 'm')
                else -> spokenUnit(sec, 's')
            }
            override fun turn(id: Int, dir: Int): Boolean { col = id; return spin(dir).also { invalidate() } }
            override fun click(id: Int, long: Boolean) = save()
        })
        fun label(hh: Int, n: Boolean) = (if (n) "-" else "+") + hh
        override fun onDraw(c: Canvas) {
            val cx = width * 0.50f; val cy = dpf(208f); val step = dpf(64f)
            // column centres 44 dp apart, the colons half-way (two wheels: hours and minutes around the centre)
            val gap = dpf(44f)
            val x0 = cx - gap * (cols - 1) / 2f
            fun center(t: String, x: Float, y: Float, p: android.text.TextPaint) = c.drawText(t, x - p.measureText(t) / 2, y - (p.descent() + p.ascent()) / 2, p)
            val hx = x0; val mx = x0 + gap; val sx = x0 + 2 * gap
            // wheel order: ... -1, -0, +0, +1 ...
            val prev = if (neg) (if (h < 12) label(h + 1, true) else null) else (if (h == 0) label(0, true) else label(h - 1, false))
            val next = if (neg) (if (h == 0) label(0, false) else label(h - 1, true)) else (if (h < maxH) label(h + 1, false) else null)
            if (col == 0) { prev?.let { center(it, hx, cy - step, tDim) }; next?.let { center(it, hx, cy + step, tDim) } }
            center(label(h, neg), hx, cy, tSel)
            center(":", hx + gap / 2, cy, tSel)
            if (col == 1) {
                if (m > 0) center("%02d".format(mins[m - 1]), mx, cy - step, tDim)
                if (m < mins.size - 1) center("%02d".format(mins[m + 1]), mx, cy + step, tDim)
            }
            center("%02d".format(mins[m]), mx, cy, tSel)
            if (seconds) {
                center(":", mx + gap / 2, cy, tSel)
                if (col == 2) {
                    if (sec > 0) center("%02d".format(sec - secStep), sx, cy - step, tDim)
                    if (sec + secStep < 60) center("%02d".format(sec + secStep), sx, cy + step, tDim)
                }
                center("%02d".format(sec), sx, cy, tSel)
            }
            nodes.drawn()
        }
        override fun onKeyDown(k: Int, e: KeyEvent): Boolean {
            when (k) {
                KeyEvent.KEYCODE_DPAD_UP -> if (spin(-1)) nodes.changed(col)
                KeyEvent.KEYCODE_DPAD_DOWN -> if (spin(1)) nodes.changed(col)
                KeyEvent.KEYCODE_DPAD_LEFT -> if (col > 0) col--
                KeyEvent.KEYCODE_DPAD_RIGHT -> if (col < cols - 1) col++
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> { save(); return true }
                else -> return super.onKeyDown(k, e)
            }
            invalidate(); return true
        }
    }
    panel = SidePanel(this, title, emptyList(), topView = v)
    panel.show()
}

/** Wheels side by side for a screen reader ([DrawnNodes]): each is turned by its scroll actions and says where it is; OK is the picker's. */
internal abstract class WheelItems(private val count: Int) : DrawnItems {
    override fun ids() = (0 until count).toList()
    override fun range(id: Int): Float? = Float.NaN
    override fun adjust(id: Int, dir: Int) = turn(id, dir)
    /** one value further (1) or back (-1), the focus on that wheel; false at its end */
    abstract fun turn(id: Int, dir: Int): Boolean
}

/** One column of [wheelPicker]: its values and the one shown. */
class Wheel(val values: List<String>, var index: Int)

/**
 * Wheels of the reference's date / time / duration pickers (new recording): the columns and their separators
 * ("/", ":") laid in one line and centred (glyphs about 13 dp apart, measured); Up / Down turn the focused wheel (its neighbours shown dimmed
 * above and under it), Left / Right change wheel, OK saves. [done] gets the index of each wheel.
 */
fun MainActivity.wheelPicker(title: String, wheels: List<Wheel>, seps: List<String>, done: (IntArray) -> Unit) {
    var col = 0
    lateinit var panel: SidePanel
    fun save() { done(IntArray(wheels.size) { wheels[it].index }); panel.close() }
    val v = object : View(this) {
        val tSel = tp(14f, SidePanel.LABEL); val tDim = tp(13f, 0xFF77797C.toInt())
        /** the middle of each wheel, as last drawn */
        val mids = FloatArray(wheels.size)
        init { isFocusable = true; minimumHeight = dp(420); defaultFocusHighlightEnabled = false }
        val nodes = DrawnNodes(this, object : WheelItems(wheels.size) {
            override val current get() = col
            override fun box(id: Int, out: android.graphics.RectF): Boolean {
                val x = mids.getOrNull(id) ?: return false
                out.set(x - dpf(14f), dpf(177f), x + dpf(14f), dpf(241f))
                return x > 0
            }
            override fun label(id: Int) = title
            override fun state(id: Int) = wheels.getOrNull(id)?.let { it.values.getOrNull(it.index) }
            override fun turn(id: Int, dir: Int): Boolean {
                val w = wheels.getOrNull(id) ?: return false
                if (w.index + dir !in w.values.indices) return false
                col = id; w.index += dir; invalidate(); return true
            }
            override fun click(id: Int, long: Boolean) = save()
        })
        override fun onDraw(c: Canvas) {
            val cy = dpf(209f); val step = dpf(64f); val gap = dpf(12.5f)
            val parts = ArrayList<Pair<String, Int>>()   // text, wheel index or -1 for a separator
            wheels.forEachIndexed { i, w -> parts += w.values[w.index] to i; seps.getOrNull(i)?.let { parts += it to -1 } }
            val total = parts.sumOf { tSel.measureText(it.first).toDouble() }.toFloat() + gap * (parts.size - 1)
            var x = width / 2f - total / 2
            fun at(t: String, cx: Float, y: Float, p: android.text.TextPaint) = c.drawText(t, cx - p.measureText(t) / 2, y - (p.descent() + p.ascent()) / 2, p)
            for ((t, i) in parts) {
                val w = tSel.measureText(t); val cx = x + w / 2
                at(t, cx, cy, tSel)
                if (i >= 0) mids[i] = cx
                if (i == col) wheels[i].let { wh ->
                    wh.values.getOrNull(wh.index - 1)?.let { at(it, cx, cy - step, tDim) }
                    wh.values.getOrNull(wh.index + 1)?.let { at(it, cx, cy + step, tDim) }
                }
                x += w + gap
            }
            nodes.drawn()
        }
        override fun onKeyDown(k: Int, e: KeyEvent): Boolean {
            val w = wheels[col]
            when (k) {
                KeyEvent.KEYCODE_DPAD_UP -> if (w.index > 0) { w.index--; nodes.changed(col) }
                KeyEvent.KEYCODE_DPAD_DOWN -> if (w.index < w.values.size - 1) { w.index++; nodes.changed(col) }
                KeyEvent.KEYCODE_DPAD_LEFT -> if (col > 0) col--
                KeyEvent.KEYCODE_DPAD_RIGHT -> if (col < wheels.size - 1) col++
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> { save(); return true }
                else -> return super.onKeyDown(k, e)
            }
            invalidate(); return true
        }
    }
    panel = SidePanel(this, title, emptyList(), topView = v)
    panel.show()
}
