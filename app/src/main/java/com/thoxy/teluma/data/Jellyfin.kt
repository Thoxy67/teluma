package com.thoxy.teluma.data

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.security.SecureRandom

/**
 * Jellyfin client (a Teluma addition, not in the reference): sign in with a password or Quick Connect, the
 * movie and series libraries, items and episodes, the address to play (direct play, else Jellyfin's HLS
 * transcoding) and the play-state reports that keep the server's resume points and watched marks in step.
 * Ported from the TV Launcher's Jellyfin.kt (same author, MIT). No Android class in here: tested on the JVM with a
 * fake [Transport].
 */
class Jellyfin(server: String, @Volatile var account: Account, private val device: String = "Android TV", private val http: Transport = Net) {
    val server = server.trim().trimEnd('/')

    /** One signed-in user of one server; [pack] is what the playlist row keeps. */
    data class Account(
        val userId: String = "",
        val token: String = "",
        val userName: String = "",
        /** this account's own id towards the server (two users of one TV are two devices for Jellyfin) */
        val deviceId: String = newDeviceId(),
        /** signed in with a password ([password] kept to sign in again when the server forgets the token), else Quick Connect */
        val withPassword: Boolean = false,
        val password: String = "",
        val serverId: String = "",
        val serverName: String = "",
        /** libraries left out, by id */
        val skip: Set<String> = emptySet(),
        /** always ask the server for a transcoded stream */
        val transcode: Boolean = false,
        /** the most the server may send, in Mbit/s; 0 = no limit (a server on the same network) */
        val maxMbps: Int = 0,
    ) {
        val signedIn get() = userId.isNotEmpty() && token.isNotEmpty()

        fun pack(): String = Json.write(linkedMapOf("uid" to userId, "token" to token, "user" to userName, "did" to deviceId, "pw" to withPassword,
            "pass" to password, "sid" to serverId, "sname" to serverName, "skip" to skip.toList(), "tc" to transcode, "mbr" to maxMbps.toLong())).toString()

        companion object {
            fun unpack(s: String): Account {
                val m = (try { Json.parse(s) } catch (_: Exception) { null }).obj() ?: return Account(deviceId = "")
                return Account(m.str("uid"), m.str("token"), m.str("user"), m.str("did"), m["pw"] == true, m.str("pass"), m.str("sid"),
                    m.str("sname"), m["skip"].list()?.mapNotNull { it as? String }?.toSet() ?: emptySet(), m["tc"] == true,
                    (m["mbr"] as? Number)?.toInt()?.coerceAtLeast(0) ?: 0)
            }
        }
    }

    fun interface Transport {
        /** One request; [Reply] whatever the status. Network failures are IOExceptions. */
        fun send(method: String, url: String, headers: Map<String, String>, body: String?): Reply
    }

    /** [location]: where a redirect (3xx) points, as the server wrote it. */
    class Reply(val code: Int, val body: String, val location: String? = null)

    class Failure(val code: Int, val status: Int = 0, detail: String? = null) : IOException(detail ?: "Jellyfin error $code ($status)") {
        companion object {
            /** sign-in refused, or the token is no longer valid */
            const val AUTH = 1
            /** the server answered with an error status */
            const val HTTP = 2
            /** not a Jellyfin server, or an answer it should not give */
            const val RESPONSE = 3
            /** Quick Connect is switched off on the server */
            const val QUICK_OFF = 4
        }
    }

    private object Net : Transport {
        override fun send(method: String, url: String, headers: Map<String, String>, body: String?): Reply {
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = 8000
            c.readTimeout = 20000
            c.requestMethod = method
            // redirects are followed by [Jellyfin.send]: the platform's would not go from http to https
            c.instanceFollowRedirects = false
            headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            try {
                if (body != null) {
                    c.doOutput = true
                    c.setRequestProperty("Content-Type", "application/json")
                    c.outputStream.use { it.write(body.toByteArray()) }
                } else if (method == "POST" || method == "DELETE") {
                    c.doOutput = method == "POST"
                    if (method == "POST") c.setFixedLengthStreamingMode(0)
                }
                val code = c.responseCode
                val text = (if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
                return Reply(code, text, if (code in 300..399) c.getHeaderField("Location") else null)
            } finally { c.disconnect() }
        }
    }

    /** Called when the account changed by itself (a new token after signing in again): the caller keeps it. */
    @Volatile var onAccount: ((Account) -> Unit)? = null

    private fun headers(token: String): Map<String, String> {
        val a = authorization(device, account.deviceId, token)
        return mapOf("Authorization" to a, "X-Emby-Authorization" to a, "Accept" to "application/json")
    }

    /**
     * One request, its redirects followed (at most 5, GET only: a reverse proxy sending http to https; a POST is not
     * sent again as something else). The sign-in headers go on only on the same server. Returns the answer and the
     * address it came from.
     */
    private fun send(method: String, url0: String, headers0: Map<String, String>, body: String?): Pair<Reply, String> {
        var url = url0; var headers = headers0
        var r = http.send(method, url, headers, body)
        var hops = 0
        while (r.code in 300..399 && method == "GET" && hops++ < 5) {
            val next = try { URL(URL(url), r.location ?: break).toString() } catch (_: Exception) { break }
            headers = com.thoxy.teluma.util.Http.keptAcross(url, next, headers) ?: headers
            url = next
            r = http.send(method, url, headers, body)
        }
        return r to url
    }

    /** One API call; on 401 a password account signs in again once and the call is made again. */
    private fun call(method: String, path: String, body: Any? = null, again: Boolean = true, anonymous: Boolean = false): Any? =
        callAt(method, path, body, again, anonymous).first

    /** [call], with the address the answer came from (after redirects). */
    private fun callAt(method: String, path: String, body: Any? = null, again: Boolean = true, anonymous: Boolean = false): Pair<Any?, String> {
        val acc = account
        val (r, at) = send(method, server + path, headers(if (anonymous) "" else acc.token), body?.let { Json.write(it).toString() })
        if (r.code == 401) {
            if (again && acc.withPassword && acc.signedIn) { renew(acc.token); return callAt(method, path, body, false) }
            throw Failure(Failure.AUTH, 401)
        }
        if (r.code !in 200..299) throw Failure(Failure.HTTP, r.code)
        if (r.body.isBlank()) return null to at
        return try { Json.parse(r.body) to at } catch (_: IllegalArgumentException) { throw Failure(Failure.RESPONSE, r.code) }
    }

    @Synchronized private fun renew(stale: String) {
        val acc = account
        if (acc.token != stale) return // another call did it meanwhile
        val fresh = signIn(acc.userName, acc.password)
        account = fresh.copy(skip = acc.skip, transcode = acc.transcode, maxMbps = acc.maxMbps)
        onAccount?.invoke(account)
    }

    // ---- sign in

    /** The server's name and id (GET /System/Info/Public, no sign-in needed). */
    fun info(): Pair<String, String> = serverInfo().let { it.second to it.third }

    /**
     * [info] with the server's base address as it answered: the address asked, or where it was redirected to (a server
     * typed as http that a proxy sends to https): the one to keep.
     */
    fun serverInfo(): Triple<String, String, String> {
        val path = "/System/Info/Public"
        val (v, at) = callAt("GET", path, again = false, anonymous = true)
        val m = v.obj() ?: throw Failure(Failure.RESPONSE)
        if (m["Id"] == null && m["ServerName"] == null) throw Failure(Failure.RESPONSE)
        val base = at.substringBefore('?').takeIf { it.endsWith(path, true) }?.dropLast(path.length)?.trimEnd('/') ?: server
        return Triple(base, m.str("ServerName").ifEmpty { "Jellyfin" }, m.str("Id"))
    }

