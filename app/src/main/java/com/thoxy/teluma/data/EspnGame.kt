package com.thoxy.teluma.data

import java.io.IOException
import java.io.Reader

/**
 * Something that happened in a game. [home]: whose; null when the feed does not say. [who] is the player (or the feed's
 * own sentence for a [Kind.SCORE]), [other] the one who made the pass or, for a [Kind.SUB], who left; [score] home then
 * away once it counted.
 */
class GameEvent(val kind: Kind, val clock: String?, val home: Boolean?, val who: String, val other: String? = null, val score: Pair<Int, Int>? = null) {
    enum class Kind { GOAL, PENALTY, OWN_GOAL, MISSED, YELLOW, RED, SUB, TRY, CONVERSION, KICK, SCORE }
}

class GamePlayer(val name: String, val number: String?, val position: String?, val captain: Boolean, val left: Boolean, val entered: Boolean)

/** Who plays for one side: [rows] the starters from the goalkeeper to the attack when the [formation] is known. */
class LineUp(val home: Boolean, val formation: String?, val starters: List<GamePlayer>, val bench: List<GamePlayer>, val rows: List<List<GamePlayer>>)

/** One figure of both sides; [share] is the home side's part of the two, 0 to 1. [key] is one of [EspnGame.STATS]. */
class GameStat(val key: String, val home: String, val away: String, val share: Float)

/** A game's best player at [key] (one of [EspnGame.LEADERS]). */
class GameLeader(val key: String, val home: Boolean, val who: String, val value: String)

/** An earlier game of the same two teams. */
class Meeting(val start: Long, val home: String, val away: String, val score: String)

/** What ESPN tells of one game. Every part may be missing: a small competition has a score and nothing else. */
class GamePage(
    val state: Int, val status: String?, val homeScore: String?, val awayScore: String?,
    /** home then away, by half, quarter, period or inning */
    val periods: List<Pair<String, String>>,
    val events: List<GameEvent>, val lineUps: List<LineUp>, val stats: List<GameStat>, val leaders: List<GameLeader>,
    val venue: String?, val meetings: List<Meeting>,
) {
    /** The same with the visitors where the home side was: American sports name them first. Earlier games keep their own order. */
    fun turned() = GamePage(
        state, status, awayScore, homeScore, periods.map { it.second to it.first },
        events.map { GameEvent(it.kind, it.clock, it.home?.not(), it.who, it.other, it.score?.let { s -> s.second to s.first }) },
        lineUps.map { LineUp(!it.home, it.formation, it.starters, it.bench, it.rows) }.sortedBy { !it.home },
        stats.map { GameStat(it.key, it.away, it.home, 1f - it.share) },
        leaders.map { GameLeader(it.key, !it.home, it.who, it.value) }, venue, meetings,
    )
}

/**
 * Reads ESPN's page of a game (…/<league>/summary?event=<id>): 0.1 to 1 MB of which a few KB are shown, so every array
 * nothing here needs is dropped as it comes and the plays are looked at one by one.
 */
object EspnGame {
    fun url(league: String, id: String, base: String = Espn.BASE) = "$base/$league/summary?event=$id"

    /** The figures shown, in this order, each sport having its own: football, basketball, American football, hockey, baseball. */
    val STATS = listOf(
        "possessionPct", "totalShots", "shotsOnTarget", "wonCorners", "saves", "totalPasses", "foulsCommitted", "offsides", "yellowCards", "redCards",
        "fieldGoalsMade-fieldGoalsAttempted", "threePointFieldGoalsMade-threePointFieldGoalsAttempted", "freeThrowsMade-freeThrowsAttempted",
        "totalRebounds", "assists", "steals", "blocks", "turnovers",
        "firstDowns", "totalYards", "netPassingYards", "rushingYards", "possessionTime",
        "shotsTotal", "hits", "powerPlayGoals", "faceoffsWon", "penaltyMinutes",
        "batting.hits", "batting.homeRuns", "batting.walks", "pitching.strikeouts", "fielding.errors",
    )
    val LEADERS = listOf("points", "rebounds", "assists")

