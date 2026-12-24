package com.thoxy.teluma.ui

import com.thoxy.teluma.R
import com.thoxy.teluma.data.EspnGame
import com.thoxy.teluma.data.Game
import com.thoxy.teluma.data.GameEvent
import com.thoxy.teluma.data.GameMatch
import com.thoxy.teluma.data.GamePage
import com.thoxy.teluma.data.League
import com.thoxy.teluma.data.LeagueTable
import com.thoxy.teluma.data.Leagues
import com.thoxy.teluma.data.Side
import com.thoxy.teluma.data.SportDetect
import com.thoxy.teluma.feature.BoardGame
import com.thoxy.teluma.feature.GameChannel
import com.thoxy.teluma.feature.SportAlerts
import com.thoxy.teluma.feature.SportGuide
import com.thoxy.teluma.feature.SportPages
import com.thoxy.teluma.feature.SportPrefs
import com.thoxy.teluma.feature.Team
import com.thoxy.teluma.feature.TeamPage
import com.thoxy.teluma.util.Time

/**
 * What a page of Sport holds, the same on TV ([TvSportPage]) and on touch ([MobileSportPage]): what can be done
 * ([side]) and its [parts], each a list of lines. [load] asks for what is missing or stale; [changed] is called when
 * something new is there to show.
 */
abstract class SportModel(protected val act: MainActivity) {
    class Part(val id: String, val label: String)
    var changed: () -> Unit = {}
    abstract val title: String
    /** the game at the top of the page, if it is one's */
    open val head: BoardGame? get() = null
    open val badge: String? get() = null
    open fun side(): List<SportLine> = emptyList()
    abstract fun parts(): List<Part>
    abstract fun lines(part: String): List<SportLine>
    /** [part]: the one on screen */
    abstract fun load(part: String?)

    protected fun s(id: Int) = act.getString(id)
    protected fun part(id: String, label: Int) = Part(id, s(label))
    protected fun note(id: Int) = listOf(SportLine.Note(s(id)))

    /** follow a team or stop, for the pages of a game and of a team */
    protected fun follow(league: String, t: Side): SportLine {
        val on = SportPrefs.follows(league, t)
        return SportLine.Act(act.getString(if (on) R.string.sp_unfollow else R.string.sp_follow, t.name), if (on) R.drawable.ic_star else R.drawable.ic_star_border) {
            val now = SportPrefs.toggleFollow(league, t)
            act.toast(act.getString(if (now) R.string.sp_followed else R.string.sp_unfollowed, t.name))
            SportGuide.clear(); SportAlerts.changed(); changed()
        }
    }

    /** The lines of a table, the teams of [marked] (ids) on a tint; with [near], only the group they are in. */
    protected fun table(t: LeagueTable, marked: Set<String>, near: Boolean): List<SportLine> {
        val groups = if (near) t.groups.filter { g -> g.rows.any { it.id in marked } }.ifEmpty { t.groups } else t.groups
        val out = ArrayList<SportLine>()
        if (t.season.isNotEmpty()) out += SportLine.Note(act.getString(R.string.sp_season, t.season))
        for (g in groups) { out += SportLine.Columns(g); g.rows.mapTo(out) { SportLine.Place(g, it, it.id != null && it.id in marked) } }
        return out
    }

    /** a line of a table: the team's page */
    fun place(l: SportLine.Place, league: League) {
        val id = l.row.id ?: return
        // a constructor is no team with a calendar
        if (league.event) return
        act.openTeam(Team(Leagues.family(league.id), id, l.row.name, league.id), l.row.logo)
    }
    /** the competition [lines] of a table are of */
    open val tableOf: League? get() = null
}

