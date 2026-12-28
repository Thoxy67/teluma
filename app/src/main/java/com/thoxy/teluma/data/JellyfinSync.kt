package com.thoxy.teluma.data

import android.os.Build
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.feature.MyList
import java.io.IOException

/**
 * Jellyfin accounts as sources (a Teluma addition): their movie and series libraries are stored like the VOD of a
 * playlist (one category per library), details and episodes are asked when a page opens, and the resume points
 * and watched marks go both ways: the server's are merged into the local ones (the latest wins), playback is
 * reported to the server (Sessions/Playing, Progress, Stopped). Items play from jf://<playlist>/<item>, whose
 * address [resolve] asks when playback starts. The protocol itself is [Jellyfin].
 */
object JellyfinSync {
    private val clients = HashMap<Long, Jellyfin>()

    /** A Quick Connect started elsewhere (the phone page): the TV shows the code and finishes the sign-in. */
    class QuickStart(val server: String, val name: String, val deviceId: String, val code: String, val secret: String)

    val device: String get() = (Build.MODEL ?: "").ifBlank { "Android TV" }

    /** The client of a Jellyfin playlist; a new token it gets by signing in again is saved in the playlist. */
    @Synchronized fun client(pl: Playlist): Jellyfin {
        clients[pl.id]?.let { if (it.server == pl.url.trim().trimEnd('/') && it.account.pack() == pl.pass) return it }
        val c = Jellyfin(pl.url, Jellyfin.Account.unpack(pl.pass), device)
        c.onAccount = { a -> App.db.updatePlaylistLogin(pl.id, pl.url, pl.user, a.pack(), pl.opts) }
        clients[pl.id] = c
        return c
    }

    /** A client for a server before any sign-in (probe, password, Quick Connect). */
    fun guest(server: String, deviceId: String = Jellyfin.newDeviceId()) = Jellyfin(server, Jellyfin.Account(deviceId = deviceId), device)

    private fun playlist(id: Long): Playlist? = App.db.playlists().firstOrNull { it.id == id && it.isJellyfin }

    private fun clientOf(url: String?): Pair<Jellyfin, String>? {
        val (pl, item) = Jellyfin.parseUrl(url) ?: return null
        val p = playlist(pl) ?: return null
        return client(p) to item
    }

    /** "http://host:8096" from what the user typed, with the server's name; checks that a Jellyfin server answers there. */
    fun probe(input: String): Triple<String, String, String> {
        var last: Throwable? = null
        for (u in Jellyfin.candidates(input)) {
            // the server's address as it answered: an http one a proxy sent to https is kept as https
            try { return guest(u).serverInfo() } catch (t: Throwable) {
                // the https address added last does not hide why the http ones failed (a typed address at home has no https)
                if (last == null || !u.startsWith("https://", true) || "://" in input) last = t
            }
        }
        throw IOException(App.app.getString(R.string.jf_no_server_at, input.trim(), reason(last)))
    }

    /** What a library holds, for its line in the lists: "Movies", "Series" or both. */
    fun kindsOf(l: Jellyfin.Library): String = l.kinds.joinToString(", ") { App.app.getString(if (it == "Movie") R.string.movies else R.string.series) }

    // ---- sync

    /**
     * What [sync] read: [info] the account line of Settings (server · user), [channels] how many TV channels the server
     * has (-1: not known this time, those stored stay), [fresh] whether they are not those stored, [sig] what tells them.
     */
    class Synced(val info: String, val channels: Int, val fresh: Boolean, val sig: String)

