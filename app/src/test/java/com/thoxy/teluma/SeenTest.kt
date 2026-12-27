package com.thoxy.teluma

import com.thoxy.teluma.data.Episode
import com.thoxy.teluma.feature.NextUp
import com.thoxy.teluma.feature.Seen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SeenTest {
    @Test fun aSeasonMarkedSeenGoesOnWithTheNextOne() {
        val eps = (1..4).map { Episode("$it", if (it < 4) 1 else 2, it, "E$it", "u$it", null, null, if (it == 2) 0 else 1500) }
        val points = Seen.points(eps.take(3).map { Seen.Title(it.key, it.title, null, it.url, it.durationSec) }, 1000)
        // seen, of unknown length too, and dated in their order
        assertTrue(points.all { it.first.watched })
        assertEquals(listOf(998L, 999L, 1000L), points.map { it.second })
        assertEquals("u4", NextUp.of(eps, points.sortedByDescending { it.second }.map { it.first })!!.url)
    }
}
