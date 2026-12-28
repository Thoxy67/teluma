package com.thoxy.teluma.feature

import com.thoxy.teluma.App
import com.thoxy.teluma.data.Json
import com.thoxy.teluma.data.SeriesInfo
import com.thoxy.teluma.data.Vod
import com.thoxy.teluma.data.VodInfo
import com.thoxy.teluma.util.Http
import java.io.File
import java.text.Normalizer

// Teluma addition: TMDB, OMDb and OpenSubtitles with the viewer's own keys (Settings > Other > VOD > API keys).
// Nothing is sent to them while the keys are empty, which they are by default.

/** The viewer's API keys; "" = not set (the service is off). */
object ApiKeys {
    private fun get(k: String) = App.prefs.sv(k).orEmpty()
    private fun set(k: String, v: String) = App.prefs.setSv(k, v.trim().ifEmpty { null })
    var tmdb: String get() = get("key_tmdb"); set(v) = set("key_tmdb", v)
    var omdb: String get() = get("key_omdb"); set(v) = set("key_omdb", v)
    var openSubtitles: String get() = get("key_osub"); set(v) = set("key_osub", v)
    /** only to share the viewer's own intro marks with IntroDB (reading needs none) */
    var introDb: String get() = get("key_introdb"); set(v) = set("key_introdb", v)

    /** the viewer's own application on trakt.tv ([Trakt]) */
    var traktId: String get() = get("key_trakt_id"); set(v) = set("key_trakt_id", v)
    var traktSecret: String get() = get("key_trakt_secret"); set(v) = set("key_trakt_secret", v)

    /** the viewer's own Google Cloud project ([GoogleDrive]) */
    var driveId: String get() = get("key_gdrive_id"); set(v) = set("key_gdrive_id", v)
    var driveSecret: String get() = get("key_gdrive_secret"); set(v) = set("key_gdrive_secret", v)

    /** "••••1a2b" for a key that is set, null otherwise */
    fun masked(k: String): String? = if (k.isEmpty()) null else "••••" + k.takeLast(4)
}

/** What an online service knows about a movie or a series. */
class MetaHit(
    val title: String? = null, val year: String? = null, val plot: String? = null, val genre: String? = null,
    val cast: String? = null, val director: String? = null, val poster: String? = null, val backdrop: String? = null,
    /** out of 10, as the provider's ("7.4") */
    val rating: String? = null, val imdbId: String? = null,
    /** other sites' ratings in one line ("IMDb 8.8  •  RT 87%") */
    val ratings: String? = null, val runtimeMin: Int = 0, val tmdbId: String? = null,
)

/** themoviedb.org API v3: search, then the details with the credits. */
object Tmdb {
    const val API = "https://api.themoviedb.org/3"
    private const val IMG = "https://image.tmdb.org/t/p/"

    /** A v4 read access token (a JWT, "eyJ…") goes in a header; a v3 key in the address. */
    fun url(key: String, path: String): Pair<String, Map<String, String>> =
        if (key.startsWith("eyJ")) (DevApi.base("tmdb", API) + path) to mapOf("Authorization" to "Bearer $key")
        else (DevApi.base("tmdb", API) + path + (if ('?' in path) "&" else "?") + "api_key=" + Http.enc(key)) to emptyMap()

    fun searchPath(series: Boolean, query: String, year: String?, lang: String): String =
        "/search/${if (series) "tv" else "movie"}?query=${Http.enc(query)}&language=${Http.enc(lang)}&include_adult=false" +
            (year?.let { if (series) "&first_air_date_year=$it" else "&year=$it" } ?: "")

    fun detailsPath(series: Boolean, id: Long, lang: String) =
        "/${if (series) "tv" else "movie"}/$id?language=${Http.enc(lang)}&append_to_response=credits,external_ids"

    /** The result to take: same title (and year when known) first, else the first one. */
    fun pick(m: Map<String, Any?>?, query: String, year: String?, series: Boolean): Long? {
        val results = (m?.get("results") as? List<*>).orEmpty().mapNotNull { it.asMap() }
        if (results.isEmpty()) return null
        val q = OnlineMeta.fold(query)
        fun title(r: Map<String, Any?>) = listOf(r.text(if (series) "name" else "title"), r.text(if (series) "original_name" else "original_title")).mapNotNull { it?.let(OnlineMeta::fold) }
        fun yearOf(r: Map<String, Any?>) = r.text(if (series) "first_air_date" else "release_date")?.take(4)
        val best = results.firstOrNull { r -> q in title(r) && (year == null || yearOf(r) == year) }
            ?: results.firstOrNull { r -> q in title(r) } ?: results.first()
        return (best["id"] as? Number)?.toLong()
    }

