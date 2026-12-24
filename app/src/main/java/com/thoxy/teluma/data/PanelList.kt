package com.thoxy.teluma.data

/**
 * An M3U list of an Xtream account, put together from what the panel's player_api lists while its get.php does not
 * answer (some panels switch it off, or time out over it): the same channels and films under the same keys and
 * addresses, so that nothing kept of them (favourites, options, resume points) changes when the list comes back. Pure.
 */
internal object PanelList {
    /** One channel as the M3U list would give it; [known]: the one stored, whose options and archive stay. */
    class Row(val live: Xtream.LiveRow, val key: String, val url: String, val known: Channel?)

    /**
     * [rows], the panel's channels in its order, each found in the stored list ([known]) by its stream number. A new
     * one gets the key [M3u] would give its name, and an address written as the others are ([address] when none is).
     */
    fun channels(rows: List<Xtream.LiveRow>, known: List<Channel>, address: (String) -> String): List<Row> {
        val byNumber = HashMap<String, Channel>()
        for (c in known) Refile.liveNumber(c.url)?.let { byNumber.putIfAbsent(it, c) }
        val sample = known.firstOrNull { Refile.liveNumber(it.url) != null }?.url
        // the keys of the channels still there first: a new one of the same name must not take theirs
        val keys = HashSet<String>()
        for (r in rows) byNumber[r.sid]?.let { keys += it.key }
        val given = HashSet<String>()
        return rows.map { r ->
            // sent twice (once for each category): the second is another entry of the list
            val k = byNumber[r.sid]?.takeIf { given.add(it.key) }
            if (k != null) return@map Row(r, k.key, k.url, k)
            var key = "m:${r.name}"
            var n = 1
            while (!keys.add(key)) key = "m:${r.name}#${++n}"
            Row(r, key, sample?.let { like(it, Refile.liveNumber(it)!!, r.sid) } ?: address(r.sid), null)
        }
    }

    /** The address of film [sid] written as [sample], a stored one of the same list, with its own container [ext]; null without a sample. */
    fun film(sample: String?, sid: String, ext: String?): String? {
        val n = sample?.let { Refile.filmNumber(it) } ?: return null
        val e = ext?.ifBlank { null } ?: "mp4"
        return sample.substring(0, sample.lastIndexOf("/$n") + 1) + sid + "." + e
    }

    /** [url], the address of stream [number], for stream [other]. */
    private fun like(url: String, number: String, other: String): String {
        val at = url.lastIndexOf("/$number") + 1
        return url.substring(0, at) + other + url.substring(at + number.length)
    }
}
