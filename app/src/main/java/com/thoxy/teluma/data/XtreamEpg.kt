package com.thoxy.teluma.data

/**
 * The guide an Xtream panel keeps per channel (get_simple_data_table, else get_short_epg), for the channels the XMLTV
 * sources left without programmes: panels whose xmltv.php is off, empty or cut short still fill them.
 */
object XtreamEpg {
    /** channels asked at most per update (one request each) */
    const val MAX_CHANNELS = 150
    /** the first channels all without a programme: the panel has nothing beyond xmltv.php, the rest are not asked */
    const val GIVE_UP_AFTER = 20
    /** requests to the panel at the same time */
    const val PARALLEL = 4

    private fun ask(src: Source, sid: String, full: Boolean): List<Xtream.Prog>? = try { src.epg(sid, full) } catch (_: java.io.IOException) { null }

    /** One channel's guide from the panel ([full]: every day, else what is on and next); null when the action is unknown. */
    fun interface Source { fun epg(sid: String, full: Boolean): List<Xtream.Prog>? }

    /**
     * Writes into [w] the panel's programmes of the [chans] that [xs] (the XMLTV sources just read) left empty.
     * Returns how many were written.
     */
    fun fill(src: Source, chans: List<Channel>, xs: Xmltv.State, w: Xmltv.Sink, from: Long, to: Long, keepDesc: Boolean): Int {
        val todo = ArrayList<Pair<String, String>>()   // stream id -> guide key
        val used = HashSet<String>()
        for (c in chans) {
            val sid = c.sid ?: continue
            if (c.epg.isNotEmpty() && c.epg in xs.filled) continue
            var key = c.epg
            if (key.isEmpty() || !used.add(key)) { key = "x:$sid"; used += key }
            if (key != c.epg) { c.epg = key; xs.updates[c.id] = key }
            todo += sid to key
            if (todo.size >= MAX_CHANNELS) break
        }
        var full = true
        var count = 0
        var asked = 0
        // a few channels asked at a time (each answer takes 0.2 to 2 s), their answers then written one after the
        // other on this thread, in the order of [todo]: the same requests decide the same way as one by one
        val pool = java.util.concurrent.Executors.newFixedThreadPool(PARALLEL)
        try {
            var i = 0
            while (i < todo.size) {
                if (asked >= GIVE_UP_AFTER && count == 0) break
                // the first channel alone: whether the panel has the full table decides how the others are asked;
                // and never past [GIVE_UP_AFTER] while nothing came, as one by one
                var n = if (i == 0) 1 else PARALLEL
                if (count == 0) n = minOf(n, GIVE_UP_AFTER - asked)
                n = minOf(n, todo.size - i)
                val chunk = todo.subList(i, i + n)
                val mode = full
                val answers = chunk.map { (sid, _) -> pool.submit(java.util.concurrent.Callable { ask(src, sid, mode) }) }
                for ((j, item) in chunk.withIndex()) {
                    val (sid, key) = item
                    asked++
                    var list = try { answers[j].get() } catch (e: java.util.concurrent.ExecutionException) { throw e.cause ?: e }
                    // asked for the full table before a channel of this chunk showed the panel has none: asked as the rest
                    if (mode && !full) list = ask(src, sid, false)
                    // a panel without the full table: what is on and next, for this one and the rest
                    else if (list == null && full) { full = false; list = ask(src, sid, false) }
                    if (list.isNullOrEmpty()) continue
                    val seen = HashSet<Long>()
                    for (p in list) {
                        if (p.stop < from || p.start > to || !seen.add(p.start)) continue
                        w.add(key, p.start, p.stop, p.title.trim(), if (keepDesc) p.desc?.trim()?.ifEmpty { null } else null)
                        count++
                    }
                    xs.filled += key
                }
                i += n
            }
        } finally { pool.shutdownNow() }
        return count
    }
}