/** Why a channel is given for a game, as shown: "In the guide: …" down to "Broadcaster according to ESPN". */
fun channelReason(act: MainActivity, c: GameChannel): String {
    val how = act.getString(when (c.why) {
        GameMatch.Why.BOTH_SIDES -> R.string.sp_why_both
        GameMatch.Why.EVENT -> R.string.sp_why_event
        GameMatch.Why.CHANNEL_NAME -> R.string.sp_why_name
        GameMatch.Why.USUAL -> R.string.sp_why_usual
        GameMatch.Why.ONE_SIDE -> R.string.sp_why_one
        GameMatch.Why.COMPETITION -> R.string.sp_why_competition
        GameMatch.Why.BROADCASTER -> R.string.sp_why_network
    })
    val sure = act.getString(if (c.seen == GameMatch.SURE) R.string.sp_showing else R.string.sp_maybe)
    return listOfNotNull(sure, how, c.prog?.let { Time.hm(it.start) + "  " + it.title }).joinToString(" · ")
}

/**
 * Plays [c], chosen by the viewer among several for a game: it is then the first one offered for that competition. A
 * channel made for that one game (named after it) says nothing of the next ones.
 */
fun MainActivity.watchFor(card: BoardGame, c: GameChannel) {
    if (c.why != GameMatch.Why.CHANNEL_NAME && Leagues.byId(card.league.id) != null) SportPrefs.setUsual(card.league.id, c.channel)
    watchChannel(c.channel, com.thoxy.teluma.data.Repo.groupOf(c.channel))
}

private fun MainActivity.openSport(m: SportModel) = push(if (isTv) TvSportPage(this, m) else MobileSportPage(this, m))
fun MainActivity.openGame(card: BoardGame) = openSport(GameModel(this, card))
fun MainActivity.openTeam(t: Team, logo: String? = null) = openSport(TeamModel(this, t, logo))
fun MainActivity.openTables(league: League? = null) = openSport(TablesModel(this, league))

/** Info on a game, and OK where nothing surely shows it now. */
internal fun surelyOn(card: BoardGame, now: Long) = card.game.live && card.channels.firstOrNull()?.let { it.seen == GameMatch.SURE && (it.prog == null || it.prog.isNow(now)) } == true

// ------------------------------------------------------------------ a game

class GameModel(act: MainActivity, private var card: BoardGame) : SportModel(act) {
    private var page: GamePage? = null
    private var asked = false
    private var failed = false
    private var table: LeagueTable? = null
    private var tableAsked = false
    private var tableFailed = false

    override val title get() = leagueName(act, card.league)
    override val head get() = card
    override val tableOf get() = card.league

    override fun load(part: String?) {
        SportPages.game(card.game) { p, bad ->
            asked = true; failed = bad
            if (p != null) { page = p; card = card.with(p) }
            changed()
        }
        SportPages.refresh(card) { card = it; page?.let { p -> card = card.with(p) }; changed() }
        if (part == TABLE || table == null && !tableAsked) SportPages.table(card.league) { t, bad -> tableAsked = true; tableFailed = bad; table = t; changed() }
    }

    override fun side(): List<SportLine> {
        val l = ArrayList<SportLine>()
        val g = card.game
        val now = Time.now()
        if (card.secret) l += SportLine.Act(s(R.string.sp_show_score), R.drawable.ic_visibility) { BoardGame.shown += g.id; changed() }
        if (g.state != Game.POST) {
            l += SportLine.Head(s(R.string.sp_where))
            if (card.channels.isEmpty()) l += SportLine.Note(s(R.string.sp_no_channel_long))
            for (c in card.channels) l += SportLine.Watch(c, channelReason(act, c), SportPrefs.isUsual(card.league.id, c.channel))
            card.channels.firstOrNull { it.prog != null && it.prog.start > now }?.let { c ->
                l += SportLine.Act(s(R.string.g_remind), R.drawable.ic_bell) { act.toggleReminder(c.channel, c.prog!!) }
            }
        }
        val ss = (sides(card)?.toList() ?: listOfNotNull(g.home, g.away)).filter { it.id != null }
        if (ss.isNotEmpty()) l += SportLine.Head(s(R.string.sp_my_teams))
        for (t in ss) {
            l += follow(g.league, t)
            if (SportPrefs.follows(g.league, t)) l += SportLine.Act(act.getString(R.string.sp_team_page, t.name), R.drawable.ic_calendar) {
                act.openTeam(Team(Leagues.family(g.league), t.id!!, t.name, g.league), t.logo)
            }
        }
        return l
    }

