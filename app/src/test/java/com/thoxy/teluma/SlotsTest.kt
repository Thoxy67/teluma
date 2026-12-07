package com.thoxy.teluma

import com.thoxy.teluma.feature.link.Slots
import com.thoxy.teluma.feature.link.Slots.Hold
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The account's streams among the linked devices: who keeps a place, whatever each device has heard of the others. */
class SlotsTest {
    private fun hold(ts: Long, id: String = "player", acct: String = "A") = Hold(acct, "ch", "t", id = id, ts = ts)
    private fun claim(ts: Long, id: String = "player", acct: String = "A") = Hold(acct, "ch", "t", id = id, ts = ts, pending = true)

    @Test fun aClaimGivesWayToAStreamThatPlays() {
        // whatever the stamps say (the clocks of two devices are not the same)
        val mine = claim(10)
        assertFalse(Slots.keeps(1, "b", mine, listOf(mine), mapOf("a" to listOf(hold(500)))))
        assertTrue(Slots.keeps(2, "b", mine, listOf(mine), mapOf("a" to listOf(hold(500)))))
        // another account's streams do not count
        assertTrue(Slots.keeps(1, "b", mine, listOf(mine), mapOf("a" to listOf(hold(1, acct = "B")))))
        // no limit known
        assertTrue(Slots.keeps(0, "b", mine, listOf(mine), mapOf("a" to listOf(hold(1), hold(2, "mv:1")))))
    }

    @Test fun twoClaimsAtOnceOnlyOneStands() {
        // each device looks at the same two claims from its own side: the earlier stands, the other gives way
        val a = claim(100); val b = claim(101)
        assertTrue(Slots.keeps(1, "a", a, listOf(a), mapOf("b" to listOf(b))))
        assertFalse(Slots.keeps(1, "b", b, listOf(b), mapOf("a" to listOf(a))))
        // the same stamp: the device's id decides, the same way on both
        val c = claim(100)
        assertTrue(Slots.keeps(1, "a", a, listOf(a), mapOf("b" to listOf(c))))
        assertFalse(Slots.keeps(1, "b", c, listOf(c), mapOf("a" to listOf(a))))
    }

    @Test fun aStreamThatPlaysIgnoresClaimsAndYieldsOnlyToAnEarlierStream() {
        val mine = hold(100)
        assertTrue(Slots.keeps(1, "b", mine, listOf(mine), mapOf("a" to listOf(claim(1)))))
        // two devices opened without hearing each other: the later one lets go, the earlier one stays
        assertFalse(Slots.keeps(1, "b", mine, listOf(mine), mapOf("a" to listOf(hold(50)))))
        assertTrue(Slots.keeps(1, "a", hold(50), emptyList(), mapOf("b" to listOf(mine))))
    }

    @Test fun thisDevicesOwnStreamsCount() {
        val player = hold(10); val rec = hold(20, "rec:1"); val next = claim(30, "mv:0")
        // a player and a recording take the two streams: a multiview screen finds none
        assertFalse(Slots.keeps(2, "a", next, listOf(player, rec, next), emptyMap()))
        assertTrue(Slots.keeps(3, "a", next, listOf(player, rec, next), emptyMap()))
        assertEquals(3, Slots.count("A", listOf(player, rec, next), mapOf("b" to listOf(hold(1, acct = "B")))))
        assertEquals(4, Slots.count("A", listOf(player, rec, next), mapOf("b" to listOf(hold(1)))))
    }

    /** Every pair of devices claiming the last places at the same moment: never more streams than the limit. */
    @Test fun neverOverTheLimitWhateverTheOrder() {
        for (limit in 1..3) for (n in 2..5) {
            val devs = (0 until n).map { "d$it" }
            // each device's claim, some with the same stamp
            val claims = devs.associateWith { d -> claim(100L + (d.hashCode() % 2)) }
            val kept = devs.count { d -> Slots.keeps(limit, d, claims[d]!!, listOf(claims[d]!!), claims.filterKeys { it != d }.mapValues { listOf(it.value) }) }
            assertEquals("limit $limit, $n devices", minOf(limit, n), kept)
            // the same once they all opened by mistake (nobody heard anybody): the surplus lets go
            val holds = devs.associateWith { d -> hold(claims[d]!!.ts) }
            val stay = devs.count { d -> Slots.keeps(limit, d, holds[d]!!, listOf(holds[d]!!), holds.filterKeys { it != d }.mapValues { listOf(it.value) }) }
            assertEquals(minOf(limit, n), stay)
        }
    }

    @Test fun theLimitTheGroupKnows() {
        // nothing known
        assertEquals(0, Slots.limit(0, false, emptyList()))
        // a device without the limit (an M3U list of the same account) takes the one another says
        assertEquals(1, Slots.limit(0, false, listOf(1 to false)))
        // the smallest of what providers say
        assertEquals(1, Slots.limit(2, false, listOf(1 to false, 3 to false)))
        // set by hand, here or elsewhere: it wins over what a provider says
        assertEquals(3, Slots.limit(1, false, listOf(3 to true)))
        assertEquals(2, Slots.limit(2, true, listOf(1 to false, 4 to true)))
    }

    @Test fun oneAccountWhateverThePlaylistKind() {
        val xtream = Slots.account(1, "http://Host.tv:8080/", "bob")
        assertEquals(xtream, Slots.account(0, "http://host.tv:8080/get.php?username=bob&password=x&type=m3u_plus", ""))
        assertNotEquals(xtream, Slots.account(1, "http://host.tv:8080", "alice"))
        assertNotEquals(xtream, Slots.account(1, "http://other.tv:8080", "bob"))
        // a list without a login: its address
        assertEquals(Slots.account(0, "http://x/list.m3u", ""), Slots.account(0, "http://x/list.m3u/", ""))
        assertNotEquals(Slots.account(0, "http://x/a.m3u", ""), Slots.account(0, "http://x/b.m3u", ""))
    }

    /** a film's address belongs to the playlist of its server and login: another list is never held to this one's limit */
    @Test fun streamsBelongToTheirAccountOnly() {
        val xt = "http://prov.example:8080"
        assertTrue(Slots.streamOf(xt, "alice", "http://prov.example:8080/movie/alice/secret/123.mkv"))
        assertTrue(Slots.streamOf("http://prov.example/get.php?username=alice&password=x&type=m3u", "", "http://prov.example/series/alice/x/9.mp4"))
        // another login on the same server, another server, a list without a login
        assertTrue(!Slots.streamOf(xt, "alice", "http://prov.example:8080/movie/bob/secret/123.mkv"))
        assertTrue(!Slots.streamOf(xt, "alice", "http://cdn.other/movie/alice/secret/123.mkv"))
        assertTrue(!Slots.streamOf("http://lists.example/films.m3u", "", "http://lists.example/f/1.mp4"))
        // a login that is only the start of another
        assertTrue(!Slots.streamOf(xt, "al", "http://prov.example:8080/movie/alice/secret/123.mkv"))
    }
}
