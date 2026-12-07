package com.thoxy.teluma.ui

import android.graphics.Canvas
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextPaint
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Group
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.util.dpf
import com.thoxy.teluma.util.drawIcon
import com.thoxy.teluma.util.textAt

/**
 * Rows of the lists of groups (TV guide, channel list of the player, movies and series) when several playlists are
 * on, as the reference draws them: the heading of each playlist (and of "All playlists") in medium type 12 dp from
 * the pill, with a chevron at the right (up while open, down once folded); its groups 12 dp further right.
 */
class GroupRowPainter(act: MainActivity, private val white: Int, private val black: Int, private val grey: Int) {
    companion object { private const val CHEVRON_FOCUSED = 0xFF595A5A.toInt() }
    private val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val tH = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply { textSize = dpf(16f); color = white; typeface = medium }
    private val tHF = TextPaint(tH).apply { color = black }
    private val chevron = act.getDrawable(R.drawable.ic_expand_more)

    /** a name too long ends with two dots, as the reference cuts it */
    fun cut(text: String, p: TextPaint, maxW: Float): String {
        if (p.measureText(text) <= maxW) return text
        val n = p.breakText(text, true, (maxW - p.measureText("..")).coerceAtLeast(0f), null)
        return text.substring(0, n).trimEnd() + ".."
    }

    /** heading rows are 40 dp high, groups 38.5 dp */
    fun height(g: Group, rowH: Int) = if (g.isHeader) dpf(40f).toInt() else rowH

    /** Left of a group name while headings are shown (they are indented under their heading). */
    fun indent(g: Group) = if (Repo.multi && !g.isHeader) dpf(12f) else 0f

    private val tCount = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply { textSize = dpf(14f) * com.thoxy.teluma.util.textScale; color = grey }
    private val tCountF = TextPaint(tCount)

    /**
     * The number of channels of group [g] at the right of its row (Settings: "group_counts", on by default; the touch
     * interface's list of groups shows it the same way): how big a group is, and an empty one, seen before opening it.
     * Returns the width it takes, to keep clear of the name (0 when nothing is drawn).
     */
    fun drawCount(c: Canvas, g: Group, r: RectF, f: Boolean): Float {
        if (g.isHeader || !com.thoxy.teluma.App.prefs.groupCounts) return 0f
        val t = g.channels.size.toString()
        // the selection colour can change in the settings: the focused shade is read each time
        val p = if (f) tCountF.apply { color = com.thoxy.teluma.util.T.onPill2(0xFF4A5260.toInt()) } else tCount
        val w = p.measureText(t)
        c.textAt(t, r.right - dpf(12f) - w, r.centerY(), p, w + 1f)
        return w + dpf(12f)
    }

    /** Draws a heading row; false for an ordinary group (the caller draws it, shifted by [indent]). */
    fun drawHeader(c: Canvas, g: Group, r: RectF, f: Boolean, folded: Boolean = Repo.isFolded(g)): Boolean {
        if (!g.isHeader) return false
        // text and chevron sit 1 dp above the middle; the focused chevron stays grey
        c.textAt(cut(g.name, tH, r.width() - dpf(60f)), r.left + dpf(12f), r.centerY() - dpf(1f), if (f) tHF else tH, r.width() - dpf(48f))
        val s = dpf(24f); val x = r.right - dpf(6f) - s; val y = r.centerY() - dpf(1f) - s / 2
        val tint = if (f) CHEVRON_FOCUSED else grey
        if (folded) c.drawIcon(chevron, x, y, s, tint)
        else { c.save(); c.rotate(180f, x + s / 2, y + s / 2); c.drawIcon(chevron, x, y, s, tint); c.restore() }
        return true
    }
}
