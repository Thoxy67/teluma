package com.thoxy.teluma.util

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import kotlin.math.atan2
import kotlin.math.cbrt
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * The colours of the touch interface by their Material 3 role (docs/mobile.md, "Colours"); the TV never has one.
 * A higher surface is a lighter one: the page, the bars and cards on it, what lies on those.
 */
class Scheme(
    val surface: Int, val low: Int, val container: Int, val high: Int, val highest: Int,
    val primary: Int, val onPrimary: Int, val primaryContainer: Int, val onPrimaryContainer: Int,
    /** what is selected: chips, the navigation, segments */
    val selected: Int, val onSelected: Int,
    /** a second accent, for what must not be taken for the first one */
    val tertiary: Int, val onTertiary: Int,
    val text: Int, val text2: Int, val text3: Int, val outline: Int,
    /** quiet buttons: [selected], unless the theme's selection is the light pill */
    val tonal: Int = selected, val onTonal: Int = onSelected,
) {
    companion object {
        /** Made from one colour, as Android makes the system's own from the wallpaper: its hue at given lightnesses. */
        fun tonal(seed: Int): Scheme {
            val (hue, chroma) = hueOf(seed)
            val c = min(chroma, 44.0)
            // a grey seed (grey, black) stays grey all through
            val n = min(chroma, 5.0); val s = min(chroma, 18.0); val t = min(chroma, 28.0); val th = hue + Math.PI / 3
            return Scheme(tone(hue, n, 6.0), tone(hue, n, 10.0), tone(hue, n, 12.5), tone(hue, n, 17.0), tone(hue, n, 22.0),
                tone(hue, c, 80.0), tone(hue, c, 18.0), tone(hue, min(c, 32.0), 30.0), tone(hue, min(c, 24.0), 90.0),
                tone(hue, s, 31.0), tone(hue, s, 91.0), tone(th, t, 32.0), tone(th, min(t, 20.0), 91.0),
                tone(hue, n / 2, 91.0), tone(hue, n * 1.5, 79.0), tone(hue, n * 1.5, 67.0), tone(hue, n * 1.5, 45.0))
        }

        /**
         * The colours chosen in Appearance > Theme colours, exactly: [dark], [mid] and [light] are the background's three
         * shades, [accent] the highlight colour. [pill] is the light selection of the setting "White", null = tonal.
         */
        fun themed(dark: Int, mid: Int, light: Int, accent: Int, pill: Pair<Int, Int>?): Scheme {
            val a = tonal(accent)
            val highest = blend(mid, light, 0.6f)
            return Scheme(dark, blend(dark, mid, 0.4f), blend(dark, mid, 0.65f), mid, highest,
                readable(a.primary, mid, 4.5), a.onPrimary, a.primaryContainer, a.onPrimaryContainer,
                pill?.first ?: a.selected, pill?.second ?: a.onSelected, a.tertiary, a.onTertiary,
                readable(0xFFE6E8EB.toInt(), highest, 4.5), readable(0xFFB9BEC6.toInt(), mid, 4.5), readable(0xFF9299A4.toInt(), blend(dark, mid, 0.65f), 4.5), blend(light, 0xFFFFFFFF.toInt(), 0.25f), a.selected, a.onSelected)
        }

        /** The system's own colours (Material You: the wallpaper's, or the ones picked in Android's settings), Android 12+. */
        @SuppressLint("NewApi")
        fun system(ctx: Context): Scheme? {
            if (Build.VERSION.SDK_INT < 31) return null
            fun c(id: Int) = ctx.getColor(id) or 0xFF000000.toInt()
            // Android 12 has the palettes only: the surfaces between two of their steps are mixed
            val n0 = c(android.R.color.system_neutral1_1000); val n10 = c(android.R.color.system_neutral1_900); val n20 = c(android.R.color.system_neutral1_800)
            val low = blend(n10, n20, 0.05f)
            return Scheme(blend(n0, n10, 0.72f), low, blend(n10, n20, 0.22f), blend(n10, n20, 0.65f), blend(n20, c(android.R.color.system_neutral1_700), 0.2f),
                c(android.R.color.system_accent1_200), c(android.R.color.system_accent1_800), c(android.R.color.system_accent1_700), c(android.R.color.system_accent1_100),
                c(android.R.color.system_accent2_700), c(android.R.color.system_accent2_100), c(android.R.color.system_accent3_700), c(android.R.color.system_accent3_100),
                c(android.R.color.system_neutral1_100), c(android.R.color.system_neutral2_200), readable(c(android.R.color.system_neutral2_400), blend(n10, n20, 0.65f), 4.5), c(android.R.color.system_neutral2_500))
        }

        // ---- the colour space: CIE Lab, whose first axis is how light a colour looks

        private fun linear(v: Int): Double { val c = v / 255.0; return if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4) }
        private fun gamma(v: Double) = if (v <= 0.0031308) v * 12.92 else 1.055 * v.pow(1 / 2.4) - 0.055

        /** hue (radians) and strength of a colour */
        private fun hueOf(c: Int): Pair<Double, Double> {
            val r = linear((c shr 16) and 0xFF); val g = linear((c shr 8) and 0xFF); val b = linear(c and 0xFF)
            fun f(t: Double) = if (t > 0.008856) cbrt(t) else 7.787 * t + 16 / 116.0
            val x = f((0.4124 * r + 0.3576 * g + 0.1805 * b) / 0.95047)
            val y = f(0.2126 * r + 0.7152 * g + 0.0722 * b)
            val z = f((0.0193 * r + 0.1192 * g + 0.9505 * b) / 1.08883)
            val a = 500 * (x - y); val bb = 200 * (y - z)
            return atan2(bb, a) to hypot(a, bb).let { if (it < 2) 0.0 else it }
        }

        /** the colour of [hue] at [light] (0..100), as strong as [chroma] or as a screen can show it */
        private fun tone(hue: Double, chroma: Double, light: Double): Int {
            var c = chroma
            while (true) {
                val fy = (light + 16) / 116; val fx = fy + c * cos(hue) / 500; val fz = fy - c * sin(hue) / 200
                fun f(t: Double) = if (t * t * t > 0.008856) t * t * t else (t - 16 / 116.0) / 7.787
                val x = f(fx) * 0.95047; val y = f(fy); val z = f(fz) * 1.08883
                val r = 3.2406 * x - 1.5372 * y - 0.4986 * z
                val g = -0.9689 * x + 1.8758 * y + 0.0415 * z
                val b = 0.0557 * x - 0.2040 * y + 1.0570 * z
                if (c <= 0 || minOf(r, g, b) >= -0.0005 && maxOf(r, g, b) <= 1.0005) {
                    fun ch(v: Double) = (gamma(v.coerceIn(0.0, 1.0)) * 255 + 0.5).toInt()
                    return (0xFF shl 24) or (ch(r) shl 16) or (ch(g) shl 8) or ch(b)
                }
                c -= 1.0
            }
        }

        fun blend(a: Int, b: Int, t: Float): Int {
            fun ch(sh: Int) = (((a shr sh) and 0xFF) * (1 - t) + ((b shr sh) and 0xFF) * t + 0.5f).toInt()
            return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
        }

        /** WCAG contrast of two opaque colours, 1..21 */
        fun contrast(a: Int, b: Int): Double {
            fun lum(c: Int) = 0.2126 * linear((c shr 16) and 0xFF) + 0.7152 * linear((c shr 8) and 0xFF) + 0.0722 * linear(c and 0xFF)
            val x = lum(a); val y = lum(b)
            return (max(x, y) + 0.05) / (min(x, y) + 0.05)
        }

        /** [c], made lighter until it reads on [on] */
        fun readable(c: Int, on: Int, ratio: Double): Int {
            var r = c; var i = 0
            while (contrast(r, on) < ratio && i++ < 20) r = blend(c, 0xFFFFFFFF.toInt(), i / 20f)
            return r
        }
    }
}
