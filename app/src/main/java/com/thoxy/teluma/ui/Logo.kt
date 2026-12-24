package com.thoxy.teluma.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Rect
import android.graphics.Shader
import android.text.TextPaint
import com.thoxy.teluma.R
import com.thoxy.teluma.util.fill
import com.thoxy.teluma.util.round
import com.thoxy.teluma.util.upright

/**
 * The app icon as a launcher shows it (the Pixel T on its dark rounded tile), at the head of the main menu,
 * followed by the app's wordmark once the menu is open.
 * The drawable is an adaptive-icon foreground: 108 units of which the middle 72 are the icon.
 */
class LogoTile(private val ctx: Context) {
    private val fg = ctx.getDrawable(R.drawable.ic_logo)!!
    private val bg = fill(ctx.getColor(R.color.logo_bg))
    // the font of the TV banner (res/font: Fira Sans SemiBold cut down to Latin-1, SIL OFL 1.1, docs/licenses/FiraSans-OFL.txt),
    // slightly tracked, in the white of the icon's stem
    private val namePaint = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply {
        color = WHITE
        typeface = ctx.resources.getFont(R.font.fira_sans_semibold)
        letterSpacing = 0.02f
    }
    private val cap = Rect()

    /** Draws the icon [size] wide, centred on ([cx], [cy]), and with [nameX] the wordmark from there, centred on the same line.
     *  While [motion] runs, the bar of the icon's T and of the wordmark's light up as [LogoAnim] tells. */
    fun draw(c: Canvas, cx: Float, cy: Float, size: Float, nameX: Float? = null, maxW: Float = Float.MAX_VALUE, motion: LogoAnim? = null) {
        val h = size / 2
        c.round(cx - h, cy - h, cx + h, cy + h, size * 0.22f, bg)
        val f = h * 108f / 72f
        c.upright(cx - f, cx + f) { LogoAnim.draw(c, motion, fg, (cx - f).toInt().toFloat(), (cy - f).toInt().toFloat(), ((cx + f).toInt() - (cx - f).toInt()).toFloat()) }
        if (nameX == null) return
        // the capitals as high as the icon's grid of squares (37 of the tile's 64)
        namePaint.textSize = size * (37f / 64f) / CAP
        val name = ctx.getString(R.string.app_name)
        val w = namePaint.measureText(name)
        if (w <= maxW) c.upright(nameX, nameX + w) { word(c, name, nameX, cy, motion) }
    }

    /** The wordmark, its bar as the icon's. */
    private fun word(c: Canvas, name: String, nameX: Float, cy: Float, motion: LogoAnim?) {
        namePaint.getTextBounds("T", 0, 1, cap)
        val base = cy + cap.height() / 2f
        // the bar of the T in the icon's three colours over its white stem, as the icon's T
        val l = nameX + cap.left - 1; val r = nameX + cap.right + 1
        val top = base - cap.height() - 1; val bar = base - cap.height() * (1 - BAR)
        c.save()
        c.clipOutRect(l, top, r, bar)
        c.drawText(name, nameX, base, namePaint)
        c.restore()
        if (!name.startsWith("T")) return
        if (motion != null && motion.running) {
            // the bar's thirds fade in with the icon's cells, from an off cell of the grid
            val third = (r - l - 2) / 3
            namePaint.color = OFF
            c.save(); c.clipRect(l, top, r, bar); c.drawText("T", nameX, base, namePaint); c.restore()
            for (i in 0..2) {
                val lit = motion.cell(i)
                if (lit <= 0f) continue
                namePaint.color = RGB[i]; namePaint.alpha = (lit * 255).toInt()
                val a = if (i == 0) l else l + 1 + third * i
                val b = if (i == 2) r else l + 1 + third * (i + 1)
                c.save(); c.clipRect(a, top, b, bar); c.drawText("T", nameX, base, namePaint); c.restore()
            }
            namePaint.color = WHITE
            return
        }
        // one shader, made again only when the wordmark moves
        if (barShader == null || l != barL || r != barR) {
            barL = l; barR = r
            barShader = LinearGradient(l + 1, 0f, r - 1, 0f, intArrayOf(RGB[0], RGB[0], RGB[1], RGB[1], RGB[2], RGB[2]),
                floatArrayOf(0f, 1 / 3f, 1 / 3f, 2 / 3f, 2 / 3f, 1f), Shader.TileMode.CLAMP)
        }
        namePaint.shader = barShader
        c.save()
        c.clipRect(l, top, r, bar)
        c.drawText("T", nameX, base, namePaint)
        c.restore()
        namePaint.shader = null
    }
    private var barShader: Shader? = null
    private var barL = 0f
    private var barR = 0f

    companion object {
        const val WHITE = 0xFFF0F0F1.toInt()
        /** a cell of the grid that is off: white at 12 % */
        const val OFF = 0x1FFFFFFF
        val RGB = intArrayOf(0xFFFF4D5E.toInt(), 0xFF3DDC97.toInt(), 0xFF3D8BFF.toInt())
        /** Fira Sans SemiBold: capitals 692 units high, the bar of the T 115 of them */
        const val CAP = 692f / 1000f
        const val BAR = 115f / 692f
    }
}
