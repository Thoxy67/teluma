package com.thoxy.teluma

import com.thoxy.teluma.data.Catalogue
import com.thoxy.teluma.data.Catalogue.Wanted
import com.thoxy.teluma.data.Json
import com.thoxy.teluma.data.Vod
import com.thoxy.teluma.feature.Credits
import com.thoxy.teluma.feature.asMap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Sagas and actors (answers of TMDB written by hand after its documentation), and what the catalogue has of them. */
class CreditsTest {
    private var n = 0L
    private fun title(name: String, year: String?, kind: Int = Vod.MOVIE, series: String? = null) =
        Vod(++n, kind, name, null, "g", "http://h/$n", "$n", null, null, year, series, 0, 0).also { it.pl = 1 }
    private fun json(s: String) = Json.parse(s).asMap()
    private fun Map<Wanted, List<Vod>>.names() = entries.associate { it.key.names[0] to it.value.map { v -> v.name } }

    @Test fun aSagaInItsOrder() {
        val w = Credits.saga(json("""{"id":1,"parts":[{"id":3,"title":"Alien 3","original_title":"Alien³","release_date":"1992-05-22"},{"id":9,"title":"Alien 9","release_date":""},
            {"id":1,"title":"Alien, le huitième passager","original_title":"Alien","release_date":"1979-05-25"},{"id":2,"title":"Aliens, le retour","original_title":"Aliens","release_date":"1986-07-18"}]}"""))
        assertEquals(listOf(1979, 1986, 1992, 0), w.map { it.year })
        val catalogue = listOf(title("FR - Alien 3 (1992) HD", null), title("Alien", "1979"), title("Alien VOSTFR", "1979"), title("Aliens", "2003"), title("Alienoid", "2022"))
        // in the order of release, whatever the name used; a namesake of another year is not it
        assertEquals(listOf("Alien", "FR - Alien 3 (1992) HD"), Catalogue.titles(w, Catalogue.match(w, catalogue)).map { it.name })
    }

    @Test fun aPersonsWork() {
        val w = Credits.work(json("""{"id":5,"cast":[
            {"id":10,"media_type":"tv","name":"Dark","original_name":"Dark","first_air_date":"2017-12-01","character":"Jonas"},
            {"id":11,"media_type":"tv","name":"The Late Show","first_air_date":"2015-09-08","character":"Self - Guest"},
            {"id":12,"media_type":"movie","title":"Heat","original_title":"Heat","release_date":"1995-12-15","character":"Neil"},
            {"id":12,"media_type":"movie","title":"Heat","original_title":"Heat","release_date":"1995-12-15","character":"Voice"}]}"""))
        assertEquals(listOf("Heat", "Dark"), w.map { it.names[0] })
        val catalogue = listOf(title("Dark", "2017"), title("Dark", "2017", Vod.SERIES), title("S01 E01", null, Vod.EPISODE, "Dark"), title("Heat", "1995", Vod.SERIES))
        assertEquals("a film is not a series of the same name; an M3U series counts when none is dated", mapOf("Dark" to listOf("Dark")), Catalogue.match(w, catalogue).names())
        assertEquals(Vod.SERIES, Catalogue.match(w, catalogue).values.single().single().kind)
    }

    @Test fun yearsOfOtherCountries() {
        fun found(year: Int, vararg v: Vod) = Catalogue.match(listOf(Wanted(listOf("Dune"), year, false)), v.toList()).values.flatten().map { it.year }
        assertEquals(listOf("2021"), found(2021, title("Dune", "2021"), title("Dune", "1984"), title("Dune", null)))
        assertEquals(listOf("2022"), found(2021, title("Dune", "2022"), title("Dune", null)))
        assertEquals(listOf<String?>(null), found(2021, title("Dune", "1984"), title("Dune", null)))
        assertEquals(emptyList<String>(), found(2021, title("Dune", "1984")))
        assertEquals(2, found(0, title("Dune", "1984"), title("Dune", "2021")).size)
    }

    @Test fun castAndSaga() {
        val x = Credits.extras(json("""{"id":348,"belongs_to_collection":{"id":8091,"name":"Alien - Saga"},"credits":{"cast":[{"id":10205,"name":"Sigourney Weaver","character":"Ripley"},{"name":"Nobody"}]}}"""))!!
        assertEquals(8091L to "Alien - Saga", x.saga)
        assertEquals(listOf("Sigourney Weaver" to "Ripley"), x.cast.map { it.name to it.role })
        assertNull(Credits.extras(json("""{"id":1,"belongs_to_collection":null}"""))!!.saga)
        assertNull(Credits.extras(json("{}")))
    }
}
