package com.thoxy.teluma

import com.thoxy.teluma.data.Json
import com.thoxy.teluma.data.VodInfo
import com.thoxy.teluma.feature.MetaCache
import com.thoxy.teluma.feature.Omdb
import com.thoxy.teluma.feature.OnlineMeta
import com.thoxy.teluma.feature.OpenSubtitles
import com.thoxy.teluma.feature.Tmdb
import com.thoxy.teluma.player.VodRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** TMDB, OMDb and OpenSubtitles answers (saved fixtures; no network: no public test key exists). */
class OnlineMetaTest {

    @Suppress("UNCHECKED_CAST")
    private fun json(name: String) = Json.parse(javaClass.getResourceAsStream("/vod/$name")!!.reader().readText()) as Map<String, Any?>

    @Test fun cleanTitles() {
        assertEquals("Inception" to "2010", OnlineMeta.cleanTitle("FR - Inception (2010) 4K"))
        assertEquals("Inception" to "2010", OnlineMeta.cleanTitle("|FR| Inception (2010)"))
        assertEquals("La Casa de Papel" to null, OnlineMeta.cleanTitle("[VOSTFR] La Casa de Papel FHD"))
        assertEquals("Dune Part Two" to "2024", OnlineMeta.cleanTitle("EN: Dune Part Two 2024 MULTI"))
        assertEquals("Amélie" to "2001", OnlineMeta.cleanTitle("Amélie [2001]"))
        assertEquals("Blade Runner 2049" to "2017", OnlineMeta.cleanTitle("Blade Runner 2049 (2017)"))
        assertEquals("Le Bureau des légendes" to null, OnlineMeta.cleanTitle("Le Bureau des légendes"))
        assertEquals("1917" to null, OnlineMeta.cleanTitle("1917"))
        assertEquals("amelie", OnlineMeta.fold("Amélie!"))
    }

    @Test fun tmdbMovie() {
        assertEquals(27205L, Tmdb.pick(json("tmdb_search_movie.json"), "Inception", "2010", series = false))
        assertNull(Tmdb.pick(mapOf("results" to emptyList<Any>()), "x", null, false))
        val h = Tmdb.details(json("tmdb_movie.json"), series = false)!!
        assertEquals("Inception", h.title)
        assertEquals("2010", h.year)
        assertEquals("Action, Science-Fiction, Aventure", h.genre)
        assertEquals("Leonardo DiCaprio, Joseph Gordon-Levitt, Ken Watanabe, Tom Hardy, Elliot Page, Dileep Rao", h.cast)
        assertEquals("Christopher Nolan", h.director)
        assertEquals("8.4", h.rating)
        assertEquals("tt1375666", h.imdbId)
        assertEquals(148, h.runtimeMin)
        assertEquals("https://image.tmdb.org/t/p/w500/aej3LRUga5rhgkmRP6XMFw3ejbl.jpg", h.poster)
        assertEquals("https://image.tmdb.org/t/p/w1280/8ZTVqvKDQ8emSGUEMjsS4yHAwrp.jpg", h.backdrop)
    }

    @Test fun tmdbSeries() {
        // the series named exactly so and of that year, not the first result
        assertEquals(70523L, Tmdb.pick(json("tmdb_search_tv.json"), "Dark", "2017", series = true))
        assertEquals(70523L, Tmdb.pick(json("tmdb_search_tv.json"), "dark", null, series = true))
        val h = Tmdb.details(json("tmdb_tv.json"), series = true)!!
        assertEquals("Dark", h.title)
        assertEquals("Baran bo Odar, Jantje Friese", h.director)
        assertEquals("Crime, Drame, Mystère", h.genre)
        assertEquals("tt5753856", h.imdbId)
        assertEquals(60, h.runtimeMin)
    }

    @Test fun tmdbAddresses() {
        val (u, hdr) = Tmdb.url("0123456789abcdef", Tmdb.searchPath(false, "Amélie", "2001", "fr-FR"))
        assertEquals("https://api.themoviedb.org/3/search/movie?query=Am%C3%A9lie&language=fr-FR&include_adult=false&year=2001&api_key=0123456789abcdef", u)
        assertTrue(hdr.isEmpty())
        // a v4 token goes in a header, never in the address
        val (u4, h4) = Tmdb.url("eyJhbGciOi.x.y", Tmdb.detailsPath(true, 70523, "en-US"))
        assertEquals("https://api.themoviedb.org/3/tv/70523?language=en-US&append_to_response=credits,external_ids", u4)
        assertEquals("Bearer eyJhbGciOi.x.y", h4["Authorization"])
        // the cache never keeps the viewer's key
        assertEquals("https://api.themoviedb.org/3/search/movie?query=x&year=2001", MetaCache.cacheKey("https://api.themoviedb.org/3/search/movie?query=x&year=2001&api_key=SECRET"))
        assertEquals("https://www.omdbapi.com/?t=Dark&type=series&plot=full", MetaCache.cacheKey(Omdb.url("SECRET", true, "Dark", null, null)))
    }

