package com.thoxy.teluma.ui

import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.CompoundButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.thoxy.teluma.R
import com.thoxy.teluma.util.T
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.style
import com.thoxy.teluma.util.visible

/**
 * What the touch assistant shows of a step of [WizardScreen] (the same rows and buttons as on TV).
 * [primary]: the full-width button at the bottom, labelled [primaryLabel]; [check]: it stays tappable to tell what is
 * missing (inline errors) instead of being dimmed; [secondary]: text buttons under it; [pos] / [count]: the place of
 * the step in its flow (0: none shown).
 */
internal class TouchStep(
    val title: String, val sub: String, val rows: List<WizardScreen.Row>,
    val primary: WizardScreen.Row?, val primaryLabel: String, val check: Boolean,
    val secondary: List<WizardScreen.Row>, val pos: Int, val count: Int,
    val loading: Boolean, val error: Boolean, val success: Boolean, val warning: Boolean, val code: String?,
)

/**
 * The add-a-playlist assistant on phones and tablets (docs/mobile.md): a top bar (back arrow, the step's title, its
 * place in the flow and a thin progress line), the step in a scrolling column at most 600 dp wide (labelled fields,
 * choice cards, check boxes, inline errors), and the main button across the column at the bottom, which the keyboard
 * pushes up (MainActivity pads the screens above it). While a playlist loads, the Teluma mark loops over the status.
 */