    /** Stores the libraries of [pl], and the live TV of its server, through [w]. */
    fun sync(pl: Playlist, w: Db.Writer): Synced {
        val c = client(pl)
        val acc = c.account
        if (!acc.signedIn) throw IllegalStateException(App.app.getString(R.string.jf_err_session))
        val serverName = try { c.info().first } catch (t: Throwable) { throw friendly(t) }
        val views = try { c.views() } catch (t: Throwable) { throw friendly(t) }
        val shared = views.filter { it.titles }
        // no library at all where there were films or series: a server still starting up, not an account that lost them
        if (shared.isEmpty() && App.db.counts(pl.id).let { it.second + it.third > 0 }) throw IOException("Jellyfin: no library, the last catalogue is kept")
        val libs = shared.filter { it.id !in acc.skip }
        val favs = App.prefs.plBool(pl.id, "jf_favs", true)
        val favourites = ArrayList<Vod>()
        val movieCats = ArrayList<String>(); val seriesCats = ArrayList<String>()
        // the genres as categories of their own, after the libraries: a title is filed under its library, and in each genre
        val byGenre = App.prefs.plBool(pl.id, "jf_genres", true)
        val movieGenres = java.util.TreeSet<String>(String.CASE_INSENSITIVE_ORDER); val seriesGenres = java.util.TreeSet<String>(String.CASE_INSENSITIVE_ORDER)
        val libNames = libs.mapTo(HashSet()) { it.name.lowercase() }
        // its collections too, after the genres: a big server has hundreds of them
        val sets = if (App.prefs.plBool(pl.id, "jf_sets", true) && libs.isNotEmpty()) collections(c, libNames) else emptyMap()
        val setNames = sets.values.flatten().associateBy { it.lowercase() }
        val movieSets = java.util.TreeSet<String>(String.CASE_INSENSITIVE_ORDER); val seriesSets = java.util.TreeSet<String>(String.CASE_INSENSITIVE_ORDER)
        flush(pl.id, c)
        // the movies' resume points merged against the stored ones read once, written in one transaction at the end
        if (App.prefs.plStr(pl.id, "jf_uid") != acc.userId) { App.db.forgetSaid(pl.id); App.prefs.plPut(pl.id, "jf_uid", acc.userId) }
        val resume = App.db.progressRows(pl.id)
        val changes = Changes()
        var read = false
        try {
            for (lib in libs) for (type in lib.kinds) {
                val kind = if (type == "Movie") Vod.MOVIE else Vod.SERIES
                (if (kind == Vod.MOVIE) movieCats else seriesCats) += lib.name
                val genres = if (kind == Vod.MOVIE) movieGenres else seriesGenres
                try {
                    c.all(lib.id, type) { i ->
                        val url = Jellyfin.url(pl.id, i.id)
                        val img = c.poster(i)
                        val rating = i.rating.takeIf { it > 0 }?.let { String.format(java.util.Locale.US, "%.1f", it) }
                        val year = i.year.takeIf { it > 0 }?.toString()
                        // a genre named like a library would be taken for it; one spelling of a genre for all ("Sci-fi", "Sci-Fi")
                        val also = if (!byGenre) emptyList() else i.genres.map { it.trim() }.filter { it.isNotEmpty() && it.lowercase() !in libNames }
                            .map { g -> genres.floor(g)?.takeIf { it.equals(g, true) } ?: (setNames[g.lowercase()] ?: g).also { genres += it } }.distinct()
                        val inSets = sets[i.id].orEmpty()
                        (if (kind == Vod.MOVIE) movieSets else seriesSets) += inSets
                        // (its number is its address: a title is found by it in its other categories)
                        w.vod(kind, i.name, img, lib.name, url, url, null, rating, year, also = (also + inSets).distinct(), genre = i.genres.joinToString(", "), tmdb = i.tmdbId)
                        val v = Vod(0, kind, i.name, img, lib.name, url, null, null, rating, year, null, 0, 0).also { it.pl = pl.id }
                        if (kind == Vod.MOVIE) mergeInto(resume, changes, pl.id, v.key, i, img, url)
                        if (favs && i.favorite) favourites += v
                    }
                } catch (t: Throwable) { throw friendly(t) }
            }
            // the episodes seen: no list of the catalogue says where they stand
            val eps = resume.entries.filter { it.key.startsWith("e:") && it.value.watched }.sortedByDescending { it.value.at }.take(SEEN_ASKED)
                .mapNotNull { (k, r) -> Jellyfin.parseUrl(r.url)?.second?.let { it to k } }.toMap()
            try {
                for (i in c.states(eps.keys.toList())) { val k = eps[i.id] ?: continue; val r = resume[k] ?: continue; mergeInto(resume, changes, pl.id, k, i, r.img, r.url!!) }
            } catch (_: IOException) {}
            read = true
        } finally {
            // what was merged before a library failed is kept, as when each item was written at once
            if (read) App.db.applyProgress(changes.all()) else try { App.db.applyProgress(changes.changes) } catch (_: Throwable) {}
        }
        App.prefs.plPut(pl.id, "vcats0", (movieCats + movieGenres + (movieSets - movieGenres)).joinToString("\n"))
        App.prefs.plPut(pl.id, "vcats1", (seriesCats + seriesGenres + (seriesSets - seriesGenres)).joinToString("\n"))
        // the rows the server makes ("Continue watching", "Recently added"); without them the catalogue is still good
        try { shelves(pl.id, c, added = true) } catch (_: Throwable) {}
        // Jellyfin's favourites join My list (added only: what is taken off My list leaves the favourites too, see [favourite])
        for (v in favourites) { val e = MyList.entryOf(v); if (!App.db.inMyList(pl.id, e.k)) App.db.setMyList(pl.id, e, true) }
        val name = serverName.ifEmpty { acc.serverName }
        if (name != acc.serverName) { c.account = acc.copy(serverName = name); App.db.updatePlaylistLogin(pl.id, pl.url, pl.user, c.account.pack(), pl.opts) }
        return live(pl, c, w, views.firstOrNull { it.live }, "$name · ${acc.userName}")
    }

    /** The collections each title is in, by its id; one named like a library is left out. Those read before a failure are kept. */
    private fun collections(c: Jellyfin, libNames: Set<String>): Map<String, List<String>> {
        val out = HashMap<String, MutableList<String>>()
        try {
            for ((id, name0) in c.collections()) {
                val name = name0.trim()
                if (name.isEmpty() || name.lowercase() in libNames) continue
                for (t in c.members(id)) out.getOrPut(t) { ArrayList(1) } += name
            }
        } catch (t: Throwable) { android.util.Log.w("Teluma", "Jellyfin collections: $t") }
        return out
    }

