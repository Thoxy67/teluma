package com.thoxy.teluma.data

/**
 * Where a failing live channel can be found otherwise (Teluma addition): the same Xtream stream in its other format
 * (.ts <-> .m3u8), and the same channel in another playlist. Pure functions; Playback decides when to use them.
 */
object LiveFallback {
    private val XTREAM_LIVE = Regex("^(.*/live/[^/]+/[^/]+/[^/?#.]+)\\.(ts|m3u8)((?:[?#].*)?)$", RegexOption.IGNORE_CASE)

    /** "ts" or "m3u8" for an Xtream live address (/live/user/pass/id.ext), else null. */
    fun xtreamFormat(url: String): String? = XTREAM_LIVE.matchEntire(url)?.groupValues?.get(2)?.lowercase()

    /**
     * The same Xtream live stream in the other format, or null: not an Xtream live address, or the account does not
     * allow the other format ([allowed] = user_info.allowed_output_formats; empty = not given, both are tried).
     */
    fun otherFormat(url: String, allowed: Collection<String> = emptyList()): String? {
        val m = XTREAM_LIVE.matchEntire(url) ?: return null
        val other = if (m.groupValues[2].equals("ts", true)) "m3u8" else "ts"
        if (allowed.isNotEmpty() && allowed.none { it.trim().equals(other, true) || other == "m3u8" && it.trim().equals("hls", true) }) return null
        return m.groupValues[1] + "." + other + m.groupValues[3]
    }

    /** [url] in format [fmt] ("ts" / "m3u8") when it is an Xtream live address, else unchanged. */
    fun withFormat(url: String, fmt: String): String {
        val m = XTREAM_LIVE.matchEntire(url) ?: return url
        return m.groupValues[1] + "." + fmt + m.groupValues[3]
    }

    /**
     * The same channel in another playlist: same guide id first (tvg-id or the guide channel it was matched to), else
     * the same name once cleaned (NameClean.matchKey: "FR| TF1 FHD" = "TF1 HD"). [others] in order of preference;
     * channels of [c]'s own playlist and the same address are left out.
     */
    fun sameChannel(c: Channel, others: List<Channel>): Channel? {
        val cand = others.filter { it.pl != c.pl && it.url != c.url }
        if (cand.isEmpty()) return null
        val id = c.epg.trim().lowercase()
        if (id.isNotEmpty()) cand.firstOrNull { it.epg.trim().lowercase() == id }?.let { return it }
        val key = NameClean.matchKey(c.origName)
        // a name of one or two letters / digits says too little to call it the same channel
        if (key.length < 2) return null
        return cand.firstOrNull { NameClean.matchKey(it.origName) == key }
    }

    /**
     * Every other source of [c] among [all], for the viewer to pick by hand: the same guide id or the same cleaned name,
     * in the other playlists and in its own (another quality); one per address, [limit] at most.
     */
    fun sources(c: Channel, all: List<Channel>, limit: Int = 40): List<Channel> {
        val id = c.epg.trim().lowercase()
        val key = NameClean.matchKey(c.origName)
        val seen = hashSetOf(c.url)
        return all.asSequence().filter { !(it.pl == c.pl && it.key == c.key) && it.url !in seen }
            .filter { id.isNotEmpty() && it.epg.trim().lowercase() == id || key.length >= 2 && NameClean.matchKey(it.origName) == key }
            .filter { seen.add(it.url) }.take(limit).toList()
    }
}
