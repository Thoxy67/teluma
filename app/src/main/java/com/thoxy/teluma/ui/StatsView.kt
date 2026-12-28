package com.thoxy.teluma.ui

import android.annotation.SuppressLint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.widget.TextView
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.dpf
import com.thoxy.teluma.util.style

/** What the engine says of the stream, over the picture (player menu > Statistics), until it is switched off. */
@SuppressLint("ViewConstructor")
class StatsView(private val act: MainActivity) : TextView(act) {
    init {
        style(12f, 0xFFFFFFFF.toInt())
        typeface = Typeface.MONOSPACE
        setLineSpacing(0f, 1.15f)
        background = GradientDrawable().apply { setColor(0xA0000000.toInt()); cornerRadius = dpf(8f) }
        setPadding(dp(12), dp(8), dp(12), dp(8))
        layoutDirection = LAYOUT_DIRECTION_LTR; textDirection = TEXT_DIRECTION_LTR
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = GONE
    }

    /** called twice a second by the player on screen */
    fun update() {
        val e = act.engine
        if (!on || e == null || act.playing == null) { if (visibility != GONE) visibility = GONE; return }
        val t = (listOf(act.engineName) + e.stats().filter { it.isNotEmpty() }).joinToString("\n")
        if (t != text.toString()) text = t
        if (visibility != VISIBLE) visibility = VISIBLE
    }

    companion object { var on = false }
}
