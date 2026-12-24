package com.thoxy.teluma.feature

import com.thoxy.teluma.App
import com.thoxy.teluma.data.Db
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Espn
import com.thoxy.teluma.data.Game
import com.thoxy.teluma.data.GameMatch
import com.thoxy.teluma.data.League
import com.thoxy.teluma.data.Leagues
import com.thoxy.teluma.data.Program
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.data.Side
import com.thoxy.teluma.data.SportDetect
import com.thoxy.teluma.util.Http
import java.io.IOException
import java.io.InputStreamReader
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * A team followed in Sport: [id] is ESPN's ("" for a name typed in the settings), [family] its competitions
 * ([Leagues.family]), [league] the one of the game it was followed from ("" when not known).
 */
class Team(val family: String, val id: String, val name: String, val league: String = "") {
    val stored get() = (listOf(family, id, name) + listOf(league).filter { it.isNotEmpty() }).joinToString(SEP)
    internal val folded = SportDetect.fold(name)
    /** the names guides give it ("PSG", "Man Utd"): short ones among them, so only for a game of its sport */
    private val aliases by lazy { GameMatch.names(Side(id, name, name, emptyList(), null, false), null).map { SportDetect.fold(it) }.filter { it.isNotBlank() } }
    private val sport by lazy { Leagues.withScores.firstOrNull { Leagues.family(it.id) == family }?.sport }

    /** The programme [folded] ([SportDetect.fold]) names this team; [matchup], [of]: what it is a game of ([SportDetect.sportOf]). */
    internal fun namedIn(folded: String, matchup: Boolean, of: String): Boolean = this.folded.isNotBlank() && folded.contains(this.folded) ||
        matchup && (sport == null || of == sport || of == SportDetect.OTHER) && aliases.any { folded.contains(it) }

    companion object {
        const val SEP = "\u001F"
        fun of(s: String) = s.split(SEP).takeIf { it.size == 3 || it.size == 4 }?.let { Team(it[0], it[1], it[2], it.getOrElse(3) { "" }) }
    }
}

/** Settings > Sport. Scores are off until the viewer turns them on: nothing is sent to ESPN before that. */
object SportPrefs {
    private val p get() = App.prefs
    var scores: Boolean
        get() = p.b("sport_scores", false)
        set(v) = p.setB("sport_scores", v)
    /** the Sport entry is left out of the main menu */
    var hidden: Boolean
        get() = p.b("sport_hidden", false)
        set(v) = p.setB("sport_hidden", v)
    /** the leagues of the scores (ids of [Leagues]); the country's own ones until the viewer picks */
    var leagues: Set<String>
        get() = p.sv("sport_leagues")?.split(',')?.filter { Leagues.byId(it) != null }?.toSet() ?: Leagues.defaults(Locale.getDefault().country)
        set(v) = p.setSv("sport_leagues", v.joinToString(","))
    var teams: List<Team>
        get() = (p.sv("sport_teams") ?: "").split('\n').mapNotNull { Team.of(it) }.sortedBy { it.name.lowercase() }
        set(v) = p.setSv("sport_teams", v.joinToString("\n") { it.stored }.ifEmpty { null })

    fun follows(league: String, side: Side): Boolean {
        val f = Leagues.family(league)
        return teams.any { t -> (t.id.isNotEmpty() && t.id == side.id && t.family == f) || (t.id.isEmpty() && GameMatch.names(side, Leagues.byId(league)).any { SportDetect.fold(it) == t.folded }) }
    }

    /** Follows [side] of a game of [league], or stops following it; true when it is now followed. */
    fun toggleFollow(league: String, side: Side): Boolean {
        val f = Leagues.family(league)
        val now = follows(league, side)
        teams = if (now) teams.filterNot { t -> (t.id.isNotEmpty() && t.id == side.id && t.family == f) || (t.id.isEmpty() && GameMatch.names(side, Leagues.byId(league)).any { SportDetect.fold(it) == t.folded }) }
        else teams + Team(f, side.id ?: "", side.name, league)
        return !now
    }
}

/**
 * A sport programme of the TV guide: on [channels] (best first: favourites, then the list's order; the same game on
 * several channels is one), its [sport] and competition, [mine] when it names a followed team.
 */
