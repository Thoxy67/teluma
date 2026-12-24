package com.thoxy.teluma

import com.thoxy.teluma.data.Espn
import com.thoxy.teluma.data.EspnGame
import com.thoxy.teluma.data.EspnTable
import com.thoxy.teluma.data.Game
import com.thoxy.teluma.data.GameEvent
import com.thoxy.teluma.data.GameMatch
import com.thoxy.teluma.data.GamePage
import com.thoxy.teluma.data.League
import com.thoxy.teluma.data.Leagues
import com.thoxy.teluma.data.Side
import com.thoxy.teluma.data.SportDetect
import com.thoxy.teluma.feature.BoardGame
import com.thoxy.teluma.feature.SportAlerts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/** The pages of Sport: a game, a table and a team's calendar (answers of the public API, cut down to a few KB). */
class SportPagesTest {
    private fun res(name: String) = javaClass.getResourceAsStream("/espn/$name")!!.reader().use { it.readText() }
    private fun game(name: String, league: String) = EspnGame.read(res(name).reader(), league)
    private fun refused(what: String, read: () -> Unit) {
        try { read() } catch (_: IOException) { return }
        fail(what)
    }

    // ---- a game

    @Test fun football() {
        val p = game("game-fra1.json", "soccer/fra.1")
        assertEquals(Game.POST, p.state); assertEquals("FT", p.status)
        assertEquals("1", p.homeScore); assertEquals("2", p.awayScore)
        assertEquals("Groupama Stadium, Lyon", p.venue)
        // the feed gives no score with a goal: it is counted
        val goals = p.events.filter { it.score != null }
        assertEquals(listOf(0 to 1, 1 to 1, 1 to 2), goals.map { it.score })
        assertEquals(listOf(GameEvent.Kind.GOAL, GameEvent.Kind.GOAL, GameEvent.Kind.PENALTY), goals.map { it.kind })
        assertEquals("Amine Gouiri", goals[0].who); assertEquals("Pierre-Emile Højbjerg", goals[0].other)
        assertEquals("18'", goals[0].clock); assertEquals(false, goals[0].home)
        assertEquals("Nicolás Tagliafico", p.events.single { it.kind == GameEvent.Kind.YELLOW }.who)
        val change = p.events.first { it.kind == GameEvent.Kind.SUB }
        assertEquals("Noah Nartey", change.who); assertEquals("Nicolás Tagliafico", change.other)
        assertEquals(6, p.events.count { it.kind == GameEvent.Kind.SUB })
        // home first, whatever the order of the feed; more than half of the ball is the home side's
        val ball = p.stats.first()
        assertEquals("possessionPct", ball.key); assertEquals("60.9 %", ball.home); assertEquals("39.1 %", ball.away)
        assertEquals(0.609f, ball.share, 0.001f)
        assertEquals("27", p.stats.first { it.key == "totalShots" }.home)
    }

    @Test fun lineUps() {
        val (home, away) = game("game-fra1.json", "soccer/fra.1").lineUps
        assertTrue(home.home); assertFalse(away.home)
        assertEquals("3-4-2-1", home.formation)
        assertEquals(listOf(1, 3, 4, 2, 1), home.rows.map { it.size })
        // from left to right
        assertEquals(listOf("Abner", "C. Tolisso", "T. Tessmann", "Z. Athekame"), home.rows[2].map { it.name })
        assertEquals(listOf(1, 4, 2, 3, 1), away.rows.map { it.size })
        assertEquals(11, home.starters.size); assertEquals(3, home.bench.size)
    }

    @Test fun rugby() {
        val p = game("game-rugby.json", "rugby/271937")
        assertEquals("52", p.homeScore); assertEquals("24", p.awayScore)
        assertEquals(GameEvent.Kind.KICK, p.events[0].kind); assertEquals(0 to 3, p.events[0].score); assertEquals("Ross Byrne", p.events[0].who)
        assertEquals(GameEvent.Kind.TRY, p.events[1].kind); assertEquals(GameEvent.Kind.CONVERSION, p.events[2].kind)
        // "substituted" and "substitute on" are one change
        val change = p.events.first { it.kind == GameEvent.Kind.SUB }
        assertEquals("Lehopa Leota", change.who); assertEquals("Liam Couturier", change.other); assertEquals("48'", change.clock)
        // the feed says nobody starts: the numbers do
        assertEquals((1..15).map { "$it" }, p.lineUps[0].starters.map { it.number })
        assertEquals(listOf("16", "17", "18"), p.lineUps[0].bench.map { it.number })
        assertTrue(p.lineUps[0].rows.isEmpty())
        // its halves are not told apart by the feed
        assertTrue(p.periods.isEmpty())
    }

