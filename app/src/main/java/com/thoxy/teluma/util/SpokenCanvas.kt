package com.thoxy.teluma.util

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF

/**
 * A canvas that keeps the words drawn on it and no picture: what a row that draws itself says to a screen reader,
 * without each list telling its texts a second time. [textAt] and [Marquee] give their whole text, not the cut one.
 */
class SpokenCanvas : Canvas() {
    private val words = ArrayList<String>()

    fun say(text: CharSequence) { text.trim().takeIf { it.isNotEmpty() }?.let { words += it.toString() } }

    /** the words drawn since the last call, in the order they were drawn */
    fun take(): String = words.joinToString(", ").also { words.clear() }

    override fun drawText(text: String, x: Float, y: Float, paint: Paint) = say(text)
    override fun drawText(text: String, start: Int, end: Int, x: Float, y: Float, paint: Paint) = say(text.substring(start, end))
    override fun drawText(text: CharSequence, start: Int, end: Int, x: Float, y: Float, paint: Paint) = say(text.subSequence(start, end))
    override fun drawText(text: CharArray, index: Int, count: Int, x: Float, y: Float, paint: Paint) = say(String(text, index, count))
    override fun drawTextRun(text: CharArray, index: Int, count: Int, contextIndex: Int, contextCount: Int, x: Float, y: Float, isRtl: Boolean, paint: Paint) =
        say(String(text, index, count))
    override fun drawTextRun(text: CharSequence, start: Int, end: Int, contextStart: Int, contextEnd: Int, x: Float, y: Float, isRtl: Boolean, paint: Paint) =
        say(text.subSequence(start, end))

    /** a StaticLayout only draws the lines that show: all of them */
    override fun getClipBounds(bounds: Rect): Boolean { bounds.set(-FAR, -FAR, FAR, FAR); return true }

    // nothing is painted; a picture kept in the memory of the GPU could not be, and would throw
    override fun drawBitmap(bitmap: Bitmap, src: Rect?, dst: RectF, paint: Paint?) {}
    override fun drawBitmap(bitmap: Bitmap, src: Rect?, dst: Rect, paint: Paint?) {}
    override fun drawBitmap(bitmap: Bitmap, left: Float, top: Float, paint: Paint?) {}
    override fun drawBitmap(bitmap: Bitmap, matrix: Matrix, paint: Paint?) {}
    override fun drawRect(r: Rect, paint: Paint) {}
    override fun drawRect(rect: RectF, paint: Paint) {}
    override fun drawRect(left: Float, top: Float, right: Float, bottom: Float, paint: Paint) {}
    override fun drawRoundRect(rect: RectF, rx: Float, ry: Float, paint: Paint) {}
    override fun drawRoundRect(left: Float, top: Float, right: Float, bottom: Float, rx: Float, ry: Float, paint: Paint) {}
    override fun drawPath(path: Path, paint: Paint) {}

    private companion object { const val FAR = 100_000 }
}
