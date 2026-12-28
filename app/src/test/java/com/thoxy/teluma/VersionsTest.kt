package com.thoxy.teluma

import com.thoxy.teluma.data.FilmMatch
import com.thoxy.teluma.data.FilmName
import com.thoxy.teluma.data.Versions
import com.thoxy.teluma.data.Vod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The versions of a film found by their names. */
class VersionsTest {
    private var n = 0L
    private fun film(name: String, year: String? = null, group: String = "g", pl: Long = 1) =
        Vod(++n, Vod.MOVIE, name, null, group, "http://h/$n.mkv", "$n", "mkv", null, year, null, 0, 0).also { it.pl = pl }
    private fun groups(vararg v: Vod) = Versions.group(v.toList()).let { g -> g.films.map { f -> listOf(f.name) + g.others[f.key].orEmpty().map { it.name } } }

    @Test fun namesTakenApart() {
        fun p(name: String, given: Int = 0) = FilmName.parse(name, given).let { "${it.key} ${it.year} ${it.tags.joinToString(",")}${it.edition?.let { e -> " <$e>" } ?: ""}" }
        assertEquals("inception 2010 FR,4K", p("FR - Inception (2010) 4K"))
        assertEquals("inception 2010 FR,VOSTFR,HD", p("|FR| Inception HD [VOSTFR] (2010)"))
        assertEquals("inception 2010 1080p", p("Inception.2010.1080p.x264"))
        assertEquals("inception 2010 4K", p("Inception 2010 ULTRA HD"))
        assertEquals("inception 2010 HD", p("Inception 2010 ᴴᴰ"))
        assertEquals("inception 0 FR", p("Inception | FR"))
        assertEquals("inception 0 VF,4K,HDR", p("Inception (4K HDR) - VF"))
        assertEquals("amelie 2001 ", p("Amélie", 2001))
        assertEquals("aliens 1986  <Director's Cut>", p("Aliens (Director's Cut)", 1986))
        // numbers that belong to the title
        assertEquals("bladerunner2049 2017 ", p("Blade Runner 2049", 2017))
        assertEquals("bladerunner2049 2017 ", p("Blade Runner 2049 (2017)"))
        assertEquals("bladerunner2049 0 ", p("Blade Runner 2049"))
        assertEquals("wonderwoman1984 2020 ", p("Wonder Woman 1984 (2020)"))
        assertEquals("2012 2009 ", p("2012 (2009)"))
        assertEquals("1917 0 ", p("1917"))
        // titles that look like tags or codes
        assertEquals("xmen 0 ", p("X-MEN"))
        assertEquals("ted2 0 ", p("TED 2"))
        assertEquals("500daysofsummer 0 ", p("(500) Days of Summer"))
        assertEquals("rec2 2009 ", p("[REC] 2 (2009)"))
        assertEquals("hd 0 ", p("HD"))
        assertEquals("thefrench 0 ", p("The French"))
        assertEquals("الرسالة 0 AR", p("AR | الرسالة"))
        assertTrue(FilmName.key("???").isNotEmpty())
    }

    @Test fun sameKeyAsTheSlowWay() {
        for (s in listOf("Dune", "FR - Dune (2021) 4K", "Dune: Part Two", "Le Fabuleux Destin d'Amélie Poulain (2001)", "Fast & Furious", "FR| Astérix et Obélix : Mission Cléopâtre [MULTI]", "Rocky II (1979) FHD", "L'Été meurtrier"))
            assertEquals(FilmMatch.key(s), FilmName.key(s))
    }

    @Test fun oneCardPerFilm() {
        assertEquals(listOf(listOf("Inception (2010)", "FR - Inception 4K", "Inception VOSTFR"), listOf("Heat")),
            groups(film("Inception (2010)"), film("Heat", "1995"), film("FR - Inception 4K", "2010"), film("Inception VOSTFR")))
    }

    @Test fun remakesAndSequelsApart() {
        assertEquals(listOf(listOf("Dune"), listOf("Dune (2021)", "Dune 4K")), groups(film("Dune", "1984"), film("Dune (2021)"), film("Dune 4K", "2021")))
        // two years known: the one without a year could be either
        assertEquals(3, groups(film("Dune", "1984"), film("Dune", "2021"), film("Dune")).size)
        assertEquals(5, groups(film("Rocky", "1976"), film("Rocky II", "1979"), film("Rocky 2", "1979"), film("Rocky III"), film("Rocky IV")).size)
        // a number that is a year in the name of a film whose year is known
        assertEquals(2, groups(film("Wonder Woman", "2017"), film("Wonder Woman 1984", "2020")).size)
    }

    @Test fun theirNumberTellsFilmsApart() {
        fun f(name: String, id: Int, year: String? = null) = film(name, year).also { it.tmdb = id }
        assertEquals(listOf(listOf("Storm", "Storm 4K"), listOf("FR - Storm")), groups(f("Storm", 10), f("FR - Storm", 20), f("Storm 4K", 10)))
        // one film though the list is wrong about a year; one without a number joins the only one there is
        assertEquals(1, groups(f("Storm (2001)", 10), f("Storm (2003) HD", 10), f("Storm 4K", 0)).size)
        // two of them: by its year, else on its own
        assertEquals(listOf(listOf("Storm (2001)", "Storm (2001) HD"), listOf("Storm (2020)"), listOf("Storm")),
            groups(f("Storm (2001)", 10), f("Storm (2020)", 20), f("Storm (2001) HD", 0), f("Storm", 0)))
    }