    /** Signs in with a user name and password; the account keeps this object's device id and server. */
    fun signIn(user: String, password: String): Account {
        val m = try { call("POST", "/Users/AuthenticateByName", mapOf("Username" to user, "Pw" to password), again = false, anonymous = true).obj() }
            catch (f: Failure) { throw if (f.status == 400 || f.status == 401 || f.status == 403) Failure(Failure.AUTH, f.status) else f }
            ?: throw Failure(Failure.RESPONSE)
        return accountOf(m, withPassword = true, password = password)
    }

    private fun accountOf(m: Map<String, Any?>, withPassword: Boolean, password: String): Account {
        val token = m.str("AccessToken")
        val u = m["User"].obj() ?: throw Failure(Failure.RESPONSE)
        if (token.isEmpty() || u.str("Id").isEmpty()) throw Failure(Failure.RESPONSE)
        return account.copy(userId = u.str("Id"), token = token, userName = u.str("Name"), withPassword = withPassword,
            password = if (withPassword) password else "", serverId = m.str("ServerId").ifEmpty { account.serverId })
    }

    class QuickCode(val code: String, val secret: String)

    /** Starts Quick Connect: the code to type in another Jellyfin app (signed in) and the secret to poll with. */
    fun quickStart(): QuickCode {
        val on = try { call("GET", "/QuickConnect/Enabled", again = false, anonymous = true) } catch (_: Failure) { true }
        if (on == false) throw Failure(Failure.QUICK_OFF)
        val m = try { call("POST", "/QuickConnect/Initiate", again = false, anonymous = true) } catch (f: Failure) {
            if (f.status == 401 || f.status == 403) throw Failure(Failure.QUICK_OFF, f.status)
            // older servers: GET
            if (f.status == 404 || f.status == 405) call("GET", "/QuickConnect/Initiate", again = false, anonymous = true) else throw f
        }.obj() ?: throw Failure(Failure.RESPONSE)
        val code = m.str("Code"); val secret = m.str("Secret")
        if (code.isEmpty() || secret.isEmpty()) throw Failure(Failure.RESPONSE)
        return QuickCode(code, secret)
    }

    /** The signed-in account once the code was accepted on the server, null while it waits. */
    fun quickPoll(secret: String): Account? {
        val m = call("GET", "/QuickConnect/Connect?secret=${enc(secret)}", again = false, anonymous = true).obj() ?: throw Failure(Failure.RESPONSE)
        if (m["Authenticated"] != true) return null
        val a = call("POST", "/Users/AuthenticateWithQuickConnect", mapOf("Secret" to secret), again = false, anonymous = true).obj() ?: throw Failure(Failure.RESPONSE)
        return accountOf(a, withPassword = false, password = "")
    }

    fun signOut() { runCatching { call("POST", "/Sessions/Logout", again = false) } }

    // ---- libraries and items

    class Library(val id: String, val name: String, val type: String) {
        val movies get() = type == MOVIES
        val live get() = type == LIVE
        /** movies, series or both (not music, photos, books...) */
        val titles get() = type == MOVIES || type == SHOWS || type.isEmpty() || type == MIXED
        /** what it holds, as the server names it (IncludeItemTypes); a library of mixed content holds both */
        val kinds: List<String> get() = when (type) { MOVIES -> listOf("Movie"); SHOWS -> listOf("Series"); else -> listOf("Movie", "Series") }
    }

    /** The movie, series and mixed libraries (no CollectionType) of the user, in the server's order. */
    fun libraries(): List<Library> = views().filter { it.titles }

    /** Everything the server's home shows the user: [libraries], and "Live TV" ([Library.live]) when it has it and the user may watch it. */
    fun views(): List<Library> {
        val l = call("GET", "/Users/${account.userId}/Views").obj()?.get("Items").list() ?: throw Failure(Failure.RESPONSE)
        return l.mapNotNull { it.obj() }.map { Library(it.str("Id"), it.str("Name"), it.str("CollectionType")) }
    }

    /** The collections (BoxSets) of the server the user sees, by name: (id, name). */
    fun collections(): List<Pair<String, String>> = parsePage(call("GET", "/Users/${account.userId}/Items?Recursive=true&IncludeItemTypes=BoxSet" +
        "&SortBy=SortName&SortOrder=Ascending&EnableImages=false&EnableUserData=false").obj() ?: throw Failure(Failure.RESPONSE)).items.map { it.id to it.name }

    /** The ids of the titles of a collection. */
    fun members(id: String): List<String> = parsePage(call("GET", "/Users/${account.userId}/Items?ParentId=${enc(id)}&IncludeItemTypes=Movie,Series" +
        "&EnableImages=false&EnableUserData=false").obj() ?: throw Failure(Failure.RESPONSE)).items.map { it.id }

    class Item(
        val id: String, val name: String, val type: String,
        val year: Int, val rating: Double, val runtimeMs: Long,
        val overview: String?, val genres: List<String>,
        /** (name, kind): Actor, Director... */
        val people: List<Pair<String, String>>,
        val trailer: String?,
        val primaryTag: String?, val backdropTag: String?,
        /** episodes: whose backdrop to show */
        val parentBackdropId: String?, val parentBackdropTag: String?,
        val seriesId: String?, val seriesName: String?, val seriesPrimaryTag: String?,
        val season: Int, val episode: Int,
        val played: Boolean, val positionMs: Long, val favorite: Boolean,
        /** last time the user played it, ms since the epoch, 0 = never */
        val lastPlayed: Long,
        val childCount: Int,
        /** ids at other sites (ProviderIds): IMDb "tt…", TMDB */
        val imdbId: String? = null, val tmdbId: String? = null,
        /** languages of the audio and subtitle tracks (MediaStreams), in the order of the file, each once */
        val audio: List<String> = emptyList(), val subs: List<String> = emptyList(),
        /** the files of the title, its versions; empty when they were not asked for */
        val sources: List<Source> = emptyList(),
    )

    /** One version of a title (a MediaSource): what the server calls it, and what its tracks say. */
    class Source(val id: String, val name: String, val width: Int, val height: Int, val range: String, val audio: List<String>)

    /** A channel of the server's live TV. */
    class LiveChannel(val id: String, val name: String, val number: String, val logoTag: String?)

    /** One programme of the server's guide; [ep] as [Xmltv.packEp] writes it. */
    class Airing(val channel: String, val start: Long, val stop: Long, val title: String, val desc: String?, val categories: List<String>, val ep: Int)

    class Page(val items: List<Item>, val total: Int)

    /** One page of the movies or series ([type] Movie / Series) under [parentId]. */
    fun items(parentId: String, type: String, start: Int, limit: Int): Page {
        val m = call("GET", "/Users/${account.userId}/Items?ParentId=${enc(parentId)}&Recursive=true&IncludeItemTypes=$type" +
            "&SortBy=SortName&SortOrder=Ascending&StartIndex=$start&Limit=$limit&EnableUserData=true&EnableImageTypes=Primary,Backdrop" +
            "&ImageTypeLimit=1&Fields=ProductionYear,CommunityRating,RunTimeTicks,Genres").obj() ?: throw Failure(Failure.RESPONSE)
        return parsePage(m)
    }

    /** Every movie or series of a library, [pageSize] at a time. */
    fun all(parentId: String, type: String, pageSize: Int = 300, each: (Item) -> Unit) {
        var start = 0
        while (true) {
            val p = items(parentId, type, start, pageSize)
            p.items.forEach(each)
            start += p.items.size
            if (p.items.isEmpty() || start >= p.total) break
        }
    }

    /** What the user has begun, movies and episodes, the latest first ("Continue watching" of the server). */
    fun resume(limit: Int = 50): List<Item> = parsePage(call("GET", "/Users/${account.userId}/Items/Resume?Limit=$limit&MediaTypes=Video&IncludeItemTypes=Movie,Episode" +
        "&EnableUserData=true&EnableImageTypes=Primary&ImageTypeLimit=1&Fields=RunTimeTicks").obj() ?: throw Failure(Failure.RESPONSE)).items

    /** The next episode of each series the user follows, the series watched last first. */
    fun nextUp(limit: Int = 50): List<Item> = parsePage(call("GET", "/Shows/NextUp?UserId=${account.userId}&Limit=$limit&EnableUserData=true" +
        "&EnableImages=false").obj() ?: throw Failure(Failure.RESPONSE)).items

