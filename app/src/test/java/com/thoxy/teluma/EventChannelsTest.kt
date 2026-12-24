package com.thoxy.teluma

import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.SportDetect
import com.thoxy.teluma.feature.EventChannels
import com.thoxy.teluma.feature.Team
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The channels a provider names after a game, found by that name alone. */
class EventChannelsTest {
    private var ids = 0L
    private fun ch(name: String, group: String = "Sport", epg: String = "", fav: Boolean = false) =
        Channel(++ids, ids.toInt(), name, null, group, "http://x/$ids", epg, null, 0, null, null, "k$ids", null).also { it.pl = 1; it.fav = fav }
    private val now = 1_796_151_600_000L   // December 2026
    private fun game(name: String, group: String? = "Sport") = EventChannels.game(name, group, 2026)

    @Test fun theGameInAName() {
        assertEquals("Cavaliers @ Bulls", game("US| NBA 03: Cavaliers @ Bulls"))
        assertEquals("PSG vs OM", game("FR - Ligue 1 05 : PSG vs OM (HD)"))
        assertEquals("Arsenal v Chelsea", game("EVENT 5 | Arsenal v Chelsea | 20:00"))
        assertEquals("Arsenal vs Chelsea", game("UK: Sky Sports Event 2: Arsenal vs Chelsea 20:00"))
        assertEquals("Utah Jazz @ Portland Trail Blazers", game("NBA 04: Utah Jazz @ Portland Trail Blazers @ 10:00 PM"))
        assertEquals("Philadelphia 76ers @ Boston Celtics", game("NBA: Philadelphia 76ers @ Boston Celtics"))
        // the competition is enough, whatever the group
        assertEquals("Lakers @ Celtics", game("NBA 1: Lakers @ Celtics", "US"))
    }

    @Test fun whatIsNoGame() {
        for (n in listOf("TF1", "NBA 1 @ 19:30", "NBA 03: No event", "beIN Sports 1", "Sky Sports - Football", "NBA 02: Lakers vs Celtics (replay)",
            "ATP 2019: Nadal vs Djokovic", "PPV 1: TBD vs TBD")) assertNull(n, game(n))
        // a film, on a channel that is not of sport
        assertNull(game("Batman v Superman", "24/7 Movies"))
    }

    @Test fun oneCardForAGame() {
        val a = ch("NBA 1: Lakers @ Celtics"); val b = ch("US NBA HD: Lakers @ Celtics", fav = true)
        val described = ch("NBA 2: Cavaliers @ Bulls", epg = "nba2"); val quiet = ch("Ligue 1 05: PSG vs OM", epg = "l1")
        val women = ch("Women NBA 7: Lakers @ Celtics")
        val bulls = Team("basketball/nba", "2", "Celtics")
        val l = EventChannels.of(listOf(a, b, described, quiet, women, ch("TF1")), listOf(bulls), now) { asked ->
            assertTrue(asked.none { it.name == "TF1" })
            setOf(described)
        }
        // the favourite first; the one the guide describes is in the guide's rows already
        val first = l.first { it.channel === b }
        assertEquals(listOf(b, a), first.channels)
        assertEquals("Lakers @ Celtics", first.title); assertEquals(SportDetect.BASKETBALL, first.sport); assertTrue(first.mine)
        assertTrue(l.any { it.channels == listOf(women) })
        val psg = l.single { it.channel === quiet }
        assertEquals(SportDetect.FOOTBALL, psg.sport); assertEquals("PSG vs OM", psg.title); assertEquals(false, psg.mine)
        assertEquals(3, l.size)
        assertEquals(psg, l.last())
    }

    @Test fun noGameAsksNothing() {
        assertTrue(EventChannels.of(listOf(ch("TF1"), ch("M6")), emptyList(), now) { throw AssertionError("the guide was read") }.isEmpty())
    }
}