    /**
     * The server's live TV as the channels of the account, in one group named as the server names it. Written only when
     * they changed: an account is read at every start, and channels written again are lists read again. [view]: null when
     * the server has none, or not for this user.
     */
    private fun live(pl: Playlist, c: Jellyfin, w: Db.Writer, view: Jellyfin.Library?, info: String): Synced {
        if (view == null || !App.prefs.plBool(pl.id, "jf_live", true)) return Synced(info, 0, false, "")
        val l = try { c.channels() } catch (t: Throwable) { android.util.Log.w("Teluma", "Jellyfin live TV: $t"); return Synced(info, -1, false, "") }
        // none in a view that is there: a server that has not read its tuners yet
        if (l.isEmpty()) return Synced(info, -1, false, "")
        val group = view.name.ifBlank { App.app.getString(R.string.tv) }
        var h = group.hashCode().toLong()
        for (x in l) for (t in listOf(x.id, x.name, x.number, x.logoTag)) h = h * 31 + (t?.hashCode() ?: 7)
        val sig = "${l.size}/$h/${c.server}"
        if (sig == App.prefs.plStr(pl.id, "jf_tvsig") && App.db.counts(pl.id).first == l.size) return Synced(info, l.size, false, sig)
        for ((i, x) in l.withIndex()) w.channel(i + 1, x.name, c.logo(x), group, Jellyfin.liveUrl(pl.id, x.id), null, null, 0, null, x.id, "jf:${x.id}", null)
        return Synced(info, l.size, true, sig)
    }

    /** The server's guide, for the channels no other source served. Returns how many programmes it gave. */
    internal fun epg(pl: Playlist, chans: List<Channel>, xs: Xmltv.State, w: Xmltv.Sink, from: Long, to: Long, keepDesc: Boolean): Int {
        val keys = HashMap<String, String>()
        for (c in chans) {
            val id = c.sid ?: continue
            if (c.epg.isNotEmpty() && c.epg in xs.filled) continue
            val key = "jf:$id"
            if (c.epg != key) { c.epg = key; xs.updates[c.key] = key }
            keys[id] = key
        }
        if (keys.isEmpty()) return 0
        var n = 0
        client(pl).guide(keys.keys.toList(), from, to) { a ->
            keys[a.channel]?.let { w.add(it, a.start, a.stop, a.title, if (keepDesc) a.desc else null, SportDetect.storedCategories(a.categories), a.ep); n++ }
        }
        return n
    }

    // ---- the server's own rows: continue watching, recently added

    /** "Continue watching" (films begun; series with an episode begun or a next one) and "Recently added" of an account. */
    const val CONTINUE = "jf_cont"
    const val ADDED = "jf_new"
    private const val ADDED_MAX = 40

    /** Keys ([Vod.key]) of the titles of a row of the server for films or series ([kind]), in its order. */
    fun shelf(pl: Long, row: String, kind: Int): List<String> = App.prefs.plStr(pl, row + if (kind == Vod.MOVIE) 0 else 1).split('\n').filter { it.isNotEmpty() }

    /** The titles of [shelf] the catalogue has (a library left out is not in it). Reads the database. */
    fun shelfTitles(pl: Long, row: String, kind: Int): List<Vod> {
        val keys = shelf(pl, row, kind)
        if (keys.isEmpty()) return emptyList()
        val by = App.db.vodsByKeys(pl, kind, keys).associateBy { it.key }
        return keys.mapNotNull { by[it] }.let { if (row == ADDED) it.take(ADDED_MAX) else it }
    }

    /**
     * Asks the server for its rows and brings the resume points in step with it: what was begun on another device is
     * offered here, what was finished there no longer is. True when a row changed.
     */
    private fun shelves(pl: Long, c: Jellyfin, added: Boolean): Boolean {
        val begun = c.resume(); val next = c.nextUp()
        val rows = App.db.progressRows(pl)
        val changes = Changes()
        // the points begun here the server may have moved since, beside those it lists
        val listed = begun.mapTo(HashSet()) { it.id }
        val open = rows.values.filter { it.pos > 0 && (it.dur <= 0 || it.dur - it.pos >= WATCHED_LEFT_MS) }.sortedByDescending { it.at }.take(100)
            .mapNotNull { r -> Jellyfin.parseUrl(r.url)?.second }.filter { it !in listed }
        for (i in begun + c.states(open)) {
            val url = Jellyfin.url(pl, i.id)
            val movie = i.type == "Movie"
            if (!movie && i.type != "Episode") continue
            val key = (if (movie) "v:" else "e:") + url
            val img = if (movie) c.poster(i) else c.image(i.id, "Primary", i.primaryTag, 480) ?: c.image(i.seriesId, "Primary", i.seriesPrimaryTag, Jellyfin.POSTER_W)
            mergeInto(rows, changes, pl, key, i, img ?: rows[key]?.img, url)
        }
        App.db.applyProgress(changes.all())
        fun key(id: String) = "v:" + Jellyfin.url(pl, id)
        var changed = changes.all().any { !it.mark }
        fun put(row: String, kind: Int, ids: List<String>) {
            val v = ids.distinct().joinToString("\n") { key(it) }
            val k = row + if (kind == Vod.MOVIE) 0 else 1
            if (App.prefs.plStr(pl, k) != v) { App.prefs.plPut(pl, k, v); changed = true }
        }
        put(CONTINUE, Vod.MOVIE, begun.filter { it.type == "Movie" }.map { it.id })
        put(CONTINUE, Vod.SERIES, (begun.filter { it.type == "Episode" } + next).mapNotNull { it.seriesId })
        if (added) for ((kind, type) in listOf(Vod.MOVIE to "Movie", Vod.SERIES to "Series")) put(ADDED, kind, c.latest(type).map { it.id })
        return changed
    }

