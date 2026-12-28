package com.thoxy.teluma.data

/**
 * An update of a portal's video club that stopped at its budget: [next] the category the next one starts with, [cats]
 * the categories the portal has by kind (null: it did not say), [read] those read to their end. The others keep the
 * rows they had, beside what came of the one cut.
 */
class PartialVod(val next: String, val cats: Map<Int, Set<String>?>, val read: Map<Int, Set<String>>)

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
     * Past the budget, what came is kept and the rest waits for the next update, which starts where this one stopped.
     */
    fun vodMore(sent: Int, elapsedMs: Long) = sent < VOD_REQUESTS && elapsedMs < VOD_MS

    /** Films then series, the category [from] first (all of them come round); null when everything was read. */
    fun vod(s: Stalker, w: Db.Writer, from: String = "", clock: () -> Long = System::currentTimeMillis): PartialVod? =
        vod(s, from, clock) { kind, name, img, grp, url, sid, ext, rating, year, genre -> w.vod(kind, name, img, grp, url, sid, ext, rating, year, genre = genre) }

    internal fun interface VodSink { fun add(kind: Int, name: String, img: String?, grp: String, url: String?, sid: String, ext: String?, rating: String?, year: String?, genre: String?) }

    internal fun vod(s: Stalker, from: String, clock: () -> Long, w: VodSink): PartialVod? {
        val r0 = s.requests; val t0 = clock()
        val more = { vodMore(s.requests - r0, clock() - t0) }
        // older portals have no "series" section: their answer is then not a list and is skipped
        val series = try { s.categories("series") } catch (_: java.io.IOException) { null }
        // (section, id, title), turned so that the category the last update stopped at comes first
        val all = (s.categories("vod").map { Triple("vod", it.first, it.second) } + series.orEmpty().map { Triple("series", it.first, it.second) })
            .let { l -> val i = l.indexOfFirst { "${it.first}:${it.second}" == from }; if (i > 0) l.drop(i) + l.take(i) else l }
        var done = 0
        for ((section, id, title) in all) {
            if (!more()) break
            s.items(section, id, more = more) { m ->
                val cmd = m.cmd
                if (section == "series") w.add(Vod.SERIES, m.name.trim(), m.img, title, null, "s:${m.id}", details(m), m.rating, m.year, m.info["genre"])
                else if (cmd == null) return@items
                // a series kept as one film with numbered episodes
                else if (m.episodes.isNotEmpty()) w.add(Vod.SERIES, m.name.trim(), m.img, title, null, "v:${m.id}", Json.write(m.info + mapOf("cmd" to cmd, "eps" to m.episodes)).toString(), m.rating, m.year, m.info["genre"])
                else w.add(Vod.MOVIE, m.name.trim(), m.img, title, Stalker.link("vod", "cmd" to cmd), m.id, details(m), m.rating, m.year, m.info["genre"])
            }
            // stopped inside this category; one that fills a whole budget by itself is not waited for again
            if (!more() && done > 0) break
            done++
        }
        if (done >= all.size) return null
        // both sections may give series, and may use the same titles: a title is read when all its categories are
        fun titles(kind: Int, l: List<Triple<String, String, String>>) = l.filter { kind == Vod.SERIES || it.first == "vod" }.map { it.third }.toSet()
        val left = all.drop(done)
        val kinds = listOf(Vod.MOVIE, Vod.SERIES)
        return PartialVod(left[0].let { "${it.first}:${it.second}" }, kinds.associateWith { k -> titles(k, all).takeIf { k == Vod.MOVIE || series != null } },
            kinds.associateWith { k -> titles(k, all) - titles(k, left) })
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
