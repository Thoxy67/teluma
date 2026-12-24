package com.thoxy.teluma

import com.thoxy.teluma.data.Leagues
import com.thoxy.teluma.data.SportDetect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Sport: telling sport programmes from the rest of the guide, in French and English guides. */
class SportDetectTest {
    private fun sport(title: String, cats: List<String> = emptyList(), channel: String = "TF1", group: String = "Généralistes") =
        SportDetect.isSport(title, cats, channel, group)

    // ---- detection

    @Test fun categoriesDecide() {
        assertTrue(sport("Paris Saint-Germain / Olympique de Marseille", listOf("Football")))
        assertTrue(sport("Stade Toulousain - Racing 92", listOf("Sport", "Rugby")))
        assertTrue(sport("Tennis : Rolex Paris Masters", listOf("Tennis")))
        assertTrue(sport("Grand Prix du Qatar", listOf("Sport mécanique")))
        assertTrue(sport("Lakers @ Celtics", listOf("Basketball")))
        assertTrue(sport("Téléfoot", listOf("Magazine sportif")))
        assertTrue(sport("Arsenal v Chelsea", listOf("Sports", "Soccer")))
        assertTrue(sport("Fußball: Bayern gegen Dortmund", listOf("Fußball")))
        // a film or a series never is, whatever its title says
        assertFalse(sport("Batman v Superman : L'Aube de la justice", listOf("Film", "Action")))
        assertFalse(sport("Kramer contre Kramer", listOf("Film")))
        assertFalse(sport("Ted Lasso", listOf("Série", "Comédie")))
        assertFalse(sport("Journal de 20h", listOf("Information")))
        // "Serie A" is a league, not a series
        assertTrue(sport("Inter - Milan", listOf("Serie A")))
    }

    @Test fun titlesCountOnSportsChannels() {
        // a matchup alone: on a sports channel (by name or group) only
        assertTrue(sport("Lyon - Monaco", channel = "beIN SPORTS 1", group = "Sport FR"))
        assertTrue(sport("Lyon - Monaco", channel = "Canal+ Foot", group = "Canal+"))
        assertTrue(sport("Manchester United vs Liverpool", channel = "Sky Sports Main Event", group = "UK"))
        assertTrue(sport("Ospreys v Leinster", channel = "Chaîne 21", group = "Sports UK"))
        assertFalse(sport("Paris - Brest", channel = "Cuisine+", group = "Loisirs"))
        assertFalse(sport("Manchester United vs Liverpool", channel = "BBC One", group = "UK"))
        // a league named with a matchup counts anywhere, a league alone on sports channels only
        assertTrue(sport("Ligue 1 : PSG - OM", channel = "Canal+", group = "Généralistes"))
        assertTrue(sport("NBA: Lakers @ Celtics", channel = "W9", group = "Généralistes"))
        assertFalse(sport("Ligue 1, le mag", channel = "Canal+", group = "Généralistes"))
        // a magazine shows no game, even on a sports channel
        assertFalse(sport("Ligue 1, le mag", channel = "RMC Sport 1", group = "Sport"))
        assertTrue(sport("Formule 1 : Grand Prix d'Abu Dhabi", channel = "Canal+ Sport 360", group = "Canal+"))
        // placeholders
        assertFalse(sport("No Event", listOf("Sport"), "DAZN 1", "Sport"))
        assertFalse(sport("Pas de programme", channel = "Eurosport 1", group = "Sport"))
        // a title with neither a matchup nor a league, on a sports channel: not sport by itself
        assertFalse(sport("Le journal du golf", channel = "TF1", group = "Généralistes"))
    }

