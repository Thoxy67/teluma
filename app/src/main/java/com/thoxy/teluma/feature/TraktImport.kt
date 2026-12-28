package com.thoxy.teluma.feature

import com.thoxy.teluma.App
import com.thoxy.teluma.data.Catalogue
import com.thoxy.teluma.data.Db
import com.thoxy.teluma.data.Episode
import com.thoxy.teluma.data.Jellyfin
import com.thoxy.teluma.data.Progress
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.data.Vod
import java.io.IOException

/**
 * What the viewer's Trakt account knows, brought into this app: films and episodes seen, those begun, the watchlist into
 * My list. Only for what the playlists that are on have ([Catalogue]); it adds, and never takes anything off. Nothing of
 * it is told back to the site.
 */
object TraktImport {
    /** Settings > Other > VOD > Trakt: by itself, once a day */
    var daily: Boolean
        get() = App.prefs.b("trakt_daily", true)
        set(v) = App.prefs.setB("trakt_daily", v)

    @Volatile var running = false; private set
    /** what the last import brought: seen, begun, in My list; null: none yet */
    val last: Triple<Int, Int, Int>? get() = App.prefs.sv("trakt_last")?.split(' ')?.mapNotNull { it.toIntOrNull() }?.takeIf { it.size == 3 }?.let { Triple(it[0], it[1], it[2]) }

    /** In the background, once a day at most, when an account is connected. */
    fun runDaily() {
        val now = System.currentTimeMillis(); val at = App.prefs.sv("trakt_at")?.toLongOrNull() ?: 0
        // (a date to come: the clock was wrong)
        if (daily && Trakt.mine && (now - at >= DAY || at > now)) run(DAILY_SERIES) {}
    }

