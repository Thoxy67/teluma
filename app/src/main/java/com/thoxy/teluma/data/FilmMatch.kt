package com.thoxy.teluma.data

import com.thoxy.teluma.feature.OnlineMeta

/**
 * The film a linked device plays, looked for in this device's playlists, which name and number their films their own way:
 * by its title without the tags of the panel, by its year, then by its length. Pure functions.
 */
object FilmMatch {
    /** two copies of a film may differ by their logos and credits, two cuts of it by much more */
    private const val SAME_LENGTH_SEC = 180

    /** what a film is called for this comparison: "FR - Inception (2010) 4K" and "Inception" are the same */
    fun key(name: String): String = NameClean.matchKey(OnlineMeta.cleanTitle(name).first)

    /** the year of a film: the one its playlist gives, else the one in its name */
    fun year(name: String, given: String?): String? = given?.trim()?.take(4)?.takeIf { it.length == 4 && it.all(Char::isDigit) && it != "0000" } ?: OnlineMeta.cleanTitle(name).second

    /** The films of [all] with the title of [name], those of another year than [year] left out; when some are of that very year, they alone. */
    fun byTitle(name: String, year: String?, all: List<Vod>): List<Vod> {
        val key = key(name)
        val same = if (key.isEmpty()) emptyList() else all.filter { it.kind == Vod.MOVIE && it.url != null && key(it.name) == key }
        year ?: return same
        val dated = same.map { it to year(it.name, it.year) }
        return dated.filter { it.second == year }.ifEmpty { dated.filter { it.second == null } }.map { it.first }
    }

    /**
     * Those of [found] that last as long as the film ([sec], 0: not known), [length] giving theirs (0: not known). None
     * does: the ones whose length is not known, one that lasts something else being another film.
     */
    fun byLength(sec: Int, found: List<Vod>, length: (Vod) -> Int): List<Vod> {
        if (sec <= 0) return found
        val lengths = found.map { it to length(it) }
        return lengths.filter { (_, l) -> l > 0 && kotlin.math.abs(l - sec) <= SAME_LENGTH_SEC }.ifEmpty { lengths.filter { it.second <= 0 } }.map { it.first }
    }

    /** The one of [left] to play without asking: the only one, or any when all are copies of one film (the same year, known). Null: the viewer is asked. */
    fun sure(left: List<Vod>): Vod? {
        val first = left.firstOrNull() ?: return null
        val y = year(first.name, first.year)
        return first.takeIf { left.size == 1 || y != null && left.all { year(it.name, it.year) == y } }
    }
}
