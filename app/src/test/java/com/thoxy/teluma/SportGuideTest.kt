package com.thoxy.teluma

import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Db
import com.thoxy.teluma.data.League
import com.thoxy.teluma.data.Leagues
import com.thoxy.teluma.data.Program
import com.thoxy.teluma.data.SportDetect
import com.thoxy.teluma.feature.SportGuide
import com.thoxy.teluma.feature.SportProg
import com.thoxy.teluma.feature.Team
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.random.Random

/** Sport read from the stored verdicts (prog.sp): the same cards as when every programme was judged on opening. */
class SportGuideTest {
    private var ids = 0L
    private fun ch(name: String, epg: String, num: Int = 1, offset: Int = 0) =
        Channel(++ids, num, name, null, "g", "http://x/$ids", epg, null, 0, null, null, "k$ids", null).also { it.pl = 1; it.epgOffset = offset }

    private val now = 1_780_000_000_000L
    private val min = 60_000L

    private fun rows(raw: List<Db.SportRow>) = raw.map { Db.SportRow(it.ch, it.start, it.stop, it.title, it.cat, SportDetect.storedVerdict(it.title, it.cat)) }

    @Test fun foldFastPathIsTheSame() {
        val samples = listOf("", " ", "PSG - OM", "LIVE: Arsenal vs. Chelsea", "Canal+2 Fussball", "F1: Abu Dhabi GP", "ligue1", "Top14", "UFC300x",
            "  a  ", "..x..", "A1B2c3", "Mr. & Mrs. Smith", "NBA: Lakers @ Celtics", "tab\there", "12h30", "x_y-z", "Pro D2")
        for (t in samples) assertEquals(t, SportDetect.foldSlow(t), SportDetect.fold(t))
        val r = Random(3)
        val alphabet = "aZ9 -_.:/@&+()'!x0Qe "
        repeat(5000) {
            val t = String(CharArray(r.nextInt(0, 30)) { alphabet[r.nextInt(alphabet.length)] })
            assertEquals(t, SportDetect.foldSlow(t), SportDetect.fold(t))
        }
        // accents and other letters keep the full path
        assertEquals(SportDetect.foldSlow("L'Équipe du soir"), SportDetect.fold("L'Équipe du soir"))
        assertEquals(" fussball ", SportDetect.fold("Fußball"))
    }

    @Test fun matchupAndLeagueShortcutsAreTheSame() {
        val r = Random(5)
        val bits = listOf("v", "vs", "V.", "VS.", "@", "at", "AT", "x", "X", "-", "–", "/", " ", "  ", "\t", "a", "PSG", "OM", "ſ", "é", ".")
        repeat(20000) {
            val t = (0 until r.nextInt(0, 9)).joinToString("") { bits[r.nextInt(bits.size)] }
            for (sc in listOf(true, false)) assertEquals("[$t] $sc", SportDetect.isMatchupByRegex(t, sc), SportDetect.isMatchup(t, sc))
        }
        fun brute(folded: String): League? {
            var best: League? = null; var len = 0
            for (l in Leagues.ALL) for (w in l.folded) if (w.length > len && folded.contains(w) && l.foldedNot.none { folded.contains(it) }) { best = l; len = w.length }
            return best
        }
        val words = Leagues.ALL.flatMap { it.words + it.notWords } + listOf("le", "mag", "PSG", "1", "2", "live", "tennis", "rugby")
        repeat(20000) {
            val f = SportDetect.fold((0 until r.nextInt(0, 5)).joinToString(" ") { words[r.nextInt(words.size)] })
            assertEquals(f, brute(f)?.id, Leagues.find(f)?.id)
        }
    }

    @Test fun storedVerdicts() {
        assertEquals(SportDetect.SP_YES, SportDetect.storedVerdict("Lyon - Monaco", SportDetect.storedCategories(listOf("Football"))))
        assertEquals(SportDetect.SP_YES, SportDetect.storedVerdict("Ligue 1 : PSG - OM", null))
        assertEquals(SportDetect.SP_ON_SPORTS_CHANNEL, SportDetect.storedVerdict("Manchester United v Liverpool", null))
        assertEquals(SportDetect.SP_NO, SportDetect.storedVerdict("Batman v Superman", SportDetect.storedCategories(listOf("Film"))))
        assertEquals(SportDetect.SP_NO, SportDetect.storedVerdict("Journal de 20h", null))
    }