    fun details(m: Map<String, Any?>?, series: Boolean): MetaHit? {
        m ?: return null
        if (m["id"] == null) return null
        val credits = m["credits"].asMap()
        val cast = (credits?.get("cast") as? List<*>).orEmpty().mapNotNull { it.asMap()?.text("name") }.take(6).joinToString(", ").ifEmpty { null }
        val director = if (series) (m["created_by"] as? List<*>).orEmpty().mapNotNull { it.asMap()?.text("name") }.joinToString(", ").ifEmpty { null }
            else (credits?.get("crew") as? List<*>).orEmpty().mapNotNull { it.asMap() }.filter { it.text("job") == "Director" }.mapNotNull { it.text("name") }.joinToString(", ").ifEmpty { null }
        val genre = (m["genres"] as? List<*>).orEmpty().mapNotNull { it.asMap()?.text("name") }.take(3).joinToString(", ").ifEmpty { null }
        val vote = (m["vote_average"] as? Number)?.toDouble()?.takeIf { it > 0 }?.let { String.format(java.util.Locale.US, "%.1f", it) }
        val runtime = if (series) ((m["episode_run_time"] as? List<*>)?.firstOrNull() as? Number)?.toInt() ?: 0 else (m["runtime"] as? Number)?.toInt() ?: 0
        return MetaHit(
            title = m.text(if (series) "name" else "title"),
            year = m.text(if (series) "first_air_date" else "release_date")?.take(4),
            plot = m.text("overview"), genre = genre, cast = cast, director = director,
            poster = m.text("poster_path")?.let { IMG + "w500" + it }, backdrop = m.text("backdrop_path")?.let { IMG + "w1280" + it },
            rating = vote, imdbId = m.text("imdb_id") ?: m["external_ids"].asMap()?.text("imdb_id"), runtimeMin = runtime, tmdbId = m.text("id"),
        )
    }
}

/** omdbapi.com: one title by IMDb id or by name, with the ratings of IMDb, Rotten Tomatoes and Metacritic. */
object Omdb {
    const val API = "https://www.omdbapi.com/"

    fun url(key: String, series: Boolean, title: String?, year: String?, imdbId: String?): String =
        DevApi.base("omdb", API) + "?apikey=" + Http.enc(key) + (if (imdbId != null) "&i=" + Http.enc(imdbId) else "&t=" + Http.enc(title.orEmpty()) + (year?.let { "&y=$it" } ?: "")) +
            "&type=" + (if (series) "series" else "movie") + "&plot=full"

    fun parse(m: Map<String, Any?>?): MetaHit? {
        m ?: return null
        if (m.text("Response")?.equals("True", true) != true) return null
        fun f(k: String) = m.text(k)?.takeIf { !it.equals("N/A", true) }
        val ratings = (m["Ratings"] as? List<*>).orEmpty().mapNotNull { it.asMap() }.mapNotNull { r ->
            val v = r.text("Value") ?: return@mapNotNull null
            when (r.text("Source")) {
                "Internet Movie Database" -> "IMDb " + v.substringBefore('/')
                "Rotten Tomatoes" -> "RT $v"
                "Metacritic" -> "MC " + v.substringBefore('/')
                else -> null
            }
        }.ifEmpty { listOfNotNull(f("imdbRating")?.let { "IMDb $it" }) }
        return MetaHit(
            title = f("Title"), year = f("Year")?.take(4), plot = f("Plot"), genre = f("Genre"), cast = f("Actors"),
            director = f("Director") ?: f("Writer")?.takeIf { f("Type") == "series" }, poster = f("Poster"),
            rating = f("imdbRating"), imdbId = f("imdbID"), ratings = ratings.joinToString("  •  ").ifEmpty { null },
            runtimeMin = f("Runtime")?.substringBefore(' ')?.toIntOrNull() ?: 0,
        )
    }
}

/** The provider's details completed with TMDB / OMDb where they are poor. */
object OnlineMeta {
    /** Accents and case off, only letters and digits: "Amélie!" and "amelie" are the same title. */
    fun fold(s: String): String = Normalizer.normalize(s, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "").lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

    private val PREFIX = Regex("^\\s*(\\[[^\\]]{1,12}]|\\|[^|]{1,10}\\||[A-Z]{2,4}(-[A-Z]{2,4})?\\s*[|:]|[A-Z]{2,4}\\s+-)\\s*")
    private val TAGS = Regex("(?i)[\\s._-]*[\\[(]?\\b(4k|uhd|fhd|hd|sd|hdr|hdr10|dv|1080p|720p|2160p|480p|multi|multi-sub|vostfr|vost|vf|vff|vfq|vo|truefrench|french|subfrench|x264|x265|hevc|h264|web-?dl|webrip|bluray|brrip)\\b[\\])]?\\s*$")
    private val YEAR = Regex("[\\s._]*[(\\[]((19|20)\\d\\d)[)\\]]|\\s((19|20)\\d\\d)$")

