package com.thoxy.teluma.ui

import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.util.T
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.dpf
import com.thoxy.teluma.util.style

/**
 * First start: no playlist yet. Measured on the reference at 1920x1080 (density 2): background #131619,
 * two centred lines (20 and 18 dp, 8 dp apart), then 40 dp lower two 36 dp buttons (14 dp text) 16 dp apart
 * ("add a playlist" has the focus, Settings next to it). The logo above is ours.
 */
class WelcomeScreen(act: MainActivity) : Screen(act) {
    private val root = FrameLayout(act)
    override val view: View get() = root
    private val add = welcomeButton(act, act.getString(R.string.add_playlist)) { act.push(WizardScreen(act, first = Repo.playlist == null)) }
    private val settings = welcomeButton(act, act.getString(R.string.settings)) { SettingsMenu(act).open() }

    init {
        root.setBackgroundColor(BG)
        if (act.isTv) tv() else touch()
    }

    /**
     * Phones and tablets: the logo and the two lines in a readable column, the main button across the bottom
     * ("add a playlist") and Settings as a text button under it.
     */
    private fun touch() {
        val page = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        val col = FormColumn(act, maxDp = 520, sideDp = 24).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(24), 0, dp(24)) }
        col.addView(ImageView(act).apply { setImageDrawable(LogoDrawable(act)) }, LinearLayout.LayoutParams(dp(120), dp(120)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        col.addView(act.text(act.getString(R.string.welcome_title, act.getString(R.string.app_name)), 22f, M.TEXT, lines = 0).apply {
            gravity = Gravity.CENTER; typeface = M.medium; setLineSpacing(0f, 1.1f)
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        col.addView(act.text(act.getString(R.string.welcome), 16f, M.TEXT2, lines = 0).apply { gravity = Gravity.CENTER; setLineSpacing(0f, 1.15f) },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        page.addView(FormScroll(act).apply { addView(col, FrameLayout.LayoutParams(-1, -2)) }, LinearLayout.LayoutParams(-1, 0, 1f))
        val buttons = FormColumn(act, maxDp = 520, sideDp = 24).apply { setPadding(0, dp(8), 0, dp(16)) }
        buttons.addView(act.wideButton(act.getString(R.string.add_playlist)) { add.performClick() }, LinearLayout.LayoutParams(-1, -2))
        buttons.addView(act.flatButton(act.getString(R.string.settings)) { settings.performClick() }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        page.addView(buttons, LinearLayout.LayoutParams(-1, -2))
        root.addView(page, FrameLayout.LayoutParams(-1, -1))
    }

    private fun tv() {
        root.addView(ImageView(act).apply { setImageDrawable(LogoDrawable(act)); translationY = -dpf(123.5f) },
            FrameLayout.LayoutParams(dp(144), dp(144), Gravity.CENTER))
        // 1 px on top: the block is an odd number of pixels high on the reference and sits on the lower one
        val col = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(0, 1, 0, 0) }
        col.addView(TextView(act).apply {
            text = act.getString(R.string.welcome_title, act.getString(R.string.app_name)); style(20f, 0xFFFFFFFF.toInt()); gravity = Gravity.CENTER
        })
        col.addView(TextView(act).apply { text = act.getString(R.string.welcome); style(18f, 0xFFA7A8A9.toInt()); gravity = Gravity.CENTER },
            LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(8) })
        val row = centredRow(act)
        row.addView(add, LinearLayout.LayoutParams(-2, dp(if (act.isTv) 36 else 48)))
        row.addView(settings, LinearLayout.LayoutParams(-2, dp(if (act.isTv) 36 else 48)).apply { marginStart = dp(16) })
        col.addView(row, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(40) })
        root.addView(col, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER).apply { leftMargin = dp(40); rightMargin = dp(40) })
    }

    override fun onShow() { if (act.isTv) add.requestFocus() }

    companion object {
        val BG get() = T.SURFACE_DARK
        const val FOCUS = 0xFFDEE0E2.toInt()
        const val BUTTON = 0xFF272A2D.toInt()
    }
}

/**
 * Row of buttons centred like the reference: the half pixel of an odd-width row goes to the right, where a centred
 * LinearLayout leaves it on the left (an even-width row is not moved).
 */
internal fun centredRow(act: MainActivity) = object : LinearLayout(act) {
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        translationX = ((r - l) and 1).toFloat()
    }
}.apply { orientation = LinearLayout.HORIZONTAL }

/** Button of the first screens (welcome, terms of use): 36 dp high, light once it has the focus. */
internal fun welcomeButton(act: MainActivity, label: String, click: () -> Unit) = object : TextView(act) {
    // the reference rounds the label's width where TextView rounds it up: one pixel less on most labels
    override fun onMeasure(w: Int, h: Int) {
        super.onMeasure(w, h)
        setMeasuredDimension(Math.round(paint.measureText(text.toString())) + paddingLeft + paddingRight, measuredHeight)
    }
}.apply {
    text = label; style(14f); gravity = Gravity.CENTER; maxLines = 1
    setPadding(dp(16), 0, dp(16), dp(1))
    fun fill(c: Int) = GradientDrawable().apply { setColor(c); cornerRadius = dpf(6f) }
    background = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), fill(WelcomeScreen.FOCUS))
        addState(intArrayOf(), fill(WelcomeScreen.BUTTON))
    }
    setTextColor(ColorStateList(arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()), intArrayOf(0xFF000000.toInt(), 0xFFFFFFFF.toInt())))
    isFocusable = true; isClickable = true
    setOnClickListener { click() }
}
