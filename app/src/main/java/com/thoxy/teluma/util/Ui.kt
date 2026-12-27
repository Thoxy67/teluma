package com.thoxy.teluma.util

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import android.widget.TextView
import com.thoxy.teluma.App
import java.util.Calendar

/** Colors of the whole app: dark guide, light focus pill (TV-guide look). */
object T {
    var BG = 0xFF0E1013.toInt(); private set
    const val PANEL = 0xF2141820.toInt()
    var PANEL_SOLID = 0xFF161A20.toInt(); private set
    const val PANEL2 = 0xFF1D2229.toInt()
    var CELL = 0xFF1A1E24.toInt(); private set
    const val CELL_PAST = 0xFF14171B.toInt()
    const val CELL_NOW = 0xFF20252D.toInt()
    const val FOCUS = 0xFFE9ECF1.toInt()
    const val FOCUS_TEXT = 0xFF0E1013.toInt()
    const val FOCUS_TEXT2 = 0xFF4A5260.toInt()
    var SELECTED = 0xFF2A3039.toInt(); private set
    var TEXT = 0xFFE6E8EB.toInt(); private set
    var TEXT2 = 0xFF9AA1AB.toInt(); private set
    var TEXT3 = 0xFF666D78.toInt(); private set
    /**
     * Appearance > Theme colours, in the reference order (names: R.array.theme_colors). Each colour has its accent pair
     * (main, light) and its background triple (surface, dark, light), taken from the reference app's colour resources.
     * The highlight colour offers every name but the last three backgrounds and "Black"; see [HIGHLIGHTS].
     */
    private val PALETTE = arrayOf(
        // accent, accent light, surface, dark, light
        intArrayOf(0xFFF44336.toInt(), 0xFFEF9A9A.toInt(), 0xFF6B2523.toInt(), 0xFF471817.toInt(), 0xFF8F312F.toInt()), // red
        intArrayOf(0xFFE91E63.toInt(), 0xFFF48FB1.toInt(), 0xFF642138.toInt(), 0xFF431625.toInt(), 0xFF862D4A.toInt()), // pink
        intArrayOf(0xFF9C27B0.toInt(), 0xFFCE93D8.toInt(), 0xFF4E1D57.toInt(), 0xFF34133A.toInt(), 0xFF692674.toInt()), // purple
        intArrayOf(0xFF3F51B5.toInt(), 0xFF9FA8DA.toInt(), 0xFF1F295F.toInt(), 0xFF151B3F.toInt(), 0xFF2A377F.toInt()), // indigo
        intArrayOf(0xFF2196F3.toInt(), 0xFF90CAF9.toInt(), 0xFF1F415C.toInt(), 0xFF142B3D.toInt(), 0xFF29577B.toInt()), // blue
        intArrayOf(0xFF00BCD4.toInt(), 0xFF80DEEA.toInt(), 0xFF174247.toInt(), 0xFF0F2C2F.toInt(), 0xFF1F585F.toInt()), // cyan
        intArrayOf(0xFF009688.toInt(), 0xFF80CBC4.toInt(), 0xFF164440.toInt(), 0xFF0E2D2A.toInt(), 0xFF1D5B55.toInt()), // teal
        intArrayOf(0xFF4CAF50.toInt(), 0xFFA5D6A7.toInt(), 0xFF194C1B.toInt(), 0xFF103312.toInt(), 0xFF216624.toInt()), // green
        intArrayOf(0xFFCDDC39.toInt(), 0xFFE6EE9C.toInt(), 0xFF575C1F.toInt(), 0xFF3A3D14.toInt(), 0xFF747B29.toInt()), // lime
        intArrayOf(0xFFFFEB3B.toInt(), 0xFFFFF59D.toInt(), 0xFF696223.toInt(), 0xFF464117.toInt(), 0xFF8D822F.toInt()), // yellow
        intArrayOf(0xFFFFC107.toInt(), 0xFFFFE082.toInt(), 0xFF58491D.toInt(), 0xFF3A3113.toInt(), 0xFF756226.toInt()), // amber
        intArrayOf(0xFFFF9800.toInt(), 0xFFFFCC80.toInt(), 0xFF553E1C.toInt(), 0xFF392912.toInt(), 0xFF725325.toInt()), // orange
        intArrayOf(0xFF795548.toInt(), 0xFFBCAAA4.toInt(), 0xFF362923.toInt(), 0xFF201913.toInt(), 0xFF4C3933.toInt()), // brown
        intArrayOf(0xFF9E9E9E.toInt(), 0xFFEEEEEE.toInt(), 0xFF363636.toInt(), 0xFF262626.toInt(), 0xFF464646.toInt()), // grey
        intArrayOf(0xFF607D8B.toInt(), 0xFFB0BEC5.toInt(), 0xFF2C333C.toInt(), 0xFF1C232C.toInt(), 0xFF3C434C.toInt()), // blue grey
        intArrayOf(0, 0, 0xFF262626.toInt(), 0xFF161616.toInt(), 0xFF363636.toInt()), // dark grey (background only)
        intArrayOf(0, 0, 0xFF232629.toInt(), 0xFF131619.toInt(), 0xFF333639.toInt()), // dark (background only)
        intArrayOf(0xFF000000.toInt(), 0xFFEEEEEE.toInt(), 0xFF131313.toInt(), 0xFF060606.toInt(), 0xFF202020.toInt()), // black
    )
    /** indices of [PALETTE] offered as highlight colour */
    val HIGHLIGHTS = (0..14).toList() + 17
    const val BG_DEFAULT = 16
    const val HL_DEFAULT = 4