class SportProg(val p: Program, val channels: List<Channel>, val sport: String, val league: League?, val mine: Boolean, val matchup: Boolean) {
    val channel get() = channels.first()
}

/**
 * The sport of the viewer's own guide, from now to the end of the evening (6 in the morning), on the visible channels.
 * Read on a worker thread from the guide's index of sport programmes (prog.sp, worked out when the guide is stored),
 * kept five minutes or until the channel lists, the followed teams or the guide change. Past that, what was found is
 * given at once and read again behind it: the screen is never left empty while a new guide is read.
 */
object SportGuide {
    /** What a reading found: at [at], of [channels] (that very list), [teams] ([Team.stored]) and [data] ([Db.dataGen]). */
    internal class Found(val at: Long, val channels: List<Channel>, val teams: String, val data: Int, val list: List<SportProg>)
    internal enum class Use { FRESH, STALE, NONE }
    @Volatile private var cache: Found? = null
    private const val KEEP = 5 * 60_000L
    /** the readings under way (main thread), by what they read: a second screen or category waits for the same one */
    private val waiting = HashMap<String, MutableList<(List<SportProg>) -> Unit>>()

    /** The end of what Sport shows: the next 6 o'clock after the coming midnight, so that a night's games are in. */
    fun windowEnd(now: Long): Long = Calendar.getInstance().run {
        timeInMillis = now
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        add(Calendar.DAY_OF_MONTH, 1); add(Calendar.HOUR_OF_DAY, 6)
        timeInMillis
    }

    /**
     * [done] gets the programmes on the main thread: on now first, then by start. Once more after a moment when what
     * it got at once was stale.
     */
    fun find(done: (List<SportProg>) -> Unit) {
        val now = System.currentTimeMillis()
        val chans = Repo.channels
        val teams = SportPrefs.teams
        val teamKey = teams.joinToString { it.stored }
        val data = App.db.dataGen
        val c = cache
        val use = use(c, chans, teamKey, data, now)
        if (c != null && use != Use.NONE) done(c.list.filter { it.p.stop > now })
        if (use == Use.FRESH) return
        val key = "${System.identityHashCode(chans)}|$data|$teamKey"
        waiting[key]?.let { it += done; return }
        waiting[key] = mutableListOf(done)
        // what the worker needs of the lists, taken here on the main thread
        val main = Repo.playlist?.id ?: 0L
        val byPl = chans.filter { it.epg.isNotEmpty() }.groupBy { if (it.pl != 0L) it.pl else main }
        val groupName = byPl.values.flatten().associateWith { Repo.groupOf(it)?.name ?: it.group }
        App.io.execute {
            val t0 = System.nanoTime()
            val l = try { App.db.prepareSport(); build(byPl, groupName, teams, now) { pl, from, to -> App.db.sportRows(pl, from, to) } } catch (_: Throwable) { emptyList() }
            if (trace) android.util.Log.i(TAG, "guide: ${l.size} programmes in ${(System.nanoTime() - t0) / 1_000_000} ms")
            App.main.post {
                cache = Found(now, chans, teamKey, data, l)
                waiting.remove(key)?.forEach { it(l) }
            }
        }
    }

    /** logcat tag of the timings, on in a debuggable build or with `adb shell setprop log.tag.TelumaSport D` */
    const val TAG = "TelumaSport"
    private val trace get() = debuggable || android.util.Log.isLoggable(TAG, android.util.Log.DEBUG)
    private val debuggable by lazy {
        try { App.app.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0 } catch (_: Throwable) { false }
    }

    /**
     * What [c] is worth now: FRESH as it is; STALE (shown while it is read again) once older than [KEEP] or when the guide
     * or the channels changed in the database; NONE for another channel list (its channels are gone) or other teams.
     */
    internal fun use(c: Found?, chans: List<Channel>, teams: String, data: Int, now: Long): Use = when {
        c == null || c.channels !== chans || c.teams != teams -> Use.NONE
        c.data != data || now - c.at >= KEEP || now < c.at -> Use.STALE
        else -> Use.FRESH
    }

