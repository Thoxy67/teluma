package com.thoxy.teluma.player

import android.content.Context
import android.graphics.Typeface
import android.view.accessibility.CaptioningManager

/**
 * The look of text subtitles: the system caption style (Settings > Accessibility > Captions) when it is switched on,
 * white on black boxes otherwise — what ExoPlayer's subtitle view does, for both engines.
 */
class SubStyle(
    val foreground: Int, val background: Int, val window: Int, val edgeType: Int, val edgeColor: Int,
    val typeface: Typeface?, val fontScale: Float,
) {
    companion object {
        const val EDGE_NONE = 0
        const val EDGE_OUTLINE = 1
        const val EDGE_DROP_SHADOW = 2
        const val EDGE_RAISED = 3
        const val EDGE_DEPRESSED = 4

        /** text height as a fraction of the video height, and the gap under the last line (ExoPlayer's values) */
        const val TEXT_SIZE = 0.0533f
        const val BOTTOM_PADDING = 0.08f

        private val DEFAULT = SubStyle(0xFFFFFFFF.toInt(), 0xFF000000.toInt(), 0, EDGE_NONE, 0xFFFFFFFF.toInt(), null, 1f)

        fun of(ctx: Context): SubStyle {
            val cm = ctx.getSystemService(CaptioningManager::class.java) ?: return DEFAULT
            if (!cm.isEnabled) return DEFAULT
            val s = cm.userStyle
            return SubStyle(
                if (s.hasForegroundColor()) s.foregroundColor else DEFAULT.foreground,
                if (s.hasBackgroundColor()) s.backgroundColor else DEFAULT.background,
                if (s.hasWindowColor()) s.windowColor else DEFAULT.window,
                if (s.hasEdgeType()) s.edgeType else DEFAULT.edgeType,
                if (s.hasEdgeColor()) s.edgeColor else DEFAULT.edgeColor,
                s.typeface, cm.fontScale,
            )
        }

        private fun color(c: Int) = "#%08X".format(c)

        /** The same style for mpv's own subtitle renderer (sizes are for a picture scaled to 720 lines). */
        fun mpvOptions(ctx: Context): Map<String, String> {
            val s = of(ctx)
            val box = (s.background ushr 24) > 0
            return mapOf(
                "sub-font-size" to "%.0f".format(java.util.Locale.US, TEXT_SIZE * 720 * s.fontScale),
                "sub-margin-y" to "%.0f".format(java.util.Locale.US, BOTTOM_PADDING * 720),
                "sub-color" to color(s.foreground),
                "sub-back-color" to color(s.background),
                "sub-border-style" to if (box) "background-box" else "outline-and-shadow",
                "sub-outline-color" to color(if (box) s.background else s.edgeColor),
                "sub-outline-size" to if (box) "2" else if (s.edgeType == EDGE_OUTLINE) "2.5" else "0",
                "sub-shadow-offset" to if (s.edgeType == EDGE_DROP_SHADOW) "2" else "0",
                "sub-shadow-color" to color(s.edgeColor),
                "sub-bold" to if (s.typeface?.isBold == true) "yes" else "no",
            )
        }
    }
}
