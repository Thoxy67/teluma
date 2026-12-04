package com.thoxy.teluma

import com.thoxy.teluma.data.Json
import com.thoxy.teluma.data.MediaSegment
import com.thoxy.teluma.feature.IntroDb
import com.thoxy.teluma.feature.IntroMark
import com.thoxy.teluma.feature.Skips
import com.thoxy.teluma.player.VodRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** IntroDB answers (the sample of its docs, and two real answers saved on 2026-12-03) and the submission body. */
class IntroDbTest {
    @Suppress("UNCHECKED_CAST")
    private fun json(name: String) = Json.parse(javaClass.getResourceAsStream("/vod/$name")!!.reader().readText()) as Map<String, Any?>
    private fun seg(t: Int, a: Long, b: Long) = MediaSegment(t, a, b)

    @Test fun addresses() {
        assertEquals("https://api.introdb.app/segments?imdb_id=tt0903747&season=1&episode=1", IntroDb.url("tt0903747", 1, 1))
        assertEquals("https://api.introdb.app/segments?imdb_id=tt1375666&is_movie=true", IntroDb.url("tt1375666", 0, 0))
    }

    @Test fun episodeWithAnIntro() {
        val r = IntroDb.parse(json("introdb_tv.json"))
        assertEquals(listOf(seg(MediaSegment.INTRO, 2_500, 58_000)), r.segments)
        assertEquals(setOf(MediaSegment.RECAP), r.absent)
    }

    @Test fun everySegmentType() {
        val r = IntroDb.parse(json("introdb_tv_full.json"))
        // the scene after the credits is offered like the credits (it ends the episode)
        assertEquals(listOf(seg(MediaSegment.RECAP, 0, 61_000), seg(MediaSegment.INTRO, 95_200, 163_400),
            seg(MediaSegment.CREDITS, 2_950_000, 3_010_500), seg(MediaSegment.CREDITS, 3_010_500, 3_060_000)), r.segments)
        assertTrue(r.absent.isEmpty())
    }

    @Test fun noIntroFlagWinsOverTheSeriesMark() {
        // real answer: Breaking Bad S1E1 has no intro (cold open), its credits are timed
        val r = IntroDb.parse(json("introdb_tv_nointro_live.json"))
        assertEquals(listOf(seg(MediaSegment.CREDITS, 3_431_000, 3_500_000)), r.segments)
        assertEquals(setOf(MediaSegment.INTRO, MediaSegment.RECAP), r.absent)
        val mark = IntroMark(0, 60_000)
        assertNull("confirmed no intro: the series' mark is not offered", Skips.at(30_000, r.segments, mark, r.absent))
        assertEquals(MediaSegment.INTRO, Skips.at(30_000, r.segments, mark, emptySet())!!.type)
        assertEquals(MediaSegment.CREDITS, Skips.at(3_450_000, r.segments, mark, r.absent)!!.type)
    }

    @Test fun movie() {
        val r = IntroDb.parse(json("introdb_movie_live.json"))
        assertEquals(listOf(seg(MediaSegment.CREDITS, 8_455_452, 8_888_260)), r.segments)
        assertTrue(r.absent.isEmpty())
        assertTrue(IntroDb.parse(mapOf()).segments.isEmpty())
        assertTrue(IntroDb.parse(null).isEmpty)
    }

    @Test fun submissionBody() {
        val ep = IntroDb.submission(VodRef("1|v:9", "Breaking Bad", "2008", 1, 2, "tt0903747", "1396"), "tt0903747", 2_500, 58_000)
        assertEquals("""{"segment_type":"intro","imdb_id":"tt0903747","season":1,"episode":2,"start_sec":2.5,"end_sec":58.0,"tmdb_id":1396}""", Json.write(ep).toString())
        val mv = IntroDb.submission(VodRef(null, "Inception", "2010"), "tt1375666", 0, 90_000)
        assertEquals("""{"segment_type":"intro","imdb_id":"tt1375666","is_movie":true,"start_sec":0.0,"end_sec":90.0}""", Json.write(mv).toString())
    }
}