    @Test fun omdb() {
        val h = Omdb.parse(json("omdb_movie.json"))!!
        assertEquals("IMDb 8.8  •  RT 87%  •  MC 74", h.ratings)
        assertEquals("8.8", h.rating)
        assertEquals("tt1375666", h.imdbId)
        assertEquals("Leonardo DiCaprio, Joseph Gordon-Levitt, Elliot Page", h.cast)
        assertEquals(148, h.runtimeMin)
        val s = Omdb.parse(json("omdb_series.json"))!!
        assertEquals("2017", s.year)
        assertEquals("Baran bo Odar, Jantje Friese", s.director)
        assertEquals("IMDb 8.7", s.ratings)
        assertNull(Omdb.parse(json("omdb_notfound.json")))
        assertEquals("https://www.omdbapi.com/?apikey=K&i=tt1375666&type=movie&plot=full", Omdb.url("K", false, "Inception", "2010", "tt1375666"))
    }

    @Test fun mergeOnlyFillsWhatIsMissing() {
        val provider = VodInfo(plot = null, genre = "Science fiction", cast = null, director = null, duration = null, backdrop = null, year = "2010", rating = "7.0")
        assertTrue(OnlineMeta.poor(provider))
        assertTrue(OnlineMeta.poor(null))
        val tmdb = Tmdb.details(json("tmdb_movie.json"), false)!!
        val omdb = Omdb.parse(json("omdb_movie.json"))!!
        val m = OnlineMeta.merge(provider, listOf(tmdb, omdb))!!
        assertEquals("the provider's own values stay", "Science fiction", m.genre)
        assertEquals("7.0", m.rating)
        assertEquals("Cobb, un voleur expérimenté dans l'art périlleux de l'extraction…", m.plot)
        assertEquals("Christopher Nolan", m.director)
        assertEquals(tmdb.backdrop, m.backdrop)
        assertEquals(148 * 60, m.durationSec)
        assertEquals("IMDb 8.8  •  RT 87%  •  MC 74", m.ratings)
        assertFalse(OnlineMeta.poor(m))
        // nothing found: the provider's as it was
        assertEquals(provider, OnlineMeta.merge(provider, emptyList()))
        // no poster to put behind it: the poster
        val noBackdrop = OnlineMeta.merge(null, listOf(omdb))!!
        assertEquals("https://m.media-amazon.com/images/M/MV5B.jpg", noBackdrop.backdrop)
    }

    // ---- OpenSubtitles

    @Test fun openSubtitlesSearchAddress() {
        val movie = OpenSubtitles.searchUrl(VodRef(null, "FR - Inception (2010) 4K", null), listOf("fr", "en"), null)
        assertEquals("${OpenSubtitles.API}/subtitles?languages=en,fr&query=inception&type=movie&year=2010", movie)
        val byId = OpenSubtitles.searchUrl(VodRef(null, "Inception", "2010"), listOf("fr", "en"), "tt1375666")
        assertEquals("${OpenSubtitles.API}/subtitles?imdb_id=1375666&languages=en,fr&type=movie", byId)
        val ep = OpenSubtitles.searchUrl(VodRef("1|v:9", "Dark", "2017", 2, 5), listOf("de"), null)
        assertEquals("${OpenSubtitles.API}/subtitles?episode_number=5&languages=de&query=dark&season_number=2&type=episode", ep)
        val epId = OpenSubtitles.searchUrl(VodRef("1|v:9", "Dark", null, 1, 1), listOf("en"), "tt5753856")
        assertEquals("${OpenSubtitles.API}/subtitles?episode_number=1&languages=en&parent_imdb_id=5753856&season_number=1&type=episode", epId)
    }

    @Test fun openSubtitlesResults() {
        val l = OpenSubtitles.parseSearch(json("opensubtitles_search.json"), listOf("fr", "en"))
        // French first (the most downloaded first), then English; a result without a file is left out
        assertEquals(listOf(6100002L, 6100001L, 5274788L), l.map { it.fileId })
        assertTrue(l[0].hearingImpaired)
        assertEquals("Inception.2010.MULTi.1080p", l[0].release)
        assertEquals("en", l[2].lang)
        assertTrue(OpenSubtitles.parseSearch(mapOf("data" to emptyList<Any>()), listOf("fr")).isEmpty())
        assertTrue(OpenSubtitles.parseSearch(null, listOf("fr")).isEmpty())
        val (link, _) = OpenSubtitles.parseDownload(json("opensubtitles_download.json"))
        assertEquals("https://www.opensubtitles.com/download/901A6E2DAA3FB9C1/subfile/inception.fr.srt", link)
        val (none, msg) = OpenSubtitles.parseDownload(json("opensubtitles_quota.json"))
        assertNull(none)
        assertTrue(msg!!.startsWith("You have downloaded your allowed 5 subtitles"))
    }
}
