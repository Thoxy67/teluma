package com.thoxy.teluma.feature

import com.thoxy.teluma.App
import com.thoxy.teluma.data.Channel

/** How long each channel was watched, for the channel sorting "Most watched first". Not counted while incognito. */
object WatchTime {
    private const val SEP = '\u0001'
    /** two looks further apart than this: nothing played in between */
    private const val GAP_MS = 5_000L
    private const val SAVE_MS = 60_000L
    private var pl = -1L
    private var map = HashMap<String, Long>()
    private var last = 0L
    private var saved = 0L
    private var key: String? = null

    /** the milliseconds of each channel of a playlist, by its key */
    fun of(pl: Long): Map<String, Long> = App.prefs.sv("wt_$pl")?.split('\n').orEmpty()
        .mapNotNull { l -> l.split(SEP).takeIf { it.size == 2 }?.let { (k, s) -> s.toLongOrNull()?.let { k to it } } }.toMap()

    /** called while a channel plays; null when nothing does */
    fun tick(c: Channel?, now: Long = System.currentTimeMillis()) {
        if (c == null) { save(now); key = null; return }
        if (c.pl != pl) { save(now); pl = c.pl; map = HashMap(of(pl)) }
        if (key == c.key && now - last in 1..GAP_MS) map[c.key] = (map[c.key] ?: 0) + (now - last)
        key = c.key; last = now
        if (now - saved >= SAVE_MS) save(now)
    }

    private fun save(now: Long) {
        saved = now
        if (pl < 0 || map.isEmpty()) return
        val s = map.entries.filter { it.value > 0 }.joinToString("\n") { it.key + SEP + it.value }
        App.prefs.setSv("wt_$pl", s)
    }
}