    /** "FR - Inception (2010) 4K" -> ("Inception", "2010"): the name to look up and its year when the name gives one. */
    fun cleanTitle(name: String): Pair<String, String?> {
        var t = name.trim()
        repeat(3) { t = PREFIX.replace(t, "") }
        var prev: String
        do { prev = t; t = TAGS.replace(t, "").trim() } while (t != prev && t.isNotEmpty())
        var year: String? = null
        YEAR.findAll(t).lastOrNull()?.let { m -> year = m.groupValues[1].ifEmpty { m.groupValues[3] }; t = t.removeRange(m.range).trim() }
        t = t.replace(Regex("\\s*[\\[(][^\\])]*[\\])]\\s*"), " ").replace(Regex("[._]+"), " ").replace(Regex("\\s+"), " ").trim().trimEnd('-', ':', '|').trim()
        return (t.ifEmpty { name.trim() }) to year
    }

    /** Worth asking the services: no overview, no picture to show behind it, no genre, or nobody named. */
    fun poor(i: VodInfo?): Boolean = i == null || i.plot.isNullOrBlank() || i.backdrop.isNullOrBlank() || i.genre.isNullOrBlank() ||
        (i.cast.isNullOrBlank() && i.director.isNullOrBlank())

    /** [base] with its empty fields filled from [hits], the first that has a value winning; the provider's values stay. */
    fun merge(base: VodInfo?, hits: List<MetaHit>): VodInfo? {
        if (hits.isEmpty()) return base
        fun pick(own: String?, f: (MetaHit) -> String?) = own?.takeIf { it.isNotBlank() } ?: hits.firstNotNullOfOrNull { h -> f(h)?.takeIf { it.isNotBlank() } }
        return VodInfo(
            plot = pick(base?.plot) { it.plot }, genre = pick(base?.genre) { it.genre }, cast = pick(base?.cast) { it.cast },
            director = pick(base?.director) { it.director }, duration = base?.duration,
            backdrop = pick(base?.backdrop) { it.backdrop ?: it.poster }, year = pick(base?.year) { it.year },
            rating = pick(base?.rating) { it.rating },
            durationSec = base?.durationSec?.takeIf { it > 0 } ?: hits.firstNotNullOfOrNull { h -> (h.runtimeMin * 60).takeIf { it > 0 } } ?: 0,
            trailer = base?.trailer, ratings = pick(base?.ratings) { it.ratings },
            imdbId = pick(base?.imdbId) { it.imdbId }, tmdbId = pick(base?.tmdbId) { it.tmdbId },
        )
    }

    val enabled get() = ApiKeys.tmdb.isNotEmpty() || ApiKeys.omdb.isNotEmpty()

    /** A movie's details (network, off the UI thread): the provider's, completed when they are poor and a key is set. */
    fun movie(v: Vod, i: VodInfo?): VodInfo? = if (!enabled || !poor(i)) i else try { merge(i, lookup(false, v.name, v.year ?: i?.year)) } catch (_: Throwable) { i }

    fun series(v: Vod, s: SeriesInfo?): SeriesInfo? {
        if (!enabled || !poor(s?.info)) return s
        val name = if (v.kind == Vod.EPISODE) v.series ?: v.name else v.name
        val info = try { merge(s?.info, lookup(true, name, v.year ?: s?.info?.year)) } catch (_: Throwable) { s?.info } ?: return s
        return SeriesInfo(info, s?.seasons ?: emptyMap())
    }

    /** IMDb id of a title once looked up (OpenSubtitles finds subtitles better with it); null when not known yet. */
    fun imdbId(series: Boolean, name: String, year: String?): String? {
        val (q, y) = cleanTitle(name)
        return synchronized(ids) { ids[key(series, q, year ?: y)] }
    }

    /**
     * The IMDb id of a title for the services that only know those (IntroDB): known before, else from its TMDB id
     * or its name with the viewer's TMDB / OMDb keys (network, off the UI thread); null without a way to find it.
     */
    fun resolveImdb(series: Boolean, name: String, year: String?, tmdbId: String?): String? {
        imdbId(series, name, year)?.let { return it }
        val tk = ApiKeys.tmdb
        val id = tmdbId?.toLongOrNull()
        if (tk.isNotEmpty() && id != null) runCatching {
            val (u, h) = Tmdb.url(tk, Tmdb.detailsPath(series, id, lang()))
            Tmdb.details(MetaCache.json(u, h), series)?.imdbId
        }.getOrNull()?.let { return it }
        return if (enabled) runCatching { lookup(series, name, year).firstNotNullOfOrNull { it.imdbId } }.getOrNull() else null
    }