    @Test fun onlySportsChannelsTakeTitlesAlone() {
        val sports = ch("beIN SPORTS 1", "bein1")
        val general = ch("TF1", "tf1", num = 2)
        val raw = listOf(
            Db.SportRow("bein1", now - 10 * min, now + 80 * min, "Manchester United v Liverpool", null),
            Db.SportRow("tf1", now - 10 * min, now + 80 * min, "Tom vs Jerry", null),
            Db.SportRow("tf1", now + 60 * min, now + 180 * min, "Ligue 1 : PSG - OM", null),
        )
        val l = SportGuide.build(mapOf(1L to listOf(sports, general)), mapOf(sports to "Sport", general to "TV"), emptyList(), now) { _, _, _ -> rows(raw) }
        assertEquals(listOf("Manchester United v Liverpool", "Ligue 1 : PSG - OM"), l.map { it.p.title })
        assertEquals(SportDetect.FOOTBALL, l[1].sport)
    }

    /** HD / FHD copies and other providers' spellings of one game make one card; an event channel naming itself makes none. */
    @Test fun oneCardPerGame() {
        val a = ch("|AR| BEIN SPORTS 6 FHD", "bein6", num = 1)
        val b = ch("|AR| BEIN SPORTS 6 HD", "bein6", num = 2)
        val c = ch("|FR| CANAL+ FOOT FHD", "cfoot", num = 3)
        val d = ch("|DE| SKY SPORT BUNDESLIGA 3 FHD (EVENT ONLY)", "skybl3", num = 4)
        val raw = listOf(
            Db.SportRow("bein6", now - 10 * min, now + 100 * min, "Manchester City vs Leeds United - English Premier League 2026/2027 - Week 13", null),
            Db.SportRow("cfoot", now - 25 * min, now + 95 * min, "Manchester City / Leeds", null),
            Db.SportRow("skybl3", now - 60 * min, now + 120 * min, "Sky Bundesliga 3", null),
        )
        val l = SportGuide.build(mapOf(1L to listOf(a, b, c, d)), mapOf(a to "SPORTS", b to "SPORTS", c to "FRANCE", d to "SPORTS"), emptyList(), now) { _, _, _ -> rows(raw) }
        assertEquals(1, l.size)
        assertEquals(listOf(a, b, c), l[0].channels)
        assertEquals("Premier League", l[0].league?.name)
    }

    /** The old reading (every programme of the window judged on opening) and the new one give the same cards. */
    @Test fun sameCardsAsJudgingOnOpening() {
        val r = Random(11)
        val teams = listOf("PSG", "OM", "Lyon", "Arsenal", "Chelsea", "Lakers", "Celtics", "Toulouse", "Racing 92")
        val leagues = listOf("Ligue 1", "Premier League", "Top 14", "NBA", "Formula 1", "ATP", "Champions League")
        val words = listOf("Journal", "Magazine", "Cuisine", "Météo", "Les feux", "Enquête", "Batman", "Superman")
        val chans = (0 until 60).map { i -> ch(if (i % 5 == 0) "Sport $i" else "Chaîne $i", "e${i % 50}", num = 60 - i, offset = if (i % 17 == 0) 60 else 0).also { it.fav = i % 7 == 0 } }
        val raw = ArrayList<Db.SportRow>()
        for (e in 0 until 50) {
            var t = now - 6 * 60 * min + r.nextLong(0, 60 * min)
            repeat(30) {
                val d = listOf(30L, 60L, 90L, 120L)[r.nextInt(4)] * min
                val x = r.nextInt(10)
                val title = when (x) {
                    0, 1 -> "${teams.random(r)} - ${teams.random(r)}"
                    2 -> "${leagues.random(r)} : ${teams.random(r)} vs ${teams.random(r)}"
                    3 -> "${leagues.random(r)}, le mag"
                    4 -> "${words.random(r)} v ${words.random(r)}"
                    else -> "${words.random(r)} ${r.nextInt(100)}"
                }
                val cats = when (r.nextInt(6)) { 0 -> listOf("Sport", "Football"); 1 -> listOf("Film"); 2 -> listOf("Rugby"); else -> emptyList() }
                raw += Db.SportRow("e$e", t, t + d, title, SportDetect.storedCategories(cats))
                t += d
            }
        }
        val groupName = chans.associateWith { it.group }
        val followed = listOf(Team("soccer", "", "PSG"))
        val byPl = mapOf(1L to chans)
        val new = SportGuide.build(byPl, groupName, followed, now) { _, from, to -> rows(raw).filter { it.sp > 0 && it.stop > from && it.start < to } }
        val old = oldLoad(byPl, groupName, followed, raw)
        fun show(l: List<SportProg>) = l.map { "${it.p.title}|${it.p.start}|${it.p.stop}|${it.channels.map { c -> c.id }}|${it.sport}|${it.league?.id}|${it.mine}|${it.matchup}" }
        assertTrue(old.size > 20)
        assertEquals(show(old), show(new))
    }