    @Test fun sportsAndLeagues() {
        assertEquals(SportDetect.FOOTBALL, SportDetect.sportOf("PSG / OM", listOf("Football")))
        assertEquals(SportDetect.RUGBY, SportDetect.sportOf("Toulouse - Racing 92", listOf("Sport", "Rugby")))
        assertEquals(SportDetect.RUGBY, SportDetect.sportOf("Top 14 : Toulouse - Racing 92", emptyList()))
        assertEquals(SportDetect.TENNIS, SportDetect.sportOf("ATP Finals : demi-finale", emptyList()))
        assertEquals(SportDetect.MOTOR, SportDetect.sportOf("Formule 1 : GP du Qatar", listOf("Sport")))
        assertEquals(SportDetect.MOTOR, SportDetect.sportOf("F1: Qatar Grand Prix - Race", emptyList()))
        assertEquals(SportDetect.BASKETBALL, SportDetect.sportOf("NBA: Lakers @ Celtics", emptyList()))
        assertEquals(SportDetect.AMERICAN_FOOTBALL, SportDetect.sportOf("Chiefs vs Bills", listOf("Football américain")))
        assertEquals(SportDetect.AMERICAN_FOOTBALL, SportDetect.sportOf("NFL: Chiefs @ Bills", listOf("Sports")))
        assertEquals(SportDetect.OTHER, SportDetect.sportOf("Dragons - Tigers", listOf("Sport")))
        // big clubs tell football when nothing else does
        assertEquals(SportDetect.FOOTBALL, SportDetect.sportOf("Lyon - Monaco", listOf("Sport")))
        assertEquals(SportDetect.FOOTBALL, SportDetect.sportOf("Lyon - Monaco", listOf("Sport"), "beIN Sports Foot"))
        assertEquals("Ligue 1", SportDetect.leagueOf("Ligue 1 McDonald's : PSG - OM", emptyList())?.name)
        assertEquals("Premier League", SportDetect.leagueOf("Premier League: Arsenal v Chelsea", emptyList())?.name)
        assertEquals("Top 14", SportDetect.leagueOf("Rugby : Toulouse - Racing", listOf("Top 14"))?.name)
        assertEquals("Champions League", SportDetect.leagueOf("Ligue des champions : Real Madrid - PSG", emptyList())?.name)
        assertEquals("Formula 1", SportDetect.leagueOf("Formule 1 : Grand Prix du Qatar", emptyList())?.name)
        // "Moto GP" is not Formula 1 although both race Grands Prix
        assertEquals("MotoGP", SportDetect.leagueOf("MotoGP : Grand Prix de Valence", emptyList())?.name)
        // the tours are named by themselves, not by "tennis"
        assertNull(SportDetect.leagueOf("Tennis : finale", emptyList()))
    }

