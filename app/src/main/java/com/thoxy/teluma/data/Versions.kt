package com.thoxy.teluma.data

import com.thoxy.teluma.App

/**
 * The versions of a film (4K, HD, VF, VOSTFR, copies in other categories or playlists): one card on the wall, a choice on
 * its page. Two titles are one film when they are called the same ([FilmName]) and no year says otherwise.
 */
object Versions {
    /** Settings > Other > VOD */
    var on: Boolean
        get() = App.prefs.b("vod_group", true)
        set(v) = App.prefs.setB("vod_group", v)

    fun yearOf(v: Vod): Int = VodFilter.yearOf(v).let { if (it > 0 || !fourDigits(v.name)) it else FilmName.parse(v.name).year }
    /** the year is given, or stands apart in the name; not a bare number at the end, which may be the title's ("Dracula 2000") */
    private fun sure(v: Vod) = VodFilter.yearOf(v) > 0
    /** most lists that give no year have none in the names either: those are not taken apart for it */
    private fun fourDigits(s: String): Boolean { var n = 0; for (c in s) if (c in '0'..'9') { if (++n == 4) return true } else n = 0; return false }

    /** [films]: one per film, where its first version was; [others]: by the key of that one, its other versions */
    class Grouped(val films: List<Vod>, val others: Map<String, List<Vod>>)

