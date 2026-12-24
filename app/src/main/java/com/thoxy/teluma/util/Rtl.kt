package com.thoxy.teluma.util

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.text.Layout
import android.text.TextDirectionHeuristics
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.thoxy.teluma.R

/**
 * Right-to-left interface (Arabic, Hebrew). Everything about it is here:
 *
 * - views made of Android's own ones follow the layout direction of their window (start / end, never left / right);
 * - a view that draws itself is a [DrawnView]: it goes on placing everything from left to right, in its own pixels, and is
 *   mirrored as a whole by the GPU. Android maps the touches back by itself, so its scrolling, its hit tests and its focus
 *   need nothing. What must not show mirrored (words, pictures, icons) is turned back where it is drawn, by [textAt],
 *   [textRight], [drawIcon], [line], [upright], [drawUpright] and [picture]: a DrawnView never calls Canvas.drawText,
 *   Canvas.drawBitmap or Layout.draw itself;
 * - the Left and Right keys are exchanged once, in MainActivity ([event]): the code says Left for "back towards the start"
 *   everywhere. What moves along a time bar of the player asks [key] for the key really pressed.
 *
 * Not mirrored: the video, logos, clocks, the transport buttons and the seek bar of the player, the remote, the subtitles.
 */
object Rtl {
    /** the texts of the app are in a right-to-left language (the app's own: a device in another such language shows it in English) */
    var on = false
        private set
    /** what is being drawn shows mirrored: a [DrawnView], outside of [upright] (main thread only, as all drawing) */
    @JvmField var flipped = false
    /** 1, or -1 when the start is on the right: for a move along x */
    val sign: Int get() = if (on) -1 else 1

    fun init(ctx: Context) { on = ctx.resources.getBoolean(R.bool.rtl) }

    /** [text] reads from right to left: its first letter says so */
    fun reads(text: CharSequence): Boolean = TextDirectionHeuristics.FIRSTSTRONG_LTR.isRtl(text, 0, text.length)

    /**
     * [text] as a mirrored view writes it: "20:00 — 21:00" has no letter to say its direction and would keep its first
     * time on the left, where the evening ends.
     */
    fun words(text: CharSequence): CharSequence = if (isSpan(text)) "\u200F$text" else text

    /** numbers around a long dash, no letter */
    fun isSpan(text: CharSequence): Boolean {
        if (text.isEmpty() || !text[0].isDigit()) return false
        var dash = false
        for (ch in text) { if (ch.isLetter()) return false; if (ch == '\u2013' || ch == '\u2014') dash = true }
        return dash
    }

    // ---- places: the same formula both ways

    /** the real left edge, in [width], of what ends at [right] counted from the start (and the other way round) */
    fun mirror(right: Int, width: Int, rtl: Boolean = on): Int = if (rtl) width - right else right
    fun mirror(right: Float, width: Float, rtl: Boolean = on): Float = if (rtl) width - right else right

    /** [r], placed from the start of a parent of [width], in its real pixels (and back) */
    fun rect(r: Rect, width: Int) {
        if (!on || r.isEmpty) return
        val l = r.left
        r.left = width - r.right; r.right = width - l
    }

    /** The left top corner of [v] on the screen, in [out]: Android gives the corner a mirrored view starts from, its right one. */
    fun onScreen(v: View, out: IntArray) {
        v.getLocationOnScreen(out)
        if (v is DrawnView && v.mirrored) out[0] -= v.width
    }

    /** How far [v] starts from the start of [root], which holds it: the margin that puts something else at the same place. */
    fun start(v: View, root: View): Int {
        val a = IntArray(2); val b = IntArray(2)
        onScreen(v, a); onScreen(root, b)
        val left = a[0] - b[0]
        return if (on) root.width - left - v.width else left
    }

    // ---- keys

    /** Left for Right and Right for Left: the key of the code for the one pressed, and back */
    fun key(code: Int, rtl: Boolean = on): Int = when {
        !rtl -> code
        code == KeyEvent.KEYCODE_DPAD_LEFT -> KeyEvent.KEYCODE_DPAD_RIGHT
        code == KeyEvent.KEYCODE_DPAD_RIGHT -> KeyEvent.KEYCODE_DPAD_LEFT
        else -> code
    }