internal class WizardTouch(
    private val act: MainActivity,
    private val back: () -> Unit,
    private val tapRow: (WizardScreen.Row) -> Unit,
    private val tapAction: (WizardScreen.Row) -> Unit,
    private val edited: (WizardScreen.Row, String) -> Unit,
) {
    /**
     * The page. Too low for the docked button and a field together (a phone held sideways with the keyboard up, when
     * the keyboard does not edit full screen), the button goes to the end of the scrolling column instead.
     */
    val view = object : LinearLayout(act) {
        override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
            super.onSizeChanged(w, h, ow, oh)
            val low = h in 1 until dp(320)
            if (low != undocked) post { dock(!low) }
        }
    }.apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(M.BG) }
    /** the scrolling column: the step, then the buttons when they are not docked */
    private val page = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
    private var undocked = false
    private val title = act.text("", 19f, M.TEXT, lines = 2).apply { typeface = M.medium }
    private val stepText = act.text("", 14f, M.TEXT2)
    private val progress = ProgressLine(act)
    private val scroll = FormScroll(act)
    private val content = FormColumn(act).apply { setPadding(0, dp(16), 0, dp(24)) }
    private val bottom = FormColumn(act).apply { setPadding(0, dp(8), 0, dp(12)) }
    private val mark = LogoMark(act)
    private val views = LinkedHashMap<WizardScreen.Row, View>()
    private val checkErrors = HashMap<WizardScreen.Row, TextView>()
    private var sub: TextView? = null
    private var shown: TouchStep? = null

    init {
        val bar = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56); setPaddingRelative(dp(4), dp(4), dp(16), dp(4))
        }
        bar.addView(act.iconButton(R.drawable.ic_back, act.getString(R.string.km_k_back)) { back() })
        bar.addView(title, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8); marginEnd = dp(8) })
        bar.addView(stepText)
        view.addView(bar, LinearLayout.LayoutParams(-1, -2))
        view.addView(progress, LinearLayout.LayoutParams(-1, dp(3)))
        page.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        scroll.addView(page, android.widget.FrameLayout.LayoutParams(-1, -2))
        view.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        view.addView(bottom, LinearLayout.LayoutParams(-1, -2))
    }

    private fun dock(docked: Boolean) {
        if (undocked == !docked) return
        undocked = !docked
        (bottom.parent as? android.view.ViewGroup)?.removeView(bottom)
        if (docked) view.addView(bottom, LinearLayout.LayoutParams(-1, -2)) else page.addView(bottom, LinearLayout.LayoutParams(-1, -2))
    }

    /** A new step: everything laid out again. */
    fun show(s: TouchStep) {
        hideKeyboard()
        shown = s
        views.clear(); checkErrors.clear(); sub = null
        content.removeAllViews()
        title.text = s.title
        content.gravity = if (s.loading || s.error || s.code != null) Gravity.CENTER_VERTICAL else Gravity.TOP
        when {
            s.loading -> loader(s)
            s.error -> message(R.drawable.ic_warning, T.RED, s.sub)
            else -> form(s)
        }
        scroll.scrollTo(0, 0)
        update(s)
    }

    private fun loader(s: TouchStep) {
        (mark.parent as? android.view.ViewGroup)?.removeView(mark)
        content.addView(mark, LinearLayout.LayoutParams(dp(168), dp(168)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        content.addView(act.text(s.title, 18f, M.TEXT, lines = 3).apply { gravity = Gravity.CENTER; typeface = M.medium },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        sub = act.text(s.sub, 14f, M.TEXT2, lines = 0).apply { gravity = Gravity.CENTER; setLineSpacing(0f, 1.15f) }
        content.addView(sub, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
    }

    private fun message(icon: Int, tint: Int, text: String) {
        content.addView(ImageView(act).apply { setImageDrawable(act.getDrawable(icon)?.mutate()?.apply { setTint(tint) }); scaleType = ImageView.ScaleType.FIT_CENTER },
            LinearLayout.LayoutParams(dp(48), dp(48)).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(16) })
        sub = act.text(text, 16f, M.TEXT2, lines = 0).apply { gravity = Gravity.CENTER; setLineSpacing(0f, 1.15f) }
        content.addView(sub, LinearLayout.LayoutParams(-1, -2))
    }

    private fun form(s: TouchStep) {
        if (s.warning) content.addView(ImageView(act).apply { setImageDrawable(act.getDrawable(R.drawable.ic_warning)?.mutate()?.apply { setTint(T.RED) }) },
            LinearLayout.LayoutParams(dp(40), dp(40)).apply { topMargin = dp(8); bottomMargin = dp(8) })
        if (s.code != null) {
            content.addView(act.text(s.code, 44f, M.TEXT).apply {
                gravity = Gravity.CENTER; letterSpacing = 0.15f; typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
                background = M.round(M.SURFACE, 16f); setPadding(dp(16), dp(20), dp(16), dp(20))
                setTextIsSelectable(true)
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8); bottomMargin = dp(20) })
        }
        if (s.success) {
            // what the playlist holds, on a card with a tick
            val card = LinearLayout(act).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                background = M.round(M.SURFACE, 14f); setPadding(dp(16), dp(14), dp(16), dp(14))
            }
            card.addView(ImageView(act).apply { setImageDrawable(act.getDrawable(R.drawable.ic_check_circle)?.mutate()?.apply { setTint(0xFF3DDC97.toInt()) }) },
                LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(14) })
            sub = act.text(s.sub, 15f, M.TEXT, lines = 0).apply { setLineSpacing(0f, 1.2f) }
            card.addView(sub, LinearLayout.LayoutParams(0, -2, 1f))
            content.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8); bottomMargin = dp(20) })
            card.visible(s.sub.isNotEmpty())
        } else {
            sub = act.text(s.sub, 15f, M.TEXT2, lines = 0).apply { setLineSpacing(0f, 1.2f) }
            content.addView(sub, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8); bottomMargin = dp(16) })
            sub?.visible(s.sub.isNotEmpty())
        }
        val fields = s.rows.filter { it.kind == WizardScreen.Row.TEXT }
        var prev: WizardScreen.Row? = null
        for (r in s.rows) {
            val gap = when {
                prev == null -> 0
                r.kind == WizardScreen.Row.HEADER -> 20
                r.kind == WizardScreen.Row.TEXT || prev.kind == WizardScreen.Row.TEXT -> 16
                r.kind == WizardScreen.Row.ACTION && prev.kind == WizardScreen.Row.ACTION -> 10
                r.kind == prev.kind -> 0
                else -> 12
            }
            val v: View = when (r.kind) {
                WizardScreen.Row.HEADER -> act.text(r.label, 14f, T.ACCENT_LIGHT, lines = 2).apply { typeface = M.medium; setPaddingRelative(dp(4), 0, 0, dp(4)) }
                WizardScreen.Row.TEXT -> field(r, fields)
                WizardScreen.Row.CHECK, WizardScreen.Row.RADIO -> act.checkRow(r.label, r.kind == WizardScreen.Row.RADIO, r.checked) { tapRow(r) }
                else -> act.choiceCard(r.icon, r.label, r.desc.ifEmpty { r.value }) { if (r.enabled) tapRow(r) }
            }
            views[r] = v
            content.addView(v, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(gap) })
            if (r.kind == WizardScreen.Row.CHECK) {
                val e = act.text("", 13f, T.RED, lines = 2).apply { setPaddingRelative(dp(12), 0, 0, 0); visibility = View.GONE }
                checkErrors[r] = e
                content.addView(e, LinearLayout.LayoutParams(-1, -2))
            }
            prev = r
        }
    }

    private fun field(r: WizardScreen.Row, fields: List<WizardScreen.Row>): FormField {
        val kind = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
            (if (r.uri) android.text.InputType.TYPE_TEXT_VARIATION_URI else 0)
        val f = FormField(act, r.label, r.hint, kind, r.password)
        f.edit.setText(r.value)
        val next = fields.getOrNull(fields.indexOf(r) + 1)
        f.ime(done = next == null) {
            if (next != null) (views[next] as? FormField)?.edit?.requestFocus()
            else { hideKeyboard(); shown?.primary?.let { p -> if (p.enabled || shown?.check == true) tapAction(p) } }
        }
        f.onText { t -> if (t.trim() != r.value) edited(r, t.trim()) }
        return f
    }

    /** The same step changed (a value, a check box, the buttons, the text): the views follow. */
    fun update(s: TouchStep) {
        shown = s
        title.text = s.title
        stepText.visible(s.count > 0)
        progress.visible(s.count > 0)
        if (s.count > 0) {
            stepText.text = "${s.pos}/${s.count}"
            stepText.contentDescription = act.getString(R.string.wz_step, s.pos, s.count)
            progress.value = s.pos.toFloat() / s.count
        }
        sub?.let { if (it.text.toString() != s.sub) it.text = s.sub; if (!s.success) it.visible(s.sub.isNotEmpty() || s.loading) else (it.parent as View).visible(s.sub.isNotEmpty()) }
        mark.loading = s.loading
        for ((r, v) in views) when (v) {
            is FormField -> {
                if (!v.edit.hasFocus() && v.edit.text.toString().trim() != r.value) v.edit.setText(r.value)
                v.error = r.error
                if (v.isEnabled != r.enabled) v.isEnabled = r.enabled
            }
            is CompoundButton -> { v.isChecked = r.checked; v.isEnabled = r.enabled; v.alpha = if (r.enabled) 1f else 0.45f }
            is LinearLayout -> { v.cardDesc(r.desc.ifEmpty { r.value }); v.isEnabled = r.enabled; v.alpha = if (r.enabled) 1f else 0.45f }
        }
        for ((r, e) in checkErrors) { e.text = r.error; e.visible(r.error.isNotEmpty()) }
        buttons(s)
    }

    private fun buttons(s: TouchStep) {
        bottom.removeAllViews()
        val p = s.primary
        if (p != null && !s.loading) {
            val b = act.wideButton(s.primaryLabel) { if (p.enabled || s.check) tapAction(p) }
            val on = p.enabled || s.check
            b.isEnabled = on; b.alpha = if (on) 1f else 0.4f
            bottom.addView(b, LinearLayout.LayoutParams(-1, -2))
        }
        if (s.secondary.isNotEmpty() && !s.loading) {
            val row = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
            for (a in s.secondary) row.addView(act.flatButton(a.label) { if (a.enabled) tapAction(a) }.apply { alpha = if (a.enabled) 1f else 0.4f },
                LinearLayout.LayoutParams(0, -2, 1f))
            bottom.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(if (p != null) 4 else 0) })
        }
        bottom.visible(bottom.childCount > 0)
    }

    /** the first field with an error takes the focus (the system brings it into view, above the keyboard) */
    fun focusError() {
        val r = views.keys.firstOrNull { it.error.isNotEmpty() } ?: return
        val v = views[r] as? FormField ?: return
        v.edit.requestFocus(); act.getSystemService(InputMethodManager::class.java)?.showSoftInput(v.edit, 0)
    }

    fun hideKeyboard() {
        act.currentFocus?.let { f -> if (f is android.widget.EditText) scroll.release(f) }
    }
}
