package com.thoxy.teluma.feature

import com.thoxy.teluma.App
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Espn
import com.thoxy.teluma.data.EspnGame
import com.thoxy.teluma.data.EspnTable
import com.thoxy.teluma.data.Game
import com.thoxy.teluma.data.GamePage
import com.thoxy.teluma.data.League
import com.thoxy.teluma.data.LeagueTable
import com.thoxy.teluma.data.Leagues
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.data.SportDetect
import java.io.IOException
import java.util.Calendar
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** A followed team: its [next] games, the soonest first, its [results], the latest first, and the competition whose table it is in. */
class TeamPage(val next: List<BoardGame>, val results: List<BoardGame>, val league: League?)

/**
 * What the pages of Sport ask of ESPN beyond the scoreboards: a game, a table, a team's calendar. Only when such a page
 * is open and scores are on; kept in memory until stale, a few pages at most. A failure keeps what was known and is
 * not asked again before half a minute.
 */
object SportPages {
    private class Kept(val at: Long, val value: Any?, val ttl: Long, val ok: Boolean) { fun fresh(now: Long) = now - at in 0 until ttl }
    private const val MIN = 60_000L
    private const val HOUR = 3_600_000L
    private const val DAY = 24 * HOUR
    private const val MOST = 12
    private val kept = object : LinkedHashMap<String, Kept>(16, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Kept>) = size > MOST
    }
    /** threads of their own (a page and its table), gone when nothing is asked */
    private val net = ThreadPoolExecutor(2, 2, 20, TimeUnit.SECONDS, LinkedBlockingQueue<Runnable>()).apply { allowCoreThreadTimeOut(true) }

    fun clear() = synchronized(kept) { kept.clear() }

    /** [done] on the main thread: at once with what is known, again with what [load] brought when that was stale. The Boolean: ESPN did not answer. */
    @Suppress("UNCHECKED_CAST")
    private fun <V : Any> ask(key: String, done: (V?, Boolean) -> Unit, ttl: (V?) -> Long, load: () -> V?) {
        if (!SportPrefs.scores) { done(null, false); return }
        val k = synchronized(kept) { kept[key] }
        if (k != null) {
            done(k.value as V?, !k.ok)
            if (k.fresh(System.currentTimeMillis())) return
        }
        net.execute {
            // the same thing asked twice in a row: the first one brought it
            val now = System.currentTimeMillis()
            val again = synchronized(kept) { kept[key] }
            val got = if (again != null && again.fresh(now)) again else {
                val n = try { load().let { Kept(now, it, ttl(it), true) } } catch (_: Exception) { Kept(now, again?.value, MIN / 2, false) }
                synchronized(kept) { kept[key] = n }
                n
            }
            App.main.post { done(got.value as V?, !got.ok) }
        }
    }

    /** The page of [g]; null for a race, a fight card or a tournament, which have none. */
    fun game(g: Game, done: (GamePage?, Boolean) -> Unit) {
        if (g.home?.id == null || g.away?.id == null || g.league.startsWith("mma/") || g.league.startsWith("tennis/")) { done(null, false); return }
        ask<GamePage>("g|${g.league}|${g.id}", done, { p ->
            when {
                p == null -> MIN
                p.state == Game.LIVE -> 45_000L
                p.state == Game.POST -> if (System.currentTimeMillis() - g.start > 6 * HOUR) 6 * HOUR else 5 * MIN
                // the line-ups come within the last hour
                g.start - System.currentTimeMillis() < 2 * HOUR -> 2 * MIN
                else -> HOUR
            }
        }) { SportScores.get(EspnGame.url(g.league, g.id, SportScores.base)) { EspnGame.read(it, g.league) } }
    }

    /** [card] with the last score of the boards and the channels that show it now; [done] on the main thread, when there is something. */
    fun refresh(card: BoardGame, done: (BoardGame) -> Unit) {
        if (!SportPrefs.scores || Leagues.byId(card.game.league) == null || card.game.state == Game.POST) return
        val chans = Repo.channels
        val main = Repo.playlist?.id ?: 0L
        net.execute {
            val g = SportScores.latest(card.game.id, card.game.league)?.takeIf { it.state >= card.game.state } ?: card.game
            val found = try { SportScores.channelsOf(g, chans, main) } catch (_: Exception) { return@execute }
            App.main.post { done(BoardGame(g, card.league, found, card.followed, card.day)) }
        }
    }

    /** The table of [league]; null when ESPN has none of this season. */
    fun table(league: League, done: (LeagueTable?, Boolean) -> Unit) {
        if (!league.table) { done(null, false); return }
        ask<LeagueTable>("t|${league.id}", done, { if (it == null) 6 * HOUR else 20 * MIN }) {
            val year = Calendar.getInstance().get(Calendar.YEAR)
            SportScores.get(EspnTable.url(league.id, SportScores.base)) { EspnTable.read(it, league.id, year) }
        }
    }

    /** The games of [t]; null for a team typed by its name, which ESPN does not know. */
    fun team(t: Team, done: (TeamPage?, Boolean) -> Unit) {
        if (t.id.isEmpty()) { done(null, false); return }
        val chans = Repo.channels
        val main = Repo.playlist?.id ?: 0L
        ask<TeamPage>("m|${t.family}|${t.id}", done, { 20 * MIN }) { teamPage(t, chans, main) }
    }

    private fun teamPage(t: Team, chans: List<Channel>, main: Long): TeamPage {
        val now = System.currentTimeMillis()
        val all = calendar(t, now).distinctBy { it.id }.filter { t.id == it.home?.id || t.id == it.away?.id }
        val (over, coming) = all.partition { it.state == Game.POST }
        val results = over.sortedByDescending { it.start }.take(10)
        // a game put off keeps its old date for a while
        val next = coming.filter { it.live || it.start > now - 6 * HOUR }.sortedBy { it.start }.take(10)
        fun card(g: Game, channels: Boolean) = BoardGame(g, leagueOf(g), if (channels) SportScores.channelsOf(g, chans, main) else emptyList(),
            listOfNotNull(g.home, g.away).filter { it.id == t.id }, 0)
        // the championship it plays, not a cup nor Europe's: the one most of its games are of
        val own = all.mapNotNull { Leagues.byId(it.league) }.filter { it.table && !it.id.startsWith("soccer/uefa.") }.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
            ?: Leagues.byId(t.league)?.takeIf { it.table }
        return TeamPage(next.mapIndexed { i, g -> card(g, i < 3 && g.start - now < 8 * DAY) }, results.map { card(it, false) }, own)
    }

    /** a competition the app has no scores of (a friendly, a small cup): its name as the feed gives it */
    private fun leagueOf(g: Game): League = Leagues.byId(g.league)
        ?: League(g.league, g.leagueName ?: "", if (g.league.startsWith("soccer/")) SportDetect.FOOTBALL else SportDetect.OTHER, emptyList(), espn = false)

    private fun calendar(t: Team, now: Long): List<Game> {
        val base = SportScores.base
        fun games(url: String, league: String) = SportScores.get(url) { Espn.read(it, league, now) }
        return when (t.family) {
            // the results, then what is to come: two answers there
            "soccer" -> "$base/${Espn.ALL_FOOTBALL}/teams/${t.id}/schedule".let { games(it, Espn.ALL_FOOTBALL) + games("$it?fixture=true", Espn.ALL_FOOTBALL) }
            // no calendar by team in rugby: the months around today, in the competitions it plays
            "rugby" -> {
                val out = ArrayList<Game>()
                var failed: IOException? = null
                for (l in Leagues.of(t.family, t.league).take(3)) for (m in -1..1) try {
                    out += games(Espn.url(l.id, month(now, m), base), l.id)
                } catch (e: IOException) { failed = e }
                failed?.let { if (out.isEmpty()) throw it }
                out
            }
            else -> games("$base/${t.family}/teams/${t.id}/schedule", t.family)
        }
    }

    private fun month(now: Long, off: Int): String {
        val c = Calendar.getInstance().apply { timeInMillis = now; set(Calendar.DAY_OF_MONTH, 1); add(Calendar.MONTH, off) }
        return String.format(java.util.Locale.US, "%04d%02d", c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1)
    }
}
