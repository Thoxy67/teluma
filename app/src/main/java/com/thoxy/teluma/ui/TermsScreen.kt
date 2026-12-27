package com.thoxy.teluma.ui

import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.Html
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Space
import android.widget.TextView
import com.thoxy.teluma.R
import com.thoxy.teluma.util.T
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.dpf
import com.thoxy.teluma.util.style

/**
 * Very first start: the terms of use, to accept once, one card per subject. Declining, like Back, leaves the app and the
 * terms come back at the next start. From Settings > About ([firstStart] false) they are only read: no confirmation, no
 * buttons, Back returns to the panel. With [privacy] it shows the privacy policy the same way, read only.
 *
 * TV: what it is and the two buttons on the left, the cards on the right; Up and Down go from card to card, Left (or Down
 * after the last one) reaches the buttons. Phones and tablets: the cards under a header, the buttons fixed at the bottom.
 */
class TermsScreen(act: MainActivity, firstStart: Boolean = true, private val privacy: Boolean = false) : Screen(act) {
    private val firstStart = firstStart && !privacy
    private val root = LinearLayout(act)
    override val view: View get() = root
    private val cards = ArrayList<View>()

    private val title get() = act.getString(if (privacy) R.string.a_privacy else R.string.terms_title)

    /** a subject: its heading (empty for the opening words) and its text */
    private class Part(val head: String, val text: CharSequence)

    /** The strings hold the whole text, each heading in <big><b>: cut there. */
    private fun parts(): List<Part> {
        val html = act.getString(if (privacy) R.string.privacy_text else R.string.terms_text).trim()
        val heads = HEAD.findAll(html).toList()
        fun body(from: Int, to: Int) = linked(html.substring(from, to).replace(EDGES, ""))
        val out = ArrayList<Part>()
        out += Part("", body(0, heads.firstOrNull()?.range?.first ?: html.length))
        heads.forEachIndexed { i, m ->
            out += Part(Html.fromHtml(m.groupValues[1], Html.FROM_HTML_MODE_LEGACY).toString().trim(), body(m.range.last + 1, heads.getOrNull(i + 1)?.range?.first ?: html.length))
        }
        return out.filter { it.head.isNotEmpty() || it.text.isNotEmpty() }
    }

    /** The text with its web addresses as links (the strings write them out in full, without a tag). */
    private fun linked(html: String): CharSequence = android.text.SpannableString(Html.fromHtml(html, Html.FROM_HTML_MODE_LEGACY).trim()).also {
        android.text.util.Linkify.addLinks(it, android.text.util.Linkify.WEB_URLS)
        // the full stop that ends a text is not part of its address
        for (u in it.getSpans(0, it.length, android.text.style.URLSpan::class.java)) {
            val s = it.getSpanStart(u); val e = it.getSpanEnd(u)
            if (it[e - 1] == '.') { it.removeSpan(u); it.setSpan(android.text.style.URLSpan(u.url.removeSuffix(".")), s, e - 1, 0) }
        }
    }

    init {
        root.setBackgroundColor(WelcomeScreen.BG)
        if (act.isTv) tv() else touch()
    }

