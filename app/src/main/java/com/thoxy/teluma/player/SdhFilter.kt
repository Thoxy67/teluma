package com.thoxy.teluma.player

import android.text.SpannableStringBuilder

/**
 * Settings > Playback > hide what is written for the hard of hearing: "[door slams]", "(sighs)", "♪ music ♪" and the
 * name of who speaks ("JOHN:") leave the text subtitles; the words said stay, with their styling.
 */
object SdhFilter {
    private val SOUNDS = Regex("\\[[^\\]\\n]*]|\\([^)\\n]*\\)|[♪♫]+[^♪♫\\n]*[♪♫]+|[♪♫]|(?m:^\\s*#[^#\\n]+#\\s*$)")
    /** at the start of a line, in capitals only: "Note: ..." is said */
    private val SPEAKER = Regex("(?m)^(\\s*[-–—]?\\s*)([\\p{Lu}][\\p{Lu}\\d .'’&-]{1,30}:)\\s*")
    private val BLANK = Regex("(?m)^[\\s\\-–—:]*$\\n?")

    /** The parts of [t] to take out, first to last. */
    internal fun cuts(t: String): List<IntRange> {
        val gone = BooleanArray(t.length)
        for (m in SOUNDS.findAll(t)) for (i in m.range) gone[i] = true
        for (m in SPEAKER.findAll(t)) { val g = m.groups[2]!!.range; for (i in g.first..m.range.last) gone[i] = true }
        val out = ArrayList<IntRange>()
        var i = 0
        while (i < t.length) { if (!gone[i]) { i++; continue }; val s = i; while (i < t.length && gone[i]) i++; out += s until i }
        return out
    }

    /** null: nothing is left to show */
    fun strip(text: CharSequence): CharSequence? {
        val c = cuts(text.toString())
        if (c.isEmpty()) return text
        val b = SpannableStringBuilder(text)
        for (r in c.asReversed()) b.delete(r.first, r.last + 1)
        for (m in BLANK.findAll(b.toString()).toList().asReversed()) if (!m.range.isEmpty()) b.delete(m.range.first, m.range.last + 1)
        while (b.isNotEmpty() && b.last().isWhitespace()) b.delete(b.length - 1, b.length)
        while (b.isNotEmpty() && b.first().isWhitespace()) b.delete(0, 1)
        return b.takeIf { it.isNotEmpty() }
    }

    fun apply(cues: List<Sub>): List<Sub> = cues.mapNotNull { s ->
        val t = s.text ?: return@mapNotNull s
        val left = strip(t) ?: return@mapNotNull null
        if (left === t) s else Sub(left, s.bitmap, s.line, s.lineIsNumber, s.lineAnchor, s.position, s.positionAnchor, s.size, s.bitmapHeight, s.align, s.windowColor)
    }

    var on: Boolean
        get() = com.thoxy.teluma.App.prefs.b("sub_no_sdh", false)
        set(v) = com.thoxy.teluma.App.prefs.setB("sub_no_sdh", v)
}
