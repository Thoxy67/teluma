package com.thoxy.teluma.ui

import com.thoxy.teluma.R
import com.thoxy.teluma.data.Leagues
import com.thoxy.teluma.data.SportDetect
import com.thoxy.teluma.feature.SportAlerts
import com.thoxy.teluma.feature.SportGuide
import com.thoxy.teluma.feature.SportPrefs
import com.thoxy.teluma.feature.SportScores
import com.thoxy.teluma.feature.Team

/**
 * Settings > Sport (a Teluma addition): the scores from the internet (off by default, with what ESPN then sees), the
 * leagues they cover, the favourite teams, the scores kept hidden, the words about those teams' games, and whether Sport shows in the main menu. Side panels as the other pages.
 */
class SportSettings(private val act: MainActivity) {
    private fun s(id: Int) = act.getString(id)
    private fun panel(title: String, build: () -> List<MenuItem>) = SidePanel(act, title, build(), builder = build, page = true).show()

    fun open() = panel(s(R.string.sport)) {
        listOf(
            MenuItem(s(R.string.sp_settings_scores), keepOpen = true, switch = SportPrefs.scores) {
                SportPrefs.scores = !SportPrefs.scores
                if (!SportPrefs.scores) SportScores.clear()
                SportAlerts.changed()
                act.refreshPanels()
            },
            MenuItem(s(R.string.sp_settings_privacy), enabled = false),
            MenuItem(s(R.string.sp_settings_leagues), act.getString(R.string.sp_settings_leagues_n, SportPrefs.leagues.size), keepOpen = true,
                enabled = SportPrefs.scores) { leagues() },
            MenuItem(s(R.string.sp_settings_teams), SportPrefs.teams.joinToString(", ") { it.name }.ifEmpty { s(R.string.sp_settings_teams_none) },
                keepOpen = true, oneLine = true) { teams() },
            MenuItem(s(R.string.sp_settings_spoiler), s(R.string.sp_settings_spoiler_sub), keepOpen = true, enabled = SportPrefs.scores, switch = SportPrefs.spoilerFree) {
                SportPrefs.spoilerFree = !SportPrefs.spoilerFree
                SportAlerts.changed()
                act.refreshPanels()
            },
            MenuItem(s(R.string.sp_settings_remind), s(R.string.sp_settings_remind_sub), keepOpen = true, enabled = SportPrefs.scores, switch = SportPrefs.remind) {
                SportPrefs.remind = !SportPrefs.remind
                SportAlerts.changed()
                act.refreshPanels()
            },
            MenuItem(s(R.string.sp_settings_goals), s(R.string.sp_settings_goals_sub), keepOpen = true, enabled = SportPrefs.scores && !SportPrefs.spoilerFree,
                switch = SportPrefs.goals && !SportPrefs.spoilerFree) {
                SportPrefs.goals = !SportPrefs.goals
                SportAlerts.changed()
                act.refreshPanels()
            },
            MenuItem(s(R.string.sp_record), s(R.string.sp_record_sub), keepOpen = true, enabled = SportPrefs.teams.isNotEmpty(), switch = com.thoxy.teluma.feature.TeamGames.on) {
                com.thoxy.teluma.feature.TeamGames.let { it.on = !it.on; it.look() }
                act.refreshPanels()
            },
            MenuItem(s(R.string.sp_settings_show_menu), keepOpen = true, switch = !SportPrefs.hidden) {
                SportPrefs.hidden = !SportPrefs.hidden
                act.refreshPanels()
            },
        )
    }

    /** The leagues of the scores, by sport, each a switch. */
    private fun leagues() = panel(s(R.string.sp_settings_leagues)) {
        val on = SportPrefs.leagues
        Leagues.withScores.groupBy { it.sport }.entries.sortedBy { SportDetect.SPORTS.indexOf(it.key) }.flatMap { (sport, list) ->
            listOf(MenuItem(sportName(act, sport), enabled = false, header = true)) + list.map { l ->
                MenuItem(leagueName(act, l), keepOpen = true, switch = l.id in on) {
                    val now = SportPrefs.leagues
                    SportPrefs.leagues = if (l.id in now) now - l.id else now + l.id
                    act.refreshPanels()
                }
            }
        }
    }

    /** The followed teams (OK asks whether to stop following one) and a row to add one by its name. */
    private fun teams() = panel(s(R.string.sp_settings_teams)) {
        SportPrefs.teams.map { t ->
            MenuItem(t.name, t.family.takeIf { it.contains('/') || it.isNotEmpty() }?.let { f -> Leagues.byId(f)?.let { leagueName(act, it) } ?: familyName(f) },
                keepOpen = true) { remove(t) }
        } + MenuItem(s(R.string.sp_settings_add_team), keepOpen = true) {
            act.editText(s(R.string.sp_settings_add_team), "", hint = s(R.string.sp_settings_team_name)) { v ->
                val name = v.trim()
                if (name.isNotEmpty() && SportPrefs.teams.none { it.name.equals(name, ignoreCase = true) }) {
                    SportPrefs.teams = SportPrefs.teams + Team("", "", name)
                    SportGuide.clear()
                }
                act.refreshPanels()
            }
        }
    }

    private fun familyName(f: String) = when (f) { "soccer" -> sportName(act, SportDetect.FOOTBALL); "rugby" -> sportName(act, SportDetect.RUGBY); else -> null }

    private fun remove(t: Team) {
        act.confirm2(act.getString(R.string.sp_settings_remove_team_q, t.name), null, s(R.string.sp_settings_remove), s(R.string.v_cancel)) {
            SportPrefs.teams = SportPrefs.teams.filterNot { it.stored == t.stored }
            SportGuide.clear()
            SportAlerts.changed()
            act.refreshPanels()
        }
    }
}