    /** "beIN Sports 1|Sport FR" -> a sports channel: the same names come back at every reading */
    private val sportsNames = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    private fun isSportsChannel(name: String, group: String?): Boolean =
        sportsNames.getOrPut(name + "\u0001" + group.orEmpty()) { SportDetect.isSportsChannel(name, group) }

    /**
     * The sport programmes of [byPl] (channels by playlist id) on now or starting before [windowEnd]; [rows] reads the
     * guide's sport rows of a playlist that end after its 2nd and start before its 3rd argument.
     */
    internal fun build(byPl: Map<Long, List<Channel>>, groupName: Map<Channel, String>, teams: List<Team>, now: Long,
                       rows: (Long, Long, Long) -> List<Db.SportRow>): List<SportProg> {
        val end = windowEnd(now)
        val hits = ArrayList<Pair<Program, Channel>>()
        val info = HashMap<Program, Triple<String, League?, Boolean>>()
        for ((pl, chans) in byPl) {
            val byEpg = chans.groupBy { it.epg }
            val sportsCh = chans.filterTo(HashSet()) { isSportsChannel(it.name, groupName[it]) }
            val sportsName = chans.filterTo(HashSet()) { isSportsChannel(it.name, null) }
            // a channel may be shifted (channel or group options): its programmes are read a little earlier / later
            val shift = chans.maxOfOrNull { kotlin.math.abs(it.epgOffset) }?.toLong()?.times(60_000L) ?: 0L
            for (r in rows(pl, now - shift, end + shift)) {
                if (r.sp == SportDetect.SP_NO) continue
                val on = byEpg[r.ch] ?: continue
                val cats = SportDetect.categoriesOf(r.cat)
                // the same for each channel of the row
                val league = SportDetect.leagueOf(r.title, cats)
                val matchup = SportDetect.isMatchup(r.title, true)
                for (c in on) {
                    if (r.sp == SportDetect.SP_ON_SPORTS_CHANNEL && c !in sportsCh) continue
                    if (r.sp == SportDetect.SP_ON_SPORTS_NAME && c !in sportsName) continue
                    val off = c.epgOffset * 60_000L
                    val p = Program(r.start + off, r.stop + off, r.title)
                    if (p.stop <= now || p.start >= end) continue
                    hits += p to c
                    info[p] = Triple(SportDetect.sportOf(r.title, cats, c.name), league, matchup)
                }
            }
        }
        return cards(hits, info, teams, now)
    }

    private const val MERGE_MS = 30 * 60_000L