    /** when the rows of each account were last asked, and what is told on the UI thread once they changed */
    private val asked = java.util.concurrent.ConcurrentHashMap<Long, Long>()
    private var watcher: java.lang.ref.WeakReference<Runnable>? = null

    /** The rows of the accounts that are on, asked again when a minute has passed; [changed] (kept by its owner) runs when one did. */
    fun refresh(changed: Runnable) {
        watcher = java.lang.ref.WeakReference(changed)
        App.net.execute { for (p in Repo.activePlaylists()) if (p.isJellyfin) refresh(p.id, false) }
    }

    private fun refresh(pl: Long, now: Boolean) {
        val t = android.os.SystemClock.elapsedRealtime()
        if (!now && t - (asked[pl] ?: -SHELF_MS) < SHELF_MS) return
        asked[pl] = t
        val c = client(playlist(pl) ?: return)
        if (!c.account.signedIn) return
        try { flush(pl, c); if (shelves(pl, c, added = false)) App.main.post { watcher?.get()?.run() } } catch (_: Throwable) {}
    }

    // ---- what the server missed

    /** One thing to tell the server: item [id] left at [pos], or seen (-1) / not seen (-2), at the time [at]. */
    internal class Late(val id: String, val pos: Long, val at: Long) {
        fun encode() = "$id,$pos,$at"
        companion object {
            const val SEEN = -1L
            const val UNSEEN = -2L
            fun decode(s: String): Late? = s.split(',').takeIf { it.size == 3 }?.let { p -> Late(p[0], p[1].toLongOrNull() ?: return null, p[2].toLongOrNull() ?: return null) }
        }
    }

    private fun late(pl: Long) = App.prefs.plStr(pl, "jf_late").split('\n').mapNotNull { Late.decode(it) }

    /** Kept to be told later: the last word on each item only. */
    @Synchronized private fun keep(pl: Long, l: Late) = App.prefs.plPut(pl, "jf_late", (late(pl).filter { it.id != l.id } + l).takeLast(200).joinToString("\n") { it.encode() })

    @Synchronized private fun told(pl: Long, l: Late) = App.prefs.plPut(pl, "jf_late", late(pl).filter { it.encode() != l.encode() }.joinToString("\n") { it.encode() })

    /** Tells the server what it missed while it was out of reach; an item played elsewhere since keeps the server's word. */
    private fun flush(pl: Long, c: Jellyfin) {
        for (l in late(pl)) {
            try {
                if (c.item(l.id).lastPlayed <= l.at) tell(c, l)
            } catch (f: Jellyfin.Failure) {
                // a server in trouble is asked again later; an item that is gone is not
                if (f.code == Jellyfin.Failure.AUTH || f.status >= 500) return
            } catch (_: IOException) { return }
            told(pl, l)
        }
    }

    private fun tell(c: Jellyfin, l: Late) = when (l.pos) {
        Late.SEEN -> c.setPlayed(l.id, true)
        Late.UNSEEN -> c.setPlayed(l.id, false)
        else -> c.setPosition(l.id, l.pos)
    }

    /** What must reach the server: [send] now, or [l] kept for later when it cannot be reached. */
    private fun assured(pl: Long, l: Late, send: () -> Unit) {
        try { send() } catch (f: Jellyfin.Failure) { if (f.code == Jellyfin.Failure.AUTH || f.status >= 500) keep(pl, l) } catch (_: IOException) { keep(pl, l) }
    }

    /** Films or episodes ([urls], jf:// ones only) marked as seen or not by hand: their server is told, then asked for its rows. */
    fun seen(urls: List<String>, on: Boolean) {
        val at = System.currentTimeMillis()
        val by = urls.mapNotNull { Jellyfin.parseUrl(it) }.groupBy({ it.first }, { it.second })
        if (by.isEmpty()) return
        App.net.execute {
            for ((pl, ids) in by) {
                val c = client(playlist(pl) ?: continue)
                for (id in ids) assured(pl, Late(id, if (on) Late.SEEN else Late.UNSEEN, at)) { c.setPlayed(id, on) }
                refresh(pl, true)
            }
        }
    }

    // ---- details

    fun vodInfo(v: Vod): VodInfo? {
        val (c, id) = clientOf(v.url) ?: return null
        val i = try { c.item(id) } catch (t: Throwable) { throw friendly(t) }
        files[v.url!!] = i.sources
        return info(c, i)
    }

    /** [tracks]: the items whose audio / subtitle languages are shown (the movie, or a series' episodes) */
    private fun info(c: Jellyfin, i: Jellyfin.Item, tracks: List<Jellyfin.Item> = listOf(i)) = VodInfo(
        plot = i.overview, genre = i.genres.take(3).joinToString(", ").ifEmpty { null },
        cast = i.people.filter { it.second == "Actor" }.take(6).joinToString(", ") { it.first }.ifEmpty { null },
        director = i.people.filter { it.second == "Director" }.joinToString(", ") { it.first }.ifEmpty { null },
        duration = null, backdrop = c.backdrop(i), year = i.year.takeIf { it > 0 }?.toString(),
        rating = i.rating.takeIf { it > 0 }?.let { String.format(java.util.Locale.US, "%.1f", it) },
        durationSec = (i.runtimeMs / 1000).toInt(), trailer = i.trailer, imdbId = i.imdbId, tmdbId = i.tmdbId,
        audio = tracks.flatMap { it.audio }.distinct().joinToString(", ").ifEmpty { null },
        subs = tracks.flatMap { it.subs }.distinct().joinToString(", ").ifEmpty { null },
    )