    override fun parts(): List<Part> {
        val p = page
        val l = ArrayList<Part>()
        // while the score is hidden, neither is shown what gives it away
        if (!card.secret) {
            if (p != null && p.events.isNotEmpty()) l += part(MOMENTS, R.string.sp_moments)
            if (p != null && (p.stats.isNotEmpty() || p.leaders.isNotEmpty() || periods(p))) l += part(STATS, R.string.sp_stats)
        }
        if (p != null && p.lineUps.isNotEmpty()) l += part(LINEUPS, R.string.sp_lineups)
        if (card.game.order.isNotEmpty() && !card.secret) l += part(ORDER, R.string.sp_ranking)
        if (table != null && !card.secret) l += part(TABLE, R.string.sp_table)
        l += part(ABOUT, R.string.sp_about)
        return l
    }

    private fun periods(p: GamePage) = p.periods.size > 1 && card.league.sport != SportDetect.FOOTBALL

    override fun lines(part: String): List<SportLine> {
        // the two sides in the order the top of the page has them
        val first = card.homeFirst
        val p = if (first) page else page?.turned()
        val h = if (first) card.game.home else card.game.away; val a = if (first) card.game.away else card.game.home
        return when (part) {
            MOMENTS -> {
                val l = p?.events.orEmpty().map { SportLine.Moment(it, what(it.kind)) }
                // under way, what just happened comes first
                if (card.game.live) l.reversed() else l
            }
            STATS -> stats(p, h, a)
            LINEUPS -> lineUps(p, h, a)
            ORDER -> card.game.order.mapIndexed { i, n -> SportLine.Fact((i + 1).toString(), n) }
            TABLE -> table?.let { table(it, setOfNotNull(h?.id, a?.id), near = true) } ?: note(R.string.sp_no_table)
            else -> about(p)
        }
    }

    private fun stats(p: GamePage?, h: Side?, a: Side?): List<SportLine> {
        p ?: return emptyList()
        val l = ArrayList<SportLine>()
        if (h != null && a != null) l += SportLine.Best("", h.short, a.short)
        if (periods(p) && h != null && a != null) l += SportLine.Periods(h.short, a.short, p.periods, (h.score ?: "") to (a.score ?: ""))
        for (k in EspnGame.LEADERS) {
            val of = p.leaders.filter { it.key == k }
            fun best(home: Boolean) = of.firstOrNull { it.home == home }?.let { "${it.who}  ${it.value}" } ?: ""
            if (of.isNotEmpty()) l += SportLine.Best(statName(k), best(true), best(false))
        }
        p.stats.mapTo(l) { SportLine.Stat(it, statName(it.key)) }
        return l
    }

    private fun lineUps(p: GamePage?, h: Side?, a: Side?): List<SportLine> {
        val l = ArrayList<SportLine>()
        val ups = p?.lineUps.orEmpty()
        val marks = !card.secret
        for (u in ups) if (u.rows.isNotEmpty()) {
            val team = (if (u.home) h else a)?.name ?: ""
            l += SportLine.Head(listOfNotNull(team, u.formation).joinToString("  ·  "))
            l += SportLine.Pitch(u, team, marks)
        }
        val home = ups.firstOrNull { it.home }; val away = ups.firstOrNull { !it.home }
        fun both(x: List<com.thoxy.teluma.data.GamePlayer>, y: List<com.thoxy.teluma.data.GamePlayer>) {
            for (i in 0 until maxOf(x.size, y.size)) l += SportLine.Players(x.getOrNull(i), y.getOrNull(i), marks)
        }
        // no formation to draw (rugby, a small competition): the two lists side by side
        if (ups.any { it.rows.isEmpty() }) {
            l += SportLine.Best("", h?.short ?: "", a?.short ?: "")
            both(home?.starters.orEmpty(), away?.starters.orEmpty())
        }
        if (ups.any { it.bench.isNotEmpty() }) {
            l += SportLine.Head(s(R.string.sp_bench))
            both(home?.bench.orEmpty(), away?.bench.orEmpty())
        }
        return l
    }

