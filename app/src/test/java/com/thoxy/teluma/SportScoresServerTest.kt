package com.thoxy.teluma

import com.sun.net.httpserver.HttpServer
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Espn
import com.thoxy.teluma.data.GameMatch
import com.thoxy.teluma.data.Leagues
import com.thoxy.teluma.feature.Board
import com.thoxy.teluma.feature.SportScores
import com.thoxy.teluma.feature.Team
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger

/** The scores asked from a local server standing for ESPN, and what is left of them when it does not answer. */
class SportScoresServerTest {
    private lateinit var server: HttpServer
    private val hits = AtomicInteger()
    @Volatile private var code = 200
    private lateinit var zone: TimeZone
    private val min = 60_000L
    /** 7 pm in New York on December 3rd: half an hour before the first game */
    private val now = Espn.time("2026-12-04T00:00Z")!!
    private val nba = Leagues.byId("basketball/nba")!!

    @Before fun up() {
        zone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
        val games = javaClass.getResourceAsStream("/espn/nba-20261203.json")!!.use { it.readBytes() }
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            hits.incrementAndGet()
            if (code != 200) { ex.sendResponseHeaders(code, -1); ex.close(); return@createContext }
            val it = ex.requestURI
            val body = if (it.path == "/basketball/nba/scoreboard" && "dates=20261203" in it.query) games else "{\"events\":[]}".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong()); ex.responseBody.use { o -> o.write(body) }
        }
        server.start()
        SportScores.clear()
        SportScores.base = "http://127.0.0.1:${server.address.port}"
    }

    @After fun down() {
        server.stop(0)
        SportScores.clear(); SportScores.base = Espn.BASE
        TimeZone.setDefault(zone)
    }

    private fun board(at: Long, day: Int = 0, teams: List<Team> = emptyList(), chans: List<Channel> = emptyList()): Board =
        SportScores.build(day, listOf(nba), teams, chans, 1L, at)
    private fun ids(b: Board) = b.leagues.flatMap { it.second }.map { it.game.id }

    @Test fun theDaysGames() {
        val c = Channel(1, 1, "NBA 1: Washington Wizards @ Miami Heat", null, "Sport", "http://x/1", "", null, 0, null, null, "k1", null)
        val b = board(now, chans = listOf(c))
        assertFalse(b.failed)
        assertEquals(listOf("401910086", "401910087", "401910089"), ids(b))
        // the provider's event channel is the game's
        val first = b.leagues.single().second.first()
        assertEquals(listOf(c), first.channels.map { it.channel }); assertEquals(GameMatch.SURE, first.channels.single().seen)
        val tomorrow = board(now, day = 1)
        assertFalse(tomorrow.failed); assertTrue(tomorrow.leagues.isEmpty())
    }

    @Test fun aFollowedTeamsGame() {
        val heat = board(now).leagues.single().second.first().game.home!!
        val b = board(now, teams = listOf(Team(Leagues.family(nba.id), heat.id!!, heat.name)))
        assertEquals(listOf("401910086"), b.mine.map { it.game.id })
        assertEquals(listOf(heat.id), b.mine.single().followed.map { it.id })
    }

    @Test fun answersAreKeptUntilTheyAreOld() {
        val noon = now - 7 * 60 * min
        board(noon)
        val asked = hits.get()
        assertTrue(asked > 0)
        board(noon + 14 * min)
        assertEquals(asked, hits.get())
        board(noon + 16 * min)
        assertTrue(hits.get() > asked)
        // a game about to start: every minute
        board(now + 20 * min)
        val before = hits.get()
        board(now + 20 * min + 30_000L); assertEquals(before, hits.get())
        board(now + 21 * min + 1); assertTrue(hits.get() > before)
    }

    @Test fun espnInTroubleKeepsWhatWasKnown() {
        board(now)
        code = 503
        val b = board(now + 16 * min)
        assertTrue(b.failed)
        assertEquals(3, ids(b).size)
        // asked again a minute later, not before
        val asked = hits.get()
        assertTrue(board(now + 16 * min + 30_000L).failed); assertEquals(asked, hits.get())
        code = 200
        assertFalse(board(now + 17 * min + 1).failed)
    }

    @Test fun espnOutOfReach() {
        board(now)
        server.stop(0)
        val b = board(now + 16 * min)
        assertTrue(b.failed); assertEquals(3, ids(b).size)
        // never reached: an empty board that says so
        SportScores.clear()
        val none = board(now)
        assertTrue(none.failed); assertTrue(none.leagues.isEmpty() && none.mine.isEmpty())
    }
}