    /** The series with its seasons; the episodes' resume points and watched marks are merged on the way. */
    fun seriesInfo(v: Vod): SeriesInfo? {
        val (pl, id) = Jellyfin.parseUrl(v.url) ?: return null
        val (c, _) = clientOf(v.url) ?: return null
        val (series, eps) = try { c.item(id) to c.episodes(id) } catch (t: Throwable) { throw friendly(t) }
        // read once: a series has hundreds of episodes
        val rows = App.db.progressRows(pl); val changes = Changes()
        val seasons = eps.map { e ->
            val url = Jellyfin.url(pl, e.id)
            val img = c.image(e.id, "Primary", e.primaryTag, 480)
            val ep = Episode(e.id, e.season, e.episode, e.name, url, e.overview, img, (e.runtimeMs / 1000).toInt())
            mergeInto(rows, changes, pl, ep.key, e, img ?: v.img, url)
            ep
        }.groupBy { it.season }.toSortedMap()
        App.db.applyProgress(changes.all(sure = true))
        return SeriesInfo(info(c, series, eps), seasons)
    }

    /** The server's resume point of a movie, for its page (episodes come with [seriesInfo]). */
    fun pullProgress(v: Vod) {
        if (v.kind != Vod.MOVIE) return
        val (c, id) = clientOf(v.url) ?: return
        val i = try { c.item(id) } catch (_: Throwable) { return }
        merge(Jellyfin.parseUrl(v.url)?.first ?: return, v.key, i, v.img, v.url!!)
    }

    /** [mergeInto] for one title. */
    private fun merge(pl: Long, key: String, i: Jellyfin.Item, img: String?, url: String) {
        val out = Changes()
        mergeInto(App.db.progressRows(pl, key), out, pl, key, i, img, url)
        App.db.applyProgress(out.all(sure = true))
    }

    /**
     * What a merge writes. The marks to take off because the server no longer has them ([gone]) are counted against those
     * it had ([said]): a server that lost all of them at once lost its users' data (restored, installed again), nobody
     * went through them one by one.
     */
    internal class Changes {
        val changes = ArrayList<Db.ProgressChange>()
        val gone = ArrayList<Db.ProgressChange>()
        var said = 0
        /** [sure]: a single film or series was read, there is nothing to compare with */
        fun all(sure: Boolean = false): List<Db.ProgressChange> = if (sure || gone.size < LOST_MIN || gone.size < said) changes + gone else changes
    }

    /**
     * The server's state of an item into the local resume points ([rows], kept up to date here), the more recent one
     * winning: watched there is watched here (the position at its end), a position there is the position here, and a
     * server that says "not watched, at the start" after the local point was saved takes it off. "Not watched" set on
     * another device has no date: it takes the mark off when the server had it seen at the last look and the point here is
     * still the one it was then ([Db.ProgressRow.said]).
     */
    internal fun mergeInto(rows: HashMap<String, Db.ProgressRow>, out: Changes, pl: Long, key: String, i: Jellyfin.Item, img: String?, url: String) {
        val r = rows[key]
        if (r?.said == true) {
            out.said++
            if (!i.played && i.positionMs <= 0) { out.gone += Db.ProgressChange(pl, key, null, 0, r.at); return }
        }
        val ch = decide(r?.pos, r?.dur, r?.at, key, i, img, url) { p, at ->
            r != null && r.pl == pl && r.pos == p.pos && r.dur == p.dur && r.at == at && r.title == p.title && r.img == p.img && r.url == p.url
        }
        if (ch == null) {
            // both say seen: remembered, for the day the server says otherwise
            if (i.played && r != null && !r.said && r.watched) {
                out.changes += Db.ProgressChange(pl, key, null, r.at, r.at, said = true, mark = true)
                rows[key] = Db.ProgressRow(r.pl, r.pos, r.dur, r.at, r.title, r.img, r.url, true)
            }
            return
        }
        val p = ch.first
        out.changes += Db.ProgressChange(pl, key, p, ch.second, r?.at, said = i.played)
        if (p == null) rows.remove(key) else rows[key] = Db.ProgressRow(pl, p.pos, p.dur, ch.second, p.title, p.img, p.url, i.played)
    }

    /**
     * What [mergeInto] does to the local point (its position, duration and date, null when there is none): nothing (null),
     * the point to write and its date, or a delete (null point). [same]: the stored row is exactly that point already.
     */
    private fun decide(pos: Long?, dur0: Long?, at0: Long?, key: String, i: Jellyfin.Item, img: String?, url: String,
                       same: (Progress, Long) -> Boolean): Pair<Progress?, Long>? {
        val remoteAt = i.lastPlayed
        if (at0 != null && at0 > remoteAt + 5_000) return null
        val dur = i.runtimeMs.takeIf { it > 0 }
        val p = when {
            i.played -> Progress(key, dur ?: 1, dur ?: 1, i.name, img, url)
            i.positionMs > 0 -> Progress(key, i.positionMs, dur ?: 0, i.name, img, url)
            at0 != null && remoteAt > 0 -> return null to 0L
            else -> return null
        }
        val at = remoteAt.takeIf { it > 0 } ?: System.currentTimeMillis()
        // every start reads the library again: a point that is already the server's is not written again
        if (at0 == at && pos == p.pos && dur0 == p.dur && same(p, at)) return null
        return p to at
    }

