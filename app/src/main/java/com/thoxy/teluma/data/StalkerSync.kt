package com.thoxy.teluma.data

/** Copies what a Stalker portal lists (channels, films, series, guide) into the database. */
internal object StalkerSync {

    fun live(s: Stalker, w: Db.Writer) {
        val genres = try { s.genres() } catch (_: java.io.IOException) { emptyMap() }
        var n = 0
        s.channels { c ->
            n++
            w.channel(c.num ?: n, c.name.trim(), c.logo, genres[c.genre] ?: "—", c.direct ?: Stalker.link("itv", "cmd" to c.cmd), c.xmltv,
                if (c.archiveDays > 0) "stalker" else null, c.archiveDays, null, c.id, "s:${c.id}", null)
        }
    }

    /**
     * Whether the video club may ask one more page after [sent] requests and [elapsedMs]: a club of 100 000 films is
     * thousands of pages asked back to back, which keeps every other update waiting and gets a box blocked by some portals.
     * Past the budget, what came is kept and the rest waits for the next update.
     */
    fun vodMore(sent: Int, elapsedMs: Long) = sent < VOD_REQUESTS && elapsedMs < VOD_MS

    fun vod(s: Stalker, w: Db.Writer, clock: () -> Long = System::currentTimeMillis) {
        val r0 = s.requests; val t0 = clock()
        val more = { vodMore(s.requests - r0, clock() - t0) }
        for ((id, title) in s.categories("vod")) if (more()) s.items("vod", id, more = more) { m ->
            val cmd = m.cmd ?: return@items
            if (m.episodes.isNotEmpty()) {
                // a series kept as one film with numbered episodes
                w.vod(Vod.SERIES, m.name.trim(), m.img, title, null, "v:${m.id}", Json.write(m.info + mapOf("cmd" to cmd, "eps" to m.episodes)).toString(), m.rating, m.year)
            } else w.vod(Vod.MOVIE, m.name.trim(), m.img, title, Stalker.link("vod", "cmd" to cmd), m.id, details(m), m.rating, m.year)
        }
        // older portals have no "series" section: their answer is then not a list and is skipped
        val cats = if (!more()) emptyList() else try { s.categories("series") } catch (_: java.io.IOException) { emptyList() }
        for ((id, title) in cats) if (more()) s.items("series", id, more = more) { m ->
            w.vod(Vod.SERIES, m.name.trim(), m.img, title, null, "s:${m.id}", details(m), m.rating, m.year)
        }
    }

    private fun details(m: Stalker.Item): String? = if (m.info.isEmpty()) null else Json.write(m.info).toString()

    /**
     * The portal's guide for the channels the XMLTV sources ([xs]) did not serve: what is coming for all of them,
     * and the past days of the channels with an archive, within a budget of requests (one table page holds few programmes).
     */
    fun epg(s: Stalker, chans: List<Channel>, xs: Xmltv.State, w: Xmltv.Sink, from: Long, to: Long, now: Long, keepDesc: Boolean): Int {
        val keys = HashMap<String, String>()        // portal channel id -> guide key
        val archive = ArrayList<Channel>()
        val used = HashSet<String>()
        for (c in chans) {
            val sid = c.sid ?: continue
            if (c.epg.isNotEmpty() && c.epg in xs.filled) continue
            var key = c.epg
            if (key.isEmpty() || !used.add(key)) { key = "s:$sid"; used += key }
            if (key != c.epg) { c.epg = key; xs.updates[c.key] = key }
            keys[sid] = key
            if (c.catchupDays > 0) archive += c
        }
        if (keys.isEmpty()) return 0
        // programmes already written: two requests can overlap (the archive's days), and an answer cut short and asked
        // again (a broken transfer) gives its first programmes a second time
        // (one array of longs, guide key and start mixed: a set per channel boxed every programme)
        val starts = Xmltv.LongSet()
        var count = 0
        fun add(key: String, p: Stalker.Prog) {
            if (p.stop < from || p.start > to) return
            if (!starts.add(key.hashCode().toLong() * 1_000_003L + p.start)) return
            w.add(key, p.start, p.stop, p.title.trim(), if (keepDesc) p.desc?.trim()?.ifEmpty { null } else null)
            count++
        }
        val hours = ((to - now) / 3_600_000L).toInt().coerceIn(1, 168)
        var failure: java.io.IOException? = null
        try { s.epgAll(hours) { ch, p -> keys[ch]?.let { add(it, p) } } } catch (e: java.io.IOException) { failure = e }
        if (count == 0) {
            // no guide in one answer on this portal: now and next, channel by channel, for the first ones
            for ((sid, key) in keys.entries.take(SHORT_EPG_CHANNELS)) try { s.epgShort(sid) { add(key, it) } } catch (e: java.io.IOException) { failure = e; break }
        }
        var budget = ARCHIVE_REQUESTS
        val days = ((now - from) / 86_400_000L).toInt().coerceIn(0, 14)
        day@ for (d in 0..days) for (c in archive) {
            if (d > c.catchupDays) continue
            if (budget <= 0) break@day
            try { budget -= s.epgDay(c.sid!!, now - d * 86_400_000L, more = { true }) { p -> if (p.start < now) add(c.epg, p) } }
            catch (_: java.io.IOException) { break@day }
        }
        if (count == 0 && failure != null) throw failure
        return count
    }

    private const val SHORT_EPG_CHANNELS = 150
    private const val ARCHIVE_REQUESTS = 600
    /** pages of the video club per update (about 56 000 titles at 14 a page), and the time it may take */
    const val VOD_REQUESTS = 4000
    const val VOD_MS = 10 * 60_000L
}
