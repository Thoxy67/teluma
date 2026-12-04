package com.thoxy.teluma.data

/**
 * A part of an episode a viewer may want to skip (Teluma addition): its intro, credits, recap, preview or an ad, in
 * ms of the file. From the Jellyfin server (MediaSegments, the Intro Skipper plugin, chapters) or the viewer's own
 * intro mark of the series.
 */
class MediaSegment(val type: Int, val startMs: Long, val endMs: Long) {
    /** A "Skip" button is offered at [pos]: inside the segment, not in its last second (skipping would gain nothing). */
    fun offers(pos: Long) = endMs - startMs >= MIN_MS && pos >= startMs && pos < endMs - 1_000

    override fun equals(other: Any?) = other is MediaSegment && other.type == type && other.startMs == startMs && other.endMs == endMs
    override fun hashCode() = (type * 31 + startMs * 17 + endMs).toInt()
    override fun toString() = "MediaSegment($type, $startMs, $endMs)"

    companion object {
        const val INTRO = 0
        /** credits / outro */
        const val CREDITS = 1
        const val RECAP = 2
        const val PREVIEW = 3
        const val COMMERCIAL = 4
        /** a shorter segment is offered no button */
        const val MIN_MS = 2_000L

        /** Jellyfin's MediaSegmentType names and the Intro Skipper plugin's AnalysisMode names. */
        fun typeOf(name: String?): Int? = when (name?.lowercase()) {
            "intro", "introduction" -> INTRO
            "outro", "credits" -> CREDITS
            "recap" -> RECAP
            "preview" -> PREVIEW
            "commercial" -> COMMERCIAL
            else -> null
        }
    }
}
