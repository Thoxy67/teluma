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

    // ---- sync

    /** Stores the libraries of [pl] through [w]; returns the account line of Settings (server · user). */
    fun sync(pl: Playlist, w: Db.Writer): String {
        val c = client(pl)
        val acc = c.account
        if (!acc.signedIn) throw IllegalStateException(App.app.getString(R.string.jf_err_session))
        val serverName = try { c.info().first } catch (t: Throwable) { throw friendly(t) }
        val shared = try { c.libraries() } catch (t: Throwable) { throw friendly(t) }
        // no library at all where there were films or series: a server still starting up, not an account that lost them
        if (shared.isEmpty() && App.db.counts(pl.id).let { it.second + it.third > 0 }) throw IOException("Jellyfin: no library, the last catalogue is kept")
        val libs = shared.filter { it.id !in acc.skip }
        val favs = App.prefs.plBool(pl.id, "jf_favs", true)
        val favourites = ArrayList<Vod>()
        val movieCats = ArrayList<String>(); val seriesCats = ArrayList<String>()
        // the movies' resume points merged against the stored ones read once, written in one transaction at the end
        val resume = App.db.progressRows(pl.id)
        val changes = ArrayList<Db.ProgressChange>()
        var read = false
        try {
            for (lib in libs) {
                val kind = if (lib.movies) Vod.MOVIE else Vod.SERIES
                (if (lib.movies) movieCats else seriesCats) += lib.name
                try {
                    c.all(lib.id, if (lib.movies) "Movie" else "Series") { i ->
                        val url = Jellyfin.url(pl.id, i.id)
                        val img = c.poster(i)
                        val rating = i.rating.takeIf { it > 0 }?.let { String.format(java.util.Locale.US, "%.1f", it) }
                        val year = i.year.takeIf { it > 0 }?.toString()
                        w.vod(kind, i.name, img, lib.name, url, null, null, rating, year)
                        val v = Vod(0, kind, i.name, img, lib.name, url, null, null, rating, year, null, 0, 0).also { it.pl = pl.id }
                        if (kind == Vod.MOVIE) mergeInto(resume, changes, pl.id, v.key, i, img, url)
                        if (favs && i.favorite) favourites += v
                    }
                } catch (t: Throwable) { throw friendly(t) }
            }
            read = true
        } finally {
            // what was merged before a library failed is kept, as when each item was written at once
            if (read) App.db.applyProgress(changes) else try { App.db.applyProgress(changes) } catch (_: Throwable) {}
        }
        App.prefs.plPut(pl.id, "vcats0", movieCats.joinToString("\n")); App.prefs.plPut(pl.id, "vcats1", seriesCats.joinToString("\n"))
        // Jellyfin's favourites join My list (added only: what is taken off My list leaves the favourites too, see [favourite])
        for (v in favourites) { val e = MyList.entryOf(v); if (!App.db.inMyList(pl.id, e.k)) App.db.setMyList(pl.id, e, true) }
        val name = serverName.ifEmpty { acc.serverName }
        if (name != acc.serverName) { c.account = acc.copy(serverName = name); App.db.updatePlaylistLogin(pl.id, pl.url, pl.user, c.account.pack(), pl.opts) }
        return "$name · ${acc.userName}"
    }

    // ---- details

    fun vodInfo(v: Vod): VodInfo? {
        val (c, id) = clientOf(v.url) ?: return null
        val i = try { c.item(id) } catch (t: Throwable) { throw friendly(t) }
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
        val seasons = eps.map { e ->
            val url = Jellyfin.url(pl, e.id)
            val img = c.image(e.id, "Primary", e.primaryTag, 480)
            val ep = Episode(e.id, e.season, e.episode, e.name, url, e.overview, img, (e.runtimeMs / 1000).toInt())
            merge(pl, ep.key, e, img ?: v.img, url)
            ep
        }.groupBy { it.season }.toSortedMap()
        return SeriesInfo(info(c, series, eps), seasons)
    }

    /** The server's resume point of a movie, for its page (episodes come with [seriesInfo]). */
    fun pullProgress(v: Vod) {
        if (v.kind != Vod.MOVIE) return
        val (c, id) = clientOf(v.url) ?: return
        val i = try { c.item(id) } catch (_: Throwable) { return }
        merge(Jellyfin.parseUrl(v.url)?.first ?: return, v.key, i, v.img, v.url!!)
    }

    /**
     * The server's state of an item into the local resume points, the more recent one winning: watched there is
     * watched here (the position at its end), a position there is the position here, and a server that says
     * "not watched, at the start" after the local point was saved takes it off.
     */
    private fun merge(pl: Long, key: String, i: Jellyfin.Item, img: String?, url: String) {
        val local = App.db.progressAt(pl, key)
        val ch = decide(local?.first?.pos, local?.first?.dur, local?.second, key, i, img, url) { p, at -> App.db.progressIs(pl, p, at) } ?: return
        val p = ch.first
        if (p == null) App.db.deleteProgress(pl, key) else App.db.putProgress(pl, p, ch.second)
    }

    /** [merge] against [rows] (the stored points, kept up to date here); the writes go to [out]. */
    private fun mergeInto(rows: HashMap<String, Db.ProgressRow>, out: MutableList<Db.ProgressChange>, pl: Long, key: String, i: Jellyfin.Item, img: String?, url: String) {
        val r = rows[key]
        val ch = decide(r?.pos, r?.dur, r?.at, key, i, img, url) { p, at ->
            r != null && r.pl == pl && r.pos == p.pos && r.dur == p.dur && r.at == at && r.title == p.title && r.img == p.img && r.url == p.url
        } ?: return
        val p = ch.first
        out += Db.ProgressChange(pl, key, p, ch.second, r?.at)
        if (p == null) rows.remove(key) else rows[key] = Db.ProgressRow(pl, p.pos, p.dur, ch.second, p.title, p.img, p.url)
    }

    /**
     * What [merge] does to the local point (its position, duration and date, null when there is none): nothing (null),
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
    fun resolve(url: String, startMs: Long = 0): String {
        val (c, id) = clientOf(url) ?: throw IllegalStateException(App.app.getString(R.string.err_server_data))
        val s = try { c.stream(id, startMs.coerceAtLeast(0), boxCodecs, videoCaps()) } catch (t: Throwable) { throw friendly(t) }
        synchronized(streams) { streams[url] = c to s }
        return s.url
    }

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
        App.io.execute { runCatching { c.started(s, startMs) } }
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
            runCatching { ses.c.stopped(ses.s, posMs) }
            runCatching { ses.c.stopEncoding(ses.s) }
            if (watched) runCatching { ses.c.setPlayed(ses.s.itemId, true) }
        }
    }

    /**
     * The segments of a jf:// item its server knows (intro, credits, recap...), empty without (network: off the UI
     * thread). The source that worked on the server is remembered with the account and asked first next time.
     */
    fun segments(url: String): List<MediaSegment> {
        val (pl, id) = Jellyfin.parseUrl(url) ?: return emptyList()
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

    private const val PROGRESS_MS = 10_000L
    /** Progress.watched: less than 3 minutes left */
    private const val WATCHED_LEFT_MS = 180_000L
}