    /** Shapes of a big multi-country Xtream list: "|XX|" names, guides without categories, titles in many languages. */
    @Test fun providerShapes() {
        // channel names with a country prefix and a quality suffix
        assertTrue(SportDetect.isSportsChannel("|TR| A SPOR FHD", "TURKEY | OTT"))
        assertTrue(SportDetect.isSportsChannel("|CA| SPORTSNET 360 FHD", "CANADA | OTT"))
        assertFalse(SportDetect.isSportsChannel("|FR| TF1 FHD", "FRANCE FHD | OTT"))
        // a sport at the head of the title: on sports channels, anywhere behind LIVE or with a matchup
        assertTrue(sport("Snooker: UK Championship", channel = "|PL| EUROSPORT 1 FHD", group = "SPORTS | OTT"))
        assertTrue(sport("Piłka nożna", channel = "|PL| CANAL+ SPORT 2 FHD", group = "POLAND | OTT"))
        assertFalse(sport("Snooker: Ronnie O'Sullivan", channel = "|PL| TVP 1", group = "POLAND | OTT"))
        assertTrue(sport("LIVE: Eishockey: National League", channel = "|CH| TV24 FHD", group = "SWITZERLAND | OTT"))
        assertTrue(sport("Házená: Turecko - Řecko", channel = "|CZ| CT 2", group = "CZ | OTT"))
        assertFalse(sport("Late Football Club", channel = "|FR| CANAL+ FOOT FHD", group = "FRANCE | OTT"))
        // a sport with an event anywhere; LIVE at the head on sports channels
        assertTrue(sport("Natation : Championnats du monde en petit bassin", channel = "|FR| FRANCE 3 FHD", group = "FRANCE | OTT"))
        assertTrue(sport("Biatlon Dünya Kupası", channel = "|TR| EUROSPORT 1 FHD", group = "SPORTS | OTT"))
        assertTrue(sport("LIVE: UK Championship", channel = "|IT| EUROSPORT 1 FHD", group = "ITALY | OTT"))
        assertFalse(sport("LIVE: UK Championship", channel = "|IT| RAI 1", group = "ITALY | OTT"))
        // a group mixing sports with other channels ("BELGES (FR-SPORTS-FLAMAND)"): a dash or LIVE alone needs the channel's name
        assertFalse(sport("Bonsoir Bruxelles – L'actu 360", channel = "|BE| BX1 FHD", group = "BELGES (FR-SPORTS-FLAMAND)"))
        assertFalse(sport("LIVE: De Afspraak", channel = "|BE| CANVAS HD", group = "BELGES (FR-SPORTS-FLAMAND)"))
        assertTrue(sport("Rijeka - Dinamo", channel = "|HR| MAX SPORT 1 FHD", group = "CROATES (HRVATI)"))
        assertTrue(sport("Fluminense x Cruzeiro", channel = "|BR| GLOBO", group = "FR SPORTS (France)"))
        // no game: highlights, magazines, talk, replays, fillers
        for (t in listOf("Premier League Highlights", "UEFA Champions League Magazine", "Après-match Pro D2", "Real Sociedad - Sevilla FC (Samenvatting)",
                "F1 Conf. Stampa Piloti", "Sem Emissão", "Sport 1 - Program Sportiv", "Best of Ligue 1 - S01E66"))
            assertFalse(t, sport(t, channel = "|XX| SPORT 1 HD", group = "SPORTS | OTT"))
        // the sport and the competition in other languages
        assertEquals(SportDetect.FOOTBALL, SportDetect.sportOf("Ποδόσφαιρο: Ομόνοια - Πάφος", emptyList()))
        assertEquals("Premier League", SportDetect.leagueOf("Футбол. Чемпионат Англии. Брентфорд - Лидс.", emptyList())?.name)
        assertEquals(SportDetect.VOLLEYBALL, SportDetect.sportOf("Pallavolo Femminile, CEV Champions League", emptyList()))
        assertEquals("CEV Champions League", SportDetect.leagueOf("Pallavolo Femminile, CEV Champions League", emptyList())?.name)
        assertEquals(SportDetect.HANDBALL, SportDetect.sportOf("EHF Champions League - Sporting CP x Dinamo", emptyList()))
        assertEquals("AFC Champions League", SportDetect.leagueOf("Kitchee vs Kuching City - AFC Champions League Two 2026/2027", emptyList())?.name)
        assertEquals(SportDetect.BASKETBALL, SportDetect.sportOf("Basketboll: NBA Charlotte - Boston", emptyList()))
        assertEquals(SportDetect.MOTOR, SportDetect.sportOf("Formel 1 - Rennen - GP Katar", emptyList()))
        assertEquals(SportDetect.AMERICAN_FOOTBALL, SportDetect.sportOf("NFL Football", emptyList()))
        assertEquals(SportDetect.HANDBALL, SportDetect.sportOf("Handbal: Sporting-Barca Handbal masculin Champions League", emptyList()))
        // a season long gone is a replay
        assertTrue(SportDetect.ofThePast("Madrid 2009: Nadal v Djokovic", 2026))
        assertFalse(SportDetect.ofThePast("Premier League 2025/26", 2026))
        assertFalse(SportDetect.ofThePast("PSG - OM", 2026))
        assertTrue(SportDetect.namesChannel("M+ Liga de Campeones 2", "|ES| M. L.CAMPEONES 2 FHD"))
        // what event channels show between games
        assertTrue(SportDetect.namesChannel("Sky Bundesliga 3", "|DE| SKY SPORT BUNDESLIGA 3 FHD (EVENT ONLY)"))
        assertFalse(SportDetect.namesChannel("Premier League", "|ES| DAZN 1 FHD"))
        // one game written two ways
        val a = SportDetect.sides("Manchester City vs Leeds United - English Premier League 2026/2027 - Week 13")!!
        val b = SportDetect.sides("Bundesliga 26/27 - Manchester City - Leeds United")!!
        assertEquals(a, b)
    }

