package com.thoxy.teluma

import com.thoxy.teluma.data.Espn
import com.thoxy.teluma.data.Game
import com.thoxy.teluma.data.GameMatch
import com.thoxy.teluma.data.Leagues
import com.thoxy.teluma.data.Side
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Sport: ESPN's scoreboards (answers saved from the public API) and their games found in guides and channel names. */
class SportScoresTest {
    // ---- ESPN

    private fun res(name: String) = javaClass.getResourceAsStream("/espn/$name")!!.reader().use { it.readText() }
    private val dec3 = Espn.time("2026-12-03T12:00Z")!!

    @Test fun premierLeagueResults() {
        val games = Espn.parse(res("eng1-20261202.json"), "soccer/eng.1", dec3)
        assertEquals(8, games.size)
        val g = games.first { it.id == "401879222" }
        assertEquals("Crystal Palace at Chelsea", g.title)
        assertEquals(Game.POST, g.state)
        assertEquals("FT", g.status)
        assertEquals("Chelsea", g.home?.name); assertEquals("2", g.home?.score); assertTrue(g.home!!.winner)
        assertEquals("Crystal Palace", g.away?.name); assertEquals("C Palace", g.away?.short); assertEquals("1", g.away?.score)
        assertEquals("363", g.home?.id)
        assertEquals(listOf("Peacock"), g.networks)
        assertEquals(Espn.time("2026-12-02T19:30Z"), g.start)
        assertEquals("Nottm Forest", games.first { it.id == "401879220" }.away?.short)
    }

    @Test fun nbaFixtures() {
        val games = Espn.parse(res("nba-20261203.json"), "basketball/nba", dec3)
        assertEquals(3, games.size)
        val g = games[0]
        assertEquals(Game.PRE, g.state)
        assertNull(g.status)   // a set time: the app writes it itself
        assertEquals("Miami Heat", g.home?.name); assertEquals("Heat", g.home?.short)
        assertEquals("Washington Wizards", g.away?.name)
        assertTrue(g.timeValid)
        // the same answer read once the games are on
        val later = Espn.parse(res("nba-20261203.json"), "basketball/nba", Espn.time("2026-12-04T02:00Z")!!)
        assertEquals(Game.PRE, later[0].state)   // ESPN says "pre": the app trusts it until the next answer
    }

    @Test fun formula1Sessions() {
        val games = Espn.parse(res("f1-qatar.json"), "racing/f1", dec3)
        assertEquals(listOf("FP1", "FP2", "FP3", "Qualifying", "Race"), games.map { it.title.substringAfter(" · ") })
        assertTrue(games.all { it.title.startsWith("Qatar Airways Qatar Grand Prix") && it.state == Game.POST })
        assertNull(games[0].home)
    }

    @Test fun top14AndUfc() {
        val rugby = Espn.parse(res("top14-20261205.json"), "rugby/270559", dec3)
        assertEquals(6, rugby.size)
        assertEquals("Stade Toulousain", rugby[0].home?.name); assertEquals("Racing 92", rugby[0].away?.name)
        val ufc = Espn.parse(res("ufc-20261205.json"), "mma/ufc", dec3)
        assertEquals(1, ufc.size)
        // a card's sides are its main event's fighters
        assertEquals("Magomedov", ufc[0].home?.name); assertEquals("Adesanya", ufc[0].away?.name)
    }

    @Test fun brokenAnswers() {
        assertTrue(Espn.parse("not json", "soccer/eng.1", dec3).isEmpty())
        assertTrue(Espn.parse("{\"events\":[{\"id\":\"1\"}]}", "soccer/eng.1", dec3).isEmpty())
        assertTrue(Espn.parse("{}", "soccer/eng.1", dec3).isEmpty())
    }

    @Test fun easternDays() {
        // 19:30 UTC on Dec 2 is still Dec 2 in New York; 01:00 UTC on Dec 3 too
        assertEquals("20261202", Espn.dayOf(Espn.time("2026-12-02T19:30Z")!!))
        assertEquals("20261202", Espn.dayOf(Espn.time("2026-12-03T01:00Z")!!))
        assertEquals(listOf("20261201", "20261202"), Espn.days(Espn.time("2026-12-01T23:00Z")!!, Espn.time("2026-12-02T23:00Z")!!))
    }

    // ---- matching games and programmes

    private val eng1 by lazy { Espn.parse(res("eng1-20261202.json"), "soccer/eng.1", dec3) }
    private fun epl(id: String) = eng1.first { it.id == id }
    private val pl = Leagues.byId("soccer/eng.1")!!