    /** highlight colour, chosen in Appearance > Theme colours */
    var ACCENT = 0xFF2196F3.toInt()
    var ACCENT_LIGHT = 0xFF90CAF9.toInt()
    /** background colour of the panels, menus and cards, its darker shade (screens) and its lighter one (panel headers) */
    var SURFACE = 0xFF232629.toInt()
    var SURFACE_DARK = 0xFF131619.toInt()
    var SURFACE_LIGHT = 0xFF333639.toInt()

    /** floating panels, menus and dialogs (#1D2023 on the default theme), and the cards that group their rows (#2B2E31) */
    var FLOAT = 0xFF1D2023.toInt()
    var GROUP = 0xFF2B2E31.toInt()
    /** corners of the floating panels, and of the cards and rows inside them (dp) */
    const val R_FLOAT = 12f
    const val R_ROW = 8f

    /** [a] and [b] mixed, [t] of the second */
    private fun mix(a: Int, b: Int, t: Float): Int {
        fun ch(sh: Int) = (((a shr sh) and 0xFF) * (1 - t) + ((b shr sh) and 0xFF) * t + 0.5f).toInt()
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    /** disc shown for colour [i] in the colour lists (the three dark backgrounds have their own grey) */
    fun swatch(i: Int) = when (i) { 15 -> 0xFF505050.toInt(); 16 -> 0xFF404046.toInt(); else -> PALETTE[i.coerceIn(0, PALETTE.size - 1)][0] }

    /**
     * Appearance > Theme colours > Selection colour (deduced from the reference's resources, not seen changed):
     * "White" = the light focus pill with black text (default); "Highlight colour" = the highlight colour at 38 % (#60)
     * with white text (opaque, values #A0FFFFFF), as measured on the reference's settings panel.
     */
    var SEL_ACCENT = false
    /** phones and tablets: the Material colours everything here was set from ([applyTouch]); null on TV */
    var touch: Scheme? = null; private set
    /** focus pill: [white] (the measured light grey of the place) or the highlight colour */
    fun pill(white: Int) = touch?.selected ?: if (SEL_ACCENT) (ACCENT and 0xFFFFFF) or 0x60000000 else white
    /** text and icons on the focus pill */
    fun onPill(dark: Int) = touch?.onSelected ?: if (SEL_ACCENT) 0xFFFFFFFF.toInt() else dark
    /** second line (values) on the focus pill */
    fun onPill2(dark: Int) = touch?.let { (it.onSelected and 0xFFFFFF) or 0xC8000000.toInt() } ?: if (SEL_ACCENT) 0xA0FFFFFF.toInt() else dark

    fun applyTheme(bg: Int, hl: Int, sel: Int = 0) {
        SEL_ACCENT = sel == 1
        val b = PALETTE[bg.coerceIn(0, PALETTE.size - 1)]
        SURFACE = b[2]; SURFACE_DARK = b[3]; SURFACE_LIGHT = b[4]
        FLOAT = mix(SURFACE_DARK, SURFACE, 0.65f); GROUP = mix(SURFACE, SURFACE_LIGHT, 0.5f)
        val a = PALETTE[if (hl in HIGHLIGHTS) hl else HL_DEFAULT]
        ACCENT = a[0]; ACCENT_LIGHT = a[1]
        // the TV's own, also after the layout was changed from a touch one
        touch = null
        BG = 0xFF0E1013.toInt(); PANEL_SOLID = 0xFF161A20.toInt(); CELL = 0xFF1A1E24.toInt(); SELECTED = 0xFF2A3039.toInt()
        TEXT = 0xFFE6E8EB.toInt(); TEXT2 = 0xFF9AA1AB.toInt(); TEXT3 = 0xFF666D78.toInt()
    }

    private fun seed(hl: Int) = PALETTE[if (hl in HIGHLIGHTS) hl else HL_DEFAULT][0]
    /** Material You without the system's colours: shades of the highlight colour */
    fun shades(hl: Int) = Scheme.tonal(seed(hl))
    /** the theme colours of the settings as a touch scheme */
    fun themed(bg: Int, hl: Int, sel: Int) = PALETTE[bg.coerceIn(0, PALETTE.size - 1)].let { b -> Scheme.themed(b[3], b[2], b[4], seed(hl), if (sel == 1) null else FOCUS to FOCUS_TEXT) }

    /**
     * Phones and tablets, after [applyTheme] with the same three choices: the Material colours of [style] (0: the
     * system's, or tones of the highlight colour before Android 12; 1: the theme colours chosen), under the names the
     * screens shared with the TV know.
     */
    fun applyTouch(ctx: Context, style: Int, bg: Int, hl: Int, sel: Int) {
        val s = if (style == 0) Scheme.system(ctx) ?: shades(hl) else themed(bg, hl, sel)
        touch = s
        SEL_ACCENT = false
        BG = s.surface; PANEL_SOLID = s.high; CELL = s.container; SELECTED = s.highest
        SURFACE_DARK = s.surface; SURFACE = s.container; SURFACE_LIGHT = s.highest
        FLOAT = s.low; GROUP = s.high
        ACCENT = s.primary; ACCENT_LIGHT = s.primary
        TEXT = s.text; TEXT2 = s.text2; TEXT3 = s.text3
    }
    /**
     * Appearance > UI transparency, %: the see-through backgrounds laid over the video (player lists, info panel, menus,
     * the guide over the video) were measured at the default 50 %. Measured on the reference's channel list over the
     * video: 0 % opaque, 50 % alpha 0.80, 100 % alpha 0.52 (0.65 of the 50 % value); straight lines in between.
     * [color] carries the alpha measured at 50 %.
     */
    fun ui(color: Int): Int {
        val t = com.thoxy.teluma.App.prefs.i("ui_alpha", 50).coerceIn(0, 100)
        val a50 = color ushr 24
        val a = (if (t <= 50) 255 - (255 - a50) * t / 50 else a50 - a50 * 35 * (t - 50) / 5000).coerceIn(0, 255)
        return (a shl 24) or (color and 0xFFFFFF)
    }
    const val RED = 0xFFE5484D.toInt()
    const val LINE = 0x1AFFFFFF
    const val SCRIM = 0xCC000000.toInt()
}

var density = 1f
var scaledDensity = 1f
/** TV is watched from the sofa: every text is drawn bigger there. */
var textScale = 1f

fun dp(v: Int): Int = (v * density + 0.5f).toInt()
fun dpf(v: Float): Float = v * density

fun tp(sizeDp: Float, color: Int = T.TEXT, bold: Boolean = false): TextPaint =
    TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = sizeDp * com.thoxy.teluma.util.density * textScale
        this.color = color
        if (bold) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

fun fill(color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }

/** Draws [text] left-aligned at x, vertically centered on cy, ellipsized to [maxW]. */
fun Canvas.textAt(text: CharSequence?, x: Float, cy: Float, p: TextPaint, maxW: Float) {
    if (text.isNullOrEmpty() || maxW <= 0) return
    if (this is SpokenCanvas) { say(text); return }
    val w = p.measureText(text, 0, text.length)
    val t = if (w > maxW) TextUtils.ellipsize(text, p, maxW, TextUtils.TruncateAt.END) else text
    val y = cy - (p.descent() + p.ascent()) / 2
    // a mirrored view (see Rtl): the same place, the words the right way round
    if (Rtl.flipped) line(Rtl.words(t), x, y, p, if (t === text) w else p.measureText(t, 0, t.length))
    else drawText(t, 0, t.length, x, y, p)
}

/** Draws [text] ending at [right] (the start of a mirrored view being on the right, its end is on the left). */
fun Canvas.textRight(text: String?, right: Float, cy: Float, p: TextPaint) {
    if (text.isNullOrEmpty()) return
    val w = p.measureText(text)
    line(if (Rtl.flipped) Rtl.words(text) else text, right - w, cy - (p.descent() + p.ascent()) / 2, p, w)
}

fun Canvas.drawIcon(d: Drawable?, l: Float, t: Float, size: Float, tint: Int) {
    d ?: return
    // its own state (kept once made): the tint of a shared one shows wherever else the same icon is
    d.mutate()
    d.setBounds(l.toInt(), t.toInt(), (l + size).toInt(), (t + size).toInt())
    d.setTint(tint)
    // the arrows (autoMirrored) turn with the interface, the other icons never do
    if (Rtl.on && d.isAutoMirrored) d.layoutDirection = View.LAYOUT_DIRECTION_RTL
    upright(l, l + size) { d.draw(this) }
}

private val tmpRect = RectF()
fun Canvas.round(l: Float, t: Float, r: Float, b: Float, radius: Float, p: Paint) {
    tmpRect.set(l, t, r, b); drawRoundRect(tmpRect, radius, radius, p)
}

fun Context.str(id: Int, vararg args: Any): String = if (args.isEmpty()) getString(id) else getString(id, *args)

fun View.visible(v: Boolean) { visibility = if (v) View.VISIBLE else View.GONE }

fun TextView.style(sizeDp: Float, color: Int = T.TEXT, bold: Boolean = false): TextView {
    setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, sizeDp * textScale)
    setTextColor(color)
    if (bold) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    return this
}