    @Test fun storedCategories() {
        assertEquals("Sport|Football", SportDetect.storedCategories(listOf("Sport", "Football")))
        assertEquals(SportDetect.FILM_MARK, SportDetect.storedCategories(listOf("Film", "Comédie")))
        assertNull(SportDetect.storedCategories(listOf("Information")))
        assertNull(SportDetect.storedCategories(emptyList()))
        assertEquals(listOf("Sport", "Football"), SportDetect.categoriesOf("Sport|Football"))
        assertFalse(SportDetect.isSport("Batman v Superman", SportDetect.categoriesOf(SportDetect.FILM_MARK), "beIN Sports 1", "Sport"))
    }

    @Test fun replaysAndRealEvents() {
        fun live(t: String, vararg c: String) = SportDetect.isSport(t, c.toList(), "Sport 1", null)
        for (t in listOf("PSG - OM (différé)", "Benfica x Porto (Repetição)", "Flamengo x Vasco (Reposição)", "Arsenal v Chelsea (Delayed)",
            "إعادة: الهلال - النصر", "ملخص الهلال - النصر")) assertFalse(t, live(t))
        for (t in listOf("Show Jumping: Grand Prix of Aachen", "WRC: Rally Finland - Special Stage 12", "Chelsea v Arsenal - Extra Time",
            "Cycling: Ardennes Classics - Liège", "Channel Islands Derby: Jersey v Guernsey", "الأهلي × الزمالك")) assertTrue(t, live(t, "Sport"))
        assertFalse(live("Show Jumping: Highlights", "Sport"))
        // a category that says talk
        assertFalse(live("Le grand débat", "Sports talk"))
    }

    @Test fun whichFootball() {
        assertEquals(SportDetect.AMERICAN_FOOTBALL, SportDetect.sportOf("NFL: Bills at Jets", listOf("Football")))
        assertEquals(SportDetect.AMERICAN_FOOTBALL, SportDetect.sportOf("College Football: Ohio State at Michigan", listOf("Football")))
        assertEquals(SportDetect.FOOTBALL, SportDetect.sportOf("Monday Night Football: Leeds v Everton", listOf("Football")))
        assertEquals(null, SportDetect.leagueOf("Calcio: Italia - Francia", emptyList()))
        assertEquals("soccer/ita.1", SportDetect.leagueOf("Calcio, Serie A: Juventus - Milan", emptyList())?.id)
    }

    @Test fun sportsChannelNames() {
        for (n in listOf("MagentaSport 1", "BandSports", "SkySport1", "Movistar Deportes", "ESPORTES", "أبوظبي الرياضية")) assertTrue(n, SportDetect.isSportsChannel(n, null))
        for (n in listOf("Transport TV", "Passport", "France 2")) assertFalse(n, SportDetect.isSportsChannel(n, null))
    }

    @Test fun sameGameKey() {
        assertEquals(SportDetect.gameKey("EN DIRECT : PSG - OM"), SportDetect.gameKey("PSG / OM"))
        assertEquals(SportDetect.gameKey("Ligue 1 : PSG - OM"), SportDetect.gameKey("PSG vs OM"))
        assertEquals("arsenal chelsea", SportDetect.gameKey("LIVE: Arsenal vs. Chelsea"))
    }