    /** SportGuide.load before the stored verdicts, with the rows its query returned. */
    private fun oldLoad(byPl: Map<Long, List<Channel>>, groupName: Map<Channel, String>, teams: List<Team>, all: List<Db.SportRow>): List<SportProg> {
        val end = SportGuide.windowEnd(now)
        val hits = ArrayList<Pair<Program, Channel>>()
        val info = HashMap<Program, Triple<String, League?, Boolean>>()
        for ((_, chans) in byPl) {
            val byEpg = chans.groupBy { it.epg }
            val sportsCh = chans.filter { SportDetect.isSportsChannel(it.name, groupName[it]) }.toHashSet()
            val shift = chans.maxOfOrNull { kotlin.math.abs(it.epgOffset) }?.toLong()?.times(60_000L) ?: 0L
            for (r in all.filter { it.start < end + shift && it.stop > now - shift }) {
                val cats = SportDetect.categoriesOf(r.cat)
                val v = SportDetect.verdict(r.title, cats)
                if (v == SportDetect.Verdict.NO) continue
                for (c in byEpg[r.ch].orEmpty()) {
                    if (v == SportDetect.Verdict.ON_SPORTS_CHANNEL && c !in sportsCh) continue
                    if (v == SportDetect.Verdict.ON_SPORTS_NAME && !SportDetect.isSportsChannel(c.name, null)) continue
                    val off = c.epgOffset * 60_000L
                    val p = Program(r.start + off, r.stop + off, r.title)
                    if (p.stop <= now || p.start >= end) continue
                    hits += p to c
                    info[p] = Triple(SportDetect.sportOf(r.title, cats, c.name), SportDetect.leagueOf(r.title, cats), SportDetect.isMatchup(r.title, true))
                }
            }
        }
        // the cards themselves are made the same way: what is compared is how the programmes are found
        return SportGuide.cards(hits, info, teams, now)
    }

    @Test fun teamsByTheirUsualNames() {
        val psg = Team("soccer", "160", "Paris Saint-Germain", "soccer/fra.1")
        val f = SportDetect.FOOTBALL
        fun named(t: Team, title: String, sport: String = f, matchup: Boolean = true) = t.namedIn(SportDetect.fold(title), matchup, sport)
        assertTrue(named(psg, "Ligue 1 : PSG - OM"))
        assertTrue(named(Team("soccer", "360", "Manchester United"), "Man Utd v Leeds"))
        // the short names are for the games of its sport
        assertFalse(named(psg, "PSG - Montpellier", SportDetect.HANDBALL)); assertFalse(named(psg, "PSG, le club", matchup = false))
        // stored as before when followed before, with its league since
        assertEquals(psg.stored, Team.of(psg.stored)?.stored); assertEquals("", Team.of("soccer\u001F160\u001FPSG")?.league)
        val asked = com.thoxy.teluma.data.Leagues.of("soccer", psg.league).map { it.id }
        assertTrue("soccer/fra.coupe_de_france" in asked && "soccer/uefa.champions" in asked && "soccer/eng.1" !in asked)
        assertTrue("soccer/eng.1" in com.thoxy.teluma.data.Leagues.of("soccer", "soccer/uefa.champions").map { it.id })
    }