    @Test fun bothSidesAreSure() {
        val g = epl("401879222")   // Crystal Palace at Chelsea
        assertEquals(GameMatch.SURE, GameMatch.programme(g, pl, "Premier League : Chelsea - Crystal Palace"))
        assertEquals(GameMatch.SURE, GameMatch.programme(g, pl, "Chelsea / Crystal Palace"))
        assertEquals(GameMatch.SURE, GameMatch.programme(g, pl, "LIVE: Chelsea v C Palace"))
        // one side with the league: a guess
        assertEquals(GameMatch.MAYBE, GameMatch.programme(g, pl, "Premier League : Chelsea - Palace"))
        // a replay, a magazine, another sport or a women's game are other programmes
        assertEquals(0, GameMatch.programme(g, pl, "Premier League : Chelsea - Crystal Palace (résumé)"))
        assertEquals(0, GameMatch.programme(g, pl, "Chelsea - Crystal Palace : highlights"))
        assertEquals(0, GameMatch.programme(g, pl, "Women's Super League: Chelsea v Crystal Palace"))
        assertEquals(0, GameMatch.programme(g, pl, "Journal de 20h"))
        // the feed's short and full names, and the guides' own ones
        assertEquals(GameMatch.SURE, GameMatch.programme(epl("401879220"), pl, "Hull - Nott'm Forest"))
        assertEquals(GameMatch.SURE, GameMatch.programme(epl("401879217"), pl, "Newcastle v Man Utd"))
        assertEquals(GameMatch.SURE, GameMatch.programme(epl("401879223"), pl, "Bournemouth - Brighton"))
        assertEquals(GameMatch.SURE, GameMatch.programme(epl("401879218"), pl, "Man City vs Leeds"))
        // "Manchester United" must not count as "Manchester City"
        assertEquals(0, GameMatch.programme(epl("401879218"), pl, "Manchester United - Newcastle"))
    }

    @Test fun frenchGuides() {
        val top14 = Leagues.byId("rugby/270559")!!
        val rugby = Espn.parse(res("top14-20261205.json"), "rugby/270559", dec3)
        val tlse = rugby[0]   // Stade Toulousain vs Racing 92
        assertEquals(GameMatch.SURE, GameMatch.programme(tlse, top14, "Rugby - Top 14 : Toulouse / Racing 92"))
        assertEquals(GameMatch.SURE, GameMatch.programme(tlse, top14, "Stade Toulousain - Racing 92"))
        val sf = rugby.first { it.away?.name == "Stade Francais Paris" }
        assertEquals(GameMatch.SURE, GameMatch.programme(sf, top14, "Top 14 : Pau - Stade Français"))
        // a football game of the same towns is another game
        assertEquals(0, GameMatch.programme(tlse, top14, "Football : Toulouse - Racing Club de Lens"))
        // PSG and OM as French guides write them
        val ligue1 = Leagues.byId("soccer/fra.1")!!
        fun side(id: String, name: String, short: String) = Side(id, name, short, listOf(name, short), null, false)
        val classico = Game("1", "soccer/fra.1", 0L, null, Game.PRE, null, "Marseille at Paris Saint-Germain",
            side("160", "Paris Saint-Germain", "PSG"), side("176", "Marseille", "Marseille"), emptyList())
        assertEquals(GameMatch.SURE, GameMatch.programme(classico, ligue1, "Ligue 1 : PSG - OM"))
        assertEquals(GameMatch.SURE, GameMatch.programme(classico, ligue1, "Paris SG / Olympique de Marseille"))
        // one side with the competition: a guess, but not when the programme opposes it to another team
        assertEquals(GameMatch.MAYBE, GameMatch.programme(classico, ligue1, "Ligue 1 : le PSG en direct"))
        assertEquals(0, GameMatch.programme(classico, ligue1, "Ligue 1 : PSG - Lens"))
    }

    @Test fun racesAndTournaments() {
        val f1 = Leagues.byId("racing/f1")!!
        val race = Espn.parse(res("f1-qatar.json"), "racing/f1", dec3).last()
        assertEquals(GameMatch.SURE, GameMatch.programme(race, f1, "Formule 1 : Grand Prix du Qatar - Course"))
        assertEquals(GameMatch.SURE, GameMatch.programme(race, f1, "F1: Qatar Grand Prix"))
        // the series alone: a guess
        assertEquals(GameMatch.MAYBE, GameMatch.programme(race, f1, "Formule 1 : le grand prix en direct"))
        assertEquals(0, GameMatch.programme(race, f1, "MotoGP : Grand Prix du Qatar"))
        assertEquals(0, GameMatch.programme(race, f1, "Formule 2 : Grand Prix du Qatar"))
    }

    @Test fun nbaAndEventChannels() {
        val nba = Leagues.byId("basketball/nba")!!
        val g = Espn.parse(res("nba-20261203.json"), "basketball/nba", dec3)[1]   // Cavaliers at Bulls
        assertEquals(GameMatch.SURE, GameMatch.programme(g, nba, "NBA : Cleveland Cavaliers @ Chicago Bulls"))
        assertEquals(GameMatch.SURE, GameMatch.programme(g, nba, "Basket - NBA : Cavaliers / Bulls"))
        assertEquals(GameMatch.MAYBE, GameMatch.programme(g, nba, "NBA Extra : les Bulls"))
        assertTrue(GameMatch.channelNamesGame(g, nba, "US| NBA 03: Cavaliers @ Bulls"))
        assertFalse(GameMatch.channelNamesGame(g, nba, "US| NBA 04: Jazz @ Trail Blazers"))
        // the wide search finds both teams, accents or not
        val terms = GameMatch.terms(g, nba)
        assertTrue(terms.toString(), "%__v_l__rs%" in terms && "%b_lls%" in terms)
    }

    @Test fun defaultLeagues() {
        val fr = Leagues.defaults("FR")
        assertTrue("soccer/fra.1" in fr && "rugby/270559" in fr && "racing/f1" in fr && "soccer/uefa.champions" in fr)
        assertFalse("hockey/nhl" in fr)
        assertTrue("hockey/nhl" in Leagues.defaults("US"))
        assertNotNull(Leagues.byId("tennis/atp"))
    }
}
