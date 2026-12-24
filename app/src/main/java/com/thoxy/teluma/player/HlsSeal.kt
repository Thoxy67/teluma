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

    /** bytes looked at before anything else is read: enough for a BOM, some blank space and #EXTM3U */
    private const val PEEK = 16

    /**
     * [input] sealed ([seal]) when it is a playlist. Anything else (a .ts file tried as HLS) is handed back after
     * [PEEK] bytes, not after 8 MiB pulled from the provider; a playlist too big to be one is handed back whole.
     */
    fun wrap(input: java.io.InputStream): java.io.InputStream {
        val p = java.io.PushbackInputStream(input, PEEK)
        val head = ByteArray(PEEK)
        var n = 0
        while (n < PEEK) { val k = p.read(head, n, PEEK - n); if (k < 0) break; n += k }
        if (n > 0) p.unread(head, 0, n)
        if (!String(head, 0, n, Charsets.UTF_8).trimStart('\uFEFF', ' ', '\r', '\n', '\t').startsWith("#EXTM3U")) return p
        val buf = ByteArray(64 * 1024)
        val b = java.io.BufferedInputStream(p, 64 * 1024)
        // the mark has to outlive everything read before giving up: up to one buffer past the limit
        b.mark(MAX_BYTES + buf.size + 1)
        val out = java.io.ByteArrayOutputStream()
        while (true) {
            val k = b.read(buf); if (k < 0) break
            out.write(buf, 0, k)
            if (out.size() > MAX_BYTES) { b.reset(); return b }
        }
        b.close()
        return java.io.ByteArrayInputStream(seal(out.toByteArray()))
    }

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
