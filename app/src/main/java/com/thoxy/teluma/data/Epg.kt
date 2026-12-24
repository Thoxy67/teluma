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
    /**
     * Programmes of a channel between [from] and [to] (those that overlap it). [prev] is the window loaded before for
     * the same channel: two readers at distant moments (the phone's grid on another day, the mini player on now)
     * would otherwise reload each other's window for ever.
     */
    private class Win(val from: Long, val to: Long, val list: List<Program>, val prev: Win? = null) {
        fun serves(at: Long) = covers(from, to, at)
    }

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
    /** key -> windows wanted (from, to), at most two; a whole guide is Long.MIN_VALUE..Long.MAX_VALUE */
    private val pending = LinkedHashMap<String, ArrayList<LongArray>>()
    private var scheduled = false
    private var generation = 0
    val listeners = ArrayList<() -> Unit>()

    /** where a batch of requests is gathered, read and handed back; tests replace them to run without Android */
    internal var later: (() -> Unit) -> Unit = { f -> App.main.postDelayed({ f() }, 10) }
    internal var onDb: (() -> Unit) -> Unit = { f -> App.dbx.execute { f() } }
    internal var onMain: (() -> Unit) -> Unit = { f -> App.main.post { f() } }
    internal var load: (Long, List<String>, Long, Long) -> Map<String, List<Program>> = { pl, ids, f, t -> App.db.programs(pl, ids, f, t) }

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
     * While a new window loads, a loaded one that holds [at] is given, never the programmes of another day.
     */
    fun of(c: Channel, at: Long = System.currentTimeMillis()): List<Program>? {
        val k = keyOf(c) ?: return emptyList()
        whole[k]?.let { return it.list }
        val w = cache[k]
        val p = w?.prev
        if (w != null && w.serves(at)) return w.list
        if (p != null && p.serves(at)) return p.list
        val (from, to) = windowFor(at)
        request(k, from, to)
        return (if (w != null && at in w.from..w.to) w else p?.takeIf { at in it.from..it.to })?.list
    }

    /** Every programme of a channel (null while loading, the listeners fire when ready). */
    fun full(c: Channel): List<Program>? {
        val k = keyOf(c) ?: return emptyList()
        whole[k]?.let { return it.list }
        request(k, Long.MIN_VALUE, Long.MAX_VALUE)
        return null
    }

    private fun request(k: String, from: Long, to: Long) {
        val l = pending.getOrPut(k) { ArrayList(2) }
        when {
            // a whole guide asked for stays asked for, and serves every window
            l.any { it[0] == Long.MIN_VALUE } -> {}
            from == Long.MIN_VALUE -> { l.clear(); l += longArrayOf(from, to) }
            l.any { it[0] == from && it[1] == to } -> {}
            else -> { if (l.size >= 2) l.removeAt(0); l += longArrayOf(from, to) }
        }
        if (!scheduled) {
            scheduled = true
            later(::flush)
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
        val asked = pending.entries.flatMap { e -> e.value.map { e.key to it } }; pending.clear()
        if (asked.isEmpty()) return
        val gen = generation
        onDb {
            // one query per playlist and window (the grid asks the same window for all its rows)
            val res = HashMap<Pair<String, Long>, List<Program>>()
            for ((group, ks) in asked.groupBy { (k, w) -> Triple(plOfKey(k), w[0], w[1]) }) {
                val (pl, from, to) = group
                // the shift of a channel moves its programmes: the window is asked in the database's times
                for ((shift, sameShift) in ks.groupBy { shiftOfKey(it.first) }) {
                    val f = if (from == Long.MIN_VALUE) from else from - shift
                    val t = if (to == Long.MAX_VALUE) to else to - shift
                    val got = load(pl, sameShift.map { idOfKey(it.first) }.distinct(), f, t)
                    for ((k, _) in sameShift) res[k to from] = got[idOfKey(k)] ?: emptyList()
                }
            }
            onMain {
                if (gen != generation) return@onMain
                for ((k, w) in asked) {
                    val l = res[k to w[0]] ?: emptyList()
                    val shift = shiftOfKey(k)
                    val list = tidy(if (shift == 0L) l else l.map { Program(it.start + shift, it.stop + shift, it.title) })
                    if (w[0] == Long.MIN_VALUE) { whole[k] = Win(w[0], w[1], list); cache.remove(k); continue }
                    // the window loaded before stays beside the new one, unless it is the same
                    val old = cache[k]
                    val keep = old?.takeIf { it.from != w[0] || it.to != w[1] }
                    cache[k] = Win(w[0], w[1], list, keep?.let { Win(it.from, it.to, it.list) })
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

    /** The sport [p] shows on [c], null when it is not one ([Db.sportShown]). */
    fun sport(c: Channel, p: Program, cb: (String?) -> Unit) {
        val pl = if (c.pl != 0L) c.pl else Repo.playlist?.id ?: return cb(null)
        App.dbx.execute {
            val s = App.db.sportShown(pl, c.epg, p.start - c.epgOffset * 60_000L, p.title, c.name)
            App.main.post { cb(s) }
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

    /** A programme read from the database as [c] shows it: moved by the channel's guide shift (tvg-shift, options). */
    fun shifted(p: Program, c: Channel): Program =
        if (c.epgOffset == 0) p else (c.epgOffset * 60_000L).let { Program(p.start + it, p.stop + it, p.title) }

    /**
     * The channel a programme found in the database belongs to, among those sharing its guide id: the one without a
     * shift (the "+1" copy of a channel uses the same id with another shift), else the first.
     */
    fun ownerOf(l: List<Channel>?): Channel? = l?.firstOrNull { it.epgOffset == 0 } ?: l?.firstOrNull()

    /** The widest guide shift of [l], to widen a time bound asked of the database. */
    fun maxShift(l: List<Channel>): Long = (l.maxOfOrNull { kotlin.math.abs(it.epgOffset) } ?: 0) * 60_000L

    /** The description with the season / episode line before it, as the description pages show it. */
    fun withEpisode(line: String?, desc: String?): String? = when {
        line == null -> desc
        desc.isNullOrBlank() -> line
        else -> "$line · $desc"
    }

    /**
     * A channel's programmes as the guide grid and the binary search ([index]) need them: one per start, none over
     * the next (merged grabs list a slot twice, or with times that overlap): a programme that runs into the next one
     * ends where it starts; of two at the same start the first is kept. [sorted] by start.
     */
    fun tidy(sorted: List<Program>): List<Program> {
        if (sorted.size < 2) return sorted
        var clean = true
        for (i in 1 until sorted.size) if (sorted[i].start <= sorted[i - 1].start || sorted[i - 1].stop > sorted[i].start) { clean = false; break }
        if (clean) return sorted
        val out = ArrayList<Program>(sorted.size)
        for (p in sorted) {
            val prev = out.lastOrNull()
            if (prev != null && p.start <= prev.start) continue
            if (prev != null && prev.stop > p.start) out[out.size - 1] = Program(prev.start, p.start, prev.title)
            out += p
        }
        return out
    }
}
