package com.thoxy.teluma.ui

import android.annotation.SuppressLint
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.thoxy.teluma.R
import com.thoxy.teluma.util.T
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.dpf
import com.thoxy.teluma.util.style
import com.thoxy.teluma.util.visible

// Form pieces of the touch interface (the add-a-playlist assistant, the first screens): a column that never gets wider
// than a comfortable reading width, labelled fields, choice cards, full-width buttons. Same theme as MobileKit.

/**
 * A vertical column centred in its width, at most [maxDp] wide (tablets), with at least [sideDp] on each side
 * (phones): the side padding follows the width it is given.
 */
@SuppressLint("ViewConstructor")
class FormColumn(ctx: android.content.Context, private val maxDp: Int = 600, private val sideDp: Int = 20) : LinearLayout(ctx) {
    init { orientation = VERTICAL }
    override fun onMeasure(ws: Int, hs: Int) {
        val w = MeasureSpec.getSize(ws)
        val side = maxOf(dp(sideDp), (w - dp(maxDp)) / 2)
        if (paddingLeft != side || paddingRight != side) setPadding(side, paddingTop, side, paddingBottom)
        super.onMeasure(ws, hs)
    }
}

/** The main button of a page, across the column: the light pill, dimmed while it cannot be used. */
fun MainActivity.wideButton(label: String, click: () -> Unit): TextView = pillButton(label, primary = true, click = click).apply {
    minHeight = dp(52)
    background = M.ripple(M.round(M.SEL, 26f), 26f)
}

/** A text button (a second, smaller choice under the main one). */
fun MainActivity.flatButton(label: String, click: () -> Unit): TextView = TextView(this).apply {
    text = label; style(15f, T.ACCENT_LIGHT); typeface = M.medium
    gravity = Gravity.CENTER; minHeight = dp(M.TOUCH); maxLines = 2
    setPadding(dp(16), 0, dp(16), 0)
    background = M.ripple(null, 24f)
    isClickable = true; isFocusable = true
    setOnClickListener { click() }
}

/**
 * A tappable card of a list of choices: an icon on its tile, a title, a line of description and a chevron.
 * The whole card is the target (at least 64 dp high).
 */
fun MainActivity.choiceCard(icon: Int, title: String, desc: String, click: () -> Unit): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
    minimumHeight = dp(64)
    setPaddingRelative(dp(14),dp(10), dp(8), dp(10))
    background = M.ripple(M.round(M.SURFACE, 14f), 14f)
    isClickable = true; isFocusable = true
    if (icon != 0) addView(ImageView(this@choiceCard).apply {
        setImageDrawable(getDrawable(icon)?.mutate()?.apply { setTint(T.ACCENT_LIGHT) })
        scaleType = ImageView.ScaleType.CENTER
        background = M.round(M.RAISED, 12f)
    }, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(14) })
    val texts = LinearLayout(this@choiceCard).apply { orientation = LinearLayout.VERTICAL }
    texts.addView(text(title, 16f, M.TEXT, lines = 2).apply { typeface = M.medium; tag = "title" })
    texts.addView(text(desc, 13f, M.TEXT2, lines = 2).apply { tag = "desc"; visible(desc.isNotEmpty()) },
        LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
    addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
    addView(ImageView(this@choiceCard).apply {
        setImageDrawable(getDrawable(R.drawable.ic_chevron_right)?.mutate()?.apply { setTint(M.TEXT3) })
        scaleType = ImageView.ScaleType.CENTER
    }, LinearLayout.LayoutParams(dp(32), dp(32)))
    contentDescription = if (desc.isEmpty()) title else "$title, $desc"
    setOnClickListener { click() }
}

/** Updates the description of a [choiceCard] (a file chosen, a server found). */
fun LinearLayout.cardDesc(desc: String) {
    (findViewWithTag<TextView>("desc"))?.let { it.text = desc; it.visible(desc.isNotEmpty()) }
    val title = findViewWithTag<TextView>("title")?.text ?: ""
    contentDescription = if (desc.isEmpty()) title else "$title, $desc"
}