    /** a bare number at the end may be the title's: "Dracula 2000" is not a version of "Dracula" */
    @Test fun aNumberThatMayBeTheTitles() {
        assertEquals(6, groups(film("Dracula"), film("Dracula 2000"), film("Airport"), film("Airport 1975"), film("Wonder Woman"), film("Wonder Woman 1984")).size)
        assertEquals(listOf(listOf("Dracula 2000", "Dracula 2000 VOSTFR"), listOf("Dracula")), groups(film("Dracula 2000"), film("Dracula 2000 VOSTFR"), film("Dracula")))
        // said for sure once: the year it is
        assertEquals(1, groups(film("Storm"), film("Storm 2010"), film("Storm (2010)")).size)
        assertEquals(1, groups(film("Storm (FR)"), film("Storm (FR) FHD 2010")).size)
        // beside films with a number at TMDB
        fun f(name: String, id: Int) = film(name).also { it.tmdb = id }
        assertEquals(2, groups(f("Dracula", 1), f("Dracula 2000", 0)).size); assertEquals(2, groups(f("Dracula", 0), f("Dracula 2000", 2)).size)
        assertEquals(1, groups(f("Dracula 2000 4K", 0), f("Dracula 2000", 2)).size)
    }

    @Test fun codesInOddPlaces() {
        fun p(name: String) = FilmName.parse(name, 0).let { "${it.key} ${it.year} ${it.tags.sorted().joinToString(",")}" }
        for (s in listOf("|IMAX UHD| Big Wave (2011)", "(AR) FHD Big Wave - 2011", "FHD (AR) Big Wave 2011", "Big Wave (FR) FHD2011", "Big Wave (MULTI) FHD 2011.")) assertTrue(s + " -> " + p(s), p(s).startsWith("bigwave 2011 "))
        assertTrue(p("HD Life").startsWith("hdlife ")); assertTrue(p("SD Gundam").startsWith("sdgundam "))
    }

    @Test fun seriesAreLeftAlone() {
        fun s() = Vod(++n, Vod.SERIES, "Dark", null, "g", null, "$n", null, null, "2017", null, 0, 0)
        val l = listOf(s(), s())
        assertEquals(l, Versions.group(l).films)
    }

    @Test fun labelsSayWhatDiffers() {
        val pls = mapOf(1L to "Home", 2L to "Other")
        fun labels(vararg v: Vod) = Versions.labels(v.toList(), { pls[it.pl] }, "Standard")
        assertEquals(listOf("4K", "Standard", "VOSTFR"), labels(film("FR - Dune 4K"), film("FR - Dune"), film("FR - Dune VOSTFR")))
        assertEquals("4K on both: the playlist alone", listOf("Home", "Other"), labels(film("Dune 4K"), film("Dune 4K", pl = 2)))
        assertEquals(listOf("4K  ·  Home", "Standard  ·  Other"), labels(film("Dune 4K"), film("Dune", pl = 2)))
        assertEquals(listOf("Action", "2021"), labels(film("Dune", group = "FR| Action"), film("Dune", group = "2021")))
        assertEquals(listOf("x", "x  (2)"), labels(film("Dune", group = "x"), film("Dune", group = "x")))
        // the category says it when the name does not
        assertEquals(listOf("4K", "VOSTFR"), labels(film("Dune", group = "FILMS | 4K"), film("Dune", group = "FILMS VOSTFR")))
    }

    @Test fun theFilmOfAPage() {
        val a = film("Dune", "1984"); val b = film("Dune (2021)"); val c = film("Dune 4K", "2021", pl = 2)
        assertEquals(listOf(b, c), Versions.of(b, listOf(a, b, c)))
        assertEquals(listOf(a), Versions.of(a, listOf(a, b, c)))
        val mine = film("Dune", "2021", pl = 3)
        assertEquals(listOf(mine, b, c), Versions.of(mine, listOf(a, b, c)))
    }

    @Test fun theLatestPointIsShared() {
        val a = film("Dune 4K", "2021"); val b = film("Dune", "2021"); val c = film("Heat", "1995")
        fun at(v: Vod, pos: Long) = v.key to com.thoxy.teluma.data.Progress(v.key, pos, 100, v.name, null, v.url!!)
        val g = Versions.group(listOf(a, b, c))
        val p = Versions.share(linkedMapOf(at(c, 5), at(b, 50), at(a, 10)), g.others)
        assertEquals(listOf(50L, 5L), listOf(p[a.key]?.pos, p[c.key]?.pos))
    }

    @Test fun aHugeList() {
        val l = List(100_000) { film("FR - Film number ${it / 3} (${1950 + it / 3 % 70}) ${listOf("4K", "HD", "VOSTFR")[it % 3]}") }
        Versions.group(l.take(3000))
        val t = System.nanoTime()
        assertEquals(33_334, Versions.group(l).films.size)
        assertTrue("${(System.nanoTime() - t) / 1_000_000} ms", System.nanoTime() - t < 3_000_000_000L)
    }
}