    // ---- the versions of a film: its files on the server

    private val files = java.util.concurrent.ConcurrentHashMap<String, List<Jellyfin.Source>>()

    /** The files of film [url] (network the first time); one or none: nothing to choose. */
    fun sources(url: String): List<Jellyfin.Source> = files[url] ?: try {
        clientOf(url)?.let { (c, id) -> c.item(id).sources.also { files[url] = it } }.orEmpty()
    } catch (_: Throwable) { emptyList() }

    private const val CHOSEN_MAX = 300

    /** The file chosen for film [url], by its id; null: the server's first. */
    fun source(url: String): String? {
        val (pl, id) = Jellyfin.parseUrl(url) ?: return null
        return App.prefs.plStr(pl, "jf_src").split('\n').firstOrNull { it.startsWith("$id\t") }?.substringAfter('\t')
    }

    fun choose(url: String, source: String) {
        val (pl, id) = Jellyfin.parseUrl(url) ?: return
        // the one before may have been asked converted: this one is tried as it is
        converted -= url
        App.prefs.plPut(pl, "jf_src", (listOf("$id\t$source") + App.prefs.plStr(pl, "jf_src").split('\n').filter { it.isNotEmpty() && !it.startsWith("$id\t") }).take(CHOSEN_MAX).joinToString("\n"))
    }

    // ---- live TV: the streams the server opened for this device

    /** A channel the server keeps open for [url] until it is told ([Jellyfin.closeLive]). */
    private class Tuned(val url: String, val c: Jellyfin, val s: Jellyfin.Stream)
    /** by who plays it (the player, a multiview tile, a recording: the owners of [Repo.playing]) */
    private val tuned = HashMap<Any, Tuned>()
    /** the last turn of each owner: a channel that opens after its owner went elsewhere is closed at once */
    private val turns = HashMap<Any, Int>()
    private var turn = 0
    /** another app plays it */
    const val EXTERNAL = "external"

    private fun tune(url: String, owner: Any): String {
        val (c, id) = clientOf(url) ?: throw IllegalStateException(App.app.getString(R.string.err_server_data))
        // the one it leaves goes first: the server may have a single tuner
        val (mine, left) = synchronized(tuned) { turns[owner] = ++turn; turn to tuned.remove(owner) }
        left?.let(::closeNow)
        val s = try { c.tune(id, boxCodecs, videoCaps()) } catch (t: Throwable) { throw friendly(t) }
        val fresh = Tuned(url, c, s)
        val old = synchronized(tuned) { if (turns[owner] != mine) fresh else tuned.put(owner, fresh) }
        old?.let(::close)
        if (old === fresh) throw IllegalStateException(App.app.getString(R.string.err_server_data))
        synchronized(streams) { streams[url] = c to s }
        return s.url
    }

    private fun close(t: Tuned) = App.io.execute { closeNow(t) }

    private fun closeNow(t: Tuned) {
        runCatching { t.c.stopEncoding(t.s) }
        if (t.s.live.isNotEmpty()) runCatching { t.c.closeLive(t.s.live) }
    }

    /** [owner] plays [url] now (null: nothing): the channel the server had open for it is let go when it is another. */
    fun playing(owner: Any, url: String?) {
        val old = synchronized(tuned) {
            if (url != null && tuned[owner]?.url == url) return
            if (owner in turns) turns[owner] = ++turn
            tuned.remove(owner)
        } ?: return
        // the player's: its session ends on the server too
        val ses = session?.takeIf { it.s === old.s }
        if (ses != null) { session = null; App.main.removeCallbacks(tick) }
        App.io.execute { if (ses != null) runCatching { ses.c.stopped(ses.s, 0) }; close(old) }
    }

    /** The player gives its channel to another app: it stays open until the next one given. */
    fun handOver(owner: Any) {
        synchronized(tuned) { tuned.remove(owner)?.let { tuned.put(EXTERNAL, it) } }?.let(::close)
    }

    // ---- playback

    private class Session(val url: String, val c: Jellyfin, val s: Jellyfin.Stream, val position: () -> Pair<Long, Boolean>?)

    /** the address last given for each jf:// item, with what the reports need */
    private val streams = HashMap<String, Pair<Jellyfin, Jellyfin.Stream>>()
    @Volatile private var session: Session? = null

    /**
     * The video codecs this box's hardware decodes (MediaCodecList, software decoders left out), as the profile
     * sent to the server names them; null when they cannot be read (the server is then told every codec plays).
     */
    private val boxCodecs: Set<String>? by lazy {
        try {
            val mimes = android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { !it.isEncoder && !software(it) }.flatMap { it.supportedTypes.toList() }
            Jellyfin.videoCodecs(mimes)
        } catch (_: Throwable) { null }
    }