    /**
     * One title per film of [l], in its order. A film without a year joins the only one of its name; remakes (two years
     * known) stay apart, and then so does the one without a year.
     */
    fun group(l: List<Vod>): Grouped {
        // name -> the films of that name
        val byName = HashMap<String, Any>(l.size * 4 / 3 + 1)
        var twins = 0
        for (v in l) {
            if (v.kind != Vod.MOVIE) continue
            val k = v.filmKey
            @Suppress("UNCHECKED_CAST")
            when (val had = byName[k]) {
                null -> byName[k] = v
                is Vod -> { byName[k] = arrayListOf(had, v); twins++ }
                else -> (had as ArrayList<Vod>) += v
            }
        }
        if (twins == 0) return Grouped(l, emptyMap())
        val others = HashMap<String, List<Vod>>(); val gone = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Vod, Boolean>())
        for (same in byName.values) {
            @Suppress("UNCHECKED_CAST")
            for (g in apart(same as? ArrayList<Vod> ?: continue)) if (g.size > 1) {
                others[g[0].key] = g.drop(1); gone += g.drop(1)
            }
        }
        return Grouped(if (gone.isEmpty()) l else l.filter { it !in gone }, others)
    }

    /**
     * Each film of [g] with the resume point of the version watched last: [p] lists the latest first, by title key; what is
     * not in several versions is as it was.
     */
    fun share(p: Map<String, Progress>, others: Map<String, List<Vod>>): Map<String, Progress> {
        if (others.isEmpty() || p.isEmpty()) return p
        val rank = HashMap<String, Int>(); for (k in p.keys) rank[k] = rank.size
        val out = LinkedHashMap(p)
        for ((k, l) in others) (l.map { it.key } + k).filter { it in rank }.minByOrNull { rank.getValue(it) }?.let { out[k] = p.getValue(it) }
        return out
    }

    /**
     * Films of one name, told apart by the number the list gives them ([Vod.tmdb]: "Resident Evil" of 2002 and of 2026,
     * though no year is said), else by their years. One without a number joins the only numbered film there is, or the
     * one of its year.
     */
    internal fun apart(same: List<Vod>): List<List<Vod>> {
        val ids = same.count { it.tmdb > 0 }
        if (ids == 0) return byYear(same)
        // in the order of the list, each film where its first version is
        val films = LinkedHashMap<Int, ArrayList<Vod>>()
        if (ids == same.size) { for (v in same) films.getOrPut(v.tmdb) { ArrayList(2) } += v; return films.values.toList() }
        val years = HashMap<Int, HashSet<Int>>()
        for (v in same) if (v.tmdb > 0) years.getOrPut(v.tmdb) { HashSet(2) }.let { s -> yearOf(v).let { if (it > 0) s += it } }
        // "Wonder Woman 1984" alone under a number: the one without a year is not it for sure
        val plain = HashSet<Int>(); for (v in same) if (v.tmdb > 0 && (sure(v) || yearOf(v) == 0)) plain += v.tmdb
        val alone = ArrayList<Vod>()
        for (v in same) {
            val y = if (v.tmdb > 0) 0 else yearOf(v)
            val id = when {
                v.tmdb > 0 -> v.tmdb
                y > 0 -> years.keys.singleOrNull { y in years.getValue(it) } ?: years.keys.singleOrNull()?.takeIf { sure(v) && years.getValue(it).isEmpty() }
                else -> years.keys.singleOrNull()?.takeIf { it in plain }
            }
            if (id == null) alone += v else films.getOrPut(id) { ArrayList(2) } += v
        }
        return films.values + (if (alone.isEmpty()) emptyList() else byYear(alone))
    }

    private fun byYear(same: List<Vod>): List<List<Vod>> {
        val by = same.groupBy { yearOf(it) }
        val known = by.keys.filter { it > 0 }
        // one year: those without one are that film, unless it is only a number at the end of a name ("Dracula", "Dracula 2000")
        return if (known.isEmpty() || known.size == 1 && (by.size == 1 || by.getValue(known[0]).any(::sure))) listOf(same) else by.values.toList()
    }

    /** Those of [same] (films of one name, [v] maybe among them) that are the film [v]. */
    fun of(v: Vod, same: List<Vod>): List<Vod> {
        val all = if (same.any { it.key == v.key && it.pl == v.pl }) same else listOf(v) + same
        return apart(all).first { g -> g.any { it.key == v.key && it.pl == v.pl } }
    }

    /**
     * The versions of [v] in the playlists that are on, [v] among them, in the order of the playlists; hidden categories
     * left out. By the index of the names: not on the main thread, but quick on any catalogue.
     */
    fun find(v: Vod): List<Vod> {
        if (!on || v.kind != Vod.MOVIE) return listOf(v)
        val pls = Repo.activePlaylists().map { it.id }.ifEmpty { listOf(Repo.plOf(v)) }
        val same = pls.flatMap { pl ->
            Catalogue.prepare(pl)
            val seen = Catalogue.visible(pl)
            App.db.vodsNamed(pl, Vod.MOVIE, listOf(v.filmKey)).filter { x -> x.key == v.key || x.url != null && seen(x) }
        }
        if (v.pl == 0L) v.pl = Repo.plOf(v)
        // the panel may send a title twice under one number
        return of(v, same).distinctBy { it.pl to it.key }
    }

    // ---- what they are called

    /**
     * What tells each of [l] from the others: quality and language in its name (else in its category's), the edition, the
     * playlist when they come from several; what is still the same gets its category, then a number.
     */
    fun labels(l: List<Vod>, playlist: (Vod) -> String?, plain: String): List<String> {
        val several = l.distinctBy { it.pl }.size > 1
        val parts = l.map { v ->
            val n = FilmName.parse(v.name)
            val g = if (n.tags.isEmpty()) categoryTags(v.group) else n.tags
            (g.sortedBy { t -> if (t in QUALITIES) 0 else 1 } + listOfNotNull(n.edition)).toMutableList()
        }
        // what all have says nothing
        if (l.size > 1) for (t in parts[0].toList()) if (parts.all { t in it }) parts.forEach { it.remove(t) }
        val none = parts.all { it.isEmpty() }
        val base = l.mapIndexed { i, v -> (parts[i].ifEmpty { if (none) emptyList() else listOf(plain) } + listOfNotNull(if (several) playlist(v) else null)).toMutableList() }
        fun text(p: List<String>) = p.filter { it.isNotBlank() }.joinToString("  ·  ")
        val twice = base.groupingBy(::text).eachCount()
        val named = l.mapIndexed { i, v -> if (twice.getValue(text(base[i])) > 1 && v.group.isNotBlank()) base[i] + NameClean.group(v.group) else base[i] }.map { text(it).ifEmpty { plain } }
        val again = named.groupingBy { it }.eachCount(); val seen = HashMap<String, Int>()
        return named.map { t -> if (again.getValue(t) == 1) t else { val n = (seen[t] ?: 0) + 1; seen[t] = n; if (n == 1) t else "$t  ($n)" } }
    }

    private val QUALITIES = FilmName.QUALITY.values.toHashSet()

    /** "FR | FILMS 4K VOSTFR" -> 4K, VOSTFR */
    private fun categoryTags(g: String): List<String> =
        g.uppercase().split(' ', '|', '-', '/', '[', ']', '(', ')', ',').mapNotNull { w -> (FilmName.QUALITY[w] ?: FilmName.LANGUAGE[w])?.ifEmpty { null } }.distinct()

    // ---- the one chosen, per film: the latest [KEPT] choices

    private const val KEPT = 300
    private fun film(v: Vod) = if (v.tmdb > 0) "#${v.tmdb}" else v.filmKey + "|" + yearOf(v)
    private fun kept() = (App.prefs.sv("vod_version") ?: "").split('\n').filter { it.isNotEmpty() }

    fun choose(v: Vod, all: List<Vod>) {
        // under every year its versions give, so that the choice is found from any of them
        val films = all.map(::film).toSet()
        App.prefs.setSv("vod_version", (films.map { it + "\t" + v.pl + "\t" + v.key } + kept().filter { it.substringBefore('\t') !in films }).take(KEPT).joinToString("\n"))
    }

    fun chosen(v: Vod, all: List<Vod>): Vod? {
        val f = film(v)
        val p = kept().firstOrNull { it.substringBefore('\t') == f }?.split('\t', limit = 3) ?: return null
        return all.firstOrNull { it.pl.toString() == p.getOrNull(1) && it.key == p.getOrNull(2) }
    }

    /** The resume point the versions [l] share: the latest one. */
    fun progress(l: List<Vod>): Progress? = l.mapNotNull { App.db.progressAt(Repo.plOf(it), it.key) }.maxByOrNull { it.second }?.first
}