    /** the arrays of the answer that are read; the others are dropped */
    private val KEPT = setOf("header", "boxscore", "rosters", "keyEvents", "scoringPlays", "plays", "gameInfo", "leaders", "headToHeadGames")
    private val UNUSED = setOf("links", "logos", "players", "athletes", "images", "jerseyImages", "broadcasts", "notes", "series", "officials", "stats", "featuredAthletes", "record", "groups")

    /** Throws [IOException] for an answer cut in the middle or that is no game's. */
    fun read(r: Reader, league: String): GamePage {
        val happened = ArrayList<Map<String, Any?>>()
        val basket = league.startsWith("basketball/")
        val answer = try {
            Json.parse(r) { path, item ->
                val top = path.firstOrNull() ?: return@parse false
                val last = path[path.size - 1]
                when {
                    top !in KEPT -> true
                    // baseball's figures are one level further down
                    last == "stats" -> top != "boxscore" || path.size < 3 || path[path.size - 2] != "statistics"
                    last in UNUSED -> true
                    path.size > 1 -> false
                    // a hundred baskets are no list of key moments
                    top == "plays" -> { item.obj()?.takeIf { !basket && it.flag("scoringPlay") }?.let { happened += it }; true }
                    top == "keyEvents" || top == "scoringPlays" -> { item.obj()?.let { happened += it }; true }
                    else -> false
                }
            }.obj()
        } catch (e: IllegalArgumentException) { throw IOException("ESPN: ${e.message}") }
        val root = answer ?: throw IOException("ESPN: no game")
        val comp = root["header"].obj()?.get("competitions").list()?.firstOrNull().obj() ?: throw IOException("ESPN: no game")
        val sides = comp["competitors"].list().orEmpty().mapNotNull { it.obj() }
        val home = sides.firstOrNull { it.s("homeAway") == "home" }
        val away = sides.firstOrNull { it.s("homeAway") == "away" }
        val homeId = home?.let(::teamId); val awayId = away?.let(::teamId)
        fun isHome(team: Any?): Boolean? = when (team.obj()?.s("id")) { null -> null; homeId -> true; awayId -> false; else -> null }
        val type = comp["status"].obj()?.get("type").obj()
        val state = when (type?.s("state")) { "post" -> Game.POST; "in" -> Game.LIVE; else -> Game.PRE }
        if (happened.isEmpty()) comp["details"].list().orEmpty().mapNotNullTo(happened) { it.obj() }
        val rosters = root["rosters"].list().orEmpty().mapNotNull { it.obj() }
        return GamePage(state, if (state == Game.PRE) null else type?.s("shortDetail"),
            home?.s("score"), away?.s("score"),
            // rugby's feed gives the whole score to the second half
            if (league.startsWith("rugby/")) emptyList() else periods(home, away),
            if (league.startsWith("rugby/")) rugby(happened, ::isHome) else events(happened, ::isHome),
            rosters.mapNotNull { lineUp(it, league.startsWith("rugby/")) }.sortedBy { !it.home },
            stats(root["boxscore"].obj()), leaders(root["leaders"].list(), basket, ::isHome),
            root["gameInfo"].obj()?.get("venue").obj()?.let(Espn::place),
            meetings(root["headToHeadGames"].list(), sides))
    }

    private fun teamId(x: Map<String, Any?>) = x["team"].obj()?.s("id") ?: x.s("id")

    private fun periods(home: Map<String, Any?>?, away: Map<String, Any?>?): List<Pair<String, String>> {
        fun of(x: Map<String, Any?>?) = x?.get("linescores").list().orEmpty().map { it.obj()?.s("displayValue") ?: "" }
        val h = of(home); val a = of(away)
        return (0 until maxOf(h.size, a.size)).map { (h.getOrNull(it) ?: "") to (a.getOrNull(it) ?: "") }
    }

    private fun people(e: Map<String, Any?>) = e["participants"].list().orEmpty().mapNotNull { it.obj()?.get("athlete").obj()?.s("displayName", "shortName") }
    private fun clock(e: Map<String, Any?>) = e["clock"].obj()?.s("displayValue")
    private fun score(e: Map<String, Any?>): Pair<Int, Int>? {
        return (e.s("homeScore")?.toIntOrNull() ?: return null) to (e.s("awayScore")?.toIntOrNull() ?: return null)
    }

