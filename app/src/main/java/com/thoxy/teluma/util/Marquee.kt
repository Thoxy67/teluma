package com.thoxy.teluma.util

import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import android.os.SystemClock
import android.text.TextPaint
import android.view.View

/**
 * The scrolling of a focused text too long for its place, as the reference does it (measured at 1920 x 1080: the
 * marquee of Android's TextView with a single pass). Until it starts the text is cut with an ellipsis; [DELAY_MS]
 * after the item got the focus it scrolls left at [SPEED_DP] dp/s, followed by a copy of itself a third of the box
 * width behind; once that copy has reached the start the text stays there, cut by a fading edge instead of the
 * ellipsis, until the focus moves away and comes back. Edges fade over [FADE_DP] dp: the left one while it scrolls,
 * the right one while text goes past it.
 *
 * One per view: only the focused item of a view scrolls. [draw] is called from onDraw with a [key] naming the item
 * (a new key starts over); the view is invalidated while the text moves.
 */
class Marquee(private val view: View) {
    private var key: Any? = null
    private var since = 0L
    private val fade = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT) }
    private var fadeLeft: LinearGradient? = null
    private var fadeRight: LinearGradient? = null
    private var fadeFor = -1f

    /** The focused item is gone (the view lost the focus): the next focus starts over. */
    fun reset() { key = null }

    /**
     * Draws [text] left-aligned at [x], centred on [cy], in [maxW]. [key] is the focused item; null = the text is not
     * focused and is only cut with an ellipsis.
     */
    fun draw(c: Canvas, text: CharSequence?, x: Float, cy: Float, p: TextPaint, maxW: Float, key: Any?) {
        if (text.isNullOrEmpty() || maxW <= 0) return
        if (c is SpokenCanvas) { c.say(text); return }
        val tw = p.measureText(text, 0, text.length)
        if (key == null || tw <= maxW) { c.textAt(text, x, cy, p, maxW); return }
        // in a mirrored view (see Rtl) all of this runs to the right, as Arabic reads; a name in Latin letters still goes left
        if (Rtl.flipped && !Rtl.reads(text)) { c.upright(x, x + maxW) { draw(c, text, x, cy, p, maxW, key) }; return }
        val now = SystemClock.uptimeMillis()
        if (key != this.key) { this.key = key; since = now }
        val t = now - since - DELAY_MS
        if (t < 0) { c.textAt(text, x, cy, p, maxW); view.postInvalidateDelayed(-t); return }
        val dist = tw + maxW / 3f
        val scroll = t * dpf(SPEED_DP) / 1000f
        val done = scroll >= dist
        val s = if (done) 0f else scroll
        val baseline = cy - (p.descent() + p.ascent()) / 2
        val top = baseline + p.ascent() - dpf(2f); val bottom = baseline + p.descent() + dpf(2f)
        val fl = dpf(FADE_DP)
        if (fadeFor != fl) {
            fadeFor = fl
            fadeLeft = LinearGradient(0f, 0f, fl, 0f, 0xFF000000.toInt(), 0, Shader.TileMode.CLAMP)
            fadeRight = LinearGradient(0f, 0f, fl, 0f, 0, 0xFF000000.toInt(), Shader.TileMode.CLAMP)
        }
        val save = c.saveLayer(x, top, x + maxW, bottom, null)
        c.clipRect(x, top, x + maxW, bottom)
        c.line(text, x - s, baseline, p, tw)
        if (!done) c.line(text, x - s + dist, baseline, p, tw)
        // left edge: fades in as the text moves under it; right edge: wherever text goes on past the box
        val left = (s / fl).coerceIn(0f, 1f)
        if (left > 0f) {
            fade.shader = fadeLeft; fade.alpha = (left * 255).toInt()
            c.save(); c.translate(x, 0f); c.drawRect(0f, top, fl, bottom, fade); c.restore()
        }
        val textRight = if (done) x + tw else x - s + dist + tw
        if (textRight > x + maxW) {
            fade.shader = fadeRight; fade.alpha = 255
            c.save(); c.translate(x + maxW - fl, 0f); c.drawRect(0f, top, fl, bottom, fade); c.restore()
        }
        c.restoreToCount(save)
        if (!done) view.postInvalidateOnAnimation()
    }

    companion object {
        const val DELAY_MS = 500L
        const val SPEED_DP = 30f
        const val FADE_DP = 12f
    }
}