    @Test fun cacheUseAndInvalidation() {
        val chans = listOf(ch("A", "a"))
        val found = SportGuide.Found(now, chans, "t", 4, emptyList())
        assertEquals(SportGuide.Use.FRESH, SportGuide.use(found, chans, "t", 4, now + 60_000))
        // five minutes on, or a new guide / channel change in the database: shown at once, read again behind
        assertEquals(SportGuide.Use.STALE, SportGuide.use(found, chans, "t", 4, now + 5 * 60_000))
        assertEquals(SportGuide.Use.STALE, SportGuide.use(found, chans, "t", 5, now + 1000))
        assertEquals(SportGuide.Use.STALE, SportGuide.use(found, chans, "t", 4, now - 1000))
        // another channel list (a playlist update) or other teams: not shown
        assertEquals(SportGuide.Use.NONE, SportGuide.use(found, chans.toList(), "t", 4, now + 1000))
        assertEquals(SportGuide.Use.NONE, SportGuide.use(found, chans, "u", 4, now + 1000))
        assertEquals(SportGuide.Use.NONE, SportGuide.use(null, chans, "t", 4, now))
    }

    /**
     * One measure on a guide of the size of a big Xtream list (tools: a TSV of "ch start stop title cat" rows):
     * SPORT_BENCH=<dir with all.tsv and hits.tsv>. Not part of the normal run.
     */
    @Test fun bench() {
        val dir = System.getenv("SPORT_BENCH")?.let(::File)
        assumeTrue(dir != null && dir.isDirectory)
        fun read(f: String) = File(dir, f).readLines().map { l -> l.split('\t').let { Db.SportRow(it[0], it[1].toLong(), it[2].toLong(), it[3], it[4].ifEmpty { null }) } }
        val all = read("all.tsv")
        val hits = read("hits.tsv")
        val chans = (0 until 5282).map { ch(if (it % 9 == 0) "Sport $it" else "Chaîne $it", "ch$it.fr", num = it) }
        val byPl = mapOf(1L to chans)
        val groupName = chans.associateWith { "Groupe ${it.num % 300}" }
        fun ms(t0: Long) = (System.nanoTime() - t0) / 1_000_000
        repeat(2) { round ->
            var t0 = System.nanoTime()
            var n = 0
            for (r in all) n += SportDetect.foldSlow(r.title).length
            val slowFold = ms(t0)
            t0 = System.nanoTime()
            for (r in all) n += SportDetect.fold(r.title).length
            val fastFold = ms(t0)
            t0 = System.nanoTime()
            val sp = all.map { SportDetect.storedVerdict(it.title, it.cat) }
            val verdicts = ms(t0)
            t0 = System.nanoTime()
            val old = oldLoadAt(byPl, groupName, hits)
            val oldMs = ms(t0)
            val stored = rows(hits).filter { it.sp > 0 }
            t0 = System.nanoTime()
            val new = SportGuide.build(byPl, groupName, emptyList(), now) { _, _, _ -> stored }
            val newMs = ms(t0)
            println("round $round: fold ${all.size} titles slow $slowFold ms / fast $fastFold ms; verdicts of all ${verdicts} ms (${sp.count { it > 0 }} sport); " +
                "opening: old ${oldMs} ms (${hits.size} rows judged) -> new ${newMs} ms (${stored.size} rows), ${old.size}/${new.size} cards $n")
        }
    }

    private fun oldLoadAt(byPl: Map<Long, List<Channel>>, groupName: Map<Channel, String>, rows: List<Db.SportRow>) = oldLoad(byPl, groupName, emptyList(), rows)

    @Test fun likeAnyMatchesLikeSqlite() {
        val t = listOf("%paris%", "%marse_lle%")
        assertTrue(com.thoxy.teluma.data.GameMatch.likeAny("Ligue 1 : PARIS SG - Lens", t))
        assertTrue(com.thoxy.teluma.data.GameMatch.likeAny("OM - Marseílle direct", t))
        assertTrue(!com.thoxy.teluma.data.GameMatch.likeAny("Lyon - Lens", t))
        assertTrue(!com.thoxy.teluma.data.GameMatch.likeAny("Pari", t))
    }
}