    /** The movies or series ([type]) added last (a series by its latest episode), the newest first. */
    fun latest(type: String, limit: Int = 100): List<Item> = parsePage(call("GET", "/Users/${account.userId}/Items?Recursive=true&IncludeItemTypes=$type" +
        "&SortBy=${if (type == "Series") "DateLastContentAdded,DateCreated" else "DateCreated"},SortName&SortOrder=Descending&Limit=$limit&EnableImages=false&EnableUserData=false")
        .obj() ?: throw Failure(Failure.RESPONSE)).items

    /** The user's state of the items [ids], by a request for every hundred of them; those that are gone are left out. */
    fun states(ids: List<String>): List<Item> = ids.distinct().chunked(100).flatMap { part ->
        parsePage(call("GET", "/Users/${account.userId}/Items?Ids=${enc(part.joinToString(","))}&EnableUserData=true&EnableImageTypes=Primary&ImageTypeLimit=1&Fields=RunTimeTicks")
            .obj() ?: throw Failure(Failure.RESPONSE)).items
    }

    /** One item with its details (overview, genres, people, trailer) and the user's state. */
    fun item(id: String): Item {
        val m = call("GET", "/Users/${account.userId}/Items/${enc(id)}?Fields=Overview,Genres,People,RemoteTrailers,ProductionYear,CommunityRating,RunTimeTicks,ProviderIds,MediaStreams,MediaSources")
            .obj() ?: throw Failure(Failure.RESPONSE)
        return parseItem(m)
    }

    /** Every episode of a series, in order (season by season). */
    fun episodes(seriesId: String, pageSize: Int = 300): List<Item> {
        val out = ArrayList<Item>()
        while (true) {
            val m = call("GET", "/Shows/${enc(seriesId)}/Episodes?UserId=${account.userId}&StartIndex=${out.size}&Limit=$pageSize" +
                "&EnableUserData=true&Fields=Overview,RunTimeTicks,MediaStreams&EnableImageTypes=Primary&ImageTypeLimit=1").obj() ?: throw Failure(Failure.RESPONSE)
            val p = parsePage(m)
            out += p.items
            if (p.items.isEmpty() || out.size >= p.total) break
        }
        return out
    }

    /** Picture of an item, at most [maxW] pixels wide (the server scales it); null without one. */
    fun image(id: String?, type: String, tag: String?, maxW: Int): String? =
        if (id.isNullOrEmpty() || tag.isNullOrEmpty()) null else "$server/Items/$id/Images/$type?maxWidth=$maxW&quality=90&tag=$tag"

    fun poster(i: Item) = image(i.id, "Primary", i.primaryTag, POSTER_W)
    fun backdrop(i: Item) = image(i.id, "Backdrop", i.backdropTag, BACKDROP_W) ?: image(i.parentBackdropId, "Backdrop", i.parentBackdropTag, BACKDROP_W)

    // ---- playback

    /** What plays: its address and the ids the reports name. */
    class Stream(val url: String, val itemId: String, val mediaSourceId: String, val playSessionId: String, val transcoded: Boolean,
                 /** subtitle files beside the video, offered as tracks */ val subtitles: List<com.thoxy.teluma.player.SideSub> = emptyList(),
                 /** the server's VideoRangeType of the picture (SDR, HDR10, DOVIWithHDR10...), empty when not given */ val videoRange: String = "",
                 /** a live channel: the stream the server opened for it, to close with [closeLive] */ val live: String = "") {
        val method get() = if (transcoded) "Transcode" else "DirectPlay"
    }

    /**
     * The address to play [itemId] from [startMs]: the file itself when the server allows it (ExoPlayer, and mpv
     * behind it, read every common container and codec, so the profile accepts them all), else the server's HLS
     * transcoding (an ISO, a bitrate above the limit, or [Account.transcode]).
     */
    fun stream(itemId: String, startMs: Long = 0, videoCodecs: Set<String>? = null, caps: VideoCaps? = null,
               /** this film is asked converted, whatever the account says: the box could not play its file */ convert: Boolean = false,
               /** the version to play ([Source.id]); one that is gone gives the server's first */ source: String? = null): Stream {
        val tc = account.transcode || convert
        val body = playbackBody(account.userId, startMs, tc, bitrate(account.maxMbps), videoCodecs, caps) + (if (source == null) emptyMap() else mapOf("MediaSourceId" to source))
        val m = call("POST", "/Items/${enc(itemId)}/PlaybackInfo?UserId=${account.userId}", body).obj()
            ?: throw Failure(Failure.RESPONSE)
        val session = m.str("PlaySessionId")
        val all = m["MediaSources"].list().orEmpty().mapNotNull { it.obj() }
        if (all.isEmpty() && source != null) return stream(itemId, startMs, videoCodecs, caps, convert)
        val src = all.firstOrNull { it.str("Id") == source } ?: all.firstOrNull() ?: throw Failure(Failure.RESPONSE)
        val sid = src.str("Id").ifEmpty { itemId }
        val direct = !tc && (src["SupportsDirectPlay"] == true || src["SupportsDirectStream"] == true)
        val subs = externalSubtitles(src, server, itemId, sid, account.token)
        if (direct) return Stream(staticUrl(itemId, sid, session), itemId, sid, session, false, subs, videoRange(src))
        val t = src.str("TranscodingUrl")
        if (t.isEmpty()) throw Failure(Failure.RESPONSE)
        // a transcoded picture is the server's H.264, tone-mapped: SDR
        return Stream(fullLength(if (t.startsWith("http")) t else server + t), itemId, sid, session, true, subs, "SDR")
    }

    // ---- live TV

    /** The channels of the server, in its order. */
    fun channels(pageSize: Int = 500): List<LiveChannel> {
        val out = ArrayList<LiveChannel>()
        while (true) {
            val m = call("GET", "/LiveTv/Channels?UserId=${account.userId}&StartIndex=${out.size}&Limit=$pageSize&EnableUserData=false&AddCurrentProgram=false" +
                "&EnableImageTypes=Primary&ImageTypeLimit=1").obj() ?: throw Failure(Failure.RESPONSE)
            val l = m["Items"].list().orEmpty().mapNotNull { it.obj() }
            l.mapTo(out) { LiveChannel(it.str("Id"), it.str("Name"), it.str("ChannelNumber").ifEmpty { it.str("Number") }, it["ImageTags"].obj()?.str("Primary")?.ifEmpty { null }) }
            if (l.isEmpty() || out.size >= m.num("TotalRecordCount")) break
        }
        return out.filter { it.id.isNotEmpty() }
    }

    fun logo(c: LiveChannel) = image(c.id, "Primary", c.logoTag, POSTER_W)

    /** The programmes of [channels] (ids) on between [from] and [to], a few channels at a time: a guide of days is big. */
    fun guide(channels: List<String>, from: Long, to: Long, each: (Airing) -> Unit) {
        for (part in channels.chunked(GUIDE_CHANNELS)) {
            val m = call("GET", "/LiveTv/Programs?UserId=${account.userId}&ChannelIds=${enc(part.joinToString(","))}&MinEndDate=${enc(iso(from))}&MaxStartDate=${enc(iso(to))}" +
                "&SortBy=StartDate&EnableTotalRecordCount=false&EnableImages=false&EnableUserData=false&Fields=Overview,Genres").obj() ?: throw Failure(Failure.RESPONSE)
            for (o in m["Items"].list().orEmpty()) parseAiring(o.obj() ?: continue)?.let(each)
        }
    }