    /** What the hardware decoders take beyond 8-bit SDR (read once); the display's part is read at each start. */
    private val decoderCaps: Jellyfin.Companion.VideoCaps? by lazy {
        try {
            val all = android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder && !software(it) }
            fun profiles(mime: String): Set<Int> = all.filter { i -> i.supportedTypes.any { it.equals(mime, true) } }
                .flatMap { i -> try { i.getCapabilitiesForType(mime).profileLevels.map { it.profile } } catch (_: Throwable) { emptyList() } }.toSet()
            fun has(mime: String) = all.any { i -> i.supportedTypes.any { it.equals(mime, true) } }
            val hevc = profiles("video/hevc"); val av1 = profiles("video/av01"); val vp9 = profiles("video/x-vnd.on2.vp9")
            // Dolby Vision profiles are bit flags (DolbyVisionProfileDvheSt = 0x100 is profile 8)
            val dv = profiles("video/dolby-vision").flatMap { f -> (0..15).filter { f and (1 shl it) != 0 } }.toSet()
            Jellyfin.Companion.VideoCaps(
                hevc = has("video/hevc"), hevcMain10 = 2 in hevc || 0x1000 in hevc || 0x2000 in hevc,
                av1 = has("video/av01"), av1Main10 = 2 in av1 || 0x1000 in av1 || 0x2000 in av1,
                vp9 = has("video/x-vnd.on2.vp9"), vp9Profile2 = vp9.any { it in setOf(4, 0x1000, 0x4000) },
                dvProfiles = dv)
        } catch (_: Throwable) { null }
    }

    /** [decoderCaps] with the HDR kinds of the display the box is connected to now. */
    private fun videoCaps(): Jellyfin.Companion.VideoCaps? {
        val d = decoderCaps ?: return null
        val types = com.thoxy.teluma.player.DisplayHdr.types(App.app)
        return Jellyfin.Companion.VideoCaps(d.hevc, d.hevcMain10, d.av1, d.av1Main10, d.vp9, d.vp9Profile2, d.dvProfiles,
            displayDv = android.view.Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION in types,
            displayHdr10 = android.view.Display.HdrCapabilities.HDR_TYPE_HDR10 in types,
            displayHlg = android.view.Display.HdrCapabilities.HDR_TYPE_HLG in types)
    }

    /** The server's VideoRangeType of the jf:// item last resolved (DOVIWithHDR10, HDR10, SDR...), "" when unknown. */
    fun videoRange(url: String): String =
        if (!Jellyfin.isUrl(url)) "" else synchronized(streams) { streams[url]?.second?.videoRange }.orEmpty()

    private fun software(i: android.media.MediaCodecInfo): Boolean =
        if (android.os.Build.VERSION.SDK_INT >= 29) i.isSoftwareOnly
        else i.name.lowercase().let { it.startsWith("omx.google.") || it.startsWith("c2.android.") }

    /** The address to play a jf:// item from [startMs] (network: off the UI thread). */
    fun resolve(url: String, startMs: Long = 0, owner: Any = Stalker.PLAYER): String {
        if (Jellyfin.isLive(url)) return tune(url, owner)
        val (c, id) = clientOf(url) ?: throw IllegalStateException(App.app.getString(R.string.err_server_data))
        val s = try { c.stream(id, startMs.coerceAtLeast(0), boxCodecs, videoCaps(), convert = url in converted, source = source(url)) } catch (t: Throwable) {
            // the server is out of reach, or converts nothing: the file itself is tried again next time
            converted -= url
            throw friendly(t)
        }
        synchronized(streams) { streams[url] = c to s }
        return s.url
    }

    /** The file of a jf:// item as its server has it, for a download: nothing is asked of the server yet, nothing converted. */
    fun original(url: String): String {
        val (c, id) = clientOf(url) ?: throw IllegalStateException(App.app.getString(R.string.err_server_data))
        return c.staticUrl(id, id, "teluma-dl-$id")
    }

    /** the items whose file this box could not play: asked converted until the app is closed */
    private val converted: MutableSet<String> = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap())

    /** The file of [url] does not play here: true when the server is to be asked to convert it (once: false if it was already). */
    fun convert(url: String): Boolean {
        if (!Jellyfin.isUrl(url) || Jellyfin.isLive(url)) return false
        val s = synchronized(streams) { streams[url]?.second } ?: return false
        return !s.transcoded && converted.add(url)
    }

    /** the seek pictures and the chapters of the item playing, by its address, once its server gave them */
    @Volatile private var trick: Triple<String, Jellyfin.Companion.Trickplay?, List<com.thoxy.teluma.player.Chapter>>? = null

    /** The chapters of [url], empty without (or not there yet). */
    fun chapters(url: String): List<com.thoxy.teluma.player.Chapter> = trick?.takeIf { it.first == url }?.third.orEmpty()

    /** The picture of [url] at [posMs] while seeking, null when its server has none. */
    fun tile(url: String, posMs: Long): Jellyfin.Companion.Tile? = trick?.takeIf { it.first == url }?.second?.at(posMs)

    /** The subtitle files of the jf:// item last resolved ([resolve]); none for other addresses. */
    fun subtitles(url: String): List<com.thoxy.teluma.player.SideSub> =
        if (!Jellyfin.isUrl(url)) emptyList() else synchronized(streams) { streams[url]?.second?.subtitles }.orEmpty()

    /** Playback of [url] started at [startMs]; [position] (UI thread) gives the position and whether it is paused, null once it stopped. */
    fun onStart(url: String, startMs: Long, position: () -> Pair<Long, Boolean>?) {
        if (!Jellyfin.isUrl(url)) return
        val (c, s) = synchronized(streams) { streams[url] } ?: return
        val ses = Session(url, c, s, position)
        // the session it replaces (an engine change, a retry, the next episode) ends on the server too
        val old = session
        session = ses
        if (old != null && old.s.playSessionId != s.playSessionId) {
            val at = (old.position() ?: (startMs to false)).first
            App.io.execute { runCatching { old.c.stopped(old.s, at) }; runCatching { old.c.stopEncoding(old.s) } }
        }
        App.io.execute {
            runCatching { c.started(s, startMs) }
            if (trick?.first != url && !Jellyfin.isLive(url)) runCatching { c.seekBar(s.itemId, s.mediaSourceId)?.let { (t, ch) -> trick = Triple(url, t, ch) } }
        }
        App.main.removeCallbacks(tick)
        App.main.postDelayed(tick, PROGRESS_MS)
    }

    private val tick: Runnable = object : Runnable {
        override fun run() {
            val ses = session ?: return
            val (pos, paused) = ses.position() ?: return
            App.io.execute { runCatching { ses.c.progress(ses.s, pos, paused) } }
            App.main.postDelayed(this, PROGRESS_MS)
        }
    }

    /** Playback of [url] stopped at [posMs] of [durMs] (or ended): the server is told, and marks it watched as Teluma does. */
    fun onLeave(url: String, posMs: Long, durMs: Long) {
        val ses = session?.takeIf { it.url == url } ?: return
        session = null
        App.main.removeCallbacks(tick)
        val watched = durMs > 0 && durMs - posMs < WATCHED_LEFT_MS
        App.io.execute {
            val pl = Jellyfin.parseUrl(url)?.first ?: return@execute
            val at = System.currentTimeMillis()
            assured(pl, Late(ses.s.itemId, posMs, at)) { ses.c.stopped(ses.s, posMs) }
            runCatching { ses.c.stopEncoding(ses.s) }
            if (watched) assured(pl, Late(ses.s.itemId, Late.SEEN, at)) { ses.c.setPlayed(ses.s.itemId, true) }
            // the film is now begun, or done: its row follows
            refresh(pl, true)
        }
    }

    /**
     * The segments of a jf:// item its server knows (intro, credits, recap...), empty without (network: off the UI
     * thread). The source that worked on the server is remembered with the account and asked first next time.
     */
    fun segments(url: String): List<MediaSegment> {
        val (pl, id) = Jellyfin.parseUrl(url)?.takeIf { !Jellyfin.isLive(url) } ?: return emptyList()
        val (c, _) = clientOf(url) ?: return emptyList()
        val known = App.prefs.plInt(pl, "jf_segsrc", Jellyfin.SEG_NONE)
        val (src, l) = try { c.segments(id, known) } catch (_: Throwable) { return emptyList() }
        if (src != Jellyfin.SEG_NONE && src != known) App.prefs.plPut(pl, "jf_segsrc", src)
        return l
    }

    /** My list changed: the Jellyfin favourite follows (when the account keeps them in step). */
    fun favourite(key: String, on: Boolean) {
        val url = key.removePrefix("v:")
        val (pl, id) = Jellyfin.parseUrl(url) ?: return
        if (!App.prefs.plBool(pl, "jf_favs", true)) return
        App.io.execute { runCatching { clientOf(url)?.first?.setFavourite(id, on) } }
    }

    // ---- errors

    /** A failure in words for the user (not the raw Java message). */
    fun friendly(t: Throwable): Throwable = if (t is Jellyfin.Failure || t is IOException) IllegalStateException(message(t), t) else t

    fun message(t: Throwable): String {
        val s = App.app
        return when {
            t is Jellyfin.Failure && t.code == Jellyfin.Failure.AUTH -> s.getString(R.string.jf_err_session)
            t is Jellyfin.Failure && t.code == Jellyfin.Failure.QUICK_OFF -> s.getString(R.string.jf_quick_off)
            t is Jellyfin.Failure && t.code == Jellyfin.Failure.HTTP -> s.getString(R.string.jf_err_unreachable, s.getString(R.string.jf_err_http, t.status))
            t is Jellyfin.Failure -> s.getString(R.string.jf_err_not_jellyfin)
            else -> s.getString(R.string.jf_err_unreachable, reason(t))
        }
    }

    /** A network error in words. */
    fun reason(t: Throwable?): String {
        val s = App.app
        return when (t) {
            is java.net.UnknownHostException -> s.getString(R.string.jf_err_not_found)
            is java.net.ConnectException, is java.net.NoRouteToHostException -> s.getString(R.string.jf_err_refused)
            is java.net.SocketTimeoutException -> s.getString(R.string.jf_err_timeout)
            is Jellyfin.Failure -> if (t.code == Jellyfin.Failure.HTTP) s.getString(R.string.jf_err_http, t.status) else s.getString(R.string.jf_err_not_jellyfin)
            else -> s.getString(R.string.jf_err_network)
        }
    }

    private const val SHELF_MS = 60_000L
    private const val LOST_MIN = 10
    /** the latest episodes seen here whose state is asked with the catalogue (it holds the films') */
    private const val SEEN_ASKED = 300
    private const val PROGRESS_MS = 10_000L
    /** Progress.watched: less than 3 minutes left */
    private const val WATCHED_LEFT_MS = 180_000L
}
