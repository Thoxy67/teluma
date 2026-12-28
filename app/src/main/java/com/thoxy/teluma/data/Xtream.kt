package com.thoxy.teluma.data

import android.util.JsonReader
import android.util.JsonToken
import com.thoxy.teluma.App
import com.thoxy.teluma.util.Http
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Xtream Codes API (player_api.php), read with a streaming JSON reader: 50k streams stay cheap.
 * [zone]: the panel's time zone, the one its archive addresses are written in ([serverZone]); [format]: the live
 * stream format of this account ("ts" / "m3u8", see [pickFormat]).
 */
class Xtream(server: String, private val user: String, private val pass: String,
             var zone: TimeZone = TimeZone.getDefault(), var format: String = "ts") {
    val base: String = server.trim().trimEnd('/').let { if ("://" in it) it else "http://$it" }
        .removeSuffix("/player_api.php").removeSuffix("/get.php")

    private val auth = "username=${Http.enc(user)}&password=${Http.enc(pass)}"
    private fun api(action: String?, extra: String = "") = "$base/player_api.php?$auth" + (action?.let { "&action=$it" } ?: "") + extra

    /** the address that answers with the account itself */
    val loginUrl get() = api(null)
    val epgUrl get() = "$base/xmltv.php?$auth"

    // the account goes in the path: a password with '#', '/', '%', '?' or a space must stay one segment
    private val u = seg(user)
    private val p = seg(pass)

    fun liveUrl(sid: String) = "$base/live/$u/$p/$sid.$format"
    fun movieUrl(sid: String, ext: String?) = "$base/movie/$u/$p/$sid.${ext?.ifBlank { null } ?: "mp4"}"
    fun episodeUrl(id: String, ext: String?) = "$base/series/$u/$p/$id.${ext?.ifBlank { null } ?: "mp4"}"

    /** The archive from [start]: the panel reads the date in its own time zone ([zone]), not the device's. */
    fun timeshiftUrl(sid: String, start: Long, durationMin: Int): String =
        "$base/timeshift/$u/$p/$durationMin/${timeshiftTime(start, zone)}/$sid.ts"

    /** The same archive by its older address, the only one some panels answer. */
    fun timeshiftPhpUrl(sid: String, start: Long, durationMin: Int): String =
        "$base/streaming/timeshift.php?$auth&stream=${Http.enc(sid)}&start=${timeshiftTime(start, zone)}&duration=$durationMin"

    /** What [login] learnt of the server: its time zone ([serverZone] form) and the stream formats the account may use. */
    var serverZoneId: String? = null; private set
    var allowedFormats: List<String> = emptyList(); private set

    /** user_info.max_connections of the last [login]: a positive count, null when not said ([Connections.parse]) */
    var maxConnections: Int? = null; private set

    /** Checks the account; returns a short status line ("Active · expires 2027-01-01 · 2 connections"). */
    fun login(): String {
        // panels answer a refused, expired or blocked account with these before any JSON
        val body = try { Http.text(api(null)) } catch (e: Http.Status) {
            if (e.code in REFUSED) throw BadAnswer(BadAnswer.AUTH, "HTTP ${e.code}") else throw e
        }
        val o = (try { Json.parse(body.substring(jsonStart(body))) } catch (_: Exception) { null }).obj()
            ?: throw BadAnswer(if (looksLikeHtml(body)) BadAnswer.HTML else BadAnswer.OTHER, body.trim().take(60))
        val ui = o["user_info"].obj() ?: throw BadAnswer(BadAnswer.OTHER, "no user_info")
        if (Json.text(ui["auth"])?.trim() == "0") throw BadAnswer(BadAnswer.AUTH, "auth=0")
        val si = o["server_info"].obj()
        serverZoneId = si?.let { serverZone(Json.text(it["timezone"]), Json.text(it["time_now"]), Json.text(it["timestamp_now"])?.toLongOrNull()) }
        allowedFormats = ui["allowed_output_formats"].list()?.mapNotNull { Json.text(it)?.trim()?.lowercase() } ?: emptyList()
        val status = Json.text(ui["status"]).orEmpty()
        val exp = Json.text(ui["exp_date"])?.toLongOrNull()?.let { SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(it * 1000)) }
        val conns = Json.text(ui["max_connections"]).orEmpty()
        maxConnections = Connections.parse(ui["max_connections"])
        return listOfNotNull(status.ifBlank { null }, exp?.let { "⏱ $it" }, conns.ifBlank { null }?.let { "⇄ $it" }).joinToString(" · ")
    }

    /** A programme of the panel's own guide (get_simple_data_table / get_short_epg). */
    class Prog(val start: Long, val stop: Long, val title: String, val desc: String?)

    /**
     * The panel's guide of one channel: get_simple_data_table (every day the panel keeps) when [full], else
     * get_short_epg (what is on and next). Null when the panel does not answer with a guide (no such action).
     */
    fun channelEpg(sid: String, full: Boolean): List<Prog>? {
        val url = if (full) api("get_simple_data_table", "&stream_id=${Http.enc(sid)}") else api("get_short_epg", "&stream_id=${Http.enc(sid)}&limit=50")
        // one small answer per channel: a panel that stays silent 10 s on one is not waited for a minute, many times
        return parseEpg(Http.text(url, readTimeout = 10_000))
    }

    /**
     * An answer of the panel that is not what was asked: [kind] AUTH (the account is refused), HTML (a web page:
     * error, maintenance, Cloudflare), EMPTY, OTHER. Nothing of the last update is replaced when it comes.
     */
    class BadAnswer(val kind: Int, detail: String) : IOException("Xtream: unexpected answer ($detail)") {
        companion object { const val AUTH = 1; const val HTML = 2; const val EMPTY = 3; const val OTHER = 4 }
    }

    fun categories(action: String): Map<String, String> {
        // in the order of the server: the categories are listed in that order
        val out = LinkedHashMap<String, String>()
        // a panel without categories may answer {} or null: the streams then go to "—"
        each(api(action), strict = false) { m -> m["category_id"]?.let { out[it] = m["category_name"] ?: it } }
        return out
    }

    /**
     * Streams each object of a JSON array result as a flat string map (only the [FIELDS]; nested values skipped; for "category_ids" see
     * [putField]). [strict]: anything but an array is an error ([BadAnswer]), never an empty list. A refused account
     * (auth 0) is one in any case.
     */
    fun each(url: String, strict: Boolean = true, f: (Map<String, String?>) -> Unit) {
        // a panel puts a list of 100,000 films together before its first byte
        Http.stream(url, readTimeout = 120_000).use { s0 ->
            val s = BufferedInputStream(s0, 64 * 1024)
            if (!expectArray(s, strict)) return
            val r = JsonReader(InputStreamReader(s, Charsets.UTF_8))
            r.isLenient = true
            if (r.peek() != JsonToken.BEGIN_ARRAY) { r.skipValue(); return }
            r.beginArray()
            val m = HashMap<String, String?>(24)
            while (r.hasNext()) {
                if (r.peek() != JsonToken.BEGIN_OBJECT) { r.skipValue(); continue }
                m.clear()
                r.beginObject()
                while (r.hasNext()) {
                    val k = r.nextName()
                    // plots, casts, pictures of the background: most of a big list, passed over without making texts of them
                    if (k !in FIELDS) { r.skipValue(); continue }
                    when (r.peek()) {
                        JsonToken.STRING, JsonToken.NUMBER -> putField(m, k, r.nextString())
                        JsonToken.BOOLEAN -> putField(m, k, r.nextBoolean().toString())
                        JsonToken.NULL -> { r.nextNull(); putField(m, k, null) }
                        JsonToken.BEGIN_ARRAY -> if (k == "category_ids") {
                            r.beginArray()
                            val ids = ArrayList<String>(2)
                            while (r.hasNext()) when (r.peek()) {
                                JsonToken.STRING, JsonToken.NUMBER -> ids += r.nextString()
                                else -> r.skipValue()
                            }
                            r.endArray()
                            putField(m, k, ids.joinToString(","))
                        } else r.skipValue()
                        else -> r.skipValue()
                    }
                }
                r.endObject()
                f(m)
            }
            r.endArray()
        }
    }

    /** [groupsBefore]: the groups the list had (an answer that lost its categories is refused, see [groupsLost]) */
    fun syncLive(w: Db.Writer, groupsBefore: Int = 0) = live(groupsBefore) { r ->
        w.channel(r.num, r.name, r.logo, r.group, liveUrl(r.sid), r.epg, r.catchup, r.catchupDays, null, r.sid, "x:${r.sid}", null, also = r.also)
    }

    /** The panel's channels, one after the other; throws when its answer cannot be the whole list. */
    fun live(groupsBefore: Int, put: (LiveRow) -> Unit) {
        val cats = categories("get_live_categories")
        var n = 0
        var orphans = 0
        val nums = HashSet<Int>()
        each(api("get_live_streams")) { m ->
            val r = liveRow(m, cats, n + 1, nums) ?: return@each
            n++
            if (!m["category_id"].isNullOrBlank() && categoryOf(m, cats) == null) orphans++
            put(r)
        }
        if (groupsLost(cats.isEmpty(), orphans, groupsBefore)) throw BadAnswer(BadAnswer.OTHER, "no categories")
    }

    /** One stream of [live]. */
    class LiveRow(val num: Int, val name: String, val logo: String?, val group: String, val sid: String, val epg: String?, val catchup: String?, val catchupDays: Int,
                  /** its other categories ([categoriesOf]) */
                  val also: List<String> = emptyList())

    /** Category names in the order of the server, filled by [syncVod]. */
    var movieCats: List<String> = emptyList(); private set
    var seriesCats: List<String> = emptyList(); private set

    /** Movies, then series (each part fails on its own, see Repo.syncPlaylist). */
    fun syncVod(w: Db.Writer) { syncMovies(w); syncSeries(w) }

    /** [asM3u]: the addresses (of a number and a container) the films are known by in an M3U list, which gives them no number and one category ([PanelList]). */
    fun syncMovies(w: Db.Writer, groupsBefore: Int = 0, asM3u: ((String, String?) -> String)? = null) {
        val cats = categories("get_vod_categories")
        movieCats = cats.values.distinct()
        var orphans = 0
        each(api("get_vod_streams")) { m ->
            val sid = m["stream_id"] ?: return@each
            val at = categoriesOf(m, cats)
            if (!m["category_id"].isNullOrBlank() && at.isEmpty()) orphans++
            w.vod(Vod.MOVIE, m["name"]?.trim() ?: sid, m["stream_icon"]?.ifBlank { null }, at.firstOrNull() ?: "—",
                asM3u?.invoke(sid, m["container_extension"]) ?: movieUrl(sid, m["container_extension"]), sid.takeIf { asM3u == null }, m["container_extension"], m["rating"]?.takeIf { it != "0" && it.isNotBlank() },
                m["year"]?.ifBlank { null } ?: m["releasedate"]?.take(4), also = if (asM3u == null) at.drop(1) else emptyList(),
                added = m["added"]?.trim()?.toLongOrNull() ?: 0, genre = m["genre"], tmdb = m["tmdb_id"]?.ifBlank { null } ?: m["tmdb"])
        }
        if (groupsLost(cats.isEmpty(), orphans, groupsBefore)) throw BadAnswer(BadAnswer.OTHER, "no categories")
    }

    fun syncSeries(w: Db.Writer, groupsBefore: Int = 0) {
        val scats = categories("get_series_categories")
        seriesCats = scats.values.distinct()
        var orphans = 0
        each(api("get_series")) { m ->
            val sid = m["series_id"] ?: return@each
            val at = categoriesOf(m, scats)
            if (!m["category_id"].isNullOrBlank() && at.isEmpty()) orphans++
            w.vod(Vod.SERIES, m["name"]?.trim() ?: sid, m["cover"]?.ifBlank { null }, at.firstOrNull() ?: "—",
                null, sid, null, m["rating"]?.takeIf { it != "0" && it.isNotBlank() }, (m["releaseDate"]?.ifBlank { null } ?: m["release_date"]?.ifBlank { null })?.take(4) ?: m["year"],
                also = at.drop(1), added = m["last_modified"]?.trim()?.toLongOrNull() ?: 0, genre = m["genre"], tmdb = m["tmdb_id"]?.ifBlank { null } ?: m["tmdb"])
        }
        if (groupsLost(scats.isEmpty(), orphans, groupsBefore)) throw BadAnswer(BadAnswer.OTHER, "no categories")
    }

    private fun json(url: String): String = Http.text(url).let { it.substring(jsonStart(it)) }

    fun vodInfo(sid: String): VodInfo {
        val o = JSONObject(json(api("get_vod_info", "&vod_id=$sid")))
        return info(o.optJSONObject("info") ?: JSONObject())
    }

    fun seriesInfo(sid: String): SeriesInfo {
        val text = json(api("get_series_info", "&series_id=$sid"))
        val o = JSONObject(text)
        val info = info(o.optJSONObject("info") ?: JSONObject())
        return SeriesInfo(info, episodes(text, ::episodeUrl))
    }

    companion object {
        /** what [each] keeps of an object: every field a list is made of */
        private val FIELDS = hashSetOf("category_id", "category_ids", "category_name", "name", "num", "stream_id", "series_id", "stream_icon", "cover",
            "epg_channel_id", "tv_archive", "tv_archive_duration", "container_extension", "rating", "year", "releasedate", "releaseDate", "release_date", "added", "last_modified",
            "genre", "tmdb", "tmdb_id")

        /**
         * The categories came back empty while the streams name categories and the list had several groups: a panel's
         * hiccup (every channel would land in "—", hidden and locked groups would match nothing). A panel that really
         * has no categories sends streams without ids, or the list was "—" alone already.
         */
        fun groupsLost(catsEmpty: Boolean, streamsWithCategory: Int, groupsBefore: Int): Boolean = catsEmpty && streamsWithCategory > 0 && groupsBefore > 1

        /**
         * The episodes of a get_series_info answer by season, each season by number; [url] makes the address of an
         * episode id and its container. Read with [Json]: a JSON null is no text (org.json's optString gives "null",
         * which made titles "null" and addresses ending in ".null"). "episodes" is an object of seasons, an array of
         * seasons, or one flat array of episodes that name their season.
         */
        fun episodes(body: String, url: (String, String?) -> String): Map<Int, List<Episode>> {
            val o = (try { Json.parse(body) } catch (_: Exception) { null }).obj() ?: return emptyMap()
            val seasons = sortedMapOf<Int, MutableList<Episode>>()
            fun add(arr: List<Any?>?, seasonHint: Int) {
                arr ?: return
                for ((i, x) in arr.withIndex()) {
                    val e = x.obj() ?: continue
                    val id = e.s("id") ?: continue
                    val s = e.s("season")?.toIntOrNull() ?: seasonHint
                    val ei = e["info"].obj()
                    seasons.getOrPut(s) { ArrayList() } += Episode(id, s, e.s("episode_num")?.toDoubleOrNull()?.toInt() ?: (i + 1),
                        e.s("title") ?: "Episode ${i + 1}", url(id, e.s("container_extension")),
                        ei?.s("plot"), ei?.s("movie_image"), ei?.s("duration_secs")?.toDoubleOrNull()?.toInt() ?: 0)
                }
            }
            when (val eps = o["episodes"]) {
                is Map<*, *> -> for ((k, v) in eps) add(v.list(), (k as? String)?.trim()?.toIntOrNull() ?: 0)
                is List<*> -> if (eps.firstOrNull { it != null }.obj() != null) add(eps, 1) else for ((i, v) in eps.withIndex()) add(v.list(), i + 1)
            }
            seasons.values.forEach { l -> l.sortBy { it.num } }
            return seasons
        }

        /**
         * A field of a stream object as [each] keeps it: a blank "category_id" does not hide the one a "category_ids"
         * list gives (in either order), nor does a list replace a category_id that is set. The list (an array, or the
         * text "[1,2]") is kept too, its ids separated by commas; ids are written one way ([catId]).
         */
        fun putField(m: HashMap<String, String?>, k: String, v: String?, fromList: Boolean = false) {
            if (k == "category_ids") {
                val ids = v.orEmpty().trim(' ', '[', ']').split(',').mapNotNull { catId(it.trim(' ', '"', '\'')) }
                m[k] = ids.joinToString(",")
                putField(m, "category_id", ids.firstOrNull(), fromList = true)
                return
            }
            if (k == "category_id") {
                val id = catId(v)
                if (fromList) { if (m[k].isNullOrBlank() && id != null) m[k] = id; return }
                if (id == null && !m[k].isNullOrBlank()) return
                m[k] = id
                return
            }
            if (v == null && k in m) return
            m[k] = v
        }

        /** A category id as the categories and the streams both write it: "07", 7 and 7.0 are the same one; null when blank. */
        fun catId(v: String?): String? {
            val t = v?.trim()?.removeSuffix(".0")?.ifEmpty { null } ?: return null
            return if (t.all { it in '0'..'9' }) t.trimStart('0').ifEmpty { "0" } else t
        }

        /** The name of a stream's category: its category_id, else the first of its category_ids that the panel lists. */
        fun categoryOf(m: Map<String, String?>, cats: Map<String, String>): String? =
            cats[m["category_id"]] ?: m["category_ids"]?.split(',')?.firstNotNullOfOrNull { cats[it] }

        /** The names of every category of a stream that the panel lists, [categoryOf] first; empty when it lists none. */
        fun categoriesOf(m: Map<String, String?>, cats: Map<String, String>): List<String> {
            val first = categoryOf(m, cats) ?: return emptyList()
            val ids = m["category_ids"]
            if (ids.isNullOrEmpty()) return listOf(first)
            return (listOf(first) + ids.split(',').mapNotNull { cats[it] }).distinct()
        }

        /**
         * One stream of get_live_streams ([m] as [each] gives it, [cats] the category names by id) as the channel
         * [syncLive] writes; [n]: its place among the streams with an id, [nums] the numbers given so far. Null without an id.
         */
        fun liveRow(m: Map<String, String?>, cats: Map<String, String>, n: Int, nums: HashSet<Int>): LiveRow? {
            val sid = m["stream_id"] ?: return null
            val archive = flag(m["tv_archive"])
            // provider num values often repeat or are 0: the place in the list then
            val num = m["num"]?.toDoubleOrNull()?.toInt()?.takeIf { it > 0 && nums.add(it) } ?: n.also { nums.add(it) }
            val at = categoriesOf(m, cats)
            return LiveRow(num, m["name"]?.trim() ?: sid, m["stream_icon"]?.ifBlank { null }, at.firstOrNull() ?: "—", sid,
                m["epg_channel_id"]?.ifBlank { null }, if (archive) "xc" else null,
                if (archive) (m["tv_archive_duration"]?.toIntOrNull() ?: 1).coerceAtLeast(1) else 0, at.drop(1))
        }

        /**
         * {"epg_listings": [{title, description (base64), start_timestamp, stop_timestamp, start, end...}]} -> programmes.
         * The timestamps (UTC) come before start / end, which are written in the panel's local time. Null when the
         * answer holds no epg_listings at all.
         */
        fun parseEpg(body: String): List<Prog>? {
            val root = try { Json.parse(body.substring(jsonStart(body))) } catch (_: Exception) { return null }
            val list = root.obj()?.get("epg_listings").list() ?: return null
            val out = ArrayList<Prog>(list.size)
            for (it in list) {
                val m = it.obj() ?: continue
                val start = (m.s("start_timestamp")?.toLongOrNull() ?: continue) * 1000
                val stop = (m.s("stop_timestamp", "end_timestamp")?.toLongOrNull() ?: continue) * 1000
                if (stop <= start) continue
                val title = b64(m.s("title")) ?: continue
                out += Prog(start, stop, title, b64(m.s("description")))
            }
            return out
        }

        /** The panels' base64 text; plain text when it is not base64 (some panels send it as is). */
        fun b64(s: String?): String? {
            val t = s?.trim()?.ifEmpty { null } ?: return null
            val bytes = try { java.util.Base64.getMimeDecoder().decode(t) } catch (_: IllegalArgumentException) { return t }
            val text = try {
                Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(bytes)).toString()
            } catch (_: java.nio.charset.CharacterCodingException) { return t }
            // a word that happens to be valid base64 ("News") decodes to control bytes: kept as written
            if (text.any { it < ' ' && it != '\n' && it != '\r' && it != '\t' }) return t
            return text.trim().ifEmpty { null }
        }

        /** HTTP answers of player_api.php that mean the account is refused (884, 512: Xtream panels' own codes) */
        val REFUSED = setOf(401, 403, 884, 512)

        /** One path segment: URL-encoded, spaces as %20 (URLEncoder's '+' would be a plus sign in a path). */
        fun seg(s: String): String = java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")

        /** "1", "true", 1.0: panels write the archive flag every way. */
        fun flag(v: String?): Boolean = v?.trim()?.lowercase().let { it == "1" || it == "true" || it == "1.0" || it == "yes" }

        /** The date part of a /timeshift/ address: "yyyy-MM-dd:HH-mm" in [zone]. */
        fun timeshiftTime(ms: Long, zone: TimeZone): String =
            SimpleDateFormat("yyyy-MM-dd:HH-mm", Locale.US).apply { timeZone = zone }.format(Date(ms))

        /**
         * The time zone of a panel, as an id for [TimeZone.getTimeZone]: [name] (server_info.timezone) when Java knows
         * it and it agrees with the panel's clock; else the offset the clock shows ("GMT+02:00"), from [timeNow]
         * ("2026-12-01 21:30:00", panel time) against [timestampNow] (UTC seconds). Null when nothing tells.
         */
        fun serverZone(name: String?, timeNow: String?, timestampNow: Long?): String? {
            val tz = name?.trim()?.takeIf { it.isNotEmpty() }?.let { n -> TimeZone.getTimeZone(n).takeIf { it.id == n || it.id.equals(n, true) } }
            val measured = measuredOffset(timeNow, timestampNow)
            if (tz != null && (measured == null || Math.abs(tz.getOffset(timestampNow!! * 1000) - measured) < 15 * 60_000)) return tz.id
            if (measured == null) return null
            val m = Math.abs(measured) / 60_000
            return "GMT" + (if (measured < 0) "-" else "+") + "%02d:%02d".format(m / 60, m % 60)
        }

        /** panel clock minus UTC, rounded to the quarter hour; null when unknown or not believable */
        private fun measuredOffset(timeNow: String?, timestampNow: Long?): Int? {
            if (timeNow.isNullOrBlank() || timestampNow == null || timestampNow <= 0) return null
            val local = try {
                SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC"); isLenient = false }.parse(timeNow.trim())?.time
            } catch (_: Exception) { null } ?: return null
            val q = 15 * 60_000L
            val off = Math.round((local - timestampNow * 1000).toDouble() / q) * q
            return if (Math.abs(off) <= 14 * 3_600_000L) off.toInt() else null
        }

        /**
         * The live format of an account: [wanted] (the setting) when the account allows it, else MPEG-TS, else HLS,
         * as the panel lists them (allowed_output_formats; empty = no list, anything goes).
         */
        fun pickFormat(wanted: String?, allowed: List<String>): String {
            val w = wanted?.lowercase()?.takeIf { it == "ts" || it == "m3u8" } ?: "ts"
            val a = allowed.map { if (it == "hls") "m3u8" else it }
            return when {
                a.isEmpty() || w in a -> w
                "ts" in a -> "ts"
                "m3u8" in a -> "m3u8"
                else -> w
            }
        }

        /** Rough test for a web page instead of JSON. */
        fun looksLikeHtml(text: String): Boolean {
            val t = text.trimStart('\uFEFF', ' ', '\n', '\r', '\t').take(512).lowercase()
            return t.startsWith("<") || "<html" in t || "<!doctype" in t
        }

        private val notice = Regex("\\b(?:Notice|Warning|Deprecated|Strict Standards)\\b.*\\bline\\b", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val value = Regex("\\[\\s*\\{\\s*\"|\\{\\s*\"|\\[\\s*\\]\\s*$|\\{\\s*\\}\\s*$")

        /**
         * Where the JSON of an answer starts: 0, or after the messages a badly set up PHP server prints before it
         * ("<br /><b>Notice</b>: Undefined index ... on line <b>12</b><br />[{...").
         */
        fun jsonStart(text: String): Int {
            val first = text.firstOrNull { !it.isWhitespace() && it != '\uFEFF' }
            if (first == null || first == '[' || first == '{') return 0
            val head = text.take(64 * 1024)
            val at = value.find(head)?.range?.first ?: return 0
            return if (notice.containsMatchIn(head.substring(0, at))) at else 0
        }

        /**
         * Looks at the start of a list answer: true for a JSON array (read it), false for a value that stands for "no
         * items" when not [strict] ({}, null, an empty body). Throws [BadAnswer] for a refused account
         * ({"user_info":{"auth":0}}), a web page, or (when [strict]) anything that is not an array.
         */
        fun expectArray(s: BufferedInputStream, strict: Boolean): Boolean {
            s.mark(64 * 1024)
            val head = ByteArray(64 * 1024)
            var n = 0
            while (n < head.size) { val r = s.read(head, n, head.size - n); if (r < 0) break; n += r }
            s.reset()
            // read past the notice of a panel's PHP, if any: the reader gets the JSON alone
            val start = jsonStart(String(head, 0, n, Charsets.ISO_8859_1))
            var left = start.toLong()
            while (left > 0) { val k = s.skip(left); if (k <= 0) break; left -= k }
            var i = start
            if (n >= 3 && head[0] == 0xEF.toByte() && head[1] == 0xBB.toByte() && head[2] == 0xBF.toByte()) i = 3
            while (i < n && (head[i] == ' '.code.toByte() || head[i] == '\n'.code.toByte() || head[i] == '\r'.code.toByte() || head[i] == '\t'.code.toByte())) i++
            if (i < n && head[i] == '['.code.toByte()) return true
            val text = String(head, i, n - i, Charsets.UTF_8)
            if (i >= n) { if (strict) throw BadAnswer(BadAnswer.EMPTY, "empty body"); return false }
            if (head[i] == '{'.code.toByte()) {
                val o = try { Json.parse(text).obj() } catch (_: Exception) { null }
                if (Json.text(o?.get("user_info").obj()?.get("auth"))?.trim() == "0") throw BadAnswer(BadAnswer.AUTH, "auth=0")
                if (!strict && o != null && o.isEmpty()) return false
            }
            if (looksLikeHtml(text)) throw BadAnswer(BadAnswer.HTML, text.trim().take(60))
            if (!strict && text.trim().let { it == "null" || it == "{}" || it == "\"\"" || it == "false" }) return false
            if (!strict && head[i] == '{'.code.toByte()) return false
            throw BadAnswer(BadAnswer.OTHER, text.trim().take(60))
        }
    }

    private fun info(i: JSONObject): VodInfo {
        val backdrop = when (val b = i.opt("backdrop_path")) {
            is JSONArray -> b.optString(0)
            is String -> b
            else -> null
        }?.ifBlank { null }
        fun s(vararg k: String) = k.firstNotNullOfOrNull { i.optString(it).takeIf { v -> v.isNotBlank() && v != "null" } }
        return VodInfo(s("plot", "description"), s("genre"), s("cast", "actors"), s("director"), s("duration"),
            backdrop ?: s("cover_big", "movie_image", "cover"), s("releasedate", "releaseDate", "year")?.take(4), s("rating")?.takeIf { it != "0" },
            s("duration_secs")?.toIntOrNull() ?: 0, s("youtube_trailer", "trailer"),
            imdbId = s("imdb_id", "imdb")?.takeIf { it.startsWith("tt") }, tmdbId = s("tmdb_id", "tmdb")?.takeIf { it.all(Char::isDigit) })
    }
}