    /** Football's key events carry no score: it is counted. The other sports' scoring plays carry a sentence and the score. */
    private fun events(list: List<Map<String, Any?>>, isHome: (Any?) -> Boolean?): List<GameEvent> {
        val out = ArrayList<GameEvent>()
        var h = 0; var a = 0
        for (e in list) {
            // the penalties after extra time make no goal
            if (e.flag("shootout")) continue
            val home = isHome(e["team"])
            val who = people(e)
            val type = e["type"].obj()?.s("type")
            val given = score(e)
            if (type == null || given != null) {
                val people = who.takeIf { e["type"].obj()?.s("abbreviation") == "goal" }?.takeIf { it.isNotEmpty() }
                if (people != null) out += GameEvent(GameEvent.Kind.GOAL, moment(e), home, people[0], people.drop(1).joinToString(", ").ifEmpty { null }, given)
                else e.s("text")?.let { out += GameEvent(GameEvent.Kind.SCORE, moment(e), home, it, null, given) }
                    ?: simple(e, home, who, h, a)?.let { x -> out += x; x.score?.let { h = it.first; a = it.second } }
                continue
            }
            val kind = when {
                type.startsWith("own-goal") -> GameEvent.Kind.OWN_GOAL
                type == "penalty---scored" -> GameEvent.Kind.PENALTY
                type.startsWith("penalty---") -> GameEvent.Kind.MISSED
                type.startsWith("goal") -> GameEvent.Kind.GOAL
                type == "yellow-card" -> GameEvent.Kind.YELLOW
                type.contains("red-card") -> GameEvent.Kind.RED
                type == "substitution" -> GameEvent.Kind.SUB
                else -> continue
            }
            // a goal the video took back stays in the list, without counting
            val counts = kind == GameEvent.Kind.GOAL || kind == GameEvent.Kind.PENALTY || kind == GameEvent.Kind.OWN_GOAL
            if (counts && !e.flag("scoringPlay")) continue
            // an own goal is already given to the team it counts for
            if (counts) when (home) { true -> h++; false -> a++; null -> {} }
            val other = who.getOrNull(1)?.takeIf { kind == GameEvent.Kind.GOAL || kind == GameEvent.Kind.SUB }
            out += GameEvent(kind, clock(e), home, who.firstOrNull() ?: continue, other, if (counts && home != null) h to a else null)
        }
        return out
    }

    /** "Q3 4:12" is each sport's own: the period then its clock, or the inning. */
    private fun moment(e: Map<String, Any?>): String? {
        val p = e["period"].obj()?.s("number")
        val c = clock(e)
        return listOfNotNull(p, c).joinToString(" · ").ifEmpty { null }
    }

    /** The short list of the header, for a football game without key events: flags instead of types. */
    private fun simple(e: Map<String, Any?>, home: Boolean?, who: List<String>, h: Int, a: Int): GameEvent? {
        val name = who.firstOrNull() ?: return null
        val kind = when {
            e.flag("redCard") -> GameEvent.Kind.RED
            e.flag("yellowCard") -> GameEvent.Kind.YELLOW
            !e.flag("scoringPlay") -> return null
            e.flag("ownGoal") -> GameEvent.Kind.OWN_GOAL
            e.flag("penaltyKick") -> GameEvent.Kind.PENALTY
            else -> GameEvent.Kind.GOAL
        }
        if (kind == GameEvent.Kind.RED || kind == GameEvent.Kind.YELLOW) return GameEvent(kind, clock(e), home, name)
        val s = when (home) { true -> h + 1 to a; false -> h to a + 1; null -> null }
        return GameEvent(kind, clock(e), home, name, who.getOrNull(1)?.takeIf { kind == GameEvent.Kind.GOAL }, s)
    }

