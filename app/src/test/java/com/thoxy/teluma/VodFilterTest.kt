package com.thoxy.teluma

import com.thoxy.teluma.data.Vod
import com.thoxy.teluma.data.VodFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VodFilterTest {
    private var n = 0L
    private fun film(name: String, year: String? = null, rating: String? = null, genre: String? = null) =
        Vod(++n, Vod.MOVIE, name, null, "g", null, "$n", null, rating, year, null, 0, 0).also { it.genre = genre }
    private fun names(f: VodFilter, vararg v: Vod) = f.apply(v.toList()).map { it.name }

    private val a = film("Alpha", "2021", "7.4", "Drama, Science-Fiction")
    private val b = film("Beta (1999)", null, "6,9", "science fiction / Action & Adventure")
    private val c = film("Gamma", "1944-03-01", null, "Comédie")
    private val d = film("Delta 2049")

    @Test fun genreWhateverItsSpelling() {
        assertEquals(listOf("Alpha", "Beta (1999)"), names(VodFilter("Science Fiction"), a, b, c, d))
        assertEquals(listOf("Gamma"), names(VodFilter("COMEDIE"), a, b, c, d))
        assertEquals(listOf("Beta (1999)"), names(VodFilter("Action & Adventure"), a, b, c, d))
        assertEquals(emptyList<String>(), names(VodFilter("Action"), a, b, c, d))
    }

    @Test fun yearFromTheListOrTheName() {
        assertEquals(listOf(2021, 1999, 1944, 0), listOf(a, b, c, d).map { VodFilter.yearOf(it) })
        assertEquals(2001, VodFilter.yearOf(film("X (2001) (VF)")))
        assertEquals(0, VodFilter.yearOf(film("X (12345)")))
        assertEquals(listOf("Beta (1999)"), names(VodFilter(from = 1990, to = 1999), a, b, c, d))
        // a title without a year is in no span, not in the oldest one either
        assertEquals(listOf("Gamma"), names(VodFilter(from = 0, to = 1949), a, b, c, d))
    }

    @Test fun yearAfterATag() {
        for (n in listOf("Xy (FR) FHD 2021", "فيلم (AR) FHD 2021", "Xy - 2021", "|FR| Xy | 2021", "Xy (FR) 2021")) assertEquals(n, 2021, VodFilter.yearIn(n))
        // the number may be the title's own
        for (n in listOf("Class of 1984", "Space 1999", "2012", "X-2021", "X 12021", "|FR| 2040", "(FR) 1917", "FR - 1917", "|FR| | 1917", "[4K] 2012", "4K 2012")) assertEquals(n, 0, VodFilter.yearIn(n))
        // too few years to choose by
        assertTrue(VodFilter.facets(listOf(a) + List(9) { film("x$it") }, 2021).years.isEmpty())
    }

    @Test fun oneGenreInEveryLanguage() {
        val l = listOf(film("1", genre = "Drame"), film("2", genre = "Dramma, Crimen"), film("3", genre = "دراما"), film("4", genre = "Drame, Krimi"), film("5", genre = "\uFEA9\uFEAD\u0627\uFEE3\u0627"))
        assertEquals(5, VodFilter("Drama").apply(l).size)
        val g = VodFilter.facets(l, 2021).genres
        assertEquals(2, g.size); assertEquals("Drame", g[0])
    }

    @Test fun ratingWithAComma() {
        assertEquals(listOf("Alpha", "Beta (1999)"), names(VodFilter(rating = 6), a, b, c, d))
        assertEquals(listOf("Alpha"), names(VodFilter(rating = 7), a, b, c, d))
        assertEquals(listOf("Alpha"), names(VodFilter("drama", 2020, 2029, 7), a, b, c, d))
    }

    @Test fun keptAsText() {
        val f = VodFilter.decode(VodFilter("Action | x", 1990, 1999, 7).encode())
        assertEquals("Action | x", f.genre); assertEquals(1990..1999, f.years); assertEquals(7, f.rating)
        assertEquals("", VodFilter.NONE.encode())
        for (s in listOf("", "junk", "1|2")) assertFalse(VodFilter.decode(s).on)
        assertFalse(f.with(genre = "", years = 0..0, rating = 0).on)
    }

    @Test fun onlyChoicesWithTitles() {
        val f = VodFilter.facets(listOf(a, b, c, d), 2021)
        assertEquals("science fiction", VodFilter.genreKey(f.genres[0]))
        assertEquals(4, f.genres.size)
        assertEquals(listOf(2021..2021, 2020..2029, 1990..1999, 0..1949), f.years)
        assertEquals(listOf(7, 6, 5), f.ratings)
        // genres too rare to be told apart by
        assertTrue(VodFilter.facets(listOf(a) + List(9) { film("x$it") }, 2021).genres.isEmpty())
        assertTrue(VodFilter.facets(listOf(d), 2021).none)
    }

    @Test fun aHugeList() {
        val l = List(100_000) { film("Film $it (${1950 + it % 70})", null, "${it % 10}.5", listOf("Drama, Crime", "Action", null)[it % 3]) }
        VodFilter.facets(l, 2024); VodFilter("Drama").apply(l)
        val t = System.nanoTime()
        val f = VodFilter.facets(l, 2024)
        assertEquals(33_334, VodFilter("Crime").apply(l).size)
        assertTrue("${(System.nanoTime() - t) / 1_000_000} ms", System.nanoTime() - t < 2_000_000_000L)
        assertEquals("Action", f.genres.first { it == "Action" })
    }
}