object Time {
    private val cal = Calendar.getInstance()
    var h24 = true

    fun now() = System.currentTimeMillis()

    /** the device's zone, followed when it changes while the app runs (as [startOfDay] does) */
    private fun zone(c: Calendar) { val tz = java.util.TimeZone.getDefault(); if (tz.id != c.timeZone.id) c.timeZone = tz }

    fun hm(ms: Long): String = synchronized(cal) {
        zone(cal)
        cal.timeInMillis = ms
        val h = cal.get(Calendar.HOUR_OF_DAY); val m = cal.get(Calendar.MINUTE)
        // built by hand: this runs for every cell of the guide, String.format is far too slow for that
        val sb = StringBuilder(8)
        if (h24) { if (h < 10) sb.append('0'); sb.append(h) } else sb.append(if (h % 12 == 0) 12 else h % 12)
        sb.append(':'); if (m < 10) sb.append('0'); sb.append(m)
        if (!h24) sb.append(if (h < 12) " AM" else " PM")
        sb.toString()
    }

    fun range(a: Long, b: Long) = hm(a) + " – " + hm(b)

    /**
     * Days from [now]'s day to [ms]'s, in the device's zone: rounded, since a day of a clock change lasts 23 or 25 hours
     * (a division gave "Today" for tomorrow on the spring change).
     */
    fun dayOffset(ms: Long, now: Long = System.currentTimeMillis()): Long = Math.round((startOfDay(ms) - startOfDay(now)) / 86_400_000.0)

