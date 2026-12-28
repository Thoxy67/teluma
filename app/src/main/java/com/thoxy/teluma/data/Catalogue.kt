package com.thoxy.teluma.data

import com.thoxy.teluma.App

/**
 * Titles other services name (a saga, an actor's films, a Trakt account), found in the playlists that are on. All of them
 * at once and by the index of the names (vod.fk): never a pass over the catalogue per title.
 */
object Catalogue {
    /** A film or a series as a service names it: [names] its title and its original one, [year] 0 when not known. */
    class Wanted(val names: List<String>, val year: Int, val series: Boolean, val tag: Any? = null, /** its number there, 0 when not known */ val tmdb: Int = 0) {
        val keys: List<String> by lazy { names.filter { it.isNotBlank() }.map { FilmName.parse(it, year).key }.distinct() }
    }

    /**
     * [found] under each of [want] it is: called the same, of the same year (one apart: the year of another country's
     * release); a title without a year only when none has the right one. The one of its TMDB number is it, whatever it is
     * called; one of another number never is. What is not in the catalogue is left out.
     */
    internal fun match(want: List<Wanted>, found: List<Vod>): Map<Wanted, List<Vod>> {
        val by = found.groupBy { (it.kind == Vod.MOVIE) to it.filmKey }
        val out = LinkedHashMap<Wanted, List<Vod>>()
        for (w in want) {
            val same = w.keys.flatMap { by[!w.series to it].orEmpty() }.distinctBy { it.pl to it.key }.filter { w.tmdb == 0 || it.tmdb == 0 }
            val exact = if (w.tmdb > 0) found.filter { it.tmdb == w.tmdb && (it.kind != Vod.MOVIE) == w.series } else emptyList()
            if (same.isEmpty() && exact.isEmpty()) continue
            val dated = same.map { it to Versions.yearOf(it) }
            val l = if (w.year <= 0) same else dated.filter { it.second == w.year }.ifEmpty { dated.filter { it.second > 0 && kotlin.math.abs(it.second - w.year) == 1 } }
                .ifEmpty { dated.filter { it.second == 0 } }.map { it.first }
            (exact + l).distinctBy { it.pl to it.key }.let { if (it.isNotEmpty()) out[w] = it }
        }
        return out
    }

    /** One title for each of [want] found, in their order (the versions of a film are on its page). */
    internal fun titles(want: List<Wanted>, found: Map<Wanted, List<Vod>>): List<Vod> {
        val seen = HashSet<String>()
        return want.mapNotNull { found[it]?.firstOrNull() }.filter { seen.add("${it.pl} ${it.key}") }.onEach { it.film = true }
    }

    /** Not on the main thread. */
    fun find(want: List<Wanted>): Map<Wanted, List<Vod>> {
        if (want.isEmpty()) return emptyMap()
        val films = want.filter { !it.series }.flatMap { it.keys }.distinct(); val series = want.filter { it.series }.flatMap { it.keys }.toHashSet()
        val filmIds = want.filter { !it.series && it.tmdb > 0 }.map { it.tmdb }; val seriesIds = want.filter { it.series && it.tmdb > 0 }.map { it.tmdb }
        val found = Repo.activePlaylists().map { it.id }.ifEmpty { listOfNotNull(Repo.playlist?.id) }.flatMap { pl ->
            prepare(pl)
            val seen = visible(pl)
            (App.db.vodsOfTmdb(pl, Vod.MOVIE, filmIds) + App.db.vodsOfTmdb(pl, Vod.SERIES, seriesIds) + App.db.vodsNamed(pl, Vod.MOVIE, films) + App.db.vodsNamed(pl, Vod.SERIES, series) +
                // the series of an M3U list are known by their episodes
                (if (series.isEmpty()) emptyList() else App.db.m3uSeries(pl).filter { it.filmKey in series })).distinctBy { it.id }.filter(seen)
        }
        return match(want, found)
    }

    /** What the viewer's settings let show of playlist [pl]: not everything in hidden categories, or in adult ones when these are hidden. */
    fun visible(pl: Long): (Vod) -> Boolean {
        val hidden = App.db.flags(pl, "hide")
        return { v -> val k = if (v.kind == Vod.MOVIE) 0 else 1; v.groups.any { "vg$k:$it" !in hidden && !Adult.hides(it) } }
    }

    private val prepared = HashSet<Long>()

    /** A list stored before the names were kept (vod.fk) gets them once, on the caller's thread: seconds over a big one. */
    fun prepare(pl: Long) {
        synchronized(prepared) { if (pl in prepared) return; App.db.nameTitles(pl); prepared += pl }
    }
}