    /** Rugby lists who leaves and who comes on one after the other: a change is the two together. */
    private fun rugby(list: List<Map<String, Any?>>, isHome: (Any?) -> Boolean?): List<GameEvent> {
        val out = ArrayList<GameEvent>()
        val left = ArrayList<Triple<Boolean?, String?, String>>()
        val entered = ArrayList<Triple<Boolean?, String?, String>>()
        for (e in list) {
            val type = e["type"].obj()?.s("text")?.lowercase() ?: continue
            val home = isHome(e["team"]); val at = clock(e)
            val name = people(e).firstOrNull() ?: continue
            if (type == "player substituted" || type == "substitute on") {
                val on = type == "substitute on"
                val pair = (if (on) left else entered).let { l -> l.firstOrNull { it.first == home && it.second == at }?.also { l.remove(it) } }
                if (pair == null) (if (on) entered else left) += Triple(home, at, name)
                else out += GameEvent(GameEvent.Kind.SUB, at, home, if (on) name else pair.third, if (on) pair.third else name)
                continue
            }
            val kind = when {
                type.contains("missed") -> continue
                type.contains("yellow") -> GameEvent.Kind.YELLOW
                type.contains("red card") -> GameEvent.Kind.RED
                type.contains("conversion") -> GameEvent.Kind.CONVERSION
                type.contains("try") -> GameEvent.Kind.TRY
                type.contains("penalty goal") || type.contains("drop goal") -> GameEvent.Kind.KICK
                else -> continue
            }
            out += GameEvent(kind, at, home, name, null, if (kind == GameEvent.Kind.YELLOW || kind == GameEvent.Kind.RED) null else score(e))
        }
        return out
    }

    private fun lineUp(x: Map<String, Any?>, rugby: Boolean): LineUp? {
        val all = x["roster"].list().orEmpty().mapNotNull { it.obj() }.mapNotNull { p ->
            val a = p["athlete"].obj() ?: return@mapNotNull null
            val number = p.s("jersey")
            // rugby's feed says nobody starts, but its numbers do
            val starts = if (rugby) (number?.toIntOrNull() ?: 99) in 1..15 else p.flag("starter")
            starts to GamePlayer(a.s("shortName", "displayName") ?: return@mapNotNull null, number, p["position"].obj()?.s("abbreviation"),
                p.flag("captain"), subbed(p["subbedOut"]), subbed(p["subbedIn"]))
        }
        val starters = all.filter { it.first }.map { it.second }
        if (starters.isEmpty()) return null
        val sorted = if (rugby) starters.sortedBy { it.number?.toIntOrNull() ?: 99 } else starters
        val formation = x.s("formation")
        val bench = all.filter { !it.first }.map { it.second }.let { l -> if (rugby) l.sortedBy { it.number?.toIntOrNull() ?: 99 } else l.sortedBy { !it.entered } }
        return LineUp(x.s("homeAway") == "home", formation, sorted, bench, if (rugby) emptyList() else rows(sorted, formation))
    }

    private fun subbed(v: Any?): Boolean = v == true || v.obj()?.flag("didSub") == true

    /** how far from the goal a place is, then from left to right */
    private fun depth(p: GamePlayer) = when (p.position?.substringBefore('-')) {
        "G", "GK" -> 0; "SW" -> 1; "CD", "LB", "RB", "D", "LWB", "RWB" -> 2; "DM" -> 3; "CM", "LM", "RM", "M" -> 4; "AM" -> 5
        "LF", "RF", "CF" -> 6; "F", "FW", "ST" -> 7; else -> 4
    }
    private fun lateral(p: GamePlayer): Int {
        val pos = p.position ?: return 0
        return when { pos.endsWith("-L") -> -1; pos.endsWith("-R") -> 1; pos.startsWith("L") -> -2; pos.startsWith("R") -> 2; else -> 0 }
    }

