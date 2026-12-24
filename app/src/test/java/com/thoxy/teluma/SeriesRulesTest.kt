package com.thoxy.teluma

import com.thoxy.teluma.data.Db
import com.thoxy.teluma.data.Xmltv
import com.thoxy.teluma.feature.SeriesRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a rule "record the series" plans out of the guide (IMP-22). */
class SeriesRulesTest {
    private val min = 60_000L
    private val hour = 60 * min
    private val now = 1_000 * hour
    private val before = 2 * min
    private val after = 5 * min
    private val rule = Db.RecRule(7, 1, "x:1", "One", "The Show")

    private fun air(h: Int, title: String = "The Show", ep: Int = 0) = Db.Airing(now + h * hour, now + h * hour + 50 * min, title, ep)
    private fun rec(a: Db.Airing, state: Int = Db.Recording.SCHEDULED, by: Long = 7, id: Long = 1, shift: Long = 0) =
        Db.Recording(id, 1, "x:1", "One", a.title, a.start - before + shift, a.stop + after + shift, "", null, state, 0, by, a.ep)
    private fun change(guide: List<Db.Airing>, recs: List<Db.Recording> = emptyList(), r: Db.RecRule = rule) = SeriesRules.change(r, guide, recs, now, before, after)

    @Test fun titlesOfOneSeries() {
        for (t in listOf("THE SHOW", "The Show (R)", "The Show S02E05", "The Show S02E05 - The end", "The Show 2x05", "The Show: Episode 12", "The Show [HD] (New)", "Thé Show"))
            assertEquals(t, SeriesRules.key("The Show"), SeriesRules.key(t))
        for (t in listOf("The Show Extra", "Show", "The Shows")) assertNotEquals(t, SeriesRules.key("The Show"), SeriesRules.key(t))
        // a title that is only an episode, a number or signs stays itself
        assertTrue(listOf("S01E01", "24", "(1)", "???").map { SeriesRules.key(it) }.let { k -> k.none { it.isEmpty() } && k.toSet().size == 4 })
    }

    @Test fun comingAiringsArePlannedOnce() {
        val guide = listOf(air(-1), air(1), air(2, "News"), air(25))
        val c = change(guide)
        assertEquals(listOf(now + hour, now + 25 * hour), c.add.map { it.start })
        assertTrue(c.move.isEmpty() && c.drop.isEmpty())
        // the next update finds them there
        val again = change(guide, c.add.mapIndexed { i, a -> rec(a, id = i + 1L) })
        assertTrue(again.add.isEmpty() && again.move.isEmpty() && again.drop.isEmpty())
    }

    @Test fun whatTheUserPlannedIsNotPlannedTwice() = assertTrue(change(listOf(air(1)), listOf(rec(air(1), by = 0))).add.isEmpty())

    @Test fun anEpisodeIsRecordedOnce() {
        val e5 = Xmltv.packEp(2, 5); val e6 = Xmltv.packEp(2, 6)
        // its rerun, the day after
        assertEquals(listOf(now + hour, now + 2 * hour), change(listOf(air(1, ep = e5), air(2, ep = e6), air(25, ep = e5))).add.map { it.start })
        // recorded whole last week; one that failed is wanted again
        assertTrue(change(listOf(air(1, ep = e5)), listOf(rec(air(-100, ep = e5), Db.Recording.DONE))).add.isEmpty())
        assertEquals(1, change(listOf(air(1, ep = e5)), listOf(rec(air(-100, ep = e5), Db.Recording.FAILED))).add.size)
        // without its season, a number names no episode
        assertEquals(2, change(listOf(air(1, ep = Xmltv.packEp(0, 5)), air(25, ep = Xmltv.packEp(0, 5)))).add.size)
    }

    @Test fun anAiringThatMovedIsRecordedAtItsNewTime() {
        val old = rec(air(1), shift = 10 * min)
        val c = change(listOf(air(1)), listOf(old))
        assertEquals(listOf(old to now + hour), c.move.map { it.first to it.second.start })
        assertTrue(c.add.isEmpty() && c.drop.isEmpty())
    }

    @Test fun anAiringReplacedIsNotRecorded() {
        val r = rec(air(1))
        assertEquals(listOf(r), change(listOf(air(1, "Football")), listOf(r)).drop)
        // a guide that says nothing of that hour cancels nothing
        assertTrue(change(emptyList(), listOf(r)).drop.isEmpty())
        assertTrue(change(listOf(air(9, "News")), listOf(r)).drop.isEmpty())
        // nor what the user planned himself, nor what is being recorded
        assertTrue(change(listOf(air(1, "Football")), listOf(rec(air(1), by = 0), rec(air(1), Db.Recording.RUNNING, id = 2))).drop.isEmpty())
    }

    @Test fun whatTheUserCancelledStaysCancelled() {
        val r = Db.RecRule(7, 1, "x:1", "One", "The Show", listOf(now + hour + 25 * min))
        assertEquals(listOf(now + 25 * hour), change(listOf(air(1), air(25)), r = r).add.map { it.start })
    }
}