    /**
     * The cards of [hits] (each programme with its channel; [info] its sport, competition and whether it is a matchup):
     * without what only names its channel or a past season ([SportDetect.ofThePast]), the same game on several channels as one card, the best placed channel's
     * programme standing for it. A game is the same by its title and start, or by its two sides starting within half an
     * hour ("Manchester City vs Leeds United - English Premier League" and "Manchester City - Leeds United").
     */
    internal fun cards(hits: List<Pair<Program, Channel>>, info: Map<Program, Triple<String, League?, Boolean>>, teams: List<Team>, now: Long): List<SportProg> {
        val order = compareBy<Channel>({ !it.fav }, { it.num }, { it.id })
        val names = HashMap<String, Boolean>()
        val year = Calendar.getInstance().run { timeInMillis = now; get(Calendar.YEAR) }
        val past = HashMap<String, Boolean>()
        val kept = hits.filter { (p, c) ->
            !past.getOrPut(p.title) { SportDetect.ofThePast(p.title, year) } && !names.getOrPut(p.title + "\u0001" + c.name) { SportDetect.namesChannel(p.title, c.name) }
        }
        val keys = HashMap<String, String>()
        val same = kept.groupBy { (p, _) -> keys.getOrPut(p.title) { SportDetect.gameKey(p.title) } + "|" + p.start }.values.toMutableList()
        // the same game written otherwise: by its sides, within half an hour
        val sides = HashMap<String, Pair<Set<String>, Set<String>>?>()
        fun sidesOf(g: List<Pair<Program, Channel>>) = g.first().first.title.let { t -> sides.getOrPut(t) { SportDetect.sides(t) } }
        same.sortBy { it.first().first.start }
        val merged = ArrayList<MutableList<Pair<Program, Channel>>>()
        val open = ArrayList<Pair<Pair<Set<String>, Set<String>>, MutableList<Pair<Program, Channel>>>>()
        for (g in same) {
            val start = g.first().first.start
            open.removeAll { start - it.second.first().first.start > MERGE_MS }
            val s = sidesOf(g)
            val team = SportDetect.team(g.first().first.title)
            val into = s?.let { mine -> open.firstOrNull { (o, l) -> sameSides(mine, o) && SportDetect.team(l.first().first.title) == team }?.second }
            if (into != null) { into += g; continue }
            val l = g.toMutableList()
            merged += l
            if (s != null) open += s to l
        }
        return merged.map { g ->
            val sorted = g.sortedWith(compareBy(order) { it.second })
            val p = sorted.first().first
            val (sport0, league0, matchup) = info.getValue(p)
            // what another channel's title tells of the game when the first one's does not
            val others = sorted.asSequence().map { info.getValue(it.first) }
            val league = league0 ?: others.firstNotNullOfOrNull { it.second }
            val sport = league?.sport ?: if (sport0 == SportDetect.OTHER) others.map { it.first }.firstOrNull { it != SportDetect.OTHER } ?: sport0 else sport0
            val t = SportDetect.fold(p.title)
            SportProg(p, sorted.map { it.second }.distinctBy { it.key }, sport, league, teams.any { it.namedIn(t, matchup, sport) }, matchup)
        }.sortedWith(compareBy({ !it.p.isNow(now) }, { it.p.start }, { !it.matchup }, { it.p.title }))
    }

    private fun sameSides(a: Pair<Set<String>, Set<String>>, b: Pair<Set<String>, Set<String>>): Boolean {
        fun meet(x: Set<String>, y: Set<String>) = x.any { it in y }
        return (meet(a.first, b.first) && meet(a.second, b.second)) || (meet(a.first, b.second) && meet(a.second, b.first))
    }

    /** The cache goes when the settings change; a new guide or channel list makes it stale by itself ([Db.dataGen]). */
    fun clear() { cache = null }
}

/** A channel that shows a game: [seen] [GameMatch.SURE] ("showing it") or [GameMatch.MAYBE], and the guide's programme that says so. */
class GameChannel(val channel: Channel, val seen: Int, val prog: Program?)

/** A card of the scores: [channels] best first (at most 12), [followed] its sides the viewer follows, [day] -1, 0 or 1 (today when live). */
class BoardGame(val game: Game, val league: League, val channels: List<GameChannel>, val followed: List<Side>, val day: Int)

/** One day of scores: My teams (their games from yesterday to tomorrow), then a row per picked league that has games, live ones first. */
class Board(val mine: List<BoardGame>, val leagues: List<Pair<League, List<BoardGame>>>, val failed: Boolean) {
    /** the game a guide programme shows for sure, by "<channel key>|<start>" (the badge of the Sport cards) */
    val byProgramme: Map<String, BoardGame> by lazy {
        val m = HashMap<String, BoardGame>()
        for (g in mine + leagues.flatMap { it.second }) for (c in g.channels) if (c.seen == GameMatch.SURE && c.prog != null) m["${c.channel.key}|${c.prog.start}"] = g
        m
    }
}

/**
 * Scores and fixtures of the viewer's leagues from ESPN's public scoreboards, matched to the channels of the lists.
 * Only while Settings > Sport > scores is on, and only when the Sport screen asks ([board]); the answers stay in
 * memory per league and US-Eastern day until stale ([ttl]).
 */
object SportScores {
    /** where the scoreboards are asked (tests point it at a local server) */
    @Volatile var base = Espn.BASE
    /** its own thread: a slow scores site holds nothing else back ([build] is one at a time anyway) */
    private val net = java.util.concurrent.Executors.newSingleThreadExecutor()
    private class Fetched(val at: Long, val games: List<Game>, val ok: Boolean)
    private val fetched = ConcurrentHashMap<String, Fetched>()
    private const val MIN = 60_000L
    private const val HOUR = 3_600_000L
    private val ORDER = compareBy<Game>({ if (it.live) 0 else if (it.state == Game.PRE) 1 else 2 }, { it.start })

