package com.thoxy.teluma.player

/** A chapter of a film: where it starts (ms) and its name, null when it has none. */
data class Chapter(val atMs: Long, val title: String?)

object Chapters {
    /**
     * The chapters worth showing: in order, one for a moment. A single one says nothing (many files have one, at their
     * start), nor does a name that is only its time ("00:10:12.345", as some tools write).
     */
    fun tidy(l: List<Chapter>): List<Chapter> {
        val out = l.filter { it.atMs >= 0 }.sortedBy { it.atMs }.distinctBy { it.atMs / 1000 }
            .map { c -> c.copy(title = c.title?.trim()?.takeIf { it.isNotEmpty() && !TIME.matches(it) }) }
        return if (out.size < 2) emptyList() else out
    }

    /** The one playing at [ms]; -1 before the first. */
    fun at(l: List<Chapter>, ms: Long): Int = l.indexOfLast { it.atMs <= ms }

    /** Where to put marks on the bar of a film of [durationMs]: fractions of it, none at its very start or end. */
    fun marks(l: List<Chapter>, durationMs: Long): FloatArray =
        if (durationMs <= 0) FloatArray(0) else l.filter { it.atMs in 1_000 until durationMs }.map { it.atMs.toFloat() / durationMs }.toFloatArray()

    private val TIME = Regex("[\\d:.,\\s]*:[\\d:.,\\s]*")
}