    /**
     * Opens channel [id] on the server (a tuner, or a stream of its own provider) and gives the address to play. The
     * server keeps it open until [closeLive]. An HLS source comes as the server's own HLS, remuxed: the address of its
     * provider is not for this device.
     */
    fun tune(id: String, videoCodecs: Set<String>? = null, caps: VideoCaps? = null): Stream {
        val body = liveBody(account.userId, account.transcode, bitrate(account.maxMbps), videoCodecs, caps)
        val m = call("POST", "/Items/${enc(id)}/PlaybackInfo?UserId=${account.userId}", body).obj() ?: throw Failure(Failure.RESPONSE)
        val session = m.str("PlaySessionId")
        var src = m["MediaSources"].list()?.firstOrNull().obj() ?: throw Failure(Failure.RESPONSE)
        // a server that did not open it by itself
        if (src.str("LiveStreamId").isEmpty() && src["RequiresOpening"] == true && src.str("OpenToken").isNotEmpty())
            src = call("POST", "/LiveStreams/Open", body + mapOf("OpenToken" to src.str("OpenToken"), "PlaySessionId" to session, "ItemId" to id)).obj()?.get("MediaSource").obj() ?: throw Failure(Failure.RESPONSE)
        val sid = src.str("Id").ifEmpty { id }; val live = src.str("LiveStreamId")
        val t = src.str("TranscodingUrl")
        if (!account.transcode && (src["SupportsDirectPlay"] == true || t.isEmpty() && src["SupportsDirectStream"] == true))
            return Stream(staticUrl(id, sid, session) + (if (live.isEmpty()) "" else "&LiveStreamId=" + enc(live)), id, sid, session, false, videoRange = videoRange(src), live = live)
        if (t.isEmpty()) { if (live.isNotEmpty()) runCatching { closeLive(live) }; throw Failure(Failure.RESPONSE) }
        return Stream(if (t.startsWith("http")) t else server + t, id, sid, session, true, videoRange = "SDR", live = live)
    }

    /** The server lets the tuner (or its provider's stream) go: once for each [tune], it counts who watches. */
    fun closeLive(live: String) { call("POST", "/LiveStreams/Close?liveStreamId=${enc(live)}") }

    /**
     * A transcoding job of the server ends with its playback: an engine change or a new address of the same film would
     * otherwise leave ffmpeg running there until the server times it out.
     */
    fun stopEncoding(s: Stream) {
        if (!s.transcoded) return
        call("DELETE", "/Videos/ActiveEncodings?DeviceId=${enc(account.deviceId)}&PlaySessionId=${enc(s.playSessionId)}")
    }

    /**
     * The file as it is, the token in the address (the players send no Jellyfin header). It is named ApiKey: every server
     * since 10.7 takes it, those of 12 no longer take "api_key" (nor the X-Emby-Authorization header).
     */
    fun staticUrl(itemId: String, sourceId: String, session: String): String =
        "$server/Videos/$itemId/stream?static=true&MediaSourceId=${enc(sourceId)}&PlaySessionId=${enc(session)}" +
            "&DeviceId=${enc(account.deviceId)}&ApiKey=${enc(account.token)}"

    fun started(s: Stream, posMs: Long) { call("POST", "/Sessions/Playing", report(s, posMs, false)) }
    fun progress(s: Stream, posMs: Long, paused: Boolean) { call("POST", "/Sessions/Playing/Progress", report(s, posMs, paused) + ("EventName" to "timeupdate")) }
    fun stopped(s: Stream, posMs: Long) { call("POST", "/Sessions/Playing/Stopped", report(s, posMs, false)) }

    /** A resume point the server missed (it was out of reach when the film was left): told as a playback that stops there. */
    fun setPosition(itemId: String, posMs: Long) {
        val s = Stream("", itemId, itemId, "teluma-" + itemId, false)
        started(s, posMs); stopped(s, posMs)
    }

    /**
     * What is on the seek bar of an item. Its chapters, and the pictures shown while seeking (Jellyfin 10.9 and later, "trickplay"): sheets of small pictures
     * taken every [intervalMs]. Null when the server made none.
     */
    fun seekBar(itemId: String, sourceId: String): Pair<Trickplay?, List<com.thoxy.teluma.player.Chapter>>? {
        val m = call("GET", "/Users/${account.userId}/Items/${enc(itemId)}?Fields=Trickplay,Chapters").obj() ?: return null
        return parseTrickplay(m, "$server/Videos/${enc(itemId)}/Trickplay", sourceId, "MediaSourceId=${enc(sourceId)}&ApiKey=${enc(account.token)}") to parseChapters(m)
    }

    /**
     * The segments of [itemId] to offer a "Skip" for (Teluma addition), from the first source of the server that has
     * some, [preferred] (the one that worked before on this server) first: Jellyfin's MediaSegments (10.10 and later,
     * fed by the Intro Skipper plugin among others), the plugin's own endpoints of its current and older releases,
     * then chapters named like an intro. Returns the source that answered (to remember) and its segments;
     * [SEG_NONE] and no segment when none has any. The token goes in the header, as for every call.
     */
    fun segments(itemId: String, preferred: Int = SEG_NONE): Pair<Int, List<MediaSegment>> {
        val order = (listOf(preferred) + SEG_SOURCES).filter { it != SEG_NONE }.distinct()
        for (src in order) {
            val l = try { segmentsFrom(src, itemId) } catch (f: Failure) { if (f.code == Failure.AUTH) throw f else null } ?: continue
            if (l.isNotEmpty()) return src to l
        }
        return SEG_NONE to emptyList()
    }

    private fun segmentsFrom(src: Int, id: String): List<MediaSegment>? {
        val e = enc(id)
        return when (src) {
            SEG_MEDIA -> parseMediaSegments(call("GET", "/MediaSegments/$e").obj())
            SEG_PLUGIN_TIMESTAMPS -> parsePluginSegments(call("GET", "/Episode/$e/Timestamps").obj())
            SEG_PLUGIN_SEGMENTS -> parsePluginSegments(call("GET", "/Episode/$e/IntroSkipperSegments").obj())
            SEG_PLUGIN_INTRO_V1 -> parseIntroTimestamps(call("GET", "/Episode/$e/IntroTimestamps/v1").obj())
            SEG_PLUGIN_INTRO -> parseIntroTimestamps(call("GET", "/Episode/$e/IntroTimestamps").obj())
            SEG_CHAPTERS -> introChapter(call("GET", "/Users/${account.userId}/Items/$e?Fields=Chapters").obj()?.get("Chapters").list())
                ?.let { (a, b) -> listOf(MediaSegment(MediaSegment.INTRO, a, b)) }
            else -> null
        }
    }

    fun setPlayed(id: String, on: Boolean) { call(if (on) "POST" else "DELETE", "/Users/${account.userId}/PlayedItems/${enc(id)}") }
    fun setFavourite(id: String, on: Boolean) { call(if (on) "POST" else "DELETE", "/Users/${account.userId}/FavoriteItems/${enc(id)}") }

    companion object {
        const val MOVIES = "movies"
        const val SHOWS = "tvshows"
        const val MIXED = "mixed"
        const val LIVE = "livetv"
        private const val GUIDE_CHANNELS = 20
        const val VERSION = "1.0"
        const val POSTER_W = 320
        const val BACKDROP_W = 1280
        /** Playlist.url of what plays: jf://<playlist id>/<item id>, its address asked when it starts */
        const val SCHEME = "jf://"
        const val DISCOVERY_PORT = 7359
        const val DISCOVERY_MESSAGE = "who is JellyfinServer?"
        private const val TICKS_PER_MS = 10_000L

        fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

        fun newDeviceId(rnd: SecureRandom = SecureRandom()): String =
            "teluma-" + ByteArray(8).also { rnd.nextBytes(it) }.joinToString("") { "%02x".format(it) }

        fun authorization(device: String, deviceId: String, token: String?): String =
            "MediaBrowser Client=\"Teluma\", Device=\"${device.replace("\"", "").replace(",", " ")}\", DeviceId=\"$deviceId\", Version=\"$VERSION\"" +
                (if (!token.isNullOrEmpty()) ", Token=\"$token\"" else "")