    /** The eleven laid out as the [formation] says ("4-2-3-1"), from the goalkeeper; nothing when the two do not fit. */
    private fun rows(starters: List<GamePlayer>, formation: String?): List<List<GamePlayer>> {
        val lines = formation?.split('-')?.map { it.trim().toIntOrNull() ?: return emptyList() } ?: return emptyList()
        val keeper = starters.filter { depth(it) == 0 }
        val field = starters.filter { depth(it) != 0 }.sortedBy(::depth)
        if (keeper.size != 1 || lines.any { it < 1 } || lines.sum() != field.size) return emptyList()
        val out = arrayListOf(keeper)
        var at = 0
        for (n in lines) { out += field.subList(at, at + n).sortedBy(::lateral); at += n }
        return out
    }

    private fun stats(box: Map<String, Any?>?): List<GameStat> {
        fun of(side: String): Map<String, String> {
            val m = HashMap<String, String>()
            val t = box?.get("teams").list().orEmpty().mapNotNull { it.obj() }.firstOrNull { it.s("homeAway") == side } ?: return m
            for (s in t["statistics"].list().orEmpty().mapNotNull { it.obj() }) {
                val name = s.s("name") ?: continue
                val inner = s["stats"].list()
                if (inner != null) for (i in inner.mapNotNull { it.obj() }) m["$name.${i.s("name")}"] = i.s("displayValue") ?: continue
                else m[name] = s.s("displayValue") ?: continue
            }
            return m
        }
        val h = of("home"); val a = of("away")
        val out = STATS.mapNotNull { k ->
            val x = h[k] ?: return@mapNotNull null; val y = a[k] ?: return@mapNotNull null
            val nx = number(x); val ny = number(y)
            if (k == "possessionPct" && nx + ny <= 0f) return@mapNotNull null
            val unit = if (k == "possessionPct" && !x.endsWith("%")) " %" else ""
            GameStat(k, x + unit, y + unit, if (nx + ny <= 0f) 0.5f else nx / (nx + ny))
        }
        // a game that has not begun: only zeros
        return if (out.all { number(it.home) == 0f && number(it.away) == 0f }) emptyList() else out
    }

    /** "49-95" (made of tried) counts 49, "31:20" its seconds */
    private fun number(s: String): Float {
        val t = s.substringBefore('-').removeSuffix("%").trim()
        if (':' in t) return t.split(':').fold(0f) { acc, x -> acc * 60 + (x.toFloatOrNull() ?: 0f) }
        return (t.toFloatOrNull() ?: 0f).coerceAtLeast(0f)
    }

    private fun leaders(l: List<Any?>?, basket: Boolean, isHome: (Any?) -> Boolean?): List<GameLeader> {
        if (!basket) return emptyList()
        return l.orEmpty().mapNotNull { it.obj() }.flatMap { t ->
            val home = isHome(t["team"]) ?: return@flatMap emptyList()
            t["leaders"].list().orEmpty().mapNotNull { it.obj() }.mapNotNull { c ->
                val key = c.s("name")?.takeIf { it in LEADERS } ?: return@mapNotNull null
                val best = c["leaders"].list()?.firstOrNull().obj() ?: return@mapNotNull null
                GameLeader(key, home, best["athlete"].obj()?.s("shortName", "displayName") ?: return@mapNotNull null, best.s("displayValue") ?: return@mapNotNull null)
            }
        }.sortedWith(compareBy({ LEADERS.indexOf(it.key) }, { !it.home }))
    }

    private fun meetings(l: List<Any?>?, sides: List<Map<String, Any?>>): List<Meeting> {
        val names = sides.mapNotNull { x -> (teamId(x) ?: return@mapNotNull null) to (x["team"].obj()?.s("displayName", "name") ?: return@mapNotNull null) }.toMap()
        return l.orEmpty().mapNotNull { it.obj() }.flatMap { it["events"].list().orEmpty() }.mapNotNull { it.obj() }.mapNotNull { e ->
            Meeting(Espn.time(e.s("gameDate")) ?: return@mapNotNull null, names[e.s("homeTeamId")] ?: return@mapNotNull null, names[e.s("awayTeamId")] ?: return@mapNotNull null,
                "${e.s("homeTeamScore") ?: return@mapNotNull null} - ${e.s("awayTeamScore") ?: return@mapNotNull null}")
        }.distinctBy { it.start }.sortedByDescending { it.start }.take(5)
    }
}
