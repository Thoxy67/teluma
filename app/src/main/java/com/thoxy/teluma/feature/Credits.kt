package com.thoxy.teluma.feature

import com.thoxy.teluma.data.Catalogue
import com.thoxy.teluma.data.FilmName
import com.thoxy.teluma.data.Vod
import com.thoxy.teluma.data.VodInfo

/**
 * The saga of a film and the other titles of its actors (TMDB, the viewer's own key), only as far as the viewer's
 * catalogue has them, in the order they came out. Without a key there is neither.
 */
object Credits {
    class Person(val id: Long, val name: String, val role: String?)
    /** [saga]: number and name of the collection the film belongs to */
    class Extras(val saga: Pair<Long, String>?, val cast: List<Person>)

    val enabled get() = ApiKeys.tmdb.isNotEmpty()
    /** actors offered at most */
    private const val CAST = 20

    internal fun extras(m: Map<String, Any?>?): Extras? {
        if (m?.get("id") == null) return null
        fun id(x: Map<String, Any?>) = (x["id"] as? Number)?.toLong()
        val saga = m["belongs_to_collection"].asMap()?.let { c -> id(c)?.let { it to (c.text("name") ?: "") } }
        val cast = (m["credits"].asMap()?.get("cast") as? List<*>).orEmpty().mapNotNull { it.asMap() }
            .mapNotNull { p -> id(p)?.let { Person(it, p.text("name") ?: return@mapNotNull null, p.text("character")) } }.distinctBy { it.id }.take(CAST)
        return Extras(saga, cast)
    }

    /** [l] (a collection's parts, a person's credits) as they came out, those without a date last; a title once. */
    private fun released(l: List<*>?, series: (Map<String, Any?>) -> Boolean): List<Catalogue.Wanted> =
        l.orEmpty().mapNotNull { it.asMap() }.distinctBy { (it["id"] as? Number)?.toLong() to series(it) }.map { m ->
            val s = series(m)
            val date = m.text(if (s) "first_air_date" else "release_date") ?: ""
            date to Catalogue.Wanted(listOfNotNull(m.text(if (s) "name" else "title"), m.text(if (s) "original_name" else "original_title")).distinct(), date.take(4).toIntOrNull() ?: 0, s, m.text(if (s) "name" else "title"), (m["id"] as? Number)?.toInt() ?: 0)
        }.filter { it.second.names.isNotEmpty() }.sortedBy { it.first.ifEmpty { "9" } }.map { it.second }

    internal fun saga(m: Map<String, Any?>?): List<Catalogue.Wanted> = released(m?.get("parts") as? List<*>) { false }

    /** What a person played in; the talk shows and news they came to as themselves are not their work. */
    internal fun work(m: Map<String, Any?>?): List<Catalogue.Wanted> =
        released((m?.get("cast") as? List<*>)?.filter { r -> r.asMap()?.let { x -> x.text("media_type") != "tv" || AS_THEMSELVES.none { x.text("character")?.startsWith(it, true) == true } } == true }) { it.text("media_type") == "tv" }
    private val AS_THEMSELVES = listOf("self", "himself", "herself", "themselves")

    private fun json(path: String): Map<String, Any?>? { val (u, h) = Tmdb.url(ApiKeys.tmdb, path); return MetaCache.json(u, h) }
    private fun lang() = com.thoxy.teluma.util.Http.enc(OnlineMeta.lang())

    /** Network, off the main thread; null without a key, or when TMDB does not know the title for sure. */
    fun of(v: Vod, info: VodInfo?): Extras? {
        if (!enabled) return null
        val series = v.kind != Vod.MOVIE
        val name = if (series) v.series ?: v.name else v.name
        val own = (info?.tmdbId ?: v.tmdbId)?.trim()?.toLongOrNull()?.takeIf { it > 0 }
        val (q, y0) = OnlineMeta.cleanTitle(name)
        val year = (v.year ?: info?.year)?.take(4)?.takeIf { it.length == 4 } ?: y0
        val id = own ?: Tmdb.pick(json(Tmdb.searchPath(series, q, year, OnlineMeta.lang())), q, year, series) ?: return null
        val m = try { json(Tmdb.detailsPath(series, id, OnlineMeta.lang())) } catch (_: java.io.IOException) { null } ?: return null
        // found by its name: the first answer may be another title altogether
        if (own == null && listOf("title", "name", "original_title", "original_name").none { k -> m.text(k)?.let { FilmName.key(it) == v.filmKey } == true }) return null
        return extras(m)
    }

    /** The other films of a saga ([v] is on the page already). */
    fun sagaOf(id: Long, v: Vod): List<Vod> {
        val want = saga(json("/collection/$id?language=${lang()}"))
        return Catalogue.titles(want, Catalogue.find(want)).filter { if (it.tmdb > 0 && v.tmdb > 0) it.tmdb != v.tmdb else it.filmKey != v.filmKey }
    }

    fun titlesOf(p: Person): List<Vod> {
        val want = work(json("/person/${p.id}/combined_credits?language=${lang()}"))
        return Catalogue.titles(want, Catalogue.find(want))
    }
}
