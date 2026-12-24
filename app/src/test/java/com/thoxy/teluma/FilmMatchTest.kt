package com.thoxy.teluma

import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.FilmMatch
import com.thoxy.teluma.data.LiveFallback
import com.thoxy.teluma.data.Vod
import com.thoxy.teluma.feature.RecordingExport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The same film, or the same channel, in lists that name them their own way. */
class FilmMatchTest {
    private var ids = 0L
    private fun film(name: String, year: String? = null, kind: Int = Vod.MOVIE) = Vod(++ids, kind, name, null, "g", "http://h/$ids.mkv", "$ids", "mkv", null, year, null, 0, 0)

    @Test fun titleAndYear() {
        val a = film("FR - Dune (2021) 4K"); val b = film("Dune", "1984"); val c = film("Dune"); val d = film("Dune: Part Two", "2024"); val s = film("Dune", "2021", Vod.SERIES)
        val all = listOf(a, b, c, d, s)
        assertEquals(listOf(a), FilmMatch.byTitle("Dune", "2021", all))
        assertEquals("no year said by the other device", listOf(a, b, c), FilmMatch.byTitle("Dune", null, all))
        assertEquals("a film without its year may be that one", listOf(c), FilmMatch.byTitle("Dune", "1999", all))
    }

    @Test fun lengthTellsNamesakes() {
        val a = film("Dune", "2021"); val b = film("Dune", "1984"); val c = film("Dune")
        val len = mapOf(a to 9_300, b to 8_200, c to 0)
        assertEquals(listOf(b), FilmMatch.byLength(8_230, listOf(a, b, c)) { len.getValue(it) })
        assertEquals("none lasts that long: the unknown one", listOf(c), FilmMatch.byLength(5_000, listOf(a, b, c)) { len.getValue(it) })
        assertEquals("nothing to compare", 3, FilmMatch.byLength(0, listOf(a, b, c)) { len.getValue(it) }.size)
    }

    @Test fun asksWhenUnsure() {
        val a = film("Dune", "2021"); val b = film("Dune 4K", "2021"); val c = film("Dune", "1984"); val d = film("Dune")
        assertEquals(a, FilmMatch.sure(listOf(a)))
        assertEquals("copies of one film", a, FilmMatch.sure(listOf(a, b)))
        assertNull(FilmMatch.sure(listOf(a, c)))
        assertNull(FilmMatch.sure(listOf(a, d)))
        assertNull(FilmMatch.sure(emptyList()))
    }

    private fun ch(name: String, pl: Long, epg: String = "", url: String = "http://h/${++ids}") = Channel(++ids, 1, name, null, "g", url, epg, null, 0, null, null, "k$ids", null).also { it.pl = pl }

    @Test fun otherSourcesOfAChannel() {
        val c = ch("FR| TF1 HD", 1, "tf1.fr")
        val hd = ch("TF1 FHD", 1); val other = ch("TF1", 2); val byId = ch("La Une", 2, "TF1.fr"); val no = ch("France 2", 2); val same = ch("TF1", 3, url = c.url); val twice = ch("TF1", 3, url = other.url)
        assertEquals(listOf(hd, other, byId), LiveFallback.sources(c, listOf(c, hd, other, byId, no, same, twice)))
    }

    @Test fun fileNames() {
        assertEquals("AC DC live 2026-12-24 20.00.ts", RecordingExport.fileName("AC/DC: live?", "2026-12-24 20.00", "ts"))
        assertEquals("2026-12-24 20.00.mp4", RecordingExport.fileName("...", "2026-12-24 20.00", "mp4"))
    }
}
