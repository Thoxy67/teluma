package com.thoxy.teluma.feature

import com.thoxy.teluma.App
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Db
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.data.SportDetect

/**
 * The games of the followed teams recorded by themselves (Settings > Sport, off by default): those the guide shows until
 * the next morning ([SportGuide]), each once, on the best placed channel. Looked at when the lists are loaded and after
 * every guide update; one the user cancelled stays cancelled.
 */
object TeamGames {
    /** what the recordings planned here have as their rule ([Db.Recording.rule]): no row of recrule */
    const val RULE = -1L
    private const val NEAR = 45 * 60_000L

    var on: Boolean get() = App.prefs.b("sport_record", false); set(v) = App.prefs.setB("sport_record", v)

    class Plan(val add: List<SportProg>, val drop: List<Db.Recording>)

    /** [games]: what the guide shows of the followed teams; [skip]: what the user cancelled ([mark]). */
    internal fun plan(games: List<SportProg>, recs: List<Db.Recording>, skip: Set<String>, now: Long, before: Long): Plan {
        fun same(r: Db.Recording, g: SportProg) = SportDetect.gameKey(r.title) == SportDetect.gameKey(g.p.title)
        fun near(r: Db.Recording, g: SportProg) = kotlin.math.abs(r.start + before - g.p.start) < NEAR
        val want = games.filter { it.mine && it.matchup && it.p.start > now && mark(it.p.title, it.p.start) !in skip }
        // moved to another hour: the old hour goes, the new one is planned like any game
        val drop = recs.filter { r -> r.rule == RULE && r.state == Db.Recording.SCHEDULED && r.start > now && want.any { same(r, it) } && want.none { same(r, it) && near(r, it) } }
        val have = recs.filter { it !in drop && it.state in listOf(Db.Recording.SCHEDULED, Db.Recording.RUNNING, Db.Recording.DONE) }
        val add = ArrayList<SportProg>()
        for (g in want) if (have.none { r -> near(r, g) && (same(r, g) || g.channels.any { it.key == r.ch }) } &&
            add.none { SportDetect.gameKey(it.p.title) == SportDetect.gameKey(g.p.title) && kotlin.math.abs(it.p.start - g.p.start) < NEAR }) add += g
        return Plan(add, drop)
    }

    internal fun mark(title: String, start: Long) = "${start / NEAR}|${SportDetect.gameKey(title)}"

    /** On the main thread, with the lists loaded. */
    fun look() {
        if (!on || SportPrefs.teams.isEmpty() || Repo.playlist == null) return
        val main = Repo.playlist?.id ?: return
        SportGuide.find { l ->
            val mine = l.filter { it.mine }
            if (mine.isNotEmpty()) App.io.execute { try { synchronized(this) { write(mine, main) } } catch (e: Exception) { android.util.Log.w("Teluma", "games not planned: $e") } }
        }
    }

    private fun write(games: List<SportProg>, main: Long) {
        val before = App.prefs.recordBefore * 60_000L; val after = App.prefs.recordAfter * 60_000L
        val now = System.currentTimeMillis()
        val p = plan(games, App.db.recordings(), skipped().toSet(), now, before)
        for (r in p.drop) { AlarmReceiver.cancel(App.app, AlarmReceiver.ACTION_RECORD, r.id); App.db.deleteRecording(r.id) }
        for (g in p.add) {
            val c: Channel = g.league?.let { lg -> g.channels.firstOrNull { SportPrefs.isUsual(lg.id, it) } } ?: g.channel
            val id = App.db.addRecording(if (c.pl != 0L) c.pl else main, c.key, c.name, g.p.title, g.p.start - before, g.p.stop + after, Repo.liveUrl(c), RULE)
            AlarmReceiver.set(App.app, AlarmReceiver.ACTION_RECORD, id, g.p.start - before)
        }
        if (p.add.isNotEmpty() || p.drop.isNotEmpty()) Recorder.notifyChanged()
    }

    private fun skipped() = App.prefs.sv("sport_rec_skip")?.split('\n').orEmpty()
    /** The user cancelled [r]: this game is not planned again. */
    fun skip(r: Db.Recording) {
        val at = r.start + App.prefs.recordBefore * 60_000L
        // (either side of a step of the clock mark)
        App.prefs.setSv("sport_rec_skip", (skipped() + listOf(at, at - 60_000).map { mark(r.title, it) }).distinct().takeLast(60).joinToString("\n"))
    }
}