    /** The guide of tools/mock_iptv.py (/sport.xml and the general mock's channels): every programme, and what Sport must say. */
    @Test fun mockGuide() {
        class P(val title: String, val cats: List<String>, val ch: String, val group: String, val sport: String?)
        val l = listOf(
            P("Ligue 1 : Lyon - Monaco", listOf("Football"), "beIN SPORTS 1", "Sport FR", SportDetect.FOOTBALL),
            P("Ligue 1 McDonald's : Paris Saint-Germain / Olympique de Marseille", listOf("Sport", "Football"), "beIN SPORTS 1", "Sport FR", SportDetect.FOOTBALL),
            P("Basket - Betclic Élite : Monaco / ASVEL", listOf("Basket-ball"), "beIN SPORTS 2", "Sport FR", SportDetect.BASKETBALL),
            P("Rugby - Top 14 : Stade Toulousain / Racing 92", listOf("Rugby"), "Canal+ Sport", "Sport FR", SportDetect.RUGBY),
            P("Premier League : Arsenal v Chelsea", listOf("Football"), "Canal+ Foot", "Sport FR", SportDetect.FOOTBALL),
            P("Liga : Real Madrid - FC Barcelone", listOf("Football"), "Canal+ Foot", "Sport FR", SportDetect.FOOTBALL),
            // a replay is no longer on the page: it is for what can be watched as it happens
            P("Ligue des champions : Real Madrid - PSG (rediffusion)", listOf("Football"), "RMC Sport 1", "Sport FR", null),
            P("Boxe : Ngannou vs Fury", listOf("Boxe"), "RMC Sport 1", "Sport FR", SportDetect.COMBAT),
            P("Tennis : ATP Finals - demi-finale", listOf("Tennis"), "Eurosport 1", "Sport FR", SportDetect.TENNIS),
            P("Cyclisme : Paris-Roubaix", listOf("Cyclisme"), "Eurosport 1", "Sport FR", SportDetect.CYCLING),
            P("Ski alpin : Coupe du monde - Slalom de Val d'Isère", listOf("Ski"), "Eurosport 2", "Sport FR", SportDetect.WINTER),
            P("Handball - Starligue : PSG Handball / Montpellier", listOf("Handball"), "L'Équipe", "Sport FR", SportDetect.HANDBALL),
            P("L'Équipe du soir", listOf("Magazine sportif"), "L'Équipe", "Sport FR", SportDetect.OTHER),
            P("Manchester United v Liverpool", emptyList(), "Sky Sports Main Event", "UK", SportDetect.FOOTBALL),
            P("Live Premier League Darts", listOf("Darts"), "Sky Sports Main Event", "UK", SportDetect.OTHER),
            P("F1: Abu Dhabi Grand Prix - Qualifying", emptyList(), "Sky Sports F1", "UK", SportDetect.MOTOR),
            P("Live: Ospreys v Leinster", listOf("Rugby Union"), "TNT Sports 1", "UK", SportDetect.RUGBY),
            P("NBA: Los Angeles Lakers @ Boston Celtics", emptyList(), "NBA TV", "US Sports", SportDetect.BASKETBALL),
            P("NHL Hockey: Lightning at Canadiens", emptyList(), "ESPN", "US Sports", SportDetect.HOCKEY),
            P("Rugby : Tournoi des Six Nations - France / Angleterre", listOf("Rugby"), "France 2", "Généralistes", SportDetect.RUGBY),
            P("Formule 1 : Grand Prix d'Abu Dhabi - Course", listOf("Sport"), "Canal+", "Généralistes", SportDetect.MOTOR),
            P("NBA : Lakers - Celtics", listOf("Basket-ball"), "W9", "Généralistes", SportDetect.BASKETBALL),
            // not sport
            P("Ligue 1, le mag", emptyList(), "Canal+", "Généralistes", null),
            P("Journal de 20h", listOf("Information"), "TF1", "Généralistes", null),
            P("Batman v Superman : L'Aube de la justice", listOf("Film", "Action"), "TF1", "Généralistes", null),
            P("Paris - Brest, la recette", listOf("Cuisine"), "Cuisine+", "Loisirs", null),
            P("Mr. & Mrs. Smith", listOf("Film"), "Ciné+ Frisson", "Cinéma", null),
            P("Kramer contre Kramer", listOf("Film", "Drame"), "Ciné+ Frisson", "Cinéma", null),
            P("Tom vs Jerry", listOf("Dessin animé"), "Gulli", "Jeunesse", null),
            P("Programme de nuit", listOf("Divertissement"), "beIN SPORTS 1", "Sport FR", null),
            // the general mock: "title — émission" on sports channels is no matchup
            P("Eurosport 2 HD 60 — émission n°102 & co: Épisode 102", listOf("Test"), "Eurosport 2 HD 60", "Sports", null),
            P("beIN Sports 1 — émission n°7 & co: Épisode 7", listOf("Test"), "beIN Sports 1", "Sports", null),
        )
        val wrong = l.filter { p ->
            val found = SportDetect.isSport(p.title, p.cats, p.ch, p.group)
            found != (p.sport != null) || (found && SportDetect.sportOf(p.title, p.cats, p.ch) != p.sport)
        }
        assertTrue(wrong.joinToString("\n") { it.title }, wrong.isEmpty())
    }
}
