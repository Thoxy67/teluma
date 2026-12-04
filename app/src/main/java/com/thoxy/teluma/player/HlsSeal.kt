package com.thoxy.teluma.player

/**
 * Catch-up served as a live HLS playlist: archives that give the programme's segments without #EXT-X-ENDLIST make
 * the player take it for a live stream (no duration, no end, so the next programme never follows, and the live edge
 * rules move the position). The archive is a finished recording: the end mark is added when it is missing.
 */
object HlsSeal {
    private const val END = "#EXT-X-ENDLIST"
    /** a catch-up playlist is small: past this, it is given as it is */
    const val MAX_BYTES = 8 shl 20

    /** [body] with the end mark added when it is an HLS media playlist without one; anything else as it is. */
    fun seal(body: ByteArray): ByteArray {
        val text = String(body, Charsets.UTF_8)
        val head = text.trimStart('\uFEFF', ' ', '\r', '\n', '\t')
        if (!head.startsWith("#EXTM3U")) return body
        // a master playlist names other playlists (each sealed when it loads); an event or live one gets the mark
        if ("#EXT-X-STREAM-INF" in text || "#EXTINF" !in text || END in text) return body
        val sep = if (text.endsWith("\n")) "" else "\n"
        return (text + sep + END + "\n").toByteArray(Charsets.UTF_8)
    }
}
