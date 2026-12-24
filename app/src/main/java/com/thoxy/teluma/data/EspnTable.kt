package com.thoxy.teluma.data

import java.io.IOException
import java.io.Reader

/** A line of a table: [id] and [logo] of the team (none for a driver), its [cells] in the order of the table's columns. */
class TableRow(val id: String?, val name: String, val logo: String?, val rank: String, val cells: List<String>, /** what the place leads to, as the feed colours it */ val color: Int?)

/** A group, a conference, or the whole table when there is one: then [name] is not to be shown. */
class TableGroup(val name: String?, val columns: List<EspnTable.Col>, val rows: List<TableRow>)

class LeagueTable(val season: String, val groups: List<TableGroup>)

/** Reads ESPN's tables (site.api.espn.com/apis/v2/sports/<league>/standings). */
object EspnTable {
    enum class Col(val names: List<String>) {
        PLAYED(listOf("gamesPlayed")), WON(listOf("wins", "gamesWon")), DRAWN(listOf("ties", "gamesDrawn")), LOST(listOf("losses", "gamesLost")),
        OVERTIME(listOf("otLosses")), DIFF(listOf("pointDifferential", "pointsDifference")), POINTS(listOf("points", "championshipPts")), PCT(listOf("winPercent")),
    }

    fun url(league: String, base: String = Espn.BASE) = base.replace("/apis/site/v2/", "/apis/v2/") + "/$league/standings"

    private fun columns(league: String): List<Col> = when {
        league.startsWith("racing/") -> listOf(Col.POINTS)
        league.startsWith("hockey/") -> listOf(Col.PLAYED, Col.WON, Col.LOST, Col.OVERTIME, Col.DIFF, Col.POINTS)
        // "points" is something else there: what counts is the part of games won
        league.startsWith("basketball/") || league.startsWith("baseball/") -> listOf(Col.WON, Col.LOST, Col.DIFF, Col.PCT)
        league.startsWith("football/") -> listOf(Col.WON, Col.DRAWN, Col.LOST, Col.DIFF, Col.PCT)
        else -> listOf(Col.PLAYED, Col.WON, Col.DRAWN, Col.LOST, Col.DIFF, Col.POINTS)
    }

    /**
     * The table, or null when the feed has none of this season or the one before: it still gives some of long ago (the
     * Top 14's is of 2023), and an old table shown as today's is worse than none. Throws [IOException] for a cut answer.
     */
    fun read(r: Reader, league: String, year: Int): LeagueTable? {
        val answer = try {
            Json.parse(r) { path, _ -> path.isNotEmpty() && path[path.size - 1].let { it == "links" || it == "seasons" } }.obj()
        } catch (e: IllegalArgumentException) { throw IOException("ESPN: ${e.message}") }
        val root = answer ?: throw IOException("ESPN: no table")
        val parts = ArrayList<Map<String, Any?>>()
        fun walk(x: Map<String, Any?>) {
            if (x["standings"].obj()?.get("entries").list()?.isNotEmpty() == true) parts += x
            x["children"].list()?.forEach { c -> c.obj()?.let(::walk) }
        }
        walk(root)
        if (parts.isEmpty()) return null
        val first = parts[0]["standings"].obj()!!
        val season = first.s("season")?.toIntOrNull()
        if (season != null && season < year - 1) return null
        val cols = columns(league)
        val groups = parts.mapNotNull { p -> group(p, league, cols, parts.size > 1) }
        if (groups.isEmpty()) return null
        // "2026-27 French Ligue 1": the years alone
        val label = first.s("seasonDisplayName")?.substringBefore(' ') ?: season?.toString() ?: ""
        return LeagueTable(label, groups)
    }

    private fun group(p: Map<String, Any?>, league: String, cols: List<Col>, named: Boolean): TableGroup? {
        val rows = p["standings"].obj()?.get("entries").list().orEmpty().mapNotNull { it.obj() }.mapNotNull { e ->
            val team = e["team"].obj()
            val who = e["athlete"].obj() ?: team ?: return@mapNotNull null
            val stats = HashMap<String, String>()
            for (s in e["stats"].list().orEmpty()) s.obj()?.let { x -> x.s("name")?.let { n -> stats[n] = x.s("displayValue") ?: "" } }
            // the feed gives the teams in no order; a conference has its places under another name
            val rank = (stats["rank"] ?: stats["playoffSeed"])?.toIntOrNull() ?: 0
            rank to TableRow(team?.s("id"), who.s("displayName", "name") ?: return@mapNotNull null, team?.let { Espn.logo(it, league) }, "",
                cols.map { c -> c.names.firstNotNullOfOrNull { stats[it] } ?: "" }, color(e["note"].obj()?.s("color")))
        }
        if (rows.isEmpty()) return null
        val sorted = rows.sortedBy { if (it.first > 0) it.first else Int.MAX_VALUE }.mapIndexed { i, (rank, r) ->
            TableRow(r.id, r.name, r.logo, (if (rank > 0) rank else i + 1).toString(), r.cells, r.color)
        }
        // a column nobody has anything in (no draw in a sport that has them) goes
        val used = cols.indices.filter { i -> sorted.any { it.cells[i].isNotEmpty() } }
        return TableGroup(if (named) p.s("name") else null, used.map { cols[it] },
            if (used.size == cols.size) sorted else sorted.map { r -> TableRow(r.id, r.name, r.logo, r.rank, used.map { r.cells[it] }, r.color) })
    }

    private fun color(hex: String?): Int? = hex?.removePrefix("#")?.takeIf { it.length == 6 }?.toLongOrNull(16)?.let { (0xFF000000 or it).toInt() }
}