    fun day(ms: Long): String = synchronized(cal) {
        zone(cal)
        cal.timeInMillis = ms
        val d = dayOffset(ms)
        when (d) {
            0L -> App.app.getString(com.thoxy.teluma.R.string.today)
            -1L -> App.app.getString(com.thoxy.teluma.R.string.yesterday)
            1L -> App.app.getString(com.thoxy.teluma.R.string.tomorrow)
            else -> android.text.format.DateFormat.format("EEE d MMM", cal).toString()
        }
    }

    /** [startOfDay]'s own: [day] calls it while it holds [cal] */
    private val dayCal = Calendar.getInstance()

    fun startOfDay(ms: Long): Long = synchronized(dayCal) {
        // called for every programme of a channel's guide: one Calendar kept instead of one made per call; a new one
        // took the zone of the device each time, so this one follows a change of it the same way
        val c = dayCal
        val tz = java.util.TimeZone.getDefault()
        if (tz.id != c.timeZone.id) c.timeZone = tz
        c.timeInMillis = ms
        c.set(Calendar.HOUR_OF_DAY, 0); c.set(Calendar.MINUTE, 0); c.set(Calendar.SECOND, 0); c.set(Calendar.MILLISECOND, 0)
        c.timeInMillis
    }

    /** 1:23:45 or 03:45, as the reference writes the times of its seek bar */
    fun clock(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%02d:%02d".format(s / 60, s % 60)
    }

    fun minutes(ms: Long) = ((ms + 59_999) / 60_000).toInt()
}
