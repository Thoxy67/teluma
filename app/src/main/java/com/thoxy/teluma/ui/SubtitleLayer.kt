package com.thoxy.teluma.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.StaticLayout
import android.text.TextPaint
import android.view.View
import com.thoxy.teluma.player.SubStyle
import com.thoxy.teluma.player.Sub

/**
 * Subtitles of ExoPlayer drawn over the picture: text cues in the system caption style, pictures (DVB, PGS) where
 * the stream puts them. mpv draws its own into the video ([com.thoxy.teluma.player.Engine.drawsSubtitles]).
 * [picture] gives the rectangle of the video on the screen.
 */
class SubtitleLayer(ctx: Context, private val picture: () -> Rect?) : View(ctx) {
    var cues: List<Sub> = emptyList()
        set(v) { if (field !== v) { field = v; invalidate() } }

    private var style = SubStyle.of(ctx)
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private val box = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bmp = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val r = Rect()
    private val rf = RectF()

    /** The caption style may have changed in the system settings. */
    fun refreshStyle() { style = SubStyle.of(context); invalidate() }

    // a change in Settings > Accessibility > Captions shows on the text on screen at once, with no new play
    private val captions = object : android.view.accessibility.CaptioningManager.CaptioningChangeListener() {
        override fun onEnabledChanged(enabled: Boolean) = refreshStyle()
        override fun onUserStyleChanged(userStyle: android.view.accessibility.CaptioningManager.CaptionStyle) = refreshStyle()
        override fun onFontScaleChanged(fontScale: Float) = refreshStyle()
    }
    private fun cm() = context.getSystemService(android.view.accessibility.CaptioningManager::class.java)

    override fun onAttachedToWindow() { super.onAttachedToWindow(); cm()?.addCaptioningChangeListener(captions); refreshStyle() }
    override fun onDetachedFromWindow() { cm()?.removeCaptioningChangeListener(captions); super.onDetachedFromWindow() }

    override fun onDraw(c: Canvas) {
        if (cues.isEmpty()) return
        val p = picture()?.takeIf { it.width() > 0 && it.height() > 0 } ?: Rect(0, 0, width, height)
        // the picture may be larger than the screen (zoom): the text stays on the screen
        r.set(maxOf(p.left, 0), maxOf(p.top, 0), minOf(p.right, width), minOf(p.bottom, height))
        for (cue in cues) if (cue.bitmap != null) drawBitmap(c, cue, p) else drawText(c, cue, r)
    }

    private fun anchored(v: Float, size: Float, anchor: Int) = when (anchor) { 1 -> v - size / 2; 2 -> v - size; else -> v }

    private fun drawBitmap(c: Canvas, cue: Sub, p: Rect) {
        val b = cue.bitmap ?: return
        val w = p.width().toFloat(); val h = p.height().toFloat()
        val bw = if (cue.size != Sub.UNSET) cue.size * w else b.width * w / 1280f
        val bh = if (cue.bitmapHeight != Sub.UNSET) cue.bitmapHeight * h else bw * b.height / b.width
        val x = p.left + anchored((if (cue.position != Sub.UNSET) cue.position else 0.5f) * w, bw, cue.positionAnchor)
        val y = p.top + anchored((if (cue.line != Sub.UNSET && !cue.lineIsNumber) cue.line else 0.9f) * h, bh, cue.lineAnchor)
        rf.set(x, y, x + bw, y + bh)
        c.drawBitmap(b, null, rf, bmp)
    }

    private fun drawText(c: Canvas, cue: Sub, area: Rect) {
        val s = cue.text ?: return
        val w = area.width().toFloat()
        // text keeps clear of the bottom edge (ExoPlayer's bottom padding), except a cue placed by its line number
        // (WebVTT's "last line"): ExoPlayer puts that one on the bottom edge of the picture, as the reference shows it
        val byLine = cue.line != Sub.UNSET && cue.lineIsNumber
        val area = Rect(area.left, area.top, area.right, area.bottom - if (byLine) 0 else (SubStyle.BOTTOM_PADDING * area.height()).toInt())
        val h = if (byLine) area.height().toFloat() else area.height().toFloat() / (1 - SubStyle.BOTTOM_PADDING)
        val size = SubStyle.TEXT_SIZE * style.fontScale * h
        text.textSize = size
        text.typeface = style.typeface
        text.color = style.foreground
        val pad = size * 0.25f
        val maxW = ((if (cue.size != Sub.UNSET) cue.size * w else w * 0.9f) - 2 * pad).toInt().coerceAtLeast(1)
        val align = cue.align ?: Layout.Alignment.ALIGN_CENTER
        val str = SpannableStringBuilder(s)
        val wide = StaticLayout.Builder.obtain(str, 0, str.length, text, maxW).setAlignment(align).setIncludePad(false).build()
        var lw = 0f
        for (i in 0 until wide.lineCount) lw = maxOf(lw, wide.getLineWidth(i))
        // laid out again as wide as its longest line: the box goes where the text is
        val layout = StaticLayout.Builder.obtain(str, 0, str.length, text, kotlin.math.ceil(lw).toInt().coerceIn(1, maxW)).setAlignment(align).setIncludePad(false).build()
        val bw = lw + 2 * pad; val bh = layout.height.toFloat()
        val cx = area.left + (if (cue.position != Sub.UNSET) cue.position else 0.5f) * w
        val left = when {
            cue.position == Sub.UNSET -> area.left + (w - bw) / 2
            else -> anchored(cx, bw, cue.positionAnchor)
        }.coerceIn(area.left.toFloat(), maxOf(area.left.toFloat(), area.right - bw))
        val lineH = layout.height.toFloat() / layout.lineCount.coerceAtLeast(1)
        val top = when {
            cue.line == Sub.UNSET -> area.bottom - bh
            cue.lineIsNumber -> if (cue.line >= 0) area.top + cue.line * lineH else area.bottom + (cue.line + 1) * lineH - bh
            else -> area.top + anchored(cue.line * h, bh, cue.lineAnchor)
        }.coerceIn(area.top.toFloat(), maxOf(area.top.toFloat(), area.bottom - bh))
        c.save()
        c.translate(left + pad, top)
        // the window behind the whole cue, then the box behind each line
        val window = cue.windowColor ?: style.window
        if (window ushr 24 != 0) { box.color = window; c.drawRect(-pad, 0f, lw + pad, bh, box) }
        if (style.background ushr 24 != 0) {
            box.color = style.background
            for (i in 0 until layout.lineCount) {
                val l = layout.getLineLeft(i); val rr = layout.getLineRight(i)
                if (rr > l) c.drawRect(l - pad, layout.getLineTop(i).toFloat(), rr + pad, layout.getLineBottom(i).toFloat(), box)
            }
        }
        when (style.edgeType) {
            SubStyle.EDGE_OUTLINE -> {
                text.style = Paint.Style.STROKE; text.strokeWidth = size / 12; text.strokeJoin = Paint.Join.ROUND; text.color = style.edgeColor
                layout.draw(c)
                text.style = Paint.Style.FILL; text.color = style.foreground
            }
            SubStyle.EDGE_DROP_SHADOW -> text.setShadowLayer(size / 12, size / 18, size / 18, style.edgeColor)
            SubStyle.EDGE_RAISED, SubStyle.EDGE_DEPRESSED -> {
                val o = if (style.edgeType == SubStyle.EDGE_RAISED) -size / 30 else size / 30
                text.setShadowLayer(size / 24, o, o, style.edgeColor)
            }
            else -> text.clearShadowLayer()
        }
        layout.draw(c)
        text.clearShadowLayer()
        c.restore()
    }
}
