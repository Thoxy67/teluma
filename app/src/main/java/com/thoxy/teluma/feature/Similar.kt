package com.thoxy.teluma.feature

import com.thoxy.teluma.App
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.data.Vod

/** "Similar titles" under the page of a film or a series: the best of its own category in its playlist. */
object Similar {
    const val MAX = 20
    private const val AROUND = 300

    /** Read from the database: not on the main thread. */
    fun of(v: Vod): List<Vod> {
        val pl = Repo.plOf(v)
        // a title kept in My list may have lost its category: the catalogue still has it
        val known = if (v.group.isNotBlank() && v.id > 0) v else App.db.vodsByKeys(pl, if (v.kind == Vod.MOVIE) Vod.MOVIE else Vod.SERIES, listOf(v.key)).firstOrNull() ?: v
        val hidden = App.db.flags(pl, "hide")
        val section = if (v.kind == Vod.MOVIE) 0 else 1
        return pick(known, known.groups.filter { it.isNotBlank() && "vg$section:$it" !in hidden }.take(3).flatMap { App.db.vodsNear(pl, v.kind, it, known.id, AROUND) })
    }

    /**
     * The best [n] of [from] for [v]: those that share the most categories, then the best rated, a film of about the same
     * years before an older one. Neither [v] itself nor a title twice (another version of the same film).
     */
    fun pick(v: Vod, from: List<Vod>, n: Int = MAX): List<Vod> {
        // a film under the name its versions share: "Heat 4K" and "Heat (1995) VF" are one
        fun name(x: Vod) = if (x.kind == Vod.MOVIE) x.filmKey else (x.series ?: Vod.shortName(x.name, x.year)).trim().lowercase()
        fun year(x: Vod) = x.year?.take(4)?.toIntOrNull()
        val own = v.groups.toSet(); val mine = year(v)
        fun score(x: Vod): Float {
            val rating = x.rating?.replace(',', '.')?.toFloatOrNull()?.takeIf { it.isFinite() } ?: 0f
            val apart = year(x)?.let { y -> mine?.let { kotlin.math.abs(y - it) } } ?: 10
            return x.groups.count { it in own } * 100f + rating - minOf(apart, 40) * 0.1f
        }
        val seen = hashSetOf(name(v))
        return from.filter { it.key != v.key }.map { it to score(it) }.sortedByDescending { it.second }.map { it.first }.filter { seen.add(name(it)) }.take(n)
    }
}
