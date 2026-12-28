package com.thoxy.teluma.feature

import com.thoxy.teluma.App
import com.thoxy.teluma.data.Channel

/** The quality a channel really came in the last time it was watched: names promise more than some streams hold (Teluma addition). */
object Measured {
    private const val SEP = '\u0001'
    private val LABELS = listOf("SD", "HD", "FHD", "4K", "8K")
    private var pl = -1L
    private var map = HashMap<String, Int>()
    private var watching: String? = null

    /** The place in [LABELS] of a picture of [w] x [h]: a film cut to 2.35 counts by its width. */
    internal fun rank(w: Int, h: Int): Int = maxOf(h, w * 9 / 16).let { if (it >= 4000) 4 else if (it >= 2000) 3 else if (it >= 1000) 2 else if (it >= 700) 1 else 0 }

    private fun load(id: Long) {
        if (id == pl) return
        pl = id
        map = HashMap(App.prefs.sv("mq_$id")?.split('\n').orEmpty().mapNotNull { l ->
            val i = l.lastIndexOf(SEP)
            if (i <= 0) null else l.substring(i + 1).toIntOrNull()?.takeIf { it in LABELS.indices }?.let { l.substring(0, i) to it }
        }.toMap())
    }

    /** null: never watched */
    fun of(c: Channel): String? { load(c.pl); return map[c.key]?.let { LABELS[it] } }

    /** What plays has a picture of this size. An adaptive stream starts low: the best of one viewing is kept. */
    fun saw(c: Channel, w: Int, h: Int) {
        if (w <= 0 || h <= 0 || Incognito.hides(vod = false)) return
        load(c.pl)
        val r = rank(w, h); val k = "${c.pl}/${c.key}"
        val old = map[c.key]
        if (old == r || watching == k && old != null && old > r) return
        watching = k
        map[c.key] = r
        App.prefs.setSv("mq_${c.pl}", map.entries.joinToString("\n") { it.key + SEP + it.value })
    }

    /** nothing plays any more */
    fun over() { watching = null }
}
