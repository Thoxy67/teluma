package com.thoxy.teluma.data

import com.thoxy.teluma.util.Http
import java.io.IOException
import java.io.InputStreamReader
import java.io.Reader
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Stalker / Ministra middleware (the portal of MAG set-top boxes): handshake for a token, profile, then
 * `type=…&action=…` requests answered as {"js": …}. Stream addresses are asked when playback starts (create_link).
 * No Android class in here: the protocol is tested on the JVM with a fake [Transport].
 */
class Stalker(portal: String, mac: String, private val opt: Options = Options(), private val http: Transport = Net,
              private val timezone: String = TimeZone.getDefault().id) {

    /** Optional identity of the box; what is left blank is derived from the MAC like a real MAG would report it. */
    class Options(val login: String = "", val password: String = "", val deviceId: String = "", val deviceId2: String = "", val serial: String = "") {
        fun pack(): String = listOf("login" to login, "password" to password, "did" to deviceId, "did2" to deviceId2, "sn" to serial)
            .filter { it.second.isNotBlank() }.joinToString("&") { "${it.first}=${enc(it.second.trim())}" }

        companion object {
            fun unpack(s: String): Options {
                val q = query(s)
                return Options(q["login"] ?: "", q["password"] ?: "", q["did"] ?: "", q["did2"] ?: "", q["sn"] ?: "")
            }
        }
    }

    fun interface Transport {
        /** GET; an HTTP error is an IOException whose message is "HTTP <code>". */
        fun get(url: String, headers: Map<String, String>): Reader

        /** Whether the transport already tries a request again after a timeout (an update's requests): no second retry on top. */
        fun retries(): Boolean = false
    }

    private object Net : Transport {
        // the answers that hold every channel or the whole guide take a big portal a while to put together
        override fun get(url: String, headers: Map<String, String>): Reader = InputStreamReader(Http.stream(url, headers,
            readTimeout = if ("action=get_all_channels" in url || "action=get_epg_info" in url) 120_000 else 60_000), Charsets.UTF_8)
        override fun retries() = Http.retrying()
    }

    class Failure(val code: Int, val detail: String? = null) : IOException(detail ?: "Stalker portal error $code") {
        companion object {
            /** login needed or refused */
            const val AUTH = 1
            /** the portal knows the box and refuses it (blocked, expired, not registered) */
            const val BLOCKED = 2
            /** not a Stalker portal, or it answered something else */
            const val RESPONSE = 3
            /** no stream address for this channel / film */
            const val LINK = 4
        }
    }

    private class Expired : IOException("token expired")

    val mac: String = normalizeMac(mac)
    private val candidates = endpoints(portal)
    private val referer = referer(portal)
    @Volatile private var endpoint: String? = null
    @Volatile private var token: String? = null
    /** requests sent, for the tests and the sync budget */
    @Volatile var requests = 0; private set

    private val serial = opt.serial.ifBlank { md5(this.mac).uppercase().take(13) }
    private val deviceId = opt.deviceId.ifBlank { sha256(this.mac).uppercase() }
    private val deviceId2 = opt.deviceId2.ifBlank { deviceId }
    private val signature = sha256(serial + this.mac).uppercase()

    // ---- session

    private fun headers(auth: Boolean): Map<String, String> = LinkedHashMap<String, String>().apply {
        put("User-Agent", MAG_UA)
        put("X-User-Agent", "Model: MAG250; Link: WiFi")
        put("Referer", referer)
        put("Accept", "*/*")
        put("Cookie", "mac=${enc(mac)}; stb_lang=en; timezone=${enc(timezone)}")
        if (auth) token?.let { put("Authorization", "Bearer $it") }
    }

    private fun api(ep: String, type: String, action: String, params: String) = "$ep?type=$type&action=$action$params&JsHttpRequest=1-xml"

    /** The "js" value of an answer. Anything that is not {"js": …} means the token is no longer accepted. */
    private fun fetch(url: String, auth: Boolean, stream: ((List<String>, Any?) -> Boolean)? = null): Any? {
        var attempt = 0
        while (true) {
            requests++
            // items already handed to [stream]: an answer cut after them is a broken transfer, not a refused token
            // (sent again, it would hand the same items a second time)
            var given = false
            val each = stream?.let { f -> { p: List<String>, v: Any? -> f(p, v).also { if (it) given = true } } }
            val root = try { http.get(url, headers(auth)).use { Json.parse(it, each) } }
            catch (e: IllegalArgumentException) { if (given) throw IOException("answer cut short", e) else throw Expired() }
            // slow portal: once more, unless the transport already did (retries at two layers multiply the wait) or the
            // server could not even be reached
            catch (e: java.net.SocketTimeoutException) { if (attempt++ == 0 && !given && !http.retries() && !unreachable(e)) continue else throw e }
            catch (e: IOException) { if (e.message == "HTTP 401" || e.message == "HTTP 403") throw Expired() else throw e }
            val o = root.obj()
            if (o == null || !o.containsKey("js")) throw Expired()
            return o["js"]
        }
    }

    /** Opens the session when there is none, or a new one when [stale] is the token that was just refused. */
    @Synchronized private fun session(stale: String? = null) {
        if (token != null && token != stale) return
        token = null
        // a profile refused (blocked box, sign-in needed, timeout): the half-open session is not kept for the next call
        try { handshake(); profile() } catch (e: Throwable) { token = null; profile = emptyMap(); throw e }
    }

    private fun handshake() {
        var last: IOException? = null
        for (ep in endpoint?.let { listOf(it) } ?: candidates) {
            try {
                val t = fetch(api(ep, "stb", "handshake", "&token=&prehash=0"), false).obj()?.s("token")
                if (t == null) { last = Failure(Failure.RESPONSE); continue }
                endpoint = ep; token = t
                return
            } catch (_: Expired) { last = Failure(Failure.RESPONSE) } catch (e: IOException) {
                // the other paths are on the same server: one that cannot be reached is not tried three more times
                if (unreachable(e)) throw e
                last = e
            }
        }
        throw last ?: Failure(Failure.RESPONSE)
    }

    private fun getProfile(): Map<String, Any?> {
        val metrics = Json.write(mapOf("mac" to mac, "sn" to serial, "model" to "MAG250", "type" to "STB", "uid" to "", "random" to "")).toString()
        val q = "&hd=1&ver=${enc(VERSION)}&num_banks=2&sn=${enc(serial)}&stb_type=MAG250&client_type=STB&image_version=218&video_out=hdmi" +
            "&device_id=${enc(deviceId)}&device_id2=${enc(deviceId2)}&signature=${enc(signature)}&auth_second_step=1&hw_version=1.7-BD-00" +
            "&not_valid_token=0&metrics=${enc(metrics)}&hw_version_2=${sha1(mac)}&timestamp=${System.currentTimeMillis() / 1000}&api_signature=262&prehash=0"
        val p = try { fetch(api(endpoint!!, "stb", "get_profile", q), true).obj() } catch (_: Expired) { null }
        // a portal that does not know the MAC answers with an empty profile
        if (p == null || p.isEmpty()) throw Failure(Failure.BLOCKED)
        p.s("token")?.let { token = it }
        return p
    }

    @Volatile private var profile: Map<String, Any?> = emptyMap()

    private fun profile() {
        var p = getProfile()
        if (p.s("status") == "2") {
            // the portal wants the subscriber's login on top of the MAC
            if (opt.login.isBlank()) throw Failure(Failure.AUTH, p.s("msg"))
            val ok = try {
                fetch(api(endpoint!!, "stb", "do_auth", "&login=${enc(opt.login)}&password=${enc(opt.password)}&device_id=${enc(deviceId)}&device_id2=${enc(deviceId2)}"), true)
            } catch (_: Expired) { null }
            if (ok != true && Json.text(ok) != "1") throw Failure(Failure.AUTH)
            p = getProfile()
            if (p.s("status") == "2") throw Failure(Failure.AUTH, p.s("msg"))
        }
        if (p.flag("blocked") || (p.s("status") ?: "0") != "0") throw Failure(Failure.BLOCKED, p.s("block_msg", "msg"))
        profile = p
    }

    /** One request with the session; a refused token is renewed once and the request sent again. */
    fun call(type: String, action: String, params: String = "", stream: ((List<String>, Any?) -> Boolean)? = null): Any? {
        session()
        val used = token
        return try { fetch(api(endpoint!!, type, action, params), true, stream) } catch (_: Expired) {
            session(stale = used)
            try { fetch(api(endpoint!!, type, action, params), true, stream) } catch (_: Expired) { throw Failure(Failure.RESPONSE) }
        }
    }

    /** Opens the session and reads the account: "⏱ 2027-03-01" when the portal tells an end date, else what it tells. */
    fun login(): String {
        session()
        val main = try { call("account_info", "get_main_info").obj() } catch (_: IOException) { null }
        val texts = listOfNotNull(main?.s("end_date"), main?.s("tariff_expired_date"), profile.s("expire_billing_date"), profile.s("tariff_expired_date"), main?.s("phone"))
        val exp = texts.firstNotNullOfOrNull { day(it) }
        val who = main?.s("fio") ?: profile.s("fname", "name", "login")
        return listOfNotNull(who?.takeIf { it != "0" }, exp?.let { "⏱ $it" }, main?.s("tariff_plan")).joinToString(" · ")
    }

    // ---- lists

    /**
     * Pages of a list ({total_items, max_page_items, data: […]}) until all items came, the portal has no more,
     * [maxPages] were read or [more] says stop. Returns the number of pages read.
     */
    fun paged(type: String, action: String, params: String, maxPages: Int = MAX_PAGES, more: () -> Boolean = { true }, each: (Map<String, Any?>) -> Unit): Int {
        var p = 1; var got = 0; var firstId: String? = null
        while (p <= maxPages && more()) {
            val js = call(type, action, "$params&p=$p").obj() ?: break
            val data = js["data"].list() ?: break
            if (data.isEmpty()) break
            // a portal that ignores the page number would send the same items for ever
            val id = data.first().obj()?.s("id")
            if (p > 1 && id != null && id == firstId) break
            firstId = id
            for (d in data) d.obj()?.let(each)
            got += data.size
            val total = js.s("total_items")?.toIntOrNull() ?: 0
            if (total in 1..got) return p
            p++
        }
        return p - 1
    }

    class Ch(val id: String, val num: Int?, val name: String, val logo: String?, val genre: String?, val cmd: String,
             val xmltv: String?, val archiveDays: Int, /** address that plays as is, null when a link has to be created */ val direct: String?)

    /** genre id -> title */
    fun genres(): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val js = call("itv", "get_genres")
        for (g in js.list() ?: js.obj()?.get("data").list() ?: emptyList()) {
            val m = g.obj() ?: continue
            val id = m.s("id") ?: continue
            if (id != "*") out[id] = m.s("title", "name") ?: id
        }
        return out
    }

    internal fun channelOf(m: Map<String, Any?>): Ch? {
        val id = m.s("id") ?: return null
        val cmd = m.s("cmd") ?: m["cmds"].list()?.firstNotNullOfOrNull { it.obj()?.s("url") } ?: return null
        val archive = m.flag("enable_tv_archive") || m.flag("tv_archive") || m.flag("archive")
        // hours; a few portals write days, and no archive is kept for three or seven hours
        val hours = (m.s("tv_archive_duration", "archive_duration")?.toIntOrNull() ?: 0).let { if (it in 1..10 || it == 14) it * 24 else it }
        val direct = if (m.flag("use_http_tmp_link") || m.flag("use_load_balancing")) null
            else cmdUrl(cmd)?.takeIf { !isLocal(it) && playsAsIs(it, candidates.first()) }
        return Ch(id, m.s("number")?.toIntOrNull(), m.s("name") ?: id, m.s("logo")?.let { absolute(it, "misc/logos/320/") }, m.s("tv_genre_id"),
            cmd, m.s("xmltv_id"), if (archive) ((hours + 23) / 24).coerceAtLeast(1) else 0, direct)
    }

    /** All channels in one answer (get_all_channels); page by page (get_ordered_list) on portals that do not have it. */
    fun channels(each: (Ch) -> Unit): Int {
        val seen = HashSet<String>()
        fun item(m: Map<String, Any?>) { channelOf(m)?.let { if (seen.add(it.id)) each(it) } }
        try {
            call("itv", "get_all_channels") { path, v ->
                if (path.firstOrNull() == "js" && (path.size == 1 || path.size == 2 && path[1] == "data")) { v.obj()?.let(::item); true } else false
            }
        } catch (e: IOException) { if (seen.isNotEmpty()) throw e }
        if (seen.isEmpty()) paged("itv", "get_ordered_list", "&genre=*&force_ch_link_check=&fav=0&sortby=number&hd=0") { item(it) }
        return seen.size
    }

    // ---- EPG

    class Prog(val id: String?, val start: Long, val stop: Long, val title: String, val desc: String?)

    internal fun progOf(m: Map<String, Any?>): Prog? {
        val start = m.s("start_timestamp")?.toLongOrNull()?.times(1000) ?: m.s("time")?.let(::localTime) ?: return null
        val stop = m.s("stop_timestamp")?.toLongOrNull()?.times(1000) ?: m.s("time_to")?.let(::localTime) ?: return null
        if (start <= 0 || stop <= start) return null
        return Prog(m.s("id", "real_id"), start, stop, m.s("name") ?: "", m.s("descr"))
    }

    private fun localTime(s: String): Long? = try {
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply { timeZone = TimeZone.getTimeZone(timezone) }.parse(s)?.time
    } catch (_: Exception) { null }

    /** Guide of every channel for the next [hours] (get_epg_info): {"data": {"<channel id>": [programme…]}}. */
    fun epgAll(hours: Int, each: (ch: String, Prog) -> Unit) {
        call("itv", "get_epg_info", "&period=$hours") { path, v ->
            val m = v.obj()
            val depth = if (path.getOrNull(1) == "data") 3 else 2
            if (path.firstOrNull() == "js" && path.size == depth && m != null) { progOf(m)?.let { each(path.last(), it) }; true } else false
        }
    }

    /** Current and next programmes of one channel. */
    fun epgShort(ch: String, each: (Prog) -> Unit) {
        val js = call("itv", "get_short_epg", "&ch_id=${enc(ch)}&size=10")
        for (x in js.list() ?: js.obj()?.get("data").list() ?: emptyList()) x.obj()?.let(::progOf)?.let(each)
    }

    /** Programmes of one channel on the day of [dayMs] (the table a MAG shows for the archive). Returns the requests made. */
    fun epgDay(ch: String, dayMs: Long, maxPages: Int = 12, more: () -> Boolean = { true }, each: (Prog) -> Unit): Int {
        val date = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getTimeZone(timezone) }.format(Date(dayMs))
        return paged("epg", "get_simple_data_table", "&ch_id=${enc(ch)}&date=$date", maxPages, more) { m -> progOf(m)?.let(each) }
    }

    // ---- films and series

    class Item(val id: String, val name: String, val img: String?, val cmd: String?, val year: String?, val rating: String?,
               /** plot, genre, director, cast, duration */ val info: Map<String, String>, /** episode numbers of a series kept as one film */ val episodes: List<Int>)

    /** [type] "vod" or "series": id to title, without the "all" entry. */
    fun categories(type: String): List<Pair<String, String>> {
        val js = call(type, "get_categories")
        return (js.list() ?: js.obj()?.get("data").list() ?: emptyList()).mapNotNull { c ->
            val m = c.obj() ?: return@mapNotNull null
            val id = m.s("id") ?: return@mapNotNull null
            if (id == "*") null else id to (m.s("title", "name") ?: id)
        }
    }

    internal fun itemOf(m: Map<String, Any?>): Item? {
        val id = m.s("id") ?: return null
        val info = LinkedHashMap<String, String>()
        m.s("description", "plot")?.let { info["plot"] = it }
        m.s("genres_str", "genre")?.let { info["genre"] = it }
        m.s("director")?.let { info["director"] = it }
        m.s("actors", "cast")?.let { info["cast"] = it }
        m.s("time", "duration")?.takeIf { it != "0" }?.let { info["duration"] = if (it.toIntOrNull() != null) "$it min" else it }
        fun rating(v: String?) = v?.takeIf { (it.toDoubleOrNull() ?: 0.0) > 0.0 }
        return Item(id, m.s("name", "o_name") ?: id, m.s("screenshot_uri", "cover_big", "pic", "cover")?.let { absolute(it, "") }, m.s("cmd"),
            m.s("year")?.take(4)?.takeIf { it != "0000" }, rating(m.s("rating_imdb")) ?: rating(m.s("rating_kinopoisk")) ?: rating(m.s("rating")),
            info, m["series"].list()?.mapNotNull { Json.text(it)?.toIntOrNull() } ?: emptyList())
    }

    fun items(type: String, category: String, maxPages: Int = MAX_PAGES, more: () -> Boolean = { true }, each: (Item) -> Unit): Int =
        paged(type, "get_ordered_list", "&category=${enc(category)}&genre=*&sortby=added", maxPages, more) { m -> itemOf(m)?.let(each) }

    /** Details of a film: they came with the list and were kept with the row. */
    fun vodInfo(v: Vod): VodInfo? {
        val m = try { Json.parse(v.ext ?: return null).obj() } catch (_: Exception) { null } ?: return null
        // the portal gives the length in minutes
        val d = m.s("duration")
        return VodInfo(m.s("plot"), m.s("genre"), m.s("cast"), m.s("director"), d, null, v.year, v.rating, durationSec = (d?.trim()?.toIntOrNull() ?: 0) * 60)
    }

    /**
     * Seasons and episodes. A series of the "series" section lists its seasons under movie_id; a season either
     * carries its episode numbers or has its own list. A series kept as one film ("v:" id) only has episode numbers.
     */
    fun seriesInfo(v: Vod): SeriesInfo {
        val kept = try { Json.parse(v.ext ?: "{}").obj() } catch (_: Exception) { null } ?: emptyMap()
        val info = VodInfo(kept.s("plot"), kept.s("genre"), kept.s("cast"), kept.s("director"), kept.s("duration"), null, v.year, v.rating)
        val sid = v.sid ?: return SeriesInfo(info, emptyMap())
        val seasons = sortedMapOf<Int, MutableList<Episode>>()
        fun add(season: Int, num: Int, title: String?, cmd: String, series: String, img: String?, plot: String?) {
            seasons.getOrPut(season) { ArrayList() } += Episode("$sid:$season:$num", season, num, title ?: "Episode $num",
                link("vod", "cmd" to cmd, "series" to series), plot, img, 0)
        }
        if (sid.startsWith("v:")) {
            val cmd = kept.s("cmd") ?: return SeriesInfo(info, emptyMap())
            for (n in kept["eps"].list()?.mapNotNull { Json.text(it)?.toIntOrNull() } ?: emptyList()) add(1, n, null, cmd, "$n", null, null)
            return SeriesInfo(info, seasons)
        }
        val id = sid.removePrefix("s:")
        var n = 0
        val list = ArrayList<Map<String, Any?>>()
        paged("series", "get_ordered_list", "&movie_id=${enc(id)}&season_id=0&episode_id=0", 50) { list += it }
        for (s in list) {
            n++
            val season = s.s("season_number", "season_num")?.toIntOrNull() ?: s.s("name")?.let { digits.find(it)?.value?.toIntOrNull() } ?: n
            val eps = s["series"].list()?.mapNotNull { Json.text(it)?.toIntOrNull() } ?: emptyList()
            val cmd = s.s("cmd")
            val img = s.s("screenshot_uri")?.let { absolute(it, "") }
            if (eps.isNotEmpty() && cmd != null) { for (e in eps) add(season, e, null, cmd, "$e", img, null); continue }
            val seasonId = s.s("id") ?: continue
            var k = 0
            paged("series", "get_ordered_list", "&movie_id=${enc(id)}&season_id=${enc(seasonId)}&episode_id=0", 50) { e ->
                k++
                val ecmd = e.s("cmd") ?: return@paged
                add(season, e.s("series_number", "episode_number")?.toIntOrNull() ?: k, e.s("name"), ecmd, e.s("series_number") ?: "",
                    e.s("screenshot_uri")?.let { absolute(it, "") }, e.s("description"))
            }
        }
        seasons.values.forEach { l -> l.sortBy { it.num } }
        return SeriesInfo(info, seasons)
    }

    // ---- keep-alive

    /**
     * How often the portal wants to hear from a box that plays (profile watchdog_timeout, in seconds; 120 when it
     * does not say), in ms. Ministra marks a box that stays silent longer as off, and some portals then drop its
     * token or refuse it new links.
     */
    val watchdogMs: Long get() = ((profile.s("watchdog_timeout")?.trim()?.toDoubleOrNull()?.toLong() ?: 120L).coerceIn(30L, 900L)) * 1000L

    /** One keep-alive, as a MAG box sends it while it plays; the answer (events for the box) is not used. */
    fun watchdog() {
        try { call("watchdog", "get_events", "&event_active_id=0&init=0&cur_play_type=1") } catch (_: IOException) {}
    }

    // ---- stream addresses

    /** Turns a "stalker://" link into the address to play right now. */
    fun resolve(link: String): String {
        val kind = link.removePrefix(SCHEME).substringBefore('?')
        val q = query(link.substringAfter('?', ""))
        return when (kind) {
            "itv" -> createLink("itv", q["cmd"] ?: throw Failure(Failure.LINK), "")
            "vod" -> createLink("vod", q["cmd"] ?: throw Failure(Failure.LINK), q["series"] ?: "")
            "archive" -> archive(q["ch"] ?: throw Failure(Failure.LINK), q["start"]?.toLongOrNull() ?: throw Failure(Failure.LINK))
            else -> throw Failure(Failure.LINK)
        }
    }

    private fun createLink(type: String, cmd: String, series: String, extra: String = ""): String {
        val js = call(type, "create_link", "&cmd=${enc(cmd)}&series=${enc(series)}&forced_storage=undefined&disable_ad=0&download=0$extra")
        val o = js.obj()
        val url = (o?.s("cmd") ?: js as? String)?.let(::cmdUrl)?.takeIf { !isLocal(it) }
        // a portal without temporary links may answer nothing: the address of the list is then the one to play
            ?: cmdUrl(cmd)?.takeIf { !isLocal(it) }
        return url ?: throw Failure(Failure.LINK, o?.s("error"))
    }

    /** The archive plays a programme by its id in the portal's guide: found again in the table of that day. */
    private fun archive(ch: String, startSec: Long): String {
        val at = startSec * 1000 + 30_000
        var id: String? = null
        epgDay(ch, startSec * 1000, more = { id == null }) { p -> if (id == null && p.id != null && p.start <= at && at < p.stop) id = p.id }
        val found = id ?: throw Failure(Failure.LINK)
        return createLink("tv_archive", "auto /media/$found.mpg", "", "&force_ch_link_check=0")
    }

    private fun absolute(u: String, dir: String): String? = when {
        u.isBlank() -> null
        "://" in u -> u
        u.startsWith("/") -> (endpoint ?: candidates.first()).let { it.substringBefore("://") + "://" + it.substringAfter("://").substringBefore('/') } + u
        else -> (endpoint ?: candidates.first()).substringBeforeLast('/').removeSuffix("/server") + "/" + dir + u
    }

    companion object {
        const val SCHEME = "stalker://"
        const val MAG_UA = "Mozilla/5.0 (QtEmbedded; U; Linux; C) AppleWebKit/533.3 (KHTML, like Gecko) MAG200 stbapp ver: 2 rev: 250 Safari/533.3"
        private const val VERSION = "ImageDescription: 0.2.18-r14-pub-250; ImageDate: Fri Jan 15 15:20:44 EET 2016; PORTAL version: 5.1.0; " +
            "API Version: JS API version: 328; STB API version: 134; Player Engine version: 0x566"
        const val MAX_PAGES = 3000
        private val digits = Regex("\\d+")

        // a few sessions: two Stalker playlists (or an update of one while the other plays) keep their own handshake
        private val sessions = object : LinkedHashMap<String, Stalker>(8, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Stalker>?) = size > 4
        }

        /** The session of a playlist, kept between calls (a new object would mean a new handshake for every channel). */
        @Synchronized fun of(portal: String, mac: String, packed: String): Stalker =
            sessions.getOrPut("$portal|$mac|$packed") { Stalker(portal, mac, Options.unpack(packed)) }

        fun isLink(url: String) = url.startsWith(SCHEME)

        /** A failure to reach the server at all (no route, refused, no name, connect timeout), not an answer of a wrong path. */
        internal fun unreachable(e: IOException): Boolean = e is java.net.ConnectException || e is java.net.UnknownHostException ||
            e is java.net.NoRouteToHostException || e is java.net.SocketTimeoutException && e.message?.contains("connect", true) == true

        /** The main player, as an owner of a keep-alive ([watch]). */
        const val PLAYER = "player"

        /** what each owner (the player, a multiview tile, a recording) plays a portal stream of */
        private val watchers = HashMap<Any, Stalker>()
        private val watchTasks = HashMap<Stalker, java.util.concurrent.ScheduledFuture<*>>()
        private val watchTimer by lazy {
            java.util.concurrent.ScheduledThreadPoolExecutor(1) { r -> Thread(r, "stalker-watchdog").apply { isDaemon = true } }
                .apply { removeOnCancelPolicy = true }
        }

        /**
         * [owner] (the player, a multiview tile, a recording) now plays a portal stream of [session] (null: nothing of a
         * portal). A session's keep-alive goes out at the interval its portal asked ([watchdogMs]) for as long as one
         * owner at least plays from it: a recording with the player stopped still keeps its box marked as on.
         */
        @Synchronized fun watch(session: Stalker?, owner: Any = PLAYER) {
            if (session == null) watchers.remove(owner) else watchers[owner] = session
            val live = watchers.values.toSet()
            val gone = watchTasks.keys.filter { it !in live }
            for (s in gone) watchTasks.remove(s)?.cancel(false)
            for (s in live) if (s !in watchTasks) {
                val every = s.watchdogMs
                watchTasks[s] = watchTimer.scheduleWithFixedDelay({ s.watchdog() }, every, every, java.util.concurrent.TimeUnit.MILLISECONDS)
            }
        }

        /** Whether [session]'s keep-alive is scheduled (for the tests). */
        @Synchronized internal fun watched(session: Stalker): Boolean = watchTasks[session]?.isCancelled == false

        /** stalker://itv?cmd=… — what to ask the portal for when this is played. */
        fun link(kind: String, vararg q: Pair<String, String>) = SCHEME + kind + "?" + q.joinToString("&") { "${it.first}=${enc(it.second)}" }

        /** A random box address in the range of MAG boxes (00:1A:79), as offered by default when adding a portal. */
        fun randomMac(r: java.util.Random = java.util.Random()) = "00:1a:79:%02x:%02x:%02x".format(r.nextInt(256), r.nextInt(256), r.nextInt(256))

        /** 001a79aabbcc, 00-1A-79-AA-BB-CC... -> 00:1A:79:AA:BB:CC (left as typed when it is no MAC). */
        fun normalizeMac(s: String): String {
            val hex = s.trim().filter { it.isLetterOrDigit() }.uppercase()
            return if (hex.length == 12 && hex.all { it in '0'..'9' || it in 'A'..'F' }) hex.chunked(2).joinToString(":") else s.trim().uppercase()
        }

        private fun root(portal: String): String {
            var u = portal.trim()
            if ("://" !in u) u = "http://$u"
            u = u.substringBefore('?').substringBefore('#').trimEnd('/')
            for (tail in listOf("/c/index.html", "/c/index.php", "/index.html", "/c")) if (u.endsWith(tail, true)) { u = u.dropLast(tail.length); break }
            return u.trimEnd('/')
        }

        /**
         * Addresses the API may answer at, most likely first. People paste the page of the box (…/c/ or
         * …/stalker_portal/c/), the bare host, or the API itself (portal.php, server/load.php).
         */
        fun endpoints(portal: String): List<String> {
            val u = root(portal)
            if (u.endsWith(".php", true)) return listOf(u)
            return if (u.endsWith("/stalker_portal", true)) listOf("$u/server/load.php", "$u/portal.php")
            else listOf("$u/portal.php", "$u/server/load.php", "$u/stalker_portal/server/load.php", "$u/stalker_portal/portal.php")
        }

        /** The page a MAG loads the portal from, sent as Referer. */
        fun referer(portal: String): String {
            val u = root(portal)
            return (if (u.endsWith(".php", true)) u.substringBeforeLast('/').removeSuffix("/server") else u) + "/c/"
        }

        /** "ffmpeg http://h/1.ts", "auto http://h/1.ts", "http://h/1.ts" -> the address; null when there is none. */
        fun cmdUrl(cmd: String): String? = cmd.trim().split(' ', '\t').lastOrNull { "://" in it }

        private val tokenKeys = setOf("token", "play_token", "tmp", "tmp_link", "mac", "sn", "stream_token", "auth", "key", "hash", "session", "sid", "e", "st", "expires")

        /**
         * Whether a channel address of the list can be stored and played as it is, later: not when it carries a token
         * (play_token=, token=, mac=..., often for one use or a few hours) or is served by the portal itself (its
         * play scripts want a fresh link). Those are asked with create_link when played, as a MAG box does.
         */
        fun playsAsIs(url: String, portal: String): Boolean {
            val host = { u: String -> u.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('@').lowercase() }
            if (host(url) == host(portal)) return false
            val q = url.substringAfter('?', "")
            if (q.isNotEmpty() && q.split('&').any { it.substringBefore('=').lowercase() in tokenKeys }) return false
            return "/play/" !in url && "live.php" !in url
        }

        /** http://localhost/ch/12_ is a placeholder: the real address comes from create_link. */
        fun isLocal(url: String): Boolean {
            val host = url.substringAfter("://").substringBefore('/').substringBefore(':').lowercase()
            return host.isEmpty() || host == "localhost" || host == "127.0.0.1" && "/ch/" in url
        }

        /** The day in "2027-03-01 00:00:00", "March 1, 2027, 12:00 am" or "01.03.2027" as 2027-03-01. */
        fun day(s: String): String? {
            Regex("(\\d{4})-(\\d{2})-(\\d{2})").find(s)?.let { return if (it.value == "0000-00-00") null else it.value }
            Regex("(\\d{2})\\.(\\d{2})\\.(\\d{4})").find(s)?.destructured?.let { (d, m, y) -> return "$y-$m-$d" }
            Regex("([A-Za-z]+) (\\d{1,2}), (\\d{4})").find(s)?.let { m ->
                return try {
                    val f = SimpleDateFormat("MMMM d, yyyy", Locale.US)
                    SimpleDateFormat("yyyy-MM-dd", Locale.US).format(f.parse(m.value)!!)
                } catch (_: Exception) { null }
            }
            return null
        }

        internal fun query(s: String): Map<String, String> = s.split('&').filter { '=' in it }
            .associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") }

        private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
        private fun hash(alg: String, s: String) = MessageDigest.getInstance(alg).digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
        private fun md5(s: String) = hash("MD5", s)
        private fun sha1(s: String) = hash("SHA-1", s)
        private fun sha256(s: String) = hash("SHA-256", s)
    }
}