    /** [done] runs on the UI thread, with what went wrong if anything did. */
    fun run(series: Int = ASKED_SERIES, done: (Throwable?) -> Unit) {
        synchronized(this) { if (running) return; running = true }
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            var err: Throwable? = null
            // dated at its start, whatever comes of it: a site that is down is not asked again at every start
            App.prefs.setSv("trakt_at", System.currentTimeMillis().toString())
            try {
                val (a, b, c) = import(series)
                App.prefs.setSv("trakt_last", "$a $b $c")
            } catch (t: Throwable) { err = t; Journal.add("trakt", "import: $t") }
            running = false
            App.main.post { HomeRows.progressChanged(); done(err) }
        }, "trakt-import").start()
    }

    // ---- what the site answers

    /** [at] ms; [percent] 0: seen, else begun and left there */
    internal class Mark(val at: Long, val percent: Double = 0.0, val runtimeMs: Long = 0)
    /** a film ([film]) or a series with its episodes, by season and number */
    internal class Title(val id: Long, val names: List<String>, val year: Int, val tmdb: Long?, val series: Boolean) {
        var film: Mark? = null
        val eps = HashMap<Pair<Int, Int>, Mark>()
        /** when anything of it was last watched */
        val latest: Long get() = maxOf(film?.at ?: 0, eps.values.maxOfOrNull { it.at } ?: 0)
        fun wanted(more: List<String> = emptyList()) = Catalogue.Wanted((names + more).distinct(), year, series, this, tmdb?.toInt() ?: 0)
    }

    private fun num(v: Any?): Long = (v as? Number)?.toLong() ?: 0
    private fun items(l: List<*>?) = l.orEmpty().mapNotNull { it.asMap() }

    private fun title(m: Map<String, Any?>?, series: Boolean): Title? {
        m ?: return null
        val names = listOfNotNull(m.text("title"), m.text("original_title")).distinct().ifEmpty { return null }
        val ids = m["ids"].asMap()
        return Title(num(ids?.get("trakt")), names, num(m["year"]).toInt(), num(ids?.get("tmdb")).takeIf { it > 0 }, series)
    }

    /** What is known of each title so far; a title comes from several lists. */
    internal class Known {
        val titles = LinkedHashMap<Pair<Boolean, Long>, Title>()
        fun of(t: Title): Title = if (t.id == 0L) t.also { titles[t.series to -titles.size - 1L] = it } else titles.getOrPut(t.series to t.id) { t }
    }

    /** /sync/watched/movies and /sync/watched/shows (with extended=progress: the episodes). */
    internal fun watched(l: List<*>?, into: Known) {
        for (m in items(l)) {
            val at = Jellyfin.date(m.text("last_watched_at") ?: "")
            title(m["movie"].asMap(), false)?.let { into.of(it).film = Mark(at) }
            val show = title(m["show"].asMap(), true)?.let(into::of) ?: continue
            for (s in items(m["seasons"] as? List<*>)) for (e in items(s["episodes"] as? List<*>))
                show.eps[num(s["number"]).toInt() to num(e["number"]).toInt()] = Mark(e.text("last_watched_at")?.let(Jellyfin::date) ?: at)
        }
    }

    /** /sync/playback: what was begun; it stands for its title when it is later than the last time it was seen whole. */
    internal fun begun(l: List<*>?, into: Known) {
        for (m in items(l)) {
            val pc = (m["progress"] as? Number)?.toDouble() ?: continue
            val at = Jellyfin.date(m.text("paused_at") ?: "")
            if (pc <= 0 || pc >= 100 || at <= 0) continue
            fun mark(x: Map<String, Any?>?) = Mark(at, pc, num(x?.get("runtime")) * 60_000)
            title(m["movie"].asMap(), false)?.let(into::of)?.let { t -> if ((t.film?.at ?: 0) < at) t.film = mark(m["movie"].asMap()) }
            val e = m["episode"].asMap() ?: continue
            val show = title(m["show"].asMap(), true)?.let(into::of) ?: continue
            val k = num(e["season"]).toInt() to num(e["number"]).toInt()
            if ((show.eps[k]?.at ?: 0) < at) show.eps[k] = mark(e)
        }
    }

    /** /sync/watchlist: its films and series (a season or an episode stands for its series), the first added first. */
    internal fun watchlist(l: List<*>?): List<Title> =
        items(l).sortedBy { it.text("listed_at") ?: "" }.mapNotNull { m -> title(m["movie"].asMap(), false) ?: title(m["show"].asMap(), true) }.distinctBy { it.series to if (it.id > 0) it.id else it.names }

    // ---- what it changes here

    /** What the viewer has here of a title, as [Db.ProgressRow] says it. */
    internal class Here(val pos: Long, val dur: Long, val at: Long) { val watched get() = Progress("", pos, dur, "", null, "").watched }

    /**
     * The point (position, length, date) [m] puts on a title that stands at [here] in this app, null: nothing. Seen here
     * stays seen; else the later of the two wins, a minute apart at least (the site dates what this app told it a little
     * after). [durMs]: its length when the playlist gives it.
     */
    internal fun merge(m: Mark, here: Here?, durMs: Long, now: Long): Triple<Long, Long, Long>? {
        val at = (if (m.at > 0) m.at else 1).coerceAtMost(now)
        if (here != null && (here.watched || here.at + 60_000 >= at)) return null
        val dur = here?.dur?.takeIf { it > 1 } ?: durMs.takeIf { it > 0 } ?: m.runtimeMs
        if (m.percent <= 0) return dur.coerceAtLeast(1).let { Triple(it, it, at) }
        // a share of a length nobody knows is no position
        if (dur <= 0) return null
        return Triple((dur * m.percent / 100).toLong().coerceAtLeast(1), dur, at)
    }

    /**
     * The dates of the episodes of a series ([eps]: season and number, with its mark), some marked together at the site: a ms
     * apart in their order, so that the series goes on from the last one.
     */
    internal fun ordered(eps: Map<Pair<Int, Int>, Mark>): List<Pair<Pair<Int, Int>, Mark>> {
        val seen = HashMap<Long, Int>()
        return eps.entries.sortedWith(compareBy({ it.key.first }, { it.key.second })).map { (k, m) ->
            val n = seen[m.at] ?: 0; seen[m.at] = n + 1
            k to if (n == 0) m else Mark(m.at + n, m.percent, m.runtimeMs)
        }
    }

    /** One title in each playlist: seen in one is seen in the other. Of its versions there, the one begun ([rows]), else the first. */
    internal fun perPlaylist(l: List<Vod>, begun: (Vod) -> Boolean): List<Vod> = l.groupBy { it.pl }.values.map { v -> v.firstOrNull(begun) ?: v.first() }

    private fun import(maxSeries: Int): Triple<Int, Int, Int> {
        val token = Trakt.token() ?: throw IOException("Trakt: not connected")
        val known = Known()
        Trakt.pages("/sync/watched/movies?extended=full", 250, token) { watched(it, known) }
        // (a page of series with their episodes holds 100 at most)
        Trakt.pages("/sync/watched/shows?extended=full,progress", 100, token) { watched(it, known) }
        Trakt.pages("/sync/playback?extended=full", 250, token) { begun(it, known) }
        val list = ArrayList<Any?>().also { l -> Trakt.pages("/sync/watchlist?extended=full", 250, token) { p -> l.addAll(p) } }.let(::watchlist)
        val titles = known.titles.values.filter { it.latest > 0 }
        val found = lookUp(titles + list)
        val rows = HashMap<Long, HashMap<String, Db.ProgressRow>>()
        fun rowsOf(pl: Long) = rows.getOrPut(pl) { App.db.progressRows(pl) }
        val now = System.currentTimeMillis()
        val changes = ArrayList<Db.ProgressChange>()
        var seen = 0; var begun = 0

        /** the change [m] makes to the title of playlist [pl] kept under [key]; whether there is one */
        fun put(pl: Long, key: String, name: String, img: String?, url: String, sec: Int, m: Mark): Boolean {
            val r = rowsOf(pl)[key]
            val (pos, dur, at) = merge(m, r?.let { Here(it.pos, it.dur, it.at) }, sec * 1000L, now) ?: return false
            changes += Db.ProgressChange(pl, key, Progress(key, pos, dur, name, img, url), at, r?.at)
            return true
        }

        for (t in titles) {
            val m = t.film ?: continue
            val l = found[t]?.filter { it.url != null } ?: continue
            // seen in one version is seen
            if (l.any { rowsOf(it.pl)[it.key]?.watched == true } && m.percent > 0) continue
            val each = perPlaylist(l) { rowsOf(it.pl)[it.key] != null }
            // one point only to resume from: two would be two films to go on with
            val at = if (m.percent <= 0) each else listOf(each.maxByOrNull { rowsOf(it.pl)[it.key]?.at ?: 0 }!!)
            if (at.count { put(it.pl, it.key, it.name, it.img, it.url!!, 0, m) } > 0) if (m.percent > 0) begun++ else seen++
        }
        App.db.applyProgress(changes); changes.clear()

        // the episodes of a series are asked of its provider: those watched since the last import only, the latest first
        val done = LinkedHashMap<String, String>()
        (App.prefs.sv("trakt_series") ?: "").split('\n').forEach { x -> x.split('\t').takeIf { it.size == 2 }?.let { done[it[0]] = it[1] } }
        var asked = 0; var failed = 0
        series@ for (t in titles.filter { it.series && it.eps.isNotEmpty() }.sortedByDescending { it.latest }) for (v in perPlaylist(found[t] ?: continue) { false }) {
            val k = "${v.pl}/${v.key}"; val state = "${t.latest}-${t.eps.size}"
            if (done[k] == state) continue
            if (v.kind == Vod.SERIES && asked++ >= maxSeries) break@series
            val eps = try { episodes(v) } catch (e: Exception) { Journal.add("trakt", "import: a series: ${e.javaClass.simpleName}")
                // a provider that is down is not asked for each of them
                if (++failed >= 3) break@series
                continue
            }
            failed = 0
            val by = eps.groupBy { it.season to it.num }
            for ((e, m) in ordered(t.eps)) {
                val same = by[e] ?: continue
                if (m.percent > 0 && same.any { rowsOf(v.pl)[it.key]?.watched == true }) continue
                // the copies of an episode: all seen, one to go on with
                val n = (if (m.percent > 0) same.take(1) else same).count { put(v.pl, it.key, it.title, it.img ?: v.img, it.url, it.durationSec, m) }
                if (n > 0) if (m.percent > 0) begun++ else seen++
            }
            // written series by series: an import cut short goes on where it was
            App.db.applyProgress(changes); changes.clear()
            done.remove(k); done[k] = state
            App.prefs.setSv("trakt_series", done.entries.toList().takeLast(2000).joinToString("\n") { it.key + "\t" + it.value })
        }

        // a title is put in My list once: taken off here, it stays off
        val put = LinkedHashSet((App.prefs.sv("trakt_listed") ?: "").split(',').filter { it.isNotEmpty() })
        var listed = 0
        for (t in list) {
            val id = (if (t.series) "s" else "m") + (if (t.id > 0) t.id.toString() else t.names[0].hashCode().toString())
            val l = found[t] ?: continue
            if (!put.add(id)) continue
            if (l.none { App.db.inMyList(it.pl, it.key) }) { App.db.setMyList(l[0].pl, MyList.entryOf(l[0]), true); listed++ }
        }
        App.prefs.setSv("trakt_listed", put.toList().takeLast(3000).joinToString(","))
        return Triple(seen, begun, listed)
    }

    /**
     * The titles the catalogue has, all looked up at once by the index of the names. The site names them in English: with
     * the viewer's TMDB key, those not found are looked up again under their name in the device's language, as many as
     * [NAMING_MS] allows (the answers are kept a week: the next import goes further).
     */
    private fun lookUp(all: List<Title>): Map<Title, List<Vod>> {
        val out = HashMap<Title, List<Vod>>()
        fun add(want: List<Catalogue.Wanted>) { for ((w, l) in Catalogue.find(want)) out[w.tag as Title] = l }
        add(all.map { it.wanted() })
        if (ApiKeys.tmdb.isEmpty()) return out
        val end = android.os.SystemClock.elapsedRealtime() + NAMING_MS
        val lang = com.thoxy.teluma.util.Http.enc(OnlineMeta.lang())
        val again = ArrayList<Catalogue.Wanted>()
        for (t in all.sortedByDescending { it.latest }) {
            if (t in out || t.tmdb == null) continue
            if (android.os.SystemClock.elapsedRealtime() > end) break
            val m = try { val (u, h) = Tmdb.url(ApiKeys.tmdb, "/${if (t.series) "tv" else "movie"}/${t.tmdb}?language=$lang"); MetaCache.json(u, h) } catch (_: IOException) { break } ?: continue
            again += t.wanted(listOfNotNull(m.text(if (t.series) "name" else "title"), m.text(if (t.series) "original_name" else "original_title")))
        }
        add(again)
        return out
    }

    private fun episodes(v: Vod): List<Episode> =
        if (v.kind == Vod.SERIES) Repo.seriesInfo(v)?.seasons?.values?.flatten().orEmpty()
        else App.db.m3uEpisodes(v.pl, v.series.orEmpty()).filter { it.url != null }.map { Episode(it.url!!, it.season, it.episode, it.name, it.url, null, it.img, 0) }

    private const val DAY = 86_400_000L
    private const val NAMING_MS = 45_000L
    /** series whose episodes are asked of their provider in one import: asked for by the viewer, by itself */
    private const val ASKED_SERIES = 200
    private const val DAILY_SERIES = 30
}