    private fun about(p: GamePage?): List<SportLine> {
        val g = card.game
        val l = ArrayList<SportLine>()
        if (!asked && g.home?.id != null) l += SportLine.Note(s(R.string.sp_loading))
        else if (failed && page == null) l += SportLine.Note(s(R.string.sp_scores_failed))
        l += SportLine.Fact(s(R.string.sp_competition), leagueName(act, card.league))
        l += SportLine.Fact(s(R.string.sp_date), if (g.timeValid && !g.allDay) Time.day(g.start) + "  " + Time.hm(g.start) else Time.day(g.start))
        (p?.venue ?: g.venue)?.let { l += SportLine.Fact(s(R.string.sp_venue), it) }
        if (g.networks.isNotEmpty()) l += SportLine.Fact(s(R.string.sp_networks), g.networks.joinToString(", "))
        if (!p?.meetings.isNullOrEmpty()) {
            l += SportLine.Head(s(R.string.sp_meetings))
            // the one on this page is among them once it is over
            for (m in p!!.meetings) if (!card.secret || m.start != g.start) l += SportLine.Fact(day(m.start), "${m.home}  ${m.score}  ${m.away}")
        }
        if (tableAsked && table == null && card.league.table) l += SportLine.Note(s(if (tableFailed) R.string.sp_scores_failed else R.string.sp_no_table))
        return l
    }

    private fun day(t: Long): String = java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(t))

    private fun what(k: GameEvent.Kind) = s(when (k) {
        GameEvent.Kind.GOAL -> R.string.sp_ev_goal; GameEvent.Kind.PENALTY -> R.string.sp_ev_penalty; GameEvent.Kind.OWN_GOAL -> R.string.sp_ev_own_goal
        GameEvent.Kind.MISSED -> R.string.sp_ev_missed; GameEvent.Kind.YELLOW -> R.string.sp_ev_yellow; GameEvent.Kind.RED -> R.string.sp_ev_red
        GameEvent.Kind.SUB -> R.string.sp_ev_sub; GameEvent.Kind.TRY -> R.string.sp_ev_try; GameEvent.Kind.CONVERSION -> R.string.sp_ev_conversion
        GameEvent.Kind.KICK -> R.string.sp_ev_kick; GameEvent.Kind.SCORE -> R.string.sp_scores
    })

    private fun statName(key: String) = s(when (key) {
        "possessionPct" -> R.string.sp_st_possession; "totalShots", "shotsTotal" -> R.string.sp_st_shots; "shotsOnTarget" -> R.string.sp_st_on_target
        "wonCorners" -> R.string.sp_st_corners; "saves" -> R.string.sp_st_saves; "totalPasses" -> R.string.sp_st_passes; "foulsCommitted" -> R.string.sp_st_fouls
        "offsides" -> R.string.sp_st_offsides; "yellowCards" -> R.string.sp_st_yellow; "redCards" -> R.string.sp_st_red
        "fieldGoalsMade-fieldGoalsAttempted" -> R.string.sp_st_field_goals; "threePointFieldGoalsMade-threePointFieldGoalsAttempted" -> R.string.sp_st_threes
        "freeThrowsMade-freeThrowsAttempted" -> R.string.sp_st_free_throws; "totalRebounds", "rebounds" -> R.string.sp_st_rebounds
        "assists" -> R.string.sp_st_assists; "steals" -> R.string.sp_st_steals; "blocks" -> R.string.sp_st_blocks; "turnovers" -> R.string.sp_st_turnovers
        "points" -> R.string.sp_st_points; "firstDowns" -> R.string.sp_st_first_downs; "totalYards" -> R.string.sp_st_yards
        "netPassingYards" -> R.string.sp_st_passing; "rushingYards" -> R.string.sp_st_rushing; "possessionTime" -> R.string.sp_st_time
        "hits" -> R.string.sp_st_checks; "powerPlayGoals" -> R.string.sp_st_power; "faceoffsWon" -> R.string.sp_st_faceoffs
        "penaltyMinutes" -> R.string.sp_st_penalties; "batting.hits" -> R.string.sp_st_hits; "batting.homeRuns" -> R.string.sp_st_homers
        "batting.walks" -> R.string.sp_st_walks; "pitching.strikeouts" -> R.string.sp_st_strikeouts; "fielding.errors" -> R.string.sp_st_errors
        else -> R.string.sp_stats
    })

    companion object {
        const val MOMENTS = "moments"; const val STATS = "stats"; const val LINEUPS = "lineups"
        const val ORDER = "order"; const val TABLE = "table"; const val ABOUT = "about"
    }
}

