package com.thoxy.teluma.feature

import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Espn
import com.thoxy.teluma.data.Game
import com.thoxy.teluma.data.GameMatch
import com.thoxy.teluma.data.Leagues
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.data.SportDetect
import com.thoxy.teluma.player.Playing
import com.thoxy.teluma.ui.MainActivity
import com.thoxy.teluma.ui.SportBanner
import com.thoxy.teluma.util.Time
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * The games of the followed teams while something else is on: a word a few minutes before they start, and when one of
 * them scores (Settings > Sport, both off by default). Only while the app is in front. The scoreboards of the
 * followed teams' competitions are read every half hour; once a game is on, that competition's alone, once a minute
 * (one a minute in turn when several are), until it is over.
 */
object SportAlerts {
    private const val MIN = 60_000L
    private const val HOUR = 60 * MIN
    /** a game that never ends for the feed (put off, stopped) is not asked for all night */
    private const val LONGEST = 4 * HOUR
    private val net = ThreadPoolExecutor(1, 1, 20, TimeUnit.SECONDS, LinkedBlockingQueue<Runnable>()).apply { allowCoreThreadTimeOut(true) }

    @android.annotation.SuppressLint("StaticFieldLeak") // only between its onStart and its onStop
    private var act: MainActivity? = null
    /** the followed games of today, as last read (main thread) */
    private var games: Map<String, Game> = emptyMap()
    private var readAt = 0L
    private var turn = 0
    private var asking = false
    private val told = HashSet<String>()

    private val on get() = SportPrefs.scores && (SportPrefs.remind || goals) && SportPrefs.teams.any { it.id.isNotEmpty() }
    private val goals get() = SportPrefs.goals && !SportPrefs.spoilerFree
    private val lead get() = (App.prefs.remindBefore.takeIf { it > 0 } ?: 10) * MIN

    private val ticker = Runnable { tick() }

    /** The app is in front: the first reading waits for it to be settled. */
    fun start(a: MainActivity) { act = a; next(20_000L) }

    fun stop(a: MainActivity) {
        if (act !== a) return
        act = null
        App.main.removeCallbacks(ticker)
        SportBanner.hide()
    }

    /** The settings or the followed teams changed. */
    fun changed() { readAt = 0L; if (act != null) next(2_000L) }

    private fun next(ms: Long) { App.main.removeCallbacks(ticker); App.main.postDelayed(ticker, ms) }

    private fun live(g: Game, now: Long) = g.state != Game.POST && g.timeValid && g.start <= now && now - g.start < LONGEST

    private fun tick() {
        act ?: return
        // nothing is asked, nor looked at again, until [changed] or the next start of the app
        if (!on) { games = emptyMap(); return }
        if (asking) return
        val now = System.currentTimeMillis()
        val teams = SportPrefs.teams.filter { it.id.isNotEmpty() }
        val whole = now - readAt >= HOUR / 2
        val playing = games.values.filter { live(it, now) }.map { it.league }.distinct()
        val ask = when {
            whole -> teams.flatMap { t -> Leagues.of(t.family, t.league) }.map { it.id }.distinct()
            goals && playing.isNotEmpty() -> listOf(playing[turn++ % playing.size])
            else -> emptyList()
        }
        if (ask.isEmpty()) { remind(now); again(now); return }
        // a game that started before midnight is still of that day
        val dates = if (whole) Espn.days(now - LONGEST, now + 12 * HOUR) else games.values.filter { it.league == ask[0] && live(it, now) }.map { Espn.dayOf(it.start) }.distinct()
        asking = true
        net.execute {
            val got = HashMap<String, List<Game>>()
            // out of reach: the others would only wait as long for nothing
            for (l in ask) got[l] = (try { SportScores.games(l, dates, now) } catch (_: Exception) { null }) ?: break
            val mine = got.mapValues { (l, list) -> list.filter { g ->
                val f = Leagues.family(l)
                teams.any { t -> t.family == f && (t.id == g.home?.id || t.id == g.away?.id) }
            } }
            App.main.post {
                asking = false
                if (act == null) return@post
                if (whole) readAt = now
                took(mine, now)
            }
        }
    }

