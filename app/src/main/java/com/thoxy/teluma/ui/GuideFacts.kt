package com.thoxy.teluma.ui

import java.text.Normalizer

/** The short facts beside the times of the TV guide's focused programme (a game's score, its sport, the channel's quality). */
object GuideFacts {
    private val WORD = Regex("[\\p{L}\\p{N}]+")

    /** The quality a channel's name announces ("beIN SPORTS 1 FHD", "TF1 ᴴᴰ", "Canal+ UHD"), the best one named; null when it says none. */
    fun quality(name: String): String? {
        var best = 0
        // the small capitals and raised letters of some lists read as plain ones
        for (m in WORD.findAll(Normalizer.normalize(name, Normalizer.Form.NFKC).uppercase(java.util.Locale.ROOT))) {
            val q = when (m.value) {
                "8K", "4320P" -> 5
                "4K", "UHD", "2160P" -> 4
                "FHD", "FULLHD", "1080P", "1080I", "1080" -> 3
                "HD", "720P", "720" -> 2
                "SD", "576P", "480P" -> 1
                else -> 0
            }
            if (q > best) best = q
        }
        return LABELS[best]
    }

    private val LABELS = arrayOf(null, "SD", "HD", "FHD", "4K", "8K")

    /**
     * How many of the chips [widths] (most useful first), [gap] apart, fit in [room]: the first ones, whole. A chip
     * too wide stops the row, so that what is shown never depends on a less useful one being short.
     */
    fun fit(widths: List<Float>, gap: Float, room: Float): Int {
        var x = 0f
        for ((i, w) in widths.withIndex()) {
            if (x + w > room) return i
            x += w + gap
        }
        return widths.size
    }
}