        fun url(pl: Long, itemId: String) = "$SCHEME$pl/$itemId"
        fun isUrl(u: String?) = u != null && u.startsWith(SCHEME)
        /** the address of a live channel */
        fun liveUrl(pl: Long, channelId: String) = url(pl, channelId) + LIVE_MARK
        fun isLive(u: String?) = isUrl(u) && u!!.endsWith(LIVE_MARK)
        private const val LIVE_MARK = "?live"
        /** (playlist id, item id) of a jf:// address */
        fun parseUrl(u: String?): Pair<Long, String>? {
            if (!isUrl(u)) return null
            val rest = u!!.substring(SCHEME.length).removeSuffix(LIVE_MARK)
            val pl = rest.substringBefore('/').toLongOrNull() ?: return null
            val id = rest.substringAfter('/', "").takeIf { it.isNotEmpty() && '/' !in it } ?: return null
            return pl to id
        }

        /** What the user typed, as addresses to try: as given, else with Jellyfin's port 8096 when none is given. */
        fun candidates(input: String): List<String> {
            var u = input.trim().trimEnd('/')
            if (u.isEmpty()) return emptyList()
            if ("://" !in u) u = "http://$u"
            val host = u.substringAfter("://").substringBefore('/')
            val hasPort = Regex(":\\d+$").containsMatchIn(host) && !host.endsWith("]")
            if (u.startsWith("https://", true) || "://" in input.trim()) return if (hasPort || u.startsWith("https://", true)) listOf(u) else listOf("$u:8096", u)
            // no scheme typed: http first (a server at home), https last (a server behind a proxy that only takes https)
            val https = "https://" + u.removePrefix("http://")
            return if (hasPort) listOf(u, https) else listOf("$u:8096", u, https)
        }

        /**
         * The external (sidecar) subtitles of a media source: MediaStreams of type Subtitle delivered "External", by
         * the address Jellyfin gives (DeliveryUrl), else its subtitle stream address. The token goes in the address
         * (the players send no Jellyfin header).
         */
        fun externalSubtitles(src: Map<String, Any?>, server: String, itemId: String, sourceId: String, token: String): List<com.thoxy.teluma.player.SideSub> =
            src["MediaStreams"].list().orEmpty().mapNotNull { it.obj() }.filter { s ->
                s.str("Type") == "Subtitle" && (s.str("DeliveryMethod") == "External" || s["IsExternal"] == true && s.str("DeliveryMethod").let { it.isEmpty() || it == "External" })
            }.mapNotNull { s ->
                val codec = s.str("Codec").lowercase().let { if (it == "subrip") "srt" else if (it == "webvtt") "vtt" else it }
                if (codec !in setOf("srt", "ass", "ssa", "vtt")) return@mapNotNull null
                val index = s.num("Index")
                var u = s.str("DeliveryUrl").ifEmpty { "/Videos/${enc(itemId)}/${enc(sourceId)}/Subtitles/$index/0/Stream.$codec" }
                if (!u.startsWith("http")) u = server + (if (u.startsWith("/")) u else "/$u")
                if (!u.contains("api_key=", true) && !u.contains("ApiKey=", true)) u += (if ('?' in u) "&" else "?") + "ApiKey=" + enc(token)
                com.thoxy.teluma.player.SideSub(u, s.str("Language").ifEmpty { null }, s.str("DisplayTitle").ifEmpty { s.str("Title").ifEmpty { null } }, codec)
            }

        /** where the picture of a moment is: the address of its sheet and its place on it, in pixels */
        class Tile(val url: String, val x: Int, val y: Int, val w: Int, val h: Int)

        class Trickplay(private val base: String, private val query: String, val width: Int, val height: Int, private val cols: Int, private val rows: Int,
                        val count: Int, val intervalMs: Long) {
            fun at(posMs: Long): Tile {
                val i = (posMs.coerceAtLeast(0) / intervalMs).coerceAtMost(count - 1L).toInt()
                val n = i % (cols * rows)
                return Tile("$base/$width/${i / (cols * rows)}.jpg?$query", n % cols * width, n / cols * height, width, height)
            }
        }

        /**
         * The Trickplay field of an item: {"<source id>": {"320": {Width, Height, TileWidth, TileHeight, ThumbnailCount,
         * Interval}}}. Of the sizes made, the smallest of at least 300 pixels, else the largest.
         */
        fun parseTrickplay(m: Map<String, Any?>, base: String, sourceId: String, query: String): Trickplay? {
            val all = m["Trickplay"].obj() ?: return null
            // ids are written with or without dashes from one release to another
            fun plain(s: String) = s.replace("-", "").lowercase()
            val of = (all.entries.firstOrNull { plain(it.key) == plain(sourceId) } ?: all.entries.singleOrNull())?.value.obj() ?: return null
            val sizes = of.values.mapNotNull { it.obj() }.map { Trickplay(base, query, it.num("Width").toInt(), it.num("Height").toInt(),
                it.num("TileWidth").toInt(), it.num("TileHeight").toInt(), it.num("ThumbnailCount").toInt(), it.num("Interval")) to (it.num("TileWidth") * it.num("TileHeight")) }
                .filter { (t, n) -> t.width > 0 && t.height > 0 && n > 0 && t.count > 0 && t.intervalMs > 0 }.map { it.first }.sortedBy { it.width }
            return sizes.firstOrNull { it.width >= 300 } ?: sizes.lastOrNull()
        }

        fun ticks(ms: Long) = ms * TICKS_PER_MS
        fun ms(ticks: Long) = ticks / TICKS_PER_MS

        /** [mbps] as the profile states a bitrate: no limit (as before) for 0. */
        fun bitrate(mbps: Int): Long = if (mbps <= 0) MAX_BITRATE else mbps * 1_000_000L

        /**
         * The transcoding address as a playlist of the whole film: the player seeks in it to the resume point, as it
         * does in a file played as it is (an address that starts at the resume point would shift every position).
         */
        fun fullLength(url: String): String {
            val q = url.indexOf('?')
            if (q < 0) return url
            val kept = url.substring(q + 1).split('&').filter { !it.startsWith("StartTimeTicks=", true) && it.isNotEmpty() }
            return url.substring(0, q) + if (kept.isEmpty()) "" else "?" + kept.joinToString("&")
        }

        /**
         * The video codecs this box plays as they are: the ones any box decodes (H.264, MPEG-2, MPEG-4, VC-1, VP8, in
         * software at worst) and, from [hardware] (the MIME types its hardware decoders take), HEVC, VP9 and AV1, whose
         * software decoding a TV box cannot keep up with. The server converts the others.
         */
        fun videoCodecs(hardware: Collection<String>): Set<String> {
            val out = linkedSetOf("h264", "mpeg2video", "mpeg4", "msmpeg4v3", "vc1", "vp8", "mjpeg")
            val mimes = hardware.map { it.lowercase() }.toSet()
            if ("video/hevc" in mimes) out += "hevc"
            if ("video/x-vnd.on2.vp9" in mimes) out += "vp9"
            if ("video/av01" in mimes) out += "av1"
            return out
        }

        /** The VideoRangeType of the first video stream of a media source ("" when the server does not give it). */
        fun videoRange(src: Map<String, Any?>): String =
            src["MediaStreams"].list().orEmpty().mapNotNull { it.obj() }.firstOrNull { it.str("Type") == "Video" }?.str("VideoRangeType").orEmpty()

        /**
         * What the box can show beyond SDR, from its hardware decoders and the display it is connected to: 10-bit HEVC,
         * AV1 and VP9 (profile 2), the Dolby Vision profiles its Dolby Vision decoders declare, and the HDR kinds the
         * display takes (Display.Mode.getSupportedHdrTypes).
         */
        class VideoCaps(
            val hevc: Boolean = false, val hevcMain10: Boolean = false,
            val av1: Boolean = false, val av1Main10: Boolean = false,
            val vp9: Boolean = false, val vp9Profile2: Boolean = false,
            /** profile numbers (5, 7, 8, 10...) a Dolby Vision decoder declares */
            val dvProfiles: Set<Int> = emptySet(),
            val displayDv: Boolean = false, val displayHdr10: Boolean = false, val displayHlg: Boolean = false,
        )