    private fun midnight(now: Long, days: Int): Long = Calendar.getInstance().run {
        timeInMillis = now
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        add(Calendar.DAY_OF_MONTH, days)
        timeInMillis
    }

    /** The scores of [day] (-1 yesterday, 0 today, 1 tomorrow) on the main thread; nothing is asked while scores are off. */
    fun board(day: Int, done: (Board?) -> Unit) {
        if (!SportPrefs.scores) { done(null); return }
        val picked = SportPrefs.leagues.let { ids -> Leagues.withScores.filter { it.id in ids } }
        val teams = SportPrefs.teams
        val chans = Repo.channels
        val main = Repo.playlist?.id ?: 0L
        net.execute {
            val b = try { build(day, picked, teams, chans, main) } catch (_: Throwable) { Board(emptyList(), emptyList(), true) }
            App.main.post { done(b) }
        }
    }

    @Synchronized
    private fun build(day: Int, picked: List<League>, teams: List<Team>, chans: List<Channel>, main: Long): Board {
        val now = System.currentTimeMillis()
        val dayDates = Espn.days(midnight(now, day), midnight(now, day + 1))
        val allDates = Espn.days(midnight(now, -1), midnight(now, 2))
        // followed teams: their games are looked for in their own competitions too ([Leagues.family])
        val followLeagues = teams.filter { it.id.isNotEmpty() }.flatMap { t -> Leagues.of(t.family, t.league) }.map { it.id }.distinct()
        val keys = (picked.flatMap { l -> dayDates.map { "${l.id}|$it" } } + followLeagues.flatMap { l -> allDates.map { "$l|$it" } }).distinct()
        val failed = refresh(keys, now)

        fun dayOf(g: Game): Int {
            val t = if (g.timeValid && !g.allDay) g.start else return when (Espn.dayOf(g.start)) {
                Espn.dayOf(midnight(now, -1) + 12 * HOUR) -> -1; Espn.dayOf(midnight(now, 0) + 12 * HOUR) -> 0; Espn.dayOf(midnight(now, 1) + 12 * HOUR) -> 1; else -> 9 }
            return when { t < midnight(now, -1) -> -9; t < midnight(now, 0) -> -1; t < midnight(now, 1) -> 0; t < midnight(now, 2) -> 1; else -> 9 }
        }
        fun on(g: Game, d: Int) = dayOf(g) == d || (d == 0 && g.live)
        fun games(league: String, dates: List<String>) = dates.mapNotNull { fetched["$league|$it"] }.sortedByDescending { it.at }.flatMap { it.games }.distinctBy { it.id }
        fun followedIn(g: Game) = listOfNotNull(g.home, g.away).filter { s ->
            val f = Leagues.family(g.league)
            teams.any { t -> (t.id.isNotEmpty() && t.id == s.id && t.family == f) || (t.id.isEmpty() && GameMatch.names(s, Leagues.byId(g.league)).any { SportDetect.fold(it) == t.folded }) }
        }

        val mine = if (teams.isEmpty()) emptyList() else (picked.map { it.id } + followLeagues).distinct()
            .flatMap { games(it, allDates) }.distinctBy { it.id }
            .filter { g -> followedIn(g).isNotEmpty() && (-1..1).any { on(g, it) } }.sortedWith(ORDER)
        val rows = picked.mapNotNull { l -> games(l.id, dayDates).filter { on(it, day) }.sortedWith(ORDER).takeIf { it.isNotEmpty() }?.let { l to it } }
            .sortedBy { (_, g) -> g.none { it.live } }
        val toMatch = (mine + rows.flatMap { it.second }).distinctBy { it.id }
            .filter { it.timeValid && (it.live || (it.state == Game.PRE && it.start - now <= 36 * HOUR)) }
        val channels = match(toMatch, chans, main, now)
        fun card(g: Game) = BoardGame(g, Leagues.byId(g.league)!!, channels[g.id].orEmpty(), followedIn(g), if (g.live) 0 else dayOf(g))
        return Board(mine.map(::card), rows.map { (l, g) -> l to g.map(::card) }, failed)
    }

