package com.thoxy.teluma

import com.thoxy.teluma.data.Catalogue
import com.thoxy.teluma.data.Json
import com.thoxy.teluma.data.Vod
import com.thoxy.teluma.feature.TraktImport
import com.thoxy.teluma.feature.TraktImport.Here
import com.thoxy.teluma.feature.TraktImport.Mark
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The answers are written after the documentation of the API (2026: watched lists by page, seasons with extended=progress). */
class TraktImportTest {
    private fun list(s: String) = Json.parse(s) as List<*>
    private val hour = 3_600_000L
    private val now = 1_800_000_000_000L

    private val movies = """[{"plays":2,"last_watched_at":"2026-05-01T20:00:00.000Z","movie":{"title":"Amelie","original_title":"Le Fabuleux Destin d'Amélie Poulain","year":2001,"ids":{"trakt":1,"tmdb":194}}},
        {"last_watched_at":"2026-05-02T20:00:00.000Z","movie":{"title":"Dune","year":2021,"ids":{"trakt":2}}}]"""
    private val shows = """[{"last_watched_at":"2026-05-03T20:00:00.000Z","show":{"title":"Dark","year":2017,"ids":{"trakt":1}},
        "seasons":[{"number":1,"episodes":[{"number":1,"last_watched_at":"2026-05-03T20:00:00.000Z"},{"number":2,"last_watched_at":"2026-05-03T20:00:00.000Z"}]},{"number":2,"episodes":[{"number":1}]}]}]"""
    private val playback = """[{"progress":40.5,"paused_at":"2026-06-01T20:00:00.000Z","type":"movie","movie":{"title":"Dune","year":2021,"runtime":155,"ids":{"trakt":2}}},
        {"progress":10,"paused_at":"2026-04-01T20:00:00.000Z","type":"movie","movie":{"title":"Amelie","year":2001,"ids":{"trakt":1}}},
        {"progress":50,"paused_at":"2026-06-02T20:00:00.000Z","type":"episode","episode":{"season":2,"number":2,"title":"x","runtime":50},"show":{"title":"Dark","year":2017,"ids":{"trakt":1}}},
        {"progress":0,"paused_at":"2026-06-02T20:00:00.000Z","type":"movie","movie":{"title":"Zero","year":2017,"ids":{"trakt":9}}}]"""

    private fun known() = TraktImport.Known().also { TraktImport.watched(list(movies), it); TraktImport.watched(list(shows), it); TraktImport.begun(list(playback), it) }

    @Test fun whatTheSiteKnowsPerTitle() {
        val t = known().titles.values.toList()
        assertEquals(listOf("Amelie", "Dune", "Dark"), t.map { it.names[0] })
        // begun before it was last seen whole: seen
        assertEquals(0.0, t[0].film!!.percent, 0.0)
        // begun again since
        t[1].film!!.let { assertEquals(40.5, it.percent, 0.0); assertEquals(155 * 60_000L, it.runtimeMs) }
        // a film and a series may have the same number
        assertTrue(t[2].series)
        assertEquals(setOf(1 to 1, 1 to 2, 2 to 1, 2 to 2), t[2].eps.keys)
        // an episode without its own date takes the series'
        assertEquals(t[2].eps[1 to 1]!!.at, t[2].eps[2 to 1]!!.at)
        assertEquals(50.0, t[2].eps[2 to 2]!!.percent, 0.0)
        assertEquals(t[2].eps[2 to 2]!!.at, t[2].latest)
    }