    private val ids = HashMap<String, String>()
    private fun key(series: Boolean, q: String, y: String?) = (if (series) "tv|" else "mv|") + fold(q) + "|" + y.orEmpty()

    internal fun lang(): String = try { App.app.resources.configuration.locales[0].toLanguageTag() } catch (_: Throwable) { "en-US" }

    private fun lookup(series: Boolean, name: String, year0: String?): List<MetaHit> {
        val (q, y) = cleanTitle(name)
        val year = year0?.take(4)?.takeIf { it.length == 4 } ?: y
        val hits = ArrayList<MetaHit>()
        val tk = ApiKeys.tmdb
        if (tk.isNotEmpty()) runCatching {
            val lang = lang()
            val (su, sh) = Tmdb.url(tk, Tmdb.searchPath(series, q, year, lang))
            val id = Tmdb.pick(MetaCache.json(su, sh), q, year, series) ?: (if (year != null) {
                // the provider's year is often the one of the upload: once more without it
                val (su2, sh2) = Tmdb.url(tk, Tmdb.searchPath(series, q, null, lang)); Tmdb.pick(MetaCache.json(su2, sh2), q, null, series)
            } else null)
            if (id != null) { val (du, dh) = Tmdb.url(tk, Tmdb.detailsPath(series, id, lang)); Tmdb.details(MetaCache.json(du, dh), series)?.let { hits += it } }
        }
        val ok = ApiKeys.omdb
        if (ok.isNotEmpty()) runCatching {
            val imdb = hits.firstNotNullOfOrNull { it.imdbId }
            Omdb.parse(MetaCache.json(Omdb.url(ok, series, q, year.takeIf { imdb == null }, imdb), emptyMap()))?.let { hits += it }
        }
        hits.firstNotNullOfOrNull { it.imdbId }?.let { synchronized(ids) { ids[key(series, q, year)] = it } }
        return hits
    }
}

/**
 * Answers of the services kept a week on disk (cache/meta), and in memory for the session: going over a wall of
 * posters asks each title once. The key is the address without the viewer's key.
 */
object MetaCache {
    private const val TTL = 7 * 86_400_000L
    private val mem = object : LinkedHashMap<String, Any?>(64, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Any?>?) = size > 200
    }
    private val dir by lazy { File(App.app.cacheDir, "meta").apply { mkdirs() } }

    /** the address without the key it carries (api_key=, apikey=) */
    fun cacheKey(url: String): String = url.replace(Regex("([?&])(api_key|apikey)=[^&]*&?"), "$1").trimEnd('&', '?')

    private fun file(k: String) = File(dir, sha1(k) + ".json")

    fun sha1(s: String): String = java.security.MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    /** The parsed answer of [url] (an object), from the cache or the network; 404 is kept as "nothing". */
    fun json(url: String, headers: Map<String, String>): Map<String, Any?>? {
        val k = cacheKey(url)
        synchronized(mem) { if (mem.containsKey(k)) return mem[k].asMap() }
        val f = file(k)
        val text = if (f.isFile && System.currentTimeMillis() - f.lastModified() < TTL) f.readText() else {
            val body = try { get(url, headers) } catch (s: Http.Status) { if (s.code == 404) "{}" else throw s }
            runCatching { f.writeText(body) }
            body
        }
        val v = runCatching { Json.parse(text) }.getOrNull()
        synchronized(mem) { mem[k] = v }
        return v.asMap()
    }

    fun get(url: String, headers: Map<String, String>): String {
        val c = Http.open(url, readTimeout = 10_000, connectTimeout = 8_000, headers = mapOf("User-Agent" to userAgent, "Accept" to "application/json") + headers)
        return try { Http.body(c).use { it.readBytes().toString(Charsets.UTF_8) } } finally { c.disconnect() }
    }

    val userAgent: String by lazy {
        val v = try { App.app.packageManager.getPackageInfo(App.app.packageName, 0).versionName } catch (_: Throwable) { null } ?: "1.0"
        "Teluma v$v"
    }
}

/**
 * Another address for a service, for tests against a local fake server: only in a debuggable build, set by hand in
 * its preferences ("ap_dev_api_tmdb" / "_omdb" / "_osub"); the real address otherwise.
 */
internal object DevApi {
    fun base(name: String, default: String): String = try {
        if (App.app.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) App.prefs.sv("dev_api_$name") ?: default else default
    } catch (_: Throwable) { default }
}

@Suppress("UNCHECKED_CAST")
internal fun Any?.asMap(): Map<String, Any?>? = this as? Map<String, Any?>
internal fun Map<String, Any?>.text(k: String): String? = Json.text(this[k])?.trim()?.takeIf { it.isNotEmpty() && it != "null" }