/** A check box or a radio button on a whole row of the column (56 dp), the label beside it. */
fun MainActivity.checkRow(label: String, radio: Boolean, checked: Boolean, click: () -> Unit): CompoundButton =
    (if (radio) android.widget.RadioButton(this) else android.widget.CheckBox(this)).apply {
        text = label; style(16f, M.TEXT)
        isChecked = checked
        buttonTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(T.ACCENT_LIGHT, M.TEXT2))
        minHeight = dp(56)
        setPaddingRelative(dp(12), 0, dp(8), 0)
        background = M.ripple(null, 12f)
        setOnClickListener { Haptics.toggle(this, isChecked); click() }
    }

/**
 * A labelled text field as the platform draws its forms (in the app's dark theme): the label above, an outlined box
 * 56 dp high (1 dp border, 2 dp in the highlight colour while it is typed in, red with an error), a hint in it, the
 * cursor and the selection in the highlight colour, a cross that clears it (an eye to show a password) and under it
 * the line of its error. No TV focus pill or scaling.
 */
@SuppressLint("ViewConstructor")
class FormField(private val act: MainActivity, label: String, hint: String, kind: Int, private val password: Boolean) : LinearLayout(act) {
    val edit = EditText(act)
    private val labelView = act.text(label, 14f, M.TEXT2, lines = 2).apply { typeface = M.medium }
    private val errorView = act.text("", 13f, T.RED, lines = 3)
    /** the eye of a password, the cross of the other fields */
    private val end: ImageView
    private var shown = false
    private val normal = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), outline(T.ACCENT_LIGHT, 2))
        addState(intArrayOf(), outline(0x47FFFFFF, 1))
    }
    private val wrong = outline(T.RED, 2)

    init {
        orientation = VERTICAL
        addView(labelView, LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        val box = FrameLayout(act)
        edit.apply {
            style(16f, M.TEXT)
            setHintTextColor(M.TEXT3)
            highlightColor = (T.ACCENT_LIGHT and 0xFFFFFF) or 0x66000000
            this.hint = hint
            setSingleLine()
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            minHeight = dp(56)
            setPaddingRelative(dp(16), dp(8), dp(52), dp(8))
            background = normal
            defaultFocusHighlightEnabled = false
            if (Build.VERSION.SDK_INT >= 29) {
                textCursorDrawable = GradientDrawable().apply { setColor(T.ACCENT_LIGHT); setSize(dp(2), 0) }
                val handle = (T.ACCENT_LIGHT)
                textSelectHandle?.setTint(handle); textSelectHandleLeft?.setTint(handle); textSelectHandleRight?.setTint(handle)
            }
            inputType = kind or if (password) InputType.TYPE_TEXT_VARIATION_PASSWORD else 0
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            contentDescription = label
        }
        box.addView(edit, FrameLayout.LayoutParams(-1, -2))
        end = if (password) act.iconButton(R.drawable.ic_visibility, act.getString(R.string.wz_show_password), M.TEXT2) { toggle() }
            else act.iconButton(R.drawable.ic_cancel, act.getString(R.string.wz_clear), M.TEXT2) { edit.setText(""); edit.requestFocus() }
        box.addView(end, FrameLayout.LayoutParams(dp(M.TOUCH), dp(M.TOUCH), Gravity.END or Gravity.CENTER_VERTICAL).apply { marginEnd = dp(4) })
        addView(box, LayoutParams(-1, -2))
        errorView.visible(false)
        // screen readers say the error when it shows
        errorView.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        addView(errorView, LayoutParams(-1, -2).apply { topMargin = dp(4); marginStart = dp(16) })
        onText { syncEnd() }
        edit.setOnFocusChangeListener { _, _ -> syncEnd() }
        syncEnd()
    }

    /** the cross shows only on a field with text that is being typed in */
    private fun syncEnd() { if (!password) end.visibility = if (edit.hasFocus() && edit.text.isNotEmpty() && edit.isEnabled) View.VISIBLE else View.INVISIBLE }

    private fun outline(color: Int, width: Int) = GradientDrawable().apply {
        setColor(M.BG); cornerRadius = dpf(8f); setStroke(dp(width), color)
    }

    /** the password shows in clear or as dots (the cursor stays where it was) */
    private fun toggle() {
        shown = !shown
        val sel = edit.selectionEnd
        edit.inputType = InputType.TYPE_CLASS_TEXT or if (shown) InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD else InputType.TYPE_TEXT_VARIATION_PASSWORD
        edit.setSelection(sel.coerceIn(0, edit.text.length))
        val d = act.getString(if (shown) R.string.wz_hide_password else R.string.wz_show_password)
        end.setImageDrawable(act.getDrawable(if (shown) R.drawable.ic_hide else R.drawable.ic_visibility)?.mutate()?.apply { setTint(M.TEXT2) })
        end.contentDescription = d; end.tooltipText = d
    }

    var error: String = ""
        set(v) {
            if (field == v) return
            field = v
            errorView.text = v; errorView.visible(v.isNotEmpty())
            edit.background = if (v.isNotEmpty()) wrong else normal
            labelView.setTextColor(if (v.isNotEmpty()) T.RED else M.TEXT2)
        }

    /** [done]: the keyboard's last action (Done) instead of Next; [action] is called on it */
    fun ime(done: Boolean, action: () -> Unit) {
        edit.imeOptions = if (done) EditorInfo.IME_ACTION_DONE else EditorInfo.IME_ACTION_NEXT
        edit.setOnEditorActionListener { _, id, e ->
            if (id == EditorInfo.IME_ACTION_DONE || id == EditorInfo.IME_ACTION_NEXT || e?.action == android.view.KeyEvent.ACTION_DOWN) { action(); true } else false
        }
    }

    fun onText(changed: (String) -> Unit) = edit.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) { changed(s?.toString().orEmpty()) }
    })

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled); edit.isEnabled = enabled; alpha = if (enabled) 1f else 0.45f; syncEnd()
    }
}