    @Test fun matchedByBothNamesAndTheYear() {
        fun v(pl: Long, kind: Int, name: String, year: String?) = Vod(0, kind, name, null, "g", "u$pl$name", null, null, null, year, null, 0, 0).also { it.pl = pl }
        val fr = v(1, Vod.MOVIE, "FR - Le Fabuleux Destin d'Amélie Poulain (2001) HD", null)
        val dune = v(1, Vod.MOVIE, "Dune 4K", "2021"); val old = v(1, Vod.MOVIE, "Dune", "1984")
        val dark = v(1, Vod.SERIES, "Dark", "2017"); val film = v(1, Vod.MOVIE, "Dark", "2017")
        val got = Catalogue.match(known().titles.values.map { it.wanted() }, listOf(fr, dune, old, dark, film)).mapKeys { (it.key.tag as TraktImport.Title).names[0] }
        assertEquals(listOf(fr), got["Amelie"]); assertEquals(listOf(dune), got["Dune"]); assertEquals(listOf(dark), got["Dark"])
        // found under the name TMDB gives in the viewer's language
        val t = known().titles.values.first { it.names[0] == "Dune" }
        assertEquals(1, Catalogue.match(listOf(t.wanted(listOf("Dune : Première partie"))), listOf(v(1, Vod.MOVIE, "Dune Première partie", "2021"))).size)
    }

    @Test fun seenThereIsSeenHere() {
        assertEquals(Triple(2 * hour, 2 * hour, 500L), TraktImport.merge(Mark(500), null, 2 * hour, now))
        // no length known: a mark all the same
        assertEquals(Triple(1L, 1L, 500L), TraktImport.merge(Mark(500), null, 0, now))
        // begun here before: seen since
        assertNotNull(TraktImport.merge(Mark(hour), Here(1000, 2 * hour, 5), 0, now))
        // begun again here since: the point here stays
        assertNull(TraktImport.merge(Mark(hour), Here(1000, 2 * hour, 2 * hour), 0, now))
        // seen here already: not written again
        assertNull(TraktImport.merge(Mark(hour), Here(2 * hour, 2 * hour, 5), 0, now))
        // a date to come is now
        assertEquals(now, TraktImport.merge(Mark(now + hour), null, 0, now)!!.third)
    }

    @Test fun aPointOnlyWhenNewerThanOurs() {
        assertEquals(Triple(hour, 2 * hour, hour), TraktImport.merge(Mark(hour, 50.0), null, 2 * hour, now))
        assertEquals(hour, TraktImport.merge(Mark(hour, 50.0, 2 * hour), null, 0, now)!!.first)
        assertNull(TraktImport.merge(Mark(hour, 50.0), null, 0, now))
        assertNull(TraktImport.merge(Mark(hour, 50.0), Here(1000, 2 * hour, hour + 1), 0, now))
        // what this app told the site comes back a moment later
        assertNull(TraktImport.merge(Mark(hour, 50.0), Here(1000, 2 * hour, hour - 2000), 0, now))
        // seen here stays seen
        assertNull(TraktImport.merge(Mark(hour, 50.0), Here(2 * hour, 2 * hour, 5), 0, now))
    }

    @Test fun episodesMarkedTogetherKeepTheirOrder() {
        val l = TraktImport.ordered(mapOf((2 to 1) to Mark(100), (1 to 2) to Mark(100), (1 to 1) to Mark(100), (1 to 3) to Mark(50)))
        assertEquals(listOf(1 to 1, 1 to 2, 1 to 3, 2 to 1), l.map { it.first })
        assertEquals(listOf(100L, 101L, 50L, 102L), l.map { it.second.at })
    }

    @Test fun theWatchlist() {
        val l = TraktImport.watchlist(list("""[{"listed_at":"2026-02-01T00:00:00.000Z","type":"movie","movie":{"title":"B","year":2000,"ids":{"trakt":5}}},
            {"listed_at":"2026-01-01T00:00:00.000Z","type":"episode","episode":{"season":1,"number":2},"show":{"title":"A","year":2001,"ids":{"trakt":5}}},
            {"listed_at":"2026-03-01T00:00:00.000Z","type":"show","show":{"title":"A","year":2001,"ids":{"trakt":5}}},{"type":"person"}]"""))
        assertEquals(listOf("A" to true, "B" to false), l.map { it.names[0] to it.series })
    }

    @Test fun oneVersionPerPlaylist() {
        fun v(pl: Long, name: String) = Vod(0, Vod.MOVIE, name, null, "g", "u$name", null, null, null, null, null, 0, 0).also { it.pl = pl }
        val l = listOf(v(1, "a"), v(1, "b"), v(2, "c"))
        assertEquals(listOf("b", "c"), TraktImport.perPlaylist(l) { it.name == "b" }.map { it.name })
    }
}
