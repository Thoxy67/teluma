package com.thoxy.teluma.data

import com.thoxy.teluma.App

/**
 * In-memory EPG of the channels on screen, loaded from SQLite in batches.
 *
 * [of] gives a channel's programmes around a moment (now, or the time the guide shows): about a day of them, read
 * again when the moment moves near the edge, not the two weeks the database may hold. That is what lists and the
 * guide grid draw for hundreds of channels. [full] gives every programme of one channel (its programme list, the
 * description pages), for the few channels that need them.
 */
object Epg {
    /** programmes of a channel between [from] and [to] (those that overlap it) */
    private class Win(val from: Long, val to: Long, val list: List<Program>)

    private val cache = object : LinkedHashMap<String, Win>(512, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Win>?) = size > MAX_CHANNELS
    }
    // whole guides of a channel: a programme list or the description pages show one or two at a time
    private val whole = object : LinkedHashMap<String, Win>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Win>?) = size > MAX_WHOLE
    }
    private const val MAX_CHANNELS = 400
    private const val MAX_WHOLE = 8
    private const val H = 3_600_000L
    /** what is read around the moment asked for */
    const val LOAD_PAST = 6 * H
    const val LOAD_AHEAD = 18 * H
    /** read again when the moment comes this close to an edge of what is loaded */
    private const val MARGIN_PAST = 2 * H
    private const val MARGIN_AHEAD = 6 * H
    private const val SEP = '\u0000'
    /** key -> window wanted (from, to); a whole guide is Long.MIN_VALUE..Long.MAX_VALUE */
    private val pending = LinkedHashMap<String, LongArray>()
    private var scheduled = false
    private var generation = 0
    val listeners = ArrayList<() -> Unit>()

    fun clear() { cache.clear(); whole.clear(); pending.clear(); generation++ }

    /** the window loaded for a moment [at] */
    fun windowFor(at: Long) = (at - LOAD_PAST) to (at + LOAD_AHEAD)

    /** whether a window [from]..[to] serves [at] without reading again */
    fun covers(from: Long, to: Long, at: Long) = from == Long.MIN_VALUE || (at - MARGIN_PAST >= from && at + MARGIN_AHEAD <= to)

    private fun keyOf(c: Channel): String? {
        val id = c.epg.ifEmpty { return null }
        // a channel with an EPG time shift (channel or group options) has its own shifted copy
        return plKey(c) + (if (c.epgOffset == 0) id else id + SEP + c.epgOffset)
    }

    /**
     * Programs of a channel around [at] if loaded (empty list = no EPG); null = loading, the listeners fire when ready.
     * While a new window loads, the one before is given.
     */
    fun of(c: Channel, at: Long = System.currentTimeMillis()): List<Program>? {
        val k = keyOf(c) ?: return emptyList()
        whole[k]?.let { return it.list }
        val w = cache[k]
        if (w != null && covers(w.from, w.to, at)) return w.list
        val (from, to) = windowFor(at)
        request(k, from, to)
        return w?.list
    }

    /** Every programme of a channel (null while loading, the listeners fire when ready). */
    fun full(c: Channel): List<Program>? {
        val k = keyOf(c) ?: return emptyList()
        whole[k]?.let { return it.list }
        request(k, Long.MIN_VALUE, Long.MAX_VALUE)
        return null
    }

    private fun request(k: String, from: Long, to: Long) {
        val old = pending[k]
        // a whole guide asked for stays asked for
        if (old == null || old[0] != Long.MIN_VALUE) pending[k] = longArrayOf(from, to)
        if (!scheduled) {
            scheduled = true
            App.main.postDelayed(::flush, 10)
        }
    }

    private const val PL = '\u0001'
    /** the guide is kept per playlist: two playlists may use the same XMLTV ids */
    private fun plKey(c: Channel) = (if (c.pl != 0L) c.pl else Repo.playlist?.id ?: 0L).toString() + PL
    private fun plOfKey(k: String) = k.substringBefore(PL).toLongOrNull() ?: 0L
    private fun idOfKey(k: String) = k.substringAfter(PL).substringBefore(SEP)
    private fun shiftOfKey(k: String) = if (SEP in k) k.substringAfter(SEP).toLong() * 60_000L else 0L

    fun now(c: Channel, t: Long = System.currentTimeMillis()): Program? = of(c, t)?.let { find(it, t) }

    fun next(c: Channel, t: Long = System.currentTimeMillis()): Program? {
        val l = of(c, t) ?: return null
        val i = index(l, t)
        return if (i >= 0) l.getOrNull(i + 1) else l.firstOrNull { it.start > t }
    }

    fun find(l: List<Program>, t: Long): Program? = index(l, t).let { if (it >= 0) l[it] else null }

    /** Binary search: index of the program airing at t, or -1. */
    fun index(l: List<Program>, t: Long): Int {
        var lo = 0; var hi = l.size - 1
        while (lo <= hi) {
            val m = (lo + hi) ushr 1
            val p = l[m]
            when {
                t < p.start -> hi = m - 1
                t >= p.stop -> lo = m + 1
                else -> return m
            }
        }
        return -1
    }

    private fun flush() {
        scheduled = false
        val asked = pending.entries.map { it.key to it.value }; pending.clear()
        if (asked.isEmpty()) return
        val gen = generation
        App.dbx.execute {
            // one query per playlist and window (the grid asks the same window for all its rows)
            val res = HashMap<String, List<Program>>()
            for ((group, ks) in asked.groupBy { (k, w) -> Triple(plOfKey(k), w[0], w[1]) }) {
                val (pl, from, to) = group
                // the shift of a channel moves its programmes: the window is asked in the database's times
                for ((shift, sameShift) in ks.groupBy { shiftOfKey(it.first) }) {
                    val f = if (from == Long.MIN_VALUE) from else from - shift
                    val t = if (to == Long.MAX_VALUE) to else to - shift
                    val got = App.db.programs(pl, sameShift.map { idOfKey(it.first) }.distinct(), f, t)
                    for ((k, _) in sameShift) res[k] = got[idOfKey(k)] ?: emptyList()
                }
            }
            App.main.post {
                if (gen != generation) return@post
                for ((k, w) in asked) {
                    val l = res[k] ?: emptyList()
                    val shift = shiftOfKey(k)
                    val list = if (shift == 0L) l else l.map { Program(it.start + shift, it.stop + shift, it.title) }
                    if (w[0] == Long.MIN_VALUE) { whole[k] = Win(w[0], w[1], list); cache.remove(k) } else cache[k] = Win(w[0], w[1], list)
                }
                listeners.toList().forEach { it() }
            }
        }
    }

    fun description(c: Channel, p: Program, cb: (String?) -> Unit) {
        val pl = if (c.pl != 0L) c.pl else Repo.playlist?.id ?: return cb(null)
        App.dbx.execute {
            val (d, ep) = App.db.description(pl, c.epg, p.start - c.epgOffset * 60_000L)
            val line = episodeLabel(ep) { se, e -> App.app.getString(com.thoxy.teluma.R.string.season_episode, se, e) }
            App.main.post { cb(withEpisode(line, d)) }
        }
    }

    /** "S1 E5" ([both] formats it the reference's way), "S1" or "E5" of a packed [ep]; null when there is none. */
    fun episodeLabel(ep: Int, both: (Int, Int) -> String): String? {
        val se = Xmltv.season(ep); val e = Xmltv.episode(ep)
        return when {
            se > 0 && e > 0 -> both(se, e)
            se > 0 -> "S$se"
            e > 0 -> "E$e"
            else -> null
        }
    }

    /** The description with the season / episode line before it, as the description pages show it. */
    fun withEpisode(line: String?, desc: String?): String? = when {
        line == null -> desc
        desc.isNullOrBlank() -> line
        else -> "$line · $desc"
    }
}