        /**
         * The picture kinds (Jellyfin 10.9+ VideoRangeType) the box shows for one codec: [tenBit] its decoder takes
         * 10-bit pictures; [dvBase] the Dolby Vision profile whose base layer is that codec (8 for HEVC, 10 for AV1).
         * A Dolby Vision file plays in Dolby Vision when a decoder declares its profile and the display takes it, else
         * its base layer plays as HDR10 / HLG / SDR (profile 5 has none: only with Dolby Vision). HDR10+ shows as HDR10
         * where the display has no HDR10+. The server converts (and tone-maps) the others.
         */
        fun videoRanges(c: VideoCaps, tenBit: Boolean, dvBase: Int = 0): List<String> {
            val hdr10 = tenBit && c.displayHdr10
            val hlg = tenBit && c.displayHlg
            fun dv(p: Int) = c.displayDv && p in c.dvProfiles
            val out = arrayListOf("SDR")
            if (hdr10) out += listOf("HDR10", "HDR10Plus")
            if (hlg) out += "HLG"
            if (dvBase == 0) return out
            val dvBl = dv(dvBase)
            // profile 5 (HEVC) / 10.0 (AV1): no base layer to fall back on
            if (dv(if (dvBase == 8) 5 else dvBase)) out += "DOVI"
            if (dvBl || hdr10) out += listOf("DOVIWithHDR10", "DOVIWithHDR10Plus")
            if (dvBl || hlg) out += "DOVIWithHLG"
            out += "DOVIWithSDR"
            // profile 7 (HEVC only): in Dolby Vision when a decoder declares it, else its HDR10 base layer
            if (dvBase == 8 && (dv(7) || hdr10)) out += listOf("DOVIWithEL", "DOVIWithELHDR10Plus")
            return out
        }

        /**
         * Conditions of the profile on what the box decodes and shows: HEVC main / main 10, AV1, VP9 and their picture
         * kinds ([videoRanges]). A condition the server cannot check (older servers, unknown range) does not refuse the
         * file (IsRequired false).
         */
        fun codecProfiles(c: VideoCaps): List<Map<String, Any?>> {
            fun cond(prop: String, value: String) = linkedMapOf("Condition" to "EqualsAny", "Property" to prop, "Value" to value, "IsRequired" to false)
            val out = ArrayList<Map<String, Any?>>()
            if (c.hevc) out += linkedMapOf("Type" to "Video", "Codec" to "hevc", "Conditions" to listOf(
                cond("VideoProfile", if (c.hevcMain10) "main|main 10" else "main"),
                cond("VideoRangeType", videoRanges(c, c.hevcMain10, 8).joinToString("|"))))
            if (c.av1) out += linkedMapOf("Type" to "Video", "Codec" to "av1", "Conditions" to listOf(
                cond("VideoRangeType", videoRanges(c, c.av1Main10, 10).joinToString("|"))))
            if (c.vp9) out += linkedMapOf("Type" to "Video", "Codec" to "vp9", "Conditions" to listOf(
                cond("VideoRangeType", videoRanges(c, c.vp9Profile2).joinToString("|"))))
            return out
        }

        /**
         * The profile sent with PlaybackInfo: every container plays as it is, and every codec, or only [videoCodecs]
         * when the box's decoders are known; HLS (H.264 / AAC) when the server must transcode; [maxBitrate] the most
         * the server may send (above it, it converts). [caps]: what the box shows beyond SDR ([codecProfiles]); null
         * when unknown (no condition).
         */
        fun playbackBody(userId: String, startMs: Long, transcode: Boolean, maxBitrate: Long = MAX_BITRATE, videoCodecs: Set<String>? = null,
                         caps: VideoCaps? = null): Map<String, Any?> = linkedMapOf(
            "UserId" to userId,
            "StartTimeTicks" to ticks(startMs),
            "AutoOpenLiveStream" to false,
            "EnableDirectPlay" to !transcode,
            "EnableDirectStream" to !transcode,
            "EnableTranscoding" to true,
            "AllowVideoStreamCopy" to true,
            "AllowAudioStreamCopy" to true,
            // subtitles are the player's (embedded tracks), never burnt into a transcoded picture unless asked
            "SubtitleStreamIndex" to -1,
            "MaxStreamingBitrate" to maxBitrate,
            "DeviceProfile" to linkedMapOf(
                "Name" to "Teluma",
                "MaxStreamingBitrate" to maxBitrate,
                "MaxStaticBitrate" to maxBitrate,
                "DirectPlayProfiles" to listOf(if (videoCodecs == null) mapOf("Type" to "Video") else mapOf("Type" to "Video", "VideoCodec" to videoCodecs.joinToString(",")),
                    mapOf("Type" to "Audio")),
                "TranscodingProfiles" to listOf(linkedMapOf("Container" to "ts", "Type" to "Video", "VideoCodec" to "h264", "AudioCodec" to "aac,ac3,eac3,mp3",
                    "Protocol" to "hls", "Context" to "Streaming", "MaxAudioChannels" to "6", "MinSegments" to 1, "BreakOnNonKeyFrames" to true)),
                "CodecProfiles" to (caps?.let { codecProfiles(it) } ?: emptyList()),
                "SubtitleProfiles" to listOf("srt", "subrip", "ass", "ssa", "vtt", "webvtt", "pgssub", "dvdsub", "dvbsub").map { mapOf("Format" to it, "Method" to "Embed") } +
                    listOf(mapOf("Format" to "vtt", "Method" to "Hls")) +
                    // subtitle files beside the video: given as their own addresses, loaded with the stream
                    listOf("srt", "subrip", "ass", "ssa", "vtt").map { mapOf("Format" to it, "Method" to "External") },
            ),
        )
        private const val MAX_BITRATE = 200_000_000L

        /** [playbackBody] for a channel: the server opens it; played as it is unless its source is a playlist (HLS). */
        fun liveBody(userId: String, transcode: Boolean, maxBitrate: Long, videoCodecs: Set<String>?, caps: VideoCaps?): Map<String, Any?> {
            val b = playbackBody(userId, 0, transcode, maxBitrate, videoCodecs, caps)
            @Suppress("UNCHECKED_CAST") val profile = b["DeviceProfile"] as Map<String, Any?>
            val direct = linkedMapOf<String, Any?>("Type" to "Video", "Container" to "ts,mpegts,mkv,mp4").also { m -> videoCodecs?.let { m["VideoCodec"] = it.joinToString(",") } }
            return b + mapOf("AutoOpenLiveStream" to true, "DeviceProfile" to profile + ("DirectPlayProfiles" to listOf(direct, mapOf("Type" to "Audio"))))
        }

        fun parseAiring(m: Map<String, Any?>): Airing? {
            val a = date(m.str("StartDate")); val b = date(m.str("EndDate"))
            if (a <= 0 || b <= a || m.str("ChannelId").isEmpty()) return null
            val sub = m.str("EpisodeTitle")
            val cats = m["Genres"].list().orEmpty().mapNotNull { it as? String } + (if (m["IsSports"] == true) listOf("Sports") else emptyList())
            return Airing(m.str("ChannelId"), a, b, m.str("Name").trim(), listOf(sub, m.str("Overview").trim()).filter { it.isNotEmpty() }.joinToString("\n").ifEmpty { null },
                cats, Xmltv.packEp(m.num("ParentIndexNumber").toInt(), m.num("IndexNumber").toInt()))
        }

        fun report(s: Stream, posMs: Long, paused: Boolean): Map<String, Any?> = linkedMapOf(
            "ItemId" to s.itemId, "MediaSourceId" to s.mediaSourceId, "PlaySessionId" to s.playSessionId,
            "PositionTicks" to ticks(posMs.coerceAtLeast(0)), "IsPaused" to paused, "CanSeek" to true, "PlayMethod" to s.method,
        )