    /** [e] with its key exchanged; itself for any other key */
    fun event(e: KeyEvent): KeyEvent {
        val code = key(e.keyCode)
        return if (code == e.keyCode) e
            else KeyEvent(e.downTime, e.eventTime, e.action, code, e.repeatCount, e.metaState, e.deviceId, e.scanCode, e.flags, e.source)
    }

    // ---- Android's own texts

    /**
     * The TextViews under [v] placed at their start keep a name in Latin letters there too: by itself Android puts it on
     * the left of the view, away from its icon.
     */
    fun alignTexts(v: View) {
        if (!on) return
        if (v is TextView) {
            if (v.textAlignment == View.TEXT_ALIGNMENT_GRAVITY && v.layoutDirection == View.LAYOUT_DIRECTION_RTL &&
                v.gravity and Gravity.RELATIVE_HORIZONTAL_GRAVITY_MASK == Gravity.START) v.textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        } else if (v is ViewGroup) for (i in 0 until v.childCount) alignTexts(v.getChildAt(i))
    }

    /** [root] and what is added to it later: [alignTexts] after each layout. Nothing at all for the other languages. */
    fun follow(root: View) {
        if (on) root.viewTreeObserver.addOnGlobalLayoutListener { alignTexts(root) }
    }
}

/** A view that draws its content itself, from left to right; see [Rtl]. */
@SuppressLint("ViewConstructor")
open class DrawnView(ctx: Context) : View(ctx) {
    val mirrored = Rtl.on

    init { if (mirrored) scaleX = -1f }

    override fun draw(c: Canvas) {
        val was = Rtl.flipped
        Rtl.flipped = mirrored
        try { super.draw(c) } finally { Rtl.flipped = was }
    }
}

/**
 * Draws what lies between [l] and [r] of a mirrored view the right way round, at the same place: [draw] is not mirrored
 * any more, whatever it calls. It must not return out of the function around it.
 */
inline fun Canvas.upright(l: Float, r: Float, draw: () -> Unit) {
    if (!Rtl.flipped) { draw(); return }
    save(); scale(-1f, 1f, (l + r) / 2, 0f)
    Rtl.flipped = false
    draw()
    Rtl.flipped = true
    restore()
}

/**
 * What a view holding others draws itself, [w] wide: mirrored as a [DrawnView] is, while its children, which have a place
 * of their own ([place]), are not. [draw] must not return out of the function around it.
 */
inline fun Canvas.fromStart(w: Float, draw: () -> Unit) {
    if (!Rtl.on) { draw(); return }
    save(); scale(-1f, 1f, w / 2, 0f)
    Rtl.flipped = true
    draw()
    Rtl.flipped = false
    restore()
}

/** One line of text from [x], [w] wide, its baseline at [y]. */
fun Canvas.line(text: CharSequence, x: Float, y: Float, p: Paint, w: Float = if (Rtl.flipped) p.measureText(text, 0, text.length) else 0f) =
    upright(x, x + w) { drawText(text, 0, text.length, x, y, p) }

/** The words of a layout, whose box starts at 0; those of a left-to-right language keep to the start of the box. */
fun Layout.drawUpright(c: Canvas) {
    if (!Rtl.flipped) { draw(c); return }
    var shift = 0f
    if (alignment == Layout.Alignment.ALIGN_NORMAL && lineCount > 0 && getParagraphDirection(0) == Layout.DIR_LEFT_TO_RIGHT) {
        var used = 0f
        for (i in 0 until lineCount) used = maxOf(used, getLineWidth(i))
        shift = (width - used).coerceAtLeast(0f)
    }
    c.upright(0f, width.toFloat()) { c.translate(shift, 0f); draw(c) }
}

/** A picture, never mirrored. */
fun Canvas.picture(b: Bitmap, src: Rect?, dst: RectF, p: Paint?) = upright(dst.left, dst.right) { drawBitmap(b, src, dst, p) }

fun Canvas.picture(b: Bitmap, src: Rect?, dst: Rect, p: Paint?) = upright(dst.left.toFloat(), dst.right.toFloat()) { drawBitmap(b, src, dst, p) }

/** [View.layout] from the start of a parent [w] wide. */
fun View.place(w: Int, l: Int, t: Int, r: Int, b: Int) = if (Rtl.on) layout(w - r, t, w - l, b) else layout(l, t, r, b)

/** setMargins, from the start to the end. */
fun ViewGroup.MarginLayoutParams.margins(start: Int, top: Int, end: Int, bottom: Int) {
    marginStart = start; topMargin = top; marginEnd = end; bottomMargin = bottom
}