// ------------------------------------------------------------------ a team

class TeamModel(act: MainActivity, private val team: Team, private val logo: String?) : SportModel(act) {
    private var page: TeamPage? = null
    private var asked = false
    private var failed = false
    private var table: LeagueTable? = null
    override val title get() = team.name
    override val badge get() = logo ?: com.thoxy.teluma.feature.SportScores.logoOf(team)
    override val tableOf get() = page?.league

    override fun load(part: String?) {
        SportPages.team(team) { p, bad ->
            asked = true; failed = bad; page = p ?: page
            page?.league?.let { l -> SportPages.table(l) { t, _ -> table = t; changed() } }
            changed()
        }
    }

    private fun asSide() = Side(team.id, team.name, team.name, listOf(team.name), null, false, badge)

    override fun side(): List<SportLine> {
        val l = ArrayList<SportLine>()
        l += follow(team.league.ifEmpty { team.family }, asSide())
        val t = table; val lg = page?.league
        // the table tells the results: not while they are hidden
        val row = t?.groups?.firstNotNullOfOrNull { g -> g.rows.firstOrNull { it.id == team.id } }
        if (row != null && lg != null && !SportPrefs.spoilerFree) l += SportLine.Note(leagueName(act, lg) + "  ·  " + act.getString(R.string.sp_place, row.rank))
        return l
    }

    override fun parts(): List<Part> {
        val l = arrayListOf(part(NEXT, R.string.sp_next_games), part(RESULTS, R.string.sp_results))
        if (table != null) l += part(GameModel.TABLE, R.string.sp_table)
        return l
    }

    override fun lines(part: String): List<SportLine> {
        if (part == GameModel.TABLE) return table?.let { table(it, setOf(team.id), near = true) } ?: note(R.string.sp_no_table)
        val list = page?.let { if (part == NEXT) it.next else it.results }
        return when {
            list == null && !asked -> note(R.string.sp_loading)
            list == null -> note(if (failed) R.string.sp_scores_failed else R.string.sp_empty_scores)
            list.isEmpty() -> note(R.string.sp_empty_scores)
            else -> list.map { SportLine.Card(it, if (it.game.state == Game.POST) Time.day(it.game.start) else gameStatus(act, it)) }
        }
    }

    companion object { const val NEXT = "next"; const val RESULTS = "results" }
}

// ------------------------------------------------------------------ the tables

/** The tables of the viewer's competitions, then the others there are. */
class TablesModel(act: MainActivity, first: League?) : SportModel(act) {
    private class Got(val table: LeagueTable?, val failed: Boolean)
    private val got = HashMap<String, Got>()
    private var shown: League? = first
    private val leagues = SportPrefs.leagues.let { on -> Leagues.withScores.filter { it.table && (it.id in on || it === first) }.sortedBy { it !== first } }
    override val title get() = s(R.string.sp_tables)
    override val tableOf get() = shown

    override fun parts() = leagues.map { Part(it.id, leagueName(act, it)) }

    override fun load(part: String?) {
        val l = leagues.firstOrNull { it.id == part } ?: return
        shown = l
        SportPages.table(l) { t, bad -> got[l.id] = Got(t, bad); changed() }
    }

    override fun lines(part: String): List<SportLine> {
        val g = got[part] ?: return note(R.string.sp_loading)
        val t = g.table ?: return note(if (g.failed) R.string.sp_scores_failed else R.string.sp_no_table)
        val mine = SportPrefs.teams.filter { it.family == Leagues.family(part) && it.id.isNotEmpty() }.map { it.id }.toSet()
        return table(t, mine, near = false)
    }
}