        fun parsePage(m: Map<String, Any?>): Page {
            val items = m["Items"].list()?.mapNotNull { it.obj()?.let(::parseItem) } ?: emptyList()
            return Page(items, (m["TotalRecordCount"] as? Long)?.toInt() ?: items.size)
        }

        fun parseItem(m: Map<String, Any?>): Item {
            val ud = m["UserData"].obj()
            return Item(
                id = m.str("Id"), name = m.str("Name"), type = m.str("Type"),
                year = m.num("ProductionYear").toInt(), rating = (m["CommunityRating"] as? Number)?.toDouble() ?: 0.0,
                runtimeMs = ms(m.num("RunTimeTicks")),
                overview = m.str("Overview").ifEmpty { null },
                genres = m["Genres"].list()?.mapNotNull { it as? String } ?: emptyList(),
                people = m["People"].list()?.mapNotNull { it.obj() }?.map { it.str("Name") to it.str("Type") }?.filter { it.first.isNotEmpty() } ?: emptyList(),
                trailer = m["RemoteTrailers"].list()?.firstOrNull().obj()?.str("Url")?.ifEmpty { null },
                primaryTag = m["ImageTags"].obj()?.str("Primary")?.ifEmpty { null },
                backdropTag = (m["BackdropImageTags"].list()?.firstOrNull() as? String)?.ifEmpty { null },
                parentBackdropId = m.str("ParentBackdropItemId").ifEmpty { null },
                parentBackdropTag = (m["ParentBackdropImageTags"].list()?.firstOrNull() as? String)?.ifEmpty { null },
                seriesId = m.str("SeriesId").ifEmpty { null }, seriesName = m.str("SeriesName").ifEmpty { null },
                seriesPrimaryTag = m.str("SeriesPrimaryImageTag").ifEmpty { null },
                season = m.num("ParentIndexNumber").toInt(), episode = m.num("IndexNumber").toInt(),
                played = ud?.get("Played") == true, positionMs = ms(ud?.num("PlaybackPositionTicks") ?: 0), favorite = ud?.get("IsFavorite") == true,
                lastPlayed = date(ud?.str("LastPlayedDate").orEmpty()),
                childCount = m.num("ChildCount").toInt(),
                imdbId = m["ProviderIds"].obj()?.str("Imdb")?.takeIf { it.startsWith("tt") },
                tmdbId = m["ProviderIds"].obj()?.str("Tmdb")?.ifEmpty { null },
                audio = languages(m["MediaStreams"].list(), "Audio"), subs = languages(m["MediaStreams"].list(), "Subtitle"),
                sources = m["MediaSources"].list().orEmpty().mapNotNull { it.obj() }.filter { it.str("Id").isNotEmpty() }.map(::parseSource),
            )
        }

        private fun parseSource(m: Map<String, Any?>): Source {
            val v = m["MediaStreams"].list().orEmpty().mapNotNull { it.obj() }.firstOrNull { it.str("Type") == "Video" }
            return Source(m.str("Id"), m.str("Name"), v?.num("Width")?.toInt() ?: 0, v?.num("Height")?.toInt() ?: 0, videoRange(m), languages(m["MediaStreams"].list(), "Audio"))
        }

        /**
         * What tells the versions of a title apart: the size of the picture, HDR, the languages, whatever is not the same
         * for all; else, or when two are still alike, the server's name of each without the [title] they all start with.
         */
        fun versionLabels(title: String, l: List<Source>): List<String> {
            fun size(s: Source) = when {
                s.width <= 0 && s.height <= 0 -> null
                s.width >= 3000 || s.height >= 1700 -> "4K"
                s.width >= 1800 || s.height >= 1000 -> "1080p"
                s.width >= 1200 || s.height >= 700 -> "720p"
                else -> "SD"
            }
            fun range(s: Source) = when { s.range.startsWith("DOVI") -> "Dolby Vision"; s.range.isEmpty() || s.range == "SDR" -> null; s.range == "HLG" -> "HLG"; else -> "HDR" }
            fun own(s: Source) = s.name.trim().let { n -> if (n.startsWith(title, true)) n.substring(title.length).trim(' ', '-', '_', '.', '[', ']', '(', ')').ifEmpty { n } else n }
            val parts = l.map { s -> listOf(size(s), range(s), s.audio.joinToString(", ").ifEmpty { null }) }
            val telling = (0..2).filter { i -> parts.map { it[i] }.distinct().size > 1 }
            val base = parts.map { p -> telling.mapNotNull { p[it] }.joinToString("  ·  ") }
            val count = base.groupingBy { it }.eachCount()
            val named = l.mapIndexed { i, s -> if (base[i].isNotEmpty() && count[base[i]] == 1) base[i] else listOf(base[i], own(s)).filter { it.isNotEmpty() }.joinToString("  ·  ") }
            val again = named.groupingBy { it }.eachCount()
            return named.mapIndexed { i, t -> if (t.isNotEmpty() && again[t] == 1) t else (t + "  (" + (named.take(i).count { it == t } + 1) + ")").trim() }
        }

        /** ISO 639-2/B codes Java does not name ("fre"), to their 639-2/T twin ("fra") */
        private val BIBLIO = mapOf("fre" to "fra", "ger" to "deu", "chi" to "zho", "dut" to "nld", "cze" to "ces", "gre" to "ell", "per" to "fas",
            "rum" to "ron", "slo" to "slk", "alb" to "sqi", "arm" to "hye", "baq" to "eus", "bur" to "mya", "geo" to "kat", "ice" to "isl",
            "mac" to "mkd", "mao" to "mri", "may" to "msa", "tib" to "bod", "wel" to "cym")

        /** 3-letter language codes to the 2-letter ones the system names everywhere ("fra" -> "fr") */
        private val ISO2: Map<String, String> by lazy {
            java.util.Locale.getISOLanguages().associateBy { runCatching { java.util.Locale.forLanguageTag(it).isO3Language }.getOrDefault(it) }
        }

        /**
         * The languages of the [type] tracks ("Audio", "Subtitle") of an item's MediaStreams, named in the device's
         * language ("Français", "English"); a track without a known language gives its title, else nothing.
         */
        fun languages(streams: List<Any?>?, type: String): List<String> {
            val out = LinkedHashSet<String>()
            for (s in streams ?: return emptyList()) {
                val m = s.obj() ?: continue
                if (m.str("Type") != type) continue
                val code = m.str("Language").lowercase().trim()
                val name = if (code.isEmpty() || code == "und" || code == "unk" || code == "mis" || code == "zxx") m.str("Title").trim()
                    else java.util.Locale.forLanguageTag((BIBLIO[code] ?: code).let { ISO2[it] ?: it }).getDisplayLanguage(java.util.Locale.getDefault()).ifEmpty { code }
                        .replaceFirstChar { it.titlecase(java.util.Locale.getDefault()) }
                if (name.isNotEmpty()) out += name
            }
            return out.toList()
        }

        /** where the segments come from: none, MediaSegments, the Intro Skipper plugin (several releases), chapters */
        const val SEG_NONE = 0
        const val SEG_MEDIA = 1
        const val SEG_PLUGIN_TIMESTAMPS = 2
        const val SEG_PLUGIN_SEGMENTS = 3
        const val SEG_PLUGIN_INTRO_V1 = 4
        const val SEG_PLUGIN_INTRO = 5
        const val SEG_CHAPTERS = 6
        /** the order they are tried in */
        val SEG_SOURCES = listOf(SEG_MEDIA, SEG_PLUGIN_TIMESTAMPS, SEG_PLUGIN_SEGMENTS, SEG_PLUGIN_INTRO_V1, SEG_PLUGIN_INTRO, SEG_CHAPTERS)

