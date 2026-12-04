package com.thoxy.teluma.data

import java.io.Reader
import java.util.Calendar
import java.util.TimeZone

/** A team, or a fighter / driver (no [id]). [names] are the ways the feed writes it, for finding it in guides. */
class Side(val id: String?, val name: String, val short: String, val names: List<String>, val score: String?, val winner: Boolean)

/**
 * A game, a race session, a fight card or a tournament on ESPN's scoreboards. [status] is the feed's own text once
 * started ("67'", "FT", "Q3 4:12") or for a game without a set time ([timeValid] false: [start] then only gives its day).
 */
class Game(
    val id: String,
    val league: String,
    val start: Long,
    val end: Long?,
    val state: Int,
    val status: String?,
    val title: String,
    val home: Side?,
    val away: Side?,
    val networks: List<String>,
    val timeValid: Boolean = true,
    /** a tournament on for days (tennis): it has no time of its own */
    val allDay: Boolean = false,
) {
    val live get() = state == LIVE
    companion object { const val PRE = 0; const val LIVE = 1; const val POST = 2 }
}

/**
 * Reads the answers of ESPN's public site API (site.api.espn.com/apis/site/v2/sports/<league>/scoreboard): one
 * league's `events`. Anything unexpected in an answer gives no games rather than an error.
 */
object Espn {
    const val BASE = "https://site.api.espn.com/apis/site/v2/sports"

    /** Scoreboard of [league] (an id of [Leagues]) for one US-Eastern day ([day] yyyyMMdd). */
    fun url(league: String, day: String, base: String = BASE) = "$base/$league/scoreboard?dates=$day&limit=200"

    fun parse(r: Reader, league: String, now: Long): List<Game> = try {
        val root = Json.parse(r).obj() ?: return emptyList()
        root["events"].list().orEmpty().flatMap { e -> e.obj()?.let { games(it, league, now) }.orEmpty() }
    } catch (_: IllegalArgumentException) { emptyList() }

    fun parse(s: String, league: String, now: Long) = parse(s.reader(), league, now)

    private val LOWER_TIERS = Regex("\\bITF\\b|\\b125\\b|Challenger", RegexOption.IGNORE_CASE)
    private val VERSUS = Regex("\\s+vs?\\.?\\s+", RegexOption.IGNORE_CASE)
    private val NAME_WORD = Regex("\\p{L}{3,}")

    private fun games(e: Map<String, Any?>, league: String, now: Long): List<Game> {
        val id = e.s("id") ?: return emptyList()
        val name = e.s("name") ?: return emptyList()
        val comps = e["competitions"].list().orEmpty().mapNotNull { it.obj() }
        if (league.startsWith("racing/")) {
            // a race weekend: one game per session (practice, qualifying, race), named after the event
            return comps.mapNotNull { c ->
                val session = c["type"].obj()?.s("abbreviation")?.let { if (it == "Qual") "Qualifying" else it }
                game(c.s("id") ?: return@mapNotNull null, league, c.s("date"), null, c["status"].obj(), c.s("timeValid") != "false",
                    listOfNotNull(name, session).joinToString(" · "), null, null, networks(c), now)
            }
        }
        // the tours' feeds also list WTA 125, ITF and Challenger events, which guides do not show
        if (league.startsWith("tennis/") && LOWER_TIERS.containsMatchIn(name)) return emptyList()
        val first = comps.firstOrNull()
        var home: Side? = null; var away: Side? = null
        if (league.startsWith("mma/")) {
            // a fight card: its sides are the main event's fighters ("UFC 320: A vs B"), the first named listed away
            val sides = name.substringAfter(':').split(VERSUS)
            if (sides.size == 2) {
                val (a, b) = sides.map { part -> NAME_WORD.findAll(part).lastOrNull()?.value?.let { Side(null, it, it, listOf(it), null, false) } }
                home = b; away = a
            }
        } else first?.let { c ->
            for (x in c["competitors"].list().orEmpty().mapNotNull { it.obj() }) {
                val side = side(x) ?: continue
                when (x.s("homeAway")) { "home" -> home = side; "away" -> away = side }
            }
        }
        val status = if (league.startsWith("mma/") || first == null) e["status"].obj() else first["status"].obj() ?: e["status"].obj()
        return listOfNotNull(game(id, league, e.s("date"), e.s("endDate"), status, first?.s("timeValid") != "false", name, home, away,
            comps.flatMap { networks(it) }.distinct(), now))
    }

    private fun side(x: Map<String, Any?>): Side? {
        val t = x["team"].obj() ?: x["athlete"].obj() ?: return null
        val display = t.s("displayName", "fullName")
        val short = t.s("shortDisplayName", "shortName")
        val nick = t.s("name")
        val name = display ?: short ?: nick ?: return null
        val score = x["score"].let { s -> s.obj()?.s("displayValue") ?: Json.text(s) }?.trim()?.ifEmpty { null }
        return Side(t.s("id") ?: x.s("id"), name, short ?: name, listOfNotNull(display, short, nick).distinct(), score, x.flag("winner"))
    }

    private fun networks(c: Map<String, Any?>): List<String> =
        c["broadcasts"].list().orEmpty().flatMap { b -> b.obj()?.get("names").list().orEmpty().mapNotNull { Json.text(it) } }

    private fun game(id: String, league: String, date: String?, endDate: String?, status: Map<String, Any?>?, timeValid: Boolean, title: String,
                     home: Side?, away: Side?, networks: List<String>, now: Long): Game? {
        val start = time(date) ?: return null
        val end = time(endDate)
        val type = status?.get("type").obj()
        val state = when (type?.s("state")) {
            "post" -> Game.POST
            "in" -> if (start > now) Game.PRE else Game.LIVE
            "pre" -> Game.PRE
            // coming tournaments have no status at all
            else -> if (start > now) Game.PRE else if (end != null && end <= now) Game.POST else Game.LIVE
        }
        val tennis = league.startsWith("tennis/")
        val text = when {
            tennis -> null
            state == Game.PRE -> type?.s("shortDetail")?.takeIf { !timeValid }
            else -> status?.s("summary") ?: type?.s("shortDetail")
        }
        val allDay = tennis && end != null && end - start > 20 * 3_600_000L
        return Game(id, league, start, end, state, text, title, home, away, networks, timeValid, allDay)
    }

    /** "2026-12-02T19:30Z" (ESPN's UTC times, with or without seconds) to epoch ms. */
    fun time(iso: String?): Long? {
        if (iso == null || iso.length < 16) return null
        val digits = iso.filter { it.isDigit() }
        if (digits.length < 12) return null
        val c = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        c.clear()
        c.set(digits.substring(0, 4).toInt(), digits.substring(4, 6).toInt() - 1, digits.substring(6, 8).toInt(),
            digits.substring(8, 10).toInt(), digits.substring(10, 12).toInt(), if (digits.length >= 14) digits.substring(12, 14).toInt() else 0)
        return c.timeInMillis
    }

    private val EASTERN: TimeZone = TimeZone.getTimeZone("America/New_York")

    /** ESPN's `dates=` days (US Eastern, yyyyMMdd) that [from, to) touches; Eastern days last 23 to 25 hours. */
    fun days(from: Long, to: Long): List<String> {
        if (to <= from) return emptyList()
        val f = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).apply { timeZone = EASTERN }
        return ((from until to step 6 * 3_600_000L) + (to - 1)).map { f.format(java.util.Date(it)) }.distinct()
    }

    /** The Eastern day of [t] (a game without a set time is on that date wherever the viewer is). */
    fun dayOf(t: Long): String = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).apply { timeZone = EASTERN }.format(java.util.Date(t))
}
