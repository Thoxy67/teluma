package com.thoxy.teluma.ui

import android.graphics.Typeface
import android.text.Html
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.thoxy.teluma.R
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.dpf
import com.thoxy.teluma.util.style

/**
 * Very first start: the terms of use, to accept once. Measured on the reference at 1920x1080 (density 2):
 * background #131619, title 24 dp bold 32 dp from the top, the text 16 dp grey (#A7A8A9, lines 23 dp apart, headings
 * bold and a quarter bigger) in a 720 dp column between 88.5 and 448 dp, two 36 dp buttons 16 dp apart, 32 dp from the bottom.
 * The text has the focus first: Down turns it by half a page, and only from its end reaches the buttons ("decline" first).
 * Declining, like Back, leaves the app and the terms come back at the next start.
 * From Settings > About ([firstStart] false) the same screen shows the terms only: no confirmation sentence, no buttons,
 * the text going down to 40 dp from the bottom (measured on the reference), Back returns to the panel.
 * With [privacy] (Settings > About > Privacy policy) it shows this app's privacy policy the same way, read only.
 */
class TermsScreen(act: MainActivity, firstStart: Boolean = true, private val privacy: Boolean = false) : Screen(act) {
    private val firstStart = firstStart && !privacy
    private val root = LinearLayout(act)
    override val view: View get() = root
    private val scroll = ScrollView(act)

    /** side margins: the TV's, narrower on touch screens */
    private val side = if (act.isTv) 120 else if (act.isTablet) 64 else 20
    private val btnH = if (act.isTv) 36 else 48

    init {
        if (act.isTv) tv() else touch()
    }

    /**
     * Phones and tablets: a top bar (with a back arrow when it is only read, from Settings), the text in a readable
     * column, and at the first start "Accept" across the bottom with "Decline and quit" as a text button under it.
     */
    private fun touch() {
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(WelcomeScreen.BG)
        val title = act.getString(if (privacy) R.string.a_privacy else R.string.terms_title)
        root.addView(act.topBar(title, if (firstStart) null else ({ act.pop() })).apply { setPadding(paddingLeft, dp(4), paddingRight, dp(4)) }, LinearLayout.LayoutParams(-1, -2))
        val col = FormColumn(act, maxDp = 640).apply { setPadding(0, dp(8), 0, dp(24)) }
        col.addView(TextView(act).apply {
            text = linked(html()); style(16f, M.TEXT2); setLineSpacing(0f, 1.3f)
            // a tap opens the address in the browser
            setLinkTextColor(com.thoxy.teluma.util.T.ACCENT_LIGHT); movementMethod = android.text.method.LinkMovementMethod.getInstance()
        })
        root.addView(FormScroll(act).apply { addView(col, android.widget.FrameLayout.LayoutParams(-1, -2)) }, LinearLayout.LayoutParams(-1, 0, 1f))
        if (!firstStart) return
        val buttons = FormColumn(act, maxDp = 640).apply { setPadding(0, dp(8), 0, dp(16)) }
        buttons.addView(act.wideButton(act.getString(R.string.terms_accept)) { act.termsAccepted() }, LinearLayout.LayoutParams(-1, -2))
        buttons.addView(act.flatButton(act.getString(R.string.terms_decline)) { act.finish() }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        root.addView(buttons, LinearLayout.LayoutParams(-1, -2))
    }

    private fun html() = act.getString(if (privacy) R.string.privacy_text else R.string.terms_text).trim() + if (firstStart) "<br/><br/>" + act.getString(R.string.terms_confirm) else ""

    /** The text with its web addresses as links (the strings write them out in full, without a tag). */
    private fun linked(html: String): CharSequence = android.text.SpannableString(Html.fromHtml(html, Html.FROM_HTML_MODE_LEGACY)).also {
        android.text.util.Linkify.addLinks(it, android.text.util.Linkify.WEB_URLS)
    }

    private fun tv() {
        root.orientation = LinearLayout.VERTICAL
        root.gravity = Gravity.CENTER_HORIZONTAL
        root.setBackgroundColor(WelcomeScreen.BG)
        root.addView(TextView(act).apply {
            text = act.getString(if (privacy) R.string.a_privacy else R.string.terms_title); style(24f, 0xFFFFFFFF.toInt()); gravity = Gravity.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setLineSpacing(dpf(4f), 1f)
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(32); leftMargin = dp(side); rightMargin = dp(side) })

        val html = html()
        scroll.addView(TextView(act).apply {
            // the addresses stand out in blue; a remote has nothing to tap them with, and most TVs no browser
            text = linked(html); style(16f, 0xFFA7A8A9.toInt()); setLinkTextColor(com.thoxy.teluma.util.T.ACCENT_LIGHT)
            setLineSpacing(dpf(4f), 1f)
        })
        scroll.isVerticalScrollBarEnabled = false
        scroll.defaultFocusHighlightEnabled = false
        scroll.id = View.generateViewId()
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f).apply {
            topMargin = dp(24); leftMargin = dp(side); rightMargin = dp(side); if (!firstStart) bottomMargin = dp(40)
        })
        if (firstStart) addButtons()
    }

    private fun addButtons() {
        val decline = welcomeButton(act, act.getString(R.string.terms_decline)) { act.finish() }
        val accept = welcomeButton(act, act.getString(R.string.terms_accept)) { act.termsAccepted() }
        decline.id = View.generateViewId()
        scroll.nextFocusDownId = decline.id
        decline.nextFocusUpId = scroll.id; accept.nextFocusUpId = scroll.id
        val row = centredRow(act)
        row.addView(decline, LinearLayout.LayoutParams(-2, dp(btnH)))
        row.addView(accept, LinearLayout.LayoutParams(-2, dp(btnH)).apply { marginStart = dp(16) })
        root.addView(row, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(24); bottomMargin = dp(32) })
    }

    override fun onShow() { if (act.isTv) scroll.requestFocus() }
}
