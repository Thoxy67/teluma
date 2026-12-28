package com.thoxy.teluma.ui

import android.content.Context
import com.thoxy.teluma.R
import com.thoxy.teluma.player.Engine
import com.thoxy.teluma.player.Languages
import com.thoxy.teluma.player.Track
import java.util.Locale

/**
 * Names of the tracks in the player cards and the menu bar, built like the reference does (it uses ExoPlayer's track
 * name rules): language, kind of track, sound layout, bitrate; a number when a subtitle track has no name at all.
 */
class TrackLabels(private val w: Words, private val locale: Locale = Locale.getDefault()) {

    /** The texts of the names (strings.xml), apart for the unit tests. */
    interface Words {
        val mono: String
        val stereo: String
        val surround: String
        val surround51: String
        val surround71: String
        val alternate: String
        val supplementary: String
        val commentary: String
        val cc: String
        /** "%1$s, %2$s" */
        fun join(a: String, b: String): String
        /** "%1$.2f Mbps" */
        fun mbps(v: Float): String
        /** "%1$d × %2$d" */
        fun size(w: Int, h: Int): String
        /** subtitle track without any name: "Closed captions 1" */
        fun numbered(n: Int): String
        val unknown: String
    }

    private fun join(parts: List<String>) = parts.filter { it.isNotEmpty() }.reduceOrNull { a, b -> w.join(a, b) } ?: ""

    private fun language(t: Track): String = Languages.displayName(t.language, locale) ?: ""

    private fun roles(t: Track): String = join(listOfNotNull(
        if (t.has(Track.ALTERNATE)) w.alternate else null,
        if (t.has(Track.SUPPLEMENTARY)) w.supplementary else null,
        if (t.has(Track.COMMENTARY)) w.commentary else null,
        if (t.has(Track.SDH) && t.codec != "cea608" && t.codec != "cea708") w.cc else null,
    ))

    // (teletext says so, with its page: often the same subtitles are there twice)
    private fun languageOrTitle(t: Track): String = join(listOf(language(t), roles(t), if (t.codec == "teletext") t.title.orEmpty() else "")).ifEmpty { t.title?.trim().orEmpty() }

    private fun channels(t: Track): String = when (t.channels) {
        0 -> ""
        1 -> w.mono
        2 -> w.stereo
        6, 7 -> w.surround51
        8 -> w.surround71
        else -> w.surround
    }

    private fun bitrate(t: Track): String = if (t.bitrate > 0) w.mbps(t.bitrate / 1_000_000f) else ""

    /** [index] = place of the track in its list (subtitles without a name are numbered from 1). */
    fun label(t: Track, index: Int): String = when (t.type) {
        Engine.TRACK_VIDEO -> join(listOf(roles(t), if (t.width > 0 && t.height > 0) w.size(t.width, t.height) else "", bitrate(t)))
        Engine.TRACK_AUDIO -> join(listOf(languageOrTitle(t), channels(t), bitrate(t)))
        else -> languageOrTitle(t)
    }.ifEmpty { if (t.type == Engine.TRACK_TEXT) w.numbered(index + 1) else w.unknown }

    /** Under the buttons of the menu bar: for the sound, the language on its own line and the rest under it. */
    fun menuLabel(t: Track, index: Int): String =
        // the picture button: its size and bitrate when the stream gives one ("1280 × 720, 2,50 Mbit/s"), as the reference
        if (t.type == Engine.TRACK_VIDEO && t.width > 0 && t.height > 0) join(listOf(w.size(t.width, t.height), bitrate(t)))
        else if (t.type != Engine.TRACK_AUDIO) label(t, index)
        // the sound: the reference puts every comma-separated part on its own line (a decimal comma too: "Mono" / "0" /
        // "07 Mbit/s", of which its two lines show "Mono" / "0…")
        else join(listOf(languageOrTitle(t), channels(t), bitrate(t))).split(',').map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n").ifEmpty { w.unknown }

    companion object {
        fun of(ctx: Context) = TrackLabels(object : Words {
            override val mono = ctx.getString(R.string.tk_mono)
            override val stereo = ctx.getString(R.string.tk_stereo)
            override val surround = ctx.getString(R.string.tk_surround)
            override val surround51 = ctx.getString(R.string.tk_surround_51)
            override val surround71 = ctx.getString(R.string.tk_surround_71)
            override val alternate = ctx.getString(R.string.tk_alternate)
            override val supplementary = ctx.getString(R.string.tk_supplementary)
            override val commentary = ctx.getString(R.string.tk_commentary)
            override val cc = ctx.getString(R.string.tk_cc)
            override fun join(a: String, b: String) = ctx.getString(R.string.tk_join, a, b)
            // the unit stays with its number (no-break space), so a label wraps before the bitrate as on the reference
            override fun mbps(v: Float) = ctx.getString(R.string.tk_mbps, v).replaceFirst(' ', '\u00A0')
            override fun size(w: Int, h: Int) = ctx.getString(R.string.tk_size, w, h)
            override fun numbered(n: Int) = ctx.getString(R.string.p_cc) + " " + n
            override val unknown = ctx.getString(R.string.tk_unknown)
        }, ctx.resources.configuration.locales[0])
    }
}