        /** A /MediaSegments answer: {"Items": [{"Type": "Intro", "StartTicks", "EndTicks"}...]}. */
        fun parseMediaSegments(m: Map<String, Any?>?): List<MediaSegment> =
            m?.get("Items").list().orEmpty().mapNotNull { it.obj() }.mapNotNull { s ->
                val t = MediaSegment.typeOf(s.str("Type")) ?: return@mapNotNull null
                MediaSegment(t, ms(s.num("StartTicks")), ms(s.num("EndTicks"))).takeIf { it.endMs > it.startMs }
            }.sortedBy { it.startMs }

        /** seconds as the plugin writes them (12.5) to ms */
        private fun secs(v: Any?): Long? = (v as? Number)?.let { (it.toDouble() * 1000).toLong() } ?: (v as? String)?.toDoubleOrNull()?.let { (it * 1000).toLong() }

        /** One plugin timestamp object: Start / End or IntroStart / IntroEnd in seconds, Valid false = nothing found. */
        private fun pluginSegment(type: Int, o: Map<String, Any?>?): MediaSegment? {
            o ?: return null
            if (o["Valid"] == false) return null
            val a = secs(o["Start"] ?: o["IntroStart"]) ?: return null
            val b = secs(o["End"] ?: o["IntroEnd"]) ?: return null
            return MediaSegment(type, a, b).takeIf { b > a }
        }

        /** Intro Skipper's /Episode/{id}/Timestamps and /IntroSkipperSegments: {"Introduction": {...}, "Credits": {...}, ...}. */
        fun parsePluginSegments(m: Map<String, Any?>?): List<MediaSegment> =
            m.orEmpty().mapNotNull { (k, v) -> MediaSegment.typeOf(k)?.let { pluginSegment(it, v.obj()) } }.sortedBy { it.startMs }

        /** The plugin's older /Episode/{id}/IntroTimestamps(/v1): one object, the intro. */
        fun parseIntroTimestamps(m: Map<String, Any?>?): List<MediaSegment> = listOfNotNull(pluginSegment(MediaSegment.INTRO, m))

        /** chapter names that mean the intro (not "Intro End", the marker some tools add after it) */
        private val INTRO_CHAPTER = Regex("^(intro|introduction|opening|opening credits|op|générique|generique)( \\d+)?$", RegexOption.IGNORE_CASE)

        fun parseChapters(m: Map<String, Any?>?): List<com.thoxy.teluma.player.Chapter> =
            com.thoxy.teluma.player.Chapters.tidy(m?.get("Chapters").list().orEmpty().mapNotNull { it.obj() }.map { com.thoxy.teluma.player.Chapter(ms(it.num("StartPositionTicks")), it.str("Name")) })

        /** The intro from the chapters of an item: the chapter named like one, up to the start of the next chapter. */
        fun introChapter(chapters: List<Any?>?): Pair<Long, Long>? {
            val l = chapters.orEmpty().mapNotNull { it.obj() }.map { it.str("Name").trim() to ms(it.num("StartPositionTicks")) }.sortedBy { it.second }
            for ((i, c) in l.withIndex()) {
                if (!INTRO_CHAPTER.matches(c.first)) continue
                val end = l.getOrNull(i + 1)?.second ?: return null
                if (end > c.second) return c.second to end
            }
            return null
        }

        /** "2026-12-02T21:55:04.8726925Z" -> ms since the epoch (0 when absent or unreadable). By hand: a guide has tens of thousands. */
        fun date(s: String): Long {
            fun n(a: Int, b: Int): Int { var v = 0; for (i in a until b) { val d = s[i] - '0'; if (d !in 0..9) return -1; v = v * 10 + d }; return v }
            if (s.length < 19 || s[4] != '-' || s[7] != '-' || s[10] != 'T' || s[13] != ':' || s[16] != ':') return 0
            val y0 = n(0, 4); val mo = n(5, 7); val d = n(8, 10); val h = n(11, 13); val mi = n(14, 16); val sec = n(17, 19)
            if (y0 < 0 || mo !in 1..12 || d !in 1..31 || h < 0 || mi < 0 || sec < 0) return 0
            // the days since 1970 of a date, years counted from March
            val y = if (mo <= 2) y0 - 1 else y0
            val era = y / 400; val yoe = y - era * 400
            val doy = (153 * (mo + (if (mo > 2) -3 else 9)) + 2) / 5 + d - 1
            val days = era * 146_097L + (yoe * 365 + yoe / 4 - yoe / 100 + doy) - 719_468
            var ms = ((days * 24 + h) * 60 + mi) * 60_000 + sec * 1000L
            var i = 19
            if (i < s.length && s[i] == '.') { var unit = 100; i++; while (i < s.length && s[i].isDigit()) { ms += (s[i] - '0') * unit; unit /= 10; i++ } }
            // "+01:00": what is not UTC
            if (i + 6 <= s.length && (s[i] == '+' || s[i] == '-')) { val zh = n(i + 1, i + 3); val zm = n(i + 4, i + 6); if (zh >= 0 && zm >= 0) ms -= (zh * 60 + zm) * 60_000L * (if (s[i] == '-') -1 else 1) }
            return ms
        }

        /** The same moment as the server reads it in a request, to the second. */
        fun iso(ms: Long): String = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.format(ms)

        // ---- discovery

        /** A server that answered the discovery; [fallback]: the address the answer came from (a server in a container advertises its own). */
        class Found(val id: String, val name: String, val address: String, val fallback: String?)

        /** The discovery answer {"Address", "Id", "Name"} sent from [from]; null when it is something else. */
        fun parseDiscovery(text: String, from: String): Found? {
            val m = (try { Json.parse(text) } catch (_: Exception) { null }).obj() ?: return null
            val addr0 = m.str("Address").trimEnd('/')
            if (addr0.isEmpty() && m.str("Id").isEmpty()) return null
            val addr = addr0.ifEmpty { "http://$from:8096" }
            val port = Regex(":(\\d+)$").find(addr.substringAfter("://").substringBefore('/'))?.groupValues?.get(1) ?: "8096"
            val scheme = addr.substringBefore("://", "http")
            val host = if (':' in from && !from.startsWith("[")) "[$from]" else from
            val alt = "$scheme://$host:$port".takeIf { it != addr }
            return Found(m.str("Id").ifEmpty { addr }, m.str("Name").ifEmpty { "Jellyfin" }, addr, alt)
        }

        /**
         * Jellyfin servers of the local network: "who is JellyfinServer?" broadcast on UDP 7359, each new server given
         * to [each] as it answers. Blocks [timeoutMs]; off the UI thread.
         */
        fun discover(timeoutMs: Int = 2500, port: Int = DISCOVERY_PORT, extra: List<String> = emptyList(), each: (Found) -> Unit) {
            val seen = HashSet<String>()
            DatagramSocket().use { sock ->
                sock.broadcast = true
                sock.soTimeout = 300
                val msg = DISCOVERY_MESSAGE.toByteArray()
                val targets = LinkedHashSet<String>(listOf("255.255.255.255") + extra)
                runCatching {
                    NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
                        .flatMap { it.interfaceAddresses }.mapNotNull { it.broadcast?.hostAddress }.forEach { targets += it }
                }
                for (t in targets) runCatching { sock.send(DatagramPacket(msg, msg.size, InetAddress.getByName(t), port)) }
                val end = System.currentTimeMillis() + timeoutMs
                val buf = ByteArray(4096)
                while (System.currentTimeMillis() < end) {
                    val pk = DatagramPacket(buf, buf.size)
                    try { sock.receive(pk) } catch (_: SocketTimeoutException) { continue }
                    val f = parseDiscovery(String(pk.data, 0, pk.length, Charsets.UTF_8), pk.address.hostAddress ?: continue) ?: continue
                    if (seen.add(f.id)) each(f)
                }
            }
        }

        private fun Map<String, Any?>.str(k: String): String = Json.text(this[k])?.takeIf { it != "null" }.orEmpty()
        private fun Map<String, Any?>.num(k: String): Long = when (val v = this[k]) { is Long -> v; is Double -> v.toLong(); is String -> v.toLongOrNull() ?: 0; else -> 0 }
    }
}