/**
 * A scrolling column of a form: it scrolls only when dragged, or when the system brings the field being typed into
 * view (just above the keyboard); a tap outside the fields puts the keyboard away.
 */
class FormScroll(ctx: android.content.Context) : android.widget.ScrollView(ctx) {
    init { isFillViewport = true; isVerticalScrollBarEnabled = false }
    private var downX = 0f; private var downY = 0f
    override fun dispatchTouchEvent(e: android.view.MotionEvent): Boolean {
        if (e.actionMasked == android.view.MotionEvent.ACTION_DOWN) { downX = e.rawX; downY = e.rawY }
        if (e.actionMasked == android.view.MotionEvent.ACTION_UP && Math.hypot((e.rawX - downX).toDouble(), (e.rawY - downY).toDouble()) < dp(8)) {
            val f = findFocus()
            if (f is EditText) {
                val r = android.graphics.Rect(); f.getGlobalVisibleRect(r)
                // a tap outside the field being typed in (not on another field): the keyboard goes away
                if (!r.contains(e.rawX.toInt(), e.rawY.toInt()) && !hitsEdit(this, e.rawX.toInt(), e.rawY.toInt())) {
                    release(f)
                }
            }
        }
        return super.dispatchTouchEvent(e)
    }
    /**
     * The field [f] lets go of the keyboard and of the focus: the column takes the focus (a plain clearFocus would hand
     * it to the first field of the page).
     */
    fun release(f: View) {
        getChildAt(0)?.let { it.isFocusableInTouchMode = true; it.requestFocus() }
        context.getSystemService(android.view.inputmethod.InputMethodManager::class.java)?.hideSoftInputFromWindow(f.windowToken, 0)
    }

    /** the field the system brings into view keeps a little room under it (its error line, the docked button) */
    override fun computeScrollDeltaToGetChildRectOnScreen(rect: android.graphics.Rect): Int {
        rect.bottom += dp(16)
        return super.computeScrollDeltaToGetChildRectOnScreen(rect)
    }

    private fun hitsEdit(v: View, x: Int, y: Int): Boolean {
        if (v is EditText) { val r = android.graphics.Rect(); return v.getGlobalVisibleRect(r) && r.contains(x, y) }
        if (v is android.view.ViewGroup) for (i in 0 until v.childCount) if (hitsEdit(v.getChildAt(i), x, y)) return true
        return false
    }
}