    /** Asks for the stale ones of [keys] ("league|yyyyMMdd"), 4 at a time. True when one of them could not be updated. */
    private fun refresh(keys: List<String>, now: Long): Boolean {
        val today = Espn.dayOf(now)
        val stale = keys.filter { k -> fetched[k].let { it == null || now - it.at >= ttl(it, k.substringAfter('|'), today, now) } }
        if (stale.isNotEmpty()) {
            val pool = Executors.newFixedThreadPool(4)
            try {
                // ESPN out of reach (two requests got no answer, none did): the rest of the round is left for the next one
                val answered = java.util.concurrent.atomic.AtomicBoolean()
                val silent = java.util.concurrent.atomic.AtomicInteger()
                val jobs = stale.map { k -> k to pool.submit<List<Game>> {
                    if (silent.get() >= 2 && !answered.get()) throw IOException("ESPN out of reach")
                    try { fetch(k, now).also { answered.set(true) } } catch (e: IOException) {
                        if (e is Http.Status) answered.set(true) else silent.incrementAndGet()
                        throw e
                    }
                } }
                for ((k, f) in jobs) {
                    val r = try { f.get(20, TimeUnit.SECONDS) } catch (_: Throwable) { null }
                    fetched[k] = Fetched(now, r ?: fetched[k]?.games.orEmpty(), r != null)
                }
            } finally { pool.shutdownNow() }
        }
        return keys.any { fetched[it]?.ok != true }
    }

    /** Asked again after a minute when it failed or a game is on (or about to be), after 6 hours once past, else after 15 minutes. */
    private fun ttl(f: Fetched, date: String, today: String, now: Long): Long = when {
        !f.ok -> MIN
        f.games.any { (it.live && !it.allDay) || (it.state == Game.PRE && it.timeValid && it.start - now <= 15 * MIN) } -> MIN
        date < today -> 6 * HOUR
        else -> 15 * MIN
    }

    private val userAgent by lazy {
        val v = try { App.app.packageManager.getPackageInfo(App.app.packageName, 0).versionName } catch (_: Throwable) { null } ?: "1"
        "Teluma/$v (Android ${android.os.Build.VERSION.RELEASE})"
    }

    private fun fetch(key: String, now: Long): List<Game> {
        val league = key.substringBefore('|')
        val c = Http.open(Espn.url(league, key.substringAfter('|'), base), readTimeout = 10_000, connectTimeout = 8_000,
            headers = mapOf("User-Agent" to userAgent, "Accept" to "application/json"))
        try {
            return InputStreamReader(Http.body(c), Charsets.UTF_8).use { Espn.parse(it.buffered(), league, now) }
        } catch (e: IOException) { throw e } finally { c.disconnect() }
    }

    /**
     * The channels of each game: the guide (what is on now for live games; what starts around the kick-off for later
     * ones), then the providers' event channels named after the game. One entry per channel, SHOWING IT first, at most 12.
     */
    /**
     * The guide's programmes named like the games, per playlist: one read of the guide for every game at once (the
     * LIKE terms scan the table, so one scan instead of one per half hour of kick-offs), kept while the guide is the
     * same, the window still covers what is asked and no new term came: the scores asked again every minute then
     * cost no read at all.
     */
    private class Rows(val gen: Int, val pl: Long, val from: Long, val to: Long, val until: Long, val terms: Set<String>, val rows: List<Db.SportRow>)
    private val rowsCache = ConcurrentHashMap<Long, Rows>()

    private fun rowsFor(pl: Long, from: Long, to: Long, until: Long, terms: Set<String>): List<Db.SportRow> {
        val gen = App.db.dataGen
        rowsCache[pl]?.let { c -> if (c.gen == gen && c.from <= from && c.to >= to && c.until <= until && c.terms.containsAll(terms)) return c.rows }
        // a wider window than asked: the next minutes' asks still fall inside it
        val f = from - HOUR; val t = to + 3 * HOUR; val u = until - HOUR
        val rows = App.db.programsLike(pl, f, t, u, terms.toList())
        rowsCache[pl] = Rows(gen, pl, f, t, u, terms, rows)
        return rows
    }

