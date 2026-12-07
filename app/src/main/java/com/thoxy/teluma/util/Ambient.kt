package com.thoxy.teluma.util

import android.graphics.Bitmap
import java.util.WeakHashMap

/**
 * A title without a backdrop shows its poster where the wide picture goes. Cropped in its middle, that poster put its
 * own lettering, blown up, behind the title of the page; its colours alone, blurred into a wash, give the page the
 * title's mood without the noise. Real backdrops (wider than high) stay sharp.
 */
object Ambient {
    /** the blurred copy of each poster, kept while the poster itself is (the image cache owns it) */
    private val cache = WeakHashMap<Bitmap, Bitmap>()

    /** a picture clearly higher than wide is a poster, not a backdrop */
    fun isPoster(b: Bitmap) = b.height > b.width * 1.15f

    fun of(b: Bitmap): Bitmap = synchronized(cache) { cache.getOrPut(b) { blur(b) } }

    /** halved until small (each step averages its pixels: no aliasing), then box-blurred three times each way */
    private fun blur(src: Bitmap): Bitmap {
        var s = src
        while (s.width > 48 && s.height > 48) {
            val n = Bitmap.createScaledBitmap(s, s.width / 2, s.height / 2, true)
            if (s !== src) s.recycle()
            s = n
        }
        // a mutable copy: the scaled bitmaps may be immutable, and an RGB 565 poster has no room for the sums' precision
        val out = s.copy(Bitmap.Config.ARGB_8888, true)
        if (s !== src) s.recycle()
        val w = out.width; val h = out.height
        val px = IntArray(w * h)
        out.getPixels(px, 0, w, 0, 0, w, h)
        val tmp = IntArray(px.size)
        val r = (w / 10).coerceIn(2, 5)
        repeat(3) { box(px, tmp, w, h, r, true); box(tmp, px, w, h, r, false) }
        out.setPixels(px, 0, w, 0, 0, w, h)
        return out
    }

    /** one pass of a box blur of radius [r] along the rows ([horizontal]) or the columns, edges clamped */
    private fun box(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int, horizontal: Boolean) {
        val len = if (horizontal) w else h
        val lines = if (horizontal) h else w
        val n = 2 * r + 1
        for (line in 0 until lines) {
            fun at(i: Int): Int { val k = i.coerceIn(0, len - 1); return if (horizontal) src[line * w + k] else src[k * w + line] }
            var sr = 0; var sg = 0; var sb = 0
            for (i in -r..r) { val c = at(i); sr += c shr 16 and 0xFF; sg += c shr 8 and 0xFF; sb += c and 0xFF }
            for (i in 0 until len) {
                val o = if (horizontal) line * w + i else i * w + line
                dst[o] = (0xFF shl 24) or (sr / n shl 16) or (sg / n shl 8) or (sb / n)
                val a = at(i - r); val b = at(i + r + 1)
                sr += (b shr 16 and 0xFF) - (a shr 16 and 0xFF)
                sg += (b shr 8 and 0xFF) - (a shr 8 and 0xFF)
                sb += (b and 0xFF) - (a and 0xFF)
            }
        }
    }
}