    private fun took(got: Map<String, List<Game>>, now: Long) {
        val old = games
        val all = LinkedHashMap(old)
        for (g in got.values.flatten()) {
            all[g.id] = g
            old[g.id]?.let { if (goals && on) scored(it, g) }
        }
        all.values.removeAll { now - it.start > 12 * HOUR }
        games = all
        remind(now)
        again(now)
    }

    /** when to look next: a minute while a game is on, else when the next one is near, at the latest in half an hour */
    private fun again(now: Long) {
        if (act == null || !on) return
        val soon = games.values.filter { it.timeValid && it.start > now }.flatMap { g ->
            listOf(g.start, g.start - lead).filter { it > now }
        }.minOrNull()
        // two games at the same time: one word after the other
        if (SportPrefs.remind && games.values.any { starting(it, now) }) { next(SportBanner.STAYS + 1_000L); return }
        val wait = if (goals && games.values.any { live(it, now) }) MIN + 2_000L else (soon?.let { it - now + 1_000L } ?: Long.MAX_VALUE)
        next(wait.coerceIn(5_000L, maxOf(5_000L, readAt + HOUR / 2 - now)))
    }

    private fun starting(g: Game, now: Long) = g.state == Game.PRE && g.timeValid && g.start > now && g.start - now <= lead + 5_000L && g.id !in told

    private fun remind(now: Long) {
        if (!SportPrefs.remind) return
        val g = games.values.filter { starting(it, now) }.minByOrNull { it.start } ?: return
        told += g.id
        show(g, null)
    }

    /**
     * [now] has more than [was]: the side that scored. A score that goes down (a goal taken back) says nothing, nor do the
     * sports that score every minute.
     */
    internal fun scorer(was: Game, now: Game): Boolean? {
        if (was.state == Game.POST || now.state == Game.PRE) return null
        fun n(s: String?) = s?.trim()?.toIntOrNull() ?: 0
        val h = n(now.home?.score) - n(was.home?.score); val a = n(now.away?.score) - n(was.away?.score)
        if (h < 0 || a < 0 || h + a == 0) return null
        return h >= a
    }

    private val COUNTED = setOf(SportDetect.FOOTBALL, SportDetect.HOCKEY, SportDetect.RUGBY, SportDetect.AMERICAN_FOOTBALL)

    private fun scored(was: Game, g: Game) {
        if (Leagues.byId(g.league)?.sport !in COUNTED) return
        // the first reading of a game already under way: how long ago it scored is not known
        val home = scorer(was, g) ?: return
        show(g, home)
    }

    /** A word on [g]: it starts soon, or ([home] not null) a side has scored; with the channel that shows it. */
    private fun show(g: Game, home: Boolean?) {
        val chans = Repo.channels
        val main = Repo.playlist?.id ?: 0L
        net.execute {
            val found = try { SportScores.channelsOf(g, chans, main) } catch (_: Exception) { emptyList() }
            App.main.post {
                val a = act ?: return@post
                if (a.isInPictureInPictureMode || !a.isResumedNow) return@post
                // already watching it: the picture tells, and later than the feed
                val watching = a.playing?.takeIf { it.kind == Playing.LIVE }?.channel
                if (watching != null && found.any { it.channel.key == watching.key && it.channel.pl == watching.pl }) return@post
                val l = Leagues.byId(g.league) ?: return@post
                val card = BoardGame(g, l, found, emptyList(), 0)
                val h = g.home ?: return@post; val v = g.away ?: return@post
                val (x, y) = if (card.homeFirst) h to v else v to h
                val title = if (home == null) "${x.name} – ${y.name}" else "${x.name}  ${x.score ?: "0"} – ${y.score ?: "0"}  ${y.name}"
                val best = found.firstOrNull()?.takeIf { it.seen == GameMatch.SURE }?.channel
                val head = if (home == null) a.getString(R.string.sp_alert_soon, Time.hm(g.start))
                    else a.getString(if (l.sport == SportDetect.FOOTBALL || l.sport == SportDetect.HOCKEY) R.string.sp_alert_goal else R.string.sp_alert_score, (if (home) h else v).name)
                SportBanner.show(a, head, title, (if (home == false) v else h).logo, card, best)
            }
        }
    }
}