    /** the pictogram of a subject on its disc, the heading beside it, the text under them */
    private fun card(p: Part, icon: Int): LinearLayout {
        val tv = act.isTv
        val box = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        val pad = dp(if (tv) 18 else 16)
        box.setPadding(pad, pad, pad, pad)
        if (p.head.isNotEmpty()) {
            val top = LinearLayout(act).apply { gravity = Gravity.CENTER_VERTICAL }
            top.addView(ImageView(act).apply {
                setImageDrawable(act.getDrawable(icon)?.mutate()?.apply { setTint(if (tv) T.ACCENT_LIGHT else M.ON_TINT) })
                val i = dp(if (tv) 7 else 9); setPadding(i, i, i, i)
                background = M.round(if (tv) T.SURFACE_LIGHT else M.TINT, 20f)
            }, LinearLayout.LayoutParams(dp(if (tv) 32 else 38), dp(if (tv) 32 else 38)))
            top.addView(TextView(act).apply { text = p.head; style(if (tv) 17f else 16f, T.TEXT); typeface = M.medium },
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(12) })
            box.addView(top, LinearLayout.LayoutParams(-1, -2))
        }
        box.addView(TextView(act).apply {
            text = p.text; style(if (tv) 14f else 15f, T.TEXT2); setLineSpacing(0f, 1.25f); setLinkTextColor(T.ACCENT_LIGHT)
            // a tap opens the address in the browser; a remote has nothing to tap it with, and most TVs no browser
            if (!tv) movementMethod = android.text.method.LinkMovementMethod.getInstance()
        }, LinearLayout.LayoutParams(-1, -2).apply { if (p.head.isNotEmpty()) topMargin = dp(10) })
        return box
    }

    private fun fill(col: LinearLayout) {
        val icons = if (privacy) PRIVACY else TERMS
        parts().forEachIndexed { i, p ->
            val c = card(p, icons.getOrElse(i - 1) { R.drawable.ic_info })
            if (act.isTv) {
                c.background = StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_focused), GradientDrawable().apply { setColor(T.SURFACE_LIGHT); cornerRadius = dpf(T.R_FLOAT); setStroke(dp(2), WelcomeScreen.FOCUS) })
                    addState(intArrayOf(), M.round(T.SURFACE, T.R_FLOAT))
                }
                c.isFocusable = true; c.defaultFocusHighlightEnabled = false; c.id = View.generateViewId()
            } else c.background = M.round(M.SURFACE, 20f)
            cards += c
            col.addView(c, LinearLayout.LayoutParams(-1, -2).apply { if (i > 0) topMargin = dp(if (act.isTv) 10 else 8) })
        }
    }

    private fun touch() {
        root.orientation = LinearLayout.VERTICAL
        if (!firstStart) root.addView(act.topBar(title, { act.pop() }).apply { setPadding(paddingLeft, dp(4), paddingRight, dp(4)) }, LinearLayout.LayoutParams(-1, -2))
        val col = FormColumn(act, maxDp = 640, sideDp = 16).apply { setPadding(0, dp(8), 0, dp(24)) }
        if (firstStart) {
            col.addView(ImageView(act).apply { setImageDrawable(LogoDrawable(act)) }, LinearLayout.LayoutParams(dp(88), dp(88)).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(8) })
            col.addView(act.text(title, 26f, M.TEXT, lines = 0).apply { gravity = Gravity.CENTER; typeface = M.medium }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(20) })
        }
        fill(col)
        root.addView(FormScroll(act).apply { addView(col, FrameLayout.LayoutParams(-1, -2)) }, LinearLayout.LayoutParams(-1, 0, 1f))
        if (!firstStart) return
        // a bar of its own: what is accepted, then the two answers
        val bar = FormColumn(act, maxDp = 640, sideDp = 20).apply { setBackgroundColor(M.SURFACE); setPadding(0, dp(12), 0, dp(8)) }
        bar.addView(act.text(act.getString(R.string.terms_confirm), 13f, M.TEXT2, lines = 0).apply { gravity = Gravity.CENTER; setLineSpacing(0f, 1.15f) }, LinearLayout.LayoutParams(-1, -2))
        bar.addView(act.wideButton(act.getString(R.string.terms_accept)) { act.termsAccepted() }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        bar.addView(act.flatButton(act.getString(R.string.terms_decline)) { act.finish() }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
        root.addView(bar, LinearLayout.LayoutParams(-1, -2))
    }

    private fun tv() {
        root.orientation = LinearLayout.HORIZONTAL
        val left = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(48), dp(40), dp(32), dp(40)) }
        left.addView(ImageView(act).apply { setImageDrawable(LogoDrawable(act)) }, LinearLayout.LayoutParams(dp(88), dp(88)).apply { marginStart = -dp(12) })
        left.addView(TextView(act).apply { text = title; style(28f, T.TEXT); typeface = M.medium }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        left.addView(Space(act), LinearLayout.LayoutParams(-1, 0, 1f))
        val col = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(40), dp(48), dp(40)) }
        fill(col)
        if (firstStart) {
            left.addView(TextView(act).apply { text = act.getString(R.string.terms_confirm); style(13f, T.TEXT2); setLineSpacing(0f, 1.2f) }, LinearLayout.LayoutParams(-1, -2))
            val accept = answer(act.getString(R.string.terms_accept)) { act.termsAccepted() }
            val decline = answer(act.getString(R.string.terms_decline)) { act.finish() }
            left.addView(accept, LinearLayout.LayoutParams(-1, dp(42)).apply { topMargin = dp(16) })
            left.addView(decline, LinearLayout.LayoutParams(-1, dp(42)).apply { topMargin = dp(8) })
            // the side the buttons are on, whichever way the interface reads
            val rtl = act.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
            for (c in cards) if (rtl) c.nextFocusRightId = accept.id else c.nextFocusLeftId = accept.id
            cards.lastOrNull()?.nextFocusDownId = accept.id
        }
        root.addView(left, LinearLayout.LayoutParams(0, -1, 0.36f))
        root.addView(ScrollView(act).apply {
            isVerticalScrollBarEnabled = false; isFocusable = false
            isVerticalFadingEdgeEnabled = true; setFadingEdgeLength(dp(40))
            addView(col, FrameLayout.LayoutParams(-1, -2))
        }, LinearLayout.LayoutParams(0, -1, 0.64f))
    }

    private fun answer(label: String, click: () -> Unit) = TextView(act).apply {
        text = label; style(15f); typeface = M.medium; gravity = Gravity.CENTER; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        setPadding(dp(16), 0, dp(16), 0); id = View.generateViewId()
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), M.round(WelcomeScreen.FOCUS, 21f))
            addState(intArrayOf(), M.round(T.SURFACE_LIGHT, 21f))
        }
        setTextColor(ColorStateList(arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()), intArrayOf(0xFF000000.toInt(), T.TEXT)))
        isFocusable = true; isClickable = true; defaultFocusHighlightEnabled = false
        setOnClickListener { click() }
    }

    override fun onShow() { if (act.isTv) cards.firstOrNull()?.requestFocus() }

    private companion object {
        val HEAD = Regex("<big><b>(.*?)</b></big>")
        /** the empty lines around a text: the cards make the room */
        val EDGES = Regex("^(\\s|<br/>)+|(\\s|<br/>)+$")
        /** in the order of the headings, the same in every language */
        val TERMS = intArrayOf(R.drawable.ic_play_arrow, R.drawable.ic_star, R.drawable.ic_check_circle, R.drawable.ic_lock, R.drawable.ic_link,
            R.drawable.ic_warning, R.drawable.ic_info, R.drawable.ic_file, R.drawable.ic_reload, R.drawable.ic_keyboard)
        val PRIVACY = intArrayOf(R.drawable.ic_lock, R.drawable.ic_link, R.drawable.ic_search, R.drawable.ic_qr, R.drawable.ic_info, R.drawable.ic_reload)
    }
}