    private fun match(games: List<Game>, chans: List<Channel>, main: Long, now: Long): Map<String, List<GameChannel>> {
        val found = HashMap<String, MutableList<GameChannel>>()
        val byPl = chans.filter { it.epg.isNotEmpty() }.groupBy { if (it.pl != 0L) it.pl else main }
        val (live, later) = games.partition { it.live }
        val groups = listOf(live).filter { it.isNotEmpty() } + later.groupBy { it.start / (30 * MIN) }.values
        if (groups.isEmpty()) return emptyMap()
        // the window and the terms of every group together: one read per playlist
        fun fromOf(g: List<Game>) = if (g.first().live) now - 12 * HOUR else g.minOf { it.start } - 120 * MIN
        fun toOf(g: List<Game>) = if (g.first().live) now else g.maxOf { it.start + Leagues.byId(it.league)!!.lateMin * MIN }
        fun untilOf(g: List<Game>) = if (g.first().live) now else g.minOf { it.start } + 20 * MIN
        val allFrom = groups.minOf { fromOf(it) } - 6 * HOUR
        val allTo = groups.maxOf { toOf(it) } + 6 * HOUR
        val allUntil = groups.minOf { untilOf(it) } - 6 * HOUR
        val allTerms = games.flatMap { GameMatch.terms(it, Leagues.byId(it.league)!!) }.toSet()
        val rowsByPl = byPl.keys.associateWith { pl -> rowsFor(pl, allFrom, allTo, allUntil, allTerms) }
        for (group in groups) {
            val onNow = group.first().live
            val from = fromOf(group) - 6 * HOUR; val to = toOf(group) + 6 * HOUR; val until = untilOf(group) - 6 * HOUR
            val terms = group.flatMap { GameMatch.terms(it, Leagues.byId(it.league)!!) }.distinct()
            // each game's names worked out once for all the programmes of the group, each title folded once for its channels and games
            val prepared = group.map { GameMatch.Prepared(it, Leagues.byId(it.league)!!) }
            for ((pl, list) in byPl) {
                val byEpg = list.groupBy { it.epg }
                // what the group's own query gave: its window, a title holding one of its terms (LIKE '%x%' ignores case)
                val mine = rowsByPl[pl].orEmpty().filter { r -> r.start in from..to && r.stop > until && GameMatch.likeAny(r.title, terms) }
                for (r in mine) {
                    var folded: String? = null
                    for (c in byEpg[r.ch].orEmpty()) {
                        val off = c.epgOffset * 60_000L
                        val p = Program(r.start + off, r.stop + off, r.title)
                        for (pg in prepared) {
                            val g = pg.game; val l = pg.league
                            val fits = if (onNow) p.isNow(now) else p.start in g.start - 120 * MIN..g.start + l.lateMin * MIN && p.stop > g.start + 20 * MIN
                            if (!fits) continue
                            val seen = GameMatch.programme(pg, folded ?: SportDetect.fold(r.title).also { folded = it })
                            if (seen > 0) found.getOrPut(g.id) { ArrayList() } += GameChannel(c, seen, p)
                        }
                    }
                }
            }
        }
        // providers' event channels named after the game ("Ligue 1 05: PSG vs OM"): live, or starting within 6 hours
        // (each game's names worked out once, each channel name folded once: every channel meets every game, every minute)
        val soon = games.filter { it.home != null && it.away != null && (it.live || it.start - now <= 6 * HOUR) }.map { GameMatch.Prepared(it, Leagues.byId(it.league)!!) }
        if (soon.isNotEmpty()) for (c in chans) {
            val name = SportDetect.fold(c.name)
            for (g in soon) if (GameMatch.channelNamesGame(g, name)) found.getOrPut(g.game.id) { ArrayList() } += GameChannel(c, GameMatch.SURE, null)
        }
        return found.mapValues { (_, l) ->
            l.sortedWith(compareBy({ -it.seen }, { !it.channel.fav }, { it.channel.num })).distinctBy { it.channel.key }.take(12)
        }
    }

    fun clear() { fetched.clear(); rowsCache.clear() }
}