    @Test fun basketball() {
        val p = game("game-nba.json", "basketball/nba")
        assertEquals(listOf("35" to "38", "32" to "29", "31" to "38", "26" to "27"), p.periods)
        assertTrue(p.events.isEmpty())   // its hundred baskets are left out
        val shots = p.stats.first { it.key == "fieldGoalsMade-fieldGoalsAttempted" }
        assertEquals("47-96", shots.home); assertEquals("49-95", shots.away); assertEquals(47f / 96f, shots.share, 0.001f)
        assertEquals(listOf("points", "points", "rebounds", "rebounds", "assists", "assists"), p.leaders.map { it.key })
        assertTrue(p.leaders[0].home); assertEquals("M. Strus", p.leaders[0].who); assertEquals("25", p.leaders[0].value)
    }

    @Test fun notStarted() {
        val p = game("game-coming.json", "soccer/eng.1")
        assertEquals(Game.PRE, p.state); assertNull(p.status); assertNull(p.homeScore)
        assertTrue(p.events.isEmpty() && p.lineUps.isEmpty() && p.stats.isEmpty() && p.periods.isEmpty())
        assertEquals("Coventry Building Society Arena, Coventry", p.venue)
    }

    @Test fun cutOrForeignAnswers() {
        val whole = res("game-fra1.json")
        refused("a page cut in the middle") { EspnGame.read(whole.take(whole.length / 2).reader(), "soccer/fra.1") }
        refused("no page") { EspnGame.read("{\"code\":404}".reader(), "soccer/fra.1") }
        refused("a web page") { EspnGame.read("<html>".reader(), "soccer/fra.1") }
        val board = res("eng1-20261202.json")
        refused("a scoreboard cut in the middle") { Espn.read(board.take(board.length / 2).reader(), "soccer/eng.1", 0L) }
        assertTrue(Espn.parse(board.take(board.length / 2), "soccer/eng.1", 0L).isEmpty())
        refused("a table cut in the middle") { EspnTable.read(res("table-nba.json").take(900).reader(), "basketball/nba", 2026) }
    }

