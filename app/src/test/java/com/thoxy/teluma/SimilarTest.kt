package com.thoxy.teluma

import com.thoxy.teluma.data.Vod
import com.thoxy.teluma.feature.Similar
import org.junit.Assert.assertEquals
import org.junit.Test

class SimilarTest {
    private fun v(id: Long, name: String, year: String? = null, rating: String? = null, group: String = "Drama", also: List<String> = emptyList()) =
        Vod(id, Vod.MOVIE, name, null, group, "http://x/$id", "$id", null, rating, year, null, 0, 0, also)

    @Test fun leavesOutTheTitleAndItsOtherVersions() {
        val me = v(1, "Dune (2021)", "2021")
        val l = Similar.pick(me, listOf(me, v(2, "Dune (2021)", "2021"), v(3, "Arrival (2016)", "2016"), v(4, "ARRIVAL", "2016")))
        assertEquals(1, l.size)
    }

    @Test fun sharedCategoriesThenRatingThenYears() {
        val me = v(1, "A", "2020", also = listOf("Space"))
        val l = Similar.pick(me, listOf(v(2, "Old", "1960", "7"), v(3, "New", "2019", "7"), v(4, "Best", "2020", "9,1"), v(5, "Both", "2020", "2", also = listOf("Space"))))
        assertEquals(listOf("Both", "Best", "New", "Old"), l.map { it.name })
    }

    @Test fun keepsToTheNumberAsked() = assertEquals(3, Similar.pick(v(1, "A"), (2L..30L).map { v(it, "T$it", rating = "nan") }, 3).size)
}
