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
        if (id.isNotEmpty()) sameId(c, id, others).firstOrNull { it.pl != c.pl && it.url != c.url }?.let { return it }
        val key = NameClean.matchKey(c.origName)
        // a name of one or two letters / digits says too little to call it the same channel
        if (key.length < 2) return null
        return cand.firstOrNull { NameClean.matchKey(it.origName) == key }
    }

    /**
     * Those of [all] that have the guide id [id] of [c] and may be the same channel. Panels put one id on channels that
     * have nothing to do with each other ("epg-generic.fr" on a hundred of them, the id of beIN 6 on beIN 8): an id that
     * one playlist gives to names without a word in common says nothing (two playlists may well name one channel
     * differently), and another number in the name is another channel.
     */
    private fun sameId(c: Channel, id: String, all: List<Channel>): List<Channel> {
        val l = all.filter { it.epg.trim().lowercase() == id }
        if (l.isEmpty()) return l
        val catchAll = (l + c).groupBy { it.pl }.values.any { of ->
            val names = of.map { it.origName }.distinct().map(::words).distinct()
            val first = names.maxBy { it.size }
            names.any { n -> n.none { it in first } }
        }
        if (catchAll) { val key = NameClean.matchKey(c.origName); return l.filter { NameClean.matchKey(it.origName) == key } }
        val n = number(c.origName)
        return l.filter { val o = number(it.origName); n.isEmpty() || o.isEmpty() || n == o }
    }

    /** the words of a channel's name that tell it: "TV" and "Channel" do not */
    private fun words(name: String): Set<String> = SportDetect.fold(NameClean.clean(name)).split(SPLIT).filterTo(HashSet()) { it.length > 1 && it !in COMMON }.ifEmpty { setOf(NameClean.matchKey(name)) }
    private fun number(name: String): List<String> = NUMBER.findAll(BRACKETS.replace(NameClean.clean(name), " ")).map { it.value.trimStart('0') }.toList()
    private val SPLIT = Regex("[^\\p{L}\\d]+")
    private val NUMBER = Regex("\\d+")
    private val BRACKETS = Regex("\\([^)]*\\)|\\[[^\\]]*\\]")
    private val COMMON = setOf("tv", "channel", "chaine", "canal", "live", "the", "la", "le")

    /**
     * Every other source of [c] among [all], for the viewer to pick by hand: the same guide id or the same cleaned name,
     * in the other playlists and in its own (another quality); one per address, [limit] at most.
     */
    fun sources(c: Channel, all: List<Channel>, limit: Int = 40): List<Channel> {
        val id = c.epg.trim().lowercase()
        val key = NameClean.matchKey(c.origName)
        val byId = if (id.isEmpty()) emptySet() else sameId(c, id, all).toHashSet()
        val seen = hashSetOf(c.url)
        return all.asSequence().filter { !(it.pl == c.pl && it.key == c.key) && it.url !in seen }
            .filter { it in byId || key.length >= 2 && NameClean.matchKey(it.origName) == key }
            .filter { seen.add(it.url) }.take(limit).toList()
    }
}