    /** The page is fresher than the board it was opened from, never the other way round. */
    @Test fun aCardTakesItsPagesScore() {
        val l = Leagues.byId("soccer/fra.1")!!
        val card = BoardGame(match(0, 1, Game.LIVE), l, emptyList(), emptyList(), 0)
        fun page(state: Int, h: String?, a: String?) = GamePage(state, "70'", h, a, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), "Vélodrome", emptyList())
        val now = card.with(page(Game.LIVE, "1", "1")).game
        assertEquals("1", now.home?.score); assertEquals("1", now.away?.score); assertEquals("70'", now.status); assertEquals("Vélodrome", now.venue)
        assertEquals("0", card.with(page(Game.PRE, null, null)).game.home?.score)
    }

    // ---- tables

    @Test fun tableWithGroups() {
        val t = EspnTable.read(res("table-groups.json").reader(), "soccer/usa.1", 2026)!!
        assertEquals("2026", t.season)
        assertEquals(listOf("Eastern Conference", "Western Conference"), t.groups.map { it.name })
        val east = t.groups[0]
        assertEquals(listOf(EspnTable.Col.PLAYED, EspnTable.Col.WON, EspnTable.Col.DRAWN, EspnTable.Col.LOST, EspnTable.Col.DIFF, EspnTable.Col.POINTS), east.columns)
        // the feed gives them in no order
        assertEquals(listOf("New England Revolution", "Chicago Fire FC", "Columbus Crew"), east.rows.map { it.name })
        assertEquals(listOf("3", "4", "7"), east.rows.map { it.rank })
        assertEquals(listOf("34", "18", "4", "12", "+8", "58"), east.rows[0].cells)
        assertEquals(0xFFB5E7CE.toInt(), east.rows[0].color)
    }

    @Test fun tablesOfOtherSports() {
        val nba = EspnTable.read(res("table-nba.json").reader(), "basketball/nba", 2026)!!
        assertEquals("2026-27", nba.season)
        assertEquals(listOf(EspnTable.Col.WON, EspnTable.Col.LOST, EspnTable.Col.DIFF, EspnTable.Col.PCT), nba.groups[0].columns)
        assertEquals("Brooklyn Nets", nba.groups[0].rows[0].name); assertEquals(listOf("11", "19", "-130", ".367"), nba.groups[0].rows[0].cells)
        val f1 = EspnTable.read(res("table-f1.json").reader(), "racing/f1", 2026)!!
        assertEquals("2026", f1.season)
        val first = f1.groups[0].rows[0]
        assertEquals("Kimi Antonelli", first.name); assertEquals(listOf("442"), first.cells); assertNull(first.id)
    }

    @Test fun aTableOfLongAgoIsNone() {
        assertNull(EspnTable.read(res("table-old.json").reader(), "rugby/270559", 2026))
        assertNotNull(EspnTable.read(res("table-old.json").reader(), "rugby/270559", 2024))
        assertNull(EspnTable.read("{\"children\":[]}".reader(), "soccer/fra.1", 2026))
        assertEquals("https://site.api.espn.com/apis/v2/sports/soccer/fra.1/standings", EspnTable.url("soccer/fra.1"))
    }

    // ---- a team's calendar, the race, the badges

    @Test fun teamCalendar() {
        val l = Espn.parse(res("team-psg.json"), Espn.ALL_FOOTBALL, Espn.time("2026-12-24T12:00Z")!!)
        assertEquals(listOf("soccer/fra.coupe_de_france", "soccer/fifa.intercontinental_cup", "soccer/fra.1"), l.map { it.league })
        assertEquals("Intercontinental Cup", l[1].leagueName)
        assertEquals("0", l[0].home?.score); assertEquals("6", l[0].away?.score); assertTrue(l[0].away!!.winner)
        assertEquals("Stade Francis-Le Blé, Brest", l[0].venue)
        assertNull(l[0].home?.logo)
    }

    @Test fun raceOrder() {
        val race = Espn.parse(res("f1-qatar.json"), "racing/f1", Espn.time("2026-12-03T12:00Z")!!).last()
        assertEquals(listOf("Kimi Antonelli", "George Russell", "Oscar Piastri"), race.order.take(3))
        assertEquals(10, race.order.size)
        assertEquals("Lusail International Circuit, Lusail", race.venue)
    }

    @Test fun badges() {
        val chelsea = "https://a.espncdn.com/i/teamlogos/soccer/500/363.png"
        val g = Espn.parse(res("eng1-20261202.json"), "soccer/eng.1", 0L).first { it.id == "401879222" }
        assertEquals(chelsea, g.home?.logo)
        assertEquals("https://a.espncdn.com/combiner/i?img=/i/teamlogos/soccer/500/363.png&w=72&h=72", Espn.small(chelsea, 72))
        assertNull(Espn.small(null))
        assertEquals("https://elsewhere.example/x.png", Espn.small("https://elsewhere.example/x.png"))
        // a club is not given the flag its letters make; a national side keeps it
        val flag = mapOf<String, Any?>("id" to "25920", "logo" to "https://a.espncdn.com/i/teamlogos/countries/500/per.png")
        assertEquals("https://a.espncdn.com/i/teamlogos/rugby/teams/500/25920.png", Espn.logo(flag, "rugby/270559"))
        assertEquals(flag["logo"], Espn.logo(flag, "soccer/fifa.world"))
    }

    // ---- matching

    private fun side(id: String, name: String, score: String? = null) = Side(id, name, name, listOf(name), score, false)
    private fun match(home: Int, away: Int, state: Int) = Game("1", "soccer/fra.1", 0L, null, state, null, "Lyon at Marseille",
        side("176", "Marseille", "$home"), side("167", "Lyon", "$away"), emptyList())
    private fun nations(league: String) = Game("2", league, 0L, null, Game.PRE, null, "Germany at France", side("478", "France"), side("481", "Germany"), emptyList())

    @Test fun nationsInTheGuidesLanguage() {
        val l = Leagues.byId("soccer/fifa.friendly")!!
        val g = nations(l.id)
        assertEquals(GameMatch.SURE, GameMatch.programme(g, l, "Football : France / Allemagne"))
        assertEquals(GameMatch.SURE, GameMatch.programme(g, l, "Fußball: Frankreich - Deutschland"))
        assertEquals(0, GameMatch.programme(g, l, "Handball : France / Allemagne"))
        assertEquals(0, GameMatch.programme(g, l, "Football : France / Espagne"))
    }

    @Test fun whyAChannelIsGiven() {
        val g = match(0, 0, Game.PRE)
        assertEquals(GameMatch.Why.BOTH_SIDES, GameMatch.why(g, GameMatch.SURE)); assertEquals(GameMatch.Why.ONE_SIDE, GameMatch.why(g, GameMatch.MAYBE))
        val race = Game("3", "racing/f1", 0L, null, Game.PRE, null, "Qatar Grand Prix", null, null, emptyList())
        assertEquals(GameMatch.Why.EVENT, GameMatch.why(race, GameMatch.SURE)); assertEquals(GameMatch.Why.COMPETITION, GameMatch.why(race, GameMatch.MAYBE))
    }

    @Test fun broadcasters() {
        val espn2 = GameMatch.networkWords("ESPN 2")
        assertTrue(GameMatch.isBroadcaster(espn2, SportDetect.fold("US| ESPN 2 FHD")))
        assertFalse(GameMatch.isBroadcaster(espn2, SportDetect.fold("US| ESPN HD")))
        assertFalse(GameMatch.isBroadcaster(GameMatch.networkWords("ESPN"), SportDetect.fold("US| ESPN 2 FHD")))
        assertTrue(GameMatch.networkWords("4K").isEmpty())
    }

    // ---- competitions

    @Test fun competitions() {
        assertEquals(Leagues.ALL.size, Leagues.ALL.map(League::id).distinct().size)
        // what was stored before a competition had scores still finds it
        assertEquals("soccer/ger.dfb_pokal", Leagues.byId("dfb_pokal")?.id)
        assertEquals("rugby/271937", Leagues.byId("champions_cup")?.id)
        // a club's competitions: no national team's, no women's
        val own = Leagues.of("soccer", "soccer/fra.1")
        assertTrue(own.none { it.nations || it.women }); assertTrue(own.any { it.id == "soccer/uefa.champions" })
        assertTrue(Leagues.of("soccer", "soccer/fifa.world").all { it.nations })
    }

    // ---- goal alerts

    @Test fun whoScored() {
        val was = match(1, 0, Game.LIVE)
        assertEquals(true, SportAlerts.scorer(was, match(2, 0, Game.LIVE)))
        assertEquals(false, SportAlerts.scorer(was, match(1, 1, Game.LIVE)))
        assertNull(SportAlerts.scorer(was, match(1, 0, Game.LIVE)))
        // a goal taken back, a game known only once over
        assertNull(SportAlerts.scorer(was, match(0, 0, Game.LIVE)))
        assertNull(SportAlerts.scorer(match(0, 0, Game.POST), match(1, 0, Game.POST)))
    }

    @Test fun theVisitorsFirstTurnsEverySide() {
        val e = com.thoxy.teluma.data.GameEvent(com.thoxy.teluma.data.GameEvent.Kind.GOAL, "10'", true, "X", null, 1 to 0)
        val t = GamePage(Game.POST, "Final", "109", "102", listOf("29" to "21"), listOf(e), emptyList(),
            listOf(com.thoxy.teluma.data.GameStat("assists", "30", "10", 0.75f)), listOf(com.thoxy.teluma.data.GameLeader("points", true, "Y", "23")), null, emptyList()).turned()
        assertEquals("102", t.homeScore); assertEquals("109", t.awayScore); assertEquals(listOf("21" to "29"), t.periods)
        assertEquals(false, t.events[0].home); assertEquals(0 to 1, t.events[0].score)
        assertEquals("10", t.stats[0].home); assertEquals(0.25f, t.stats[0].share, 0.001f); assertEquals(false, t.leaders[0].home)
    }
}
