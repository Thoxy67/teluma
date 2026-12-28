package com.thoxy.teluma.feature

import com.thoxy.teluma.App
import com.thoxy.teluma.data.Json
import com.thoxy.teluma.data.Secrets
import com.thoxy.teluma.player.VodRef
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Trakt, with the viewer's own application there (Settings > Other > VOD > API keys), off until connected: what is
 * watched, marked seen and put in My list is told to it. What it knows already is read by [TraktImport].
 */
object Trakt {
    private const val API = "https://api.trakt.tv"
    private const val TOKENS = "trakt_tokens"

    /** what the viewer types on the site while connecting: the address, the code */
    class Code(val url: String, val code: String)
    @Volatile var code: Code? = null; private set
    /** why the last connection failed */
    @Volatile var error: String? = null; private set
    /** the attempt running: a later one, or [cancel], ends it */
    @Volatile private var attempt = 0

    private val ready get() = ApiKeys.traktId.isNotEmpty() && ApiKeys.traktSecret.isNotEmpty()
    val connected get() = ready && Secrets.has(TOKENS)
    /** the account is the first profile's: what the others watch is neither sent nor filled from it */
    val mine get() = connected && Profiles.current == 0

    internal class Answer(val code: Int, val body: Map<String, Any?>?)

    private fun post(path: String, body: Any, token: String? = null): Answer {
        val c = URL(DevApi.base("trakt", API) + path).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 8_000; c.readTimeout = 15_000
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("User-Agent", MetaCache.userAgent)
            c.setRequestProperty("trakt-api-version", "2")
            c.setRequestProperty("trakt-api-key", ApiKeys.traktId)
            token?.let { c.setRequestProperty("Authorization", "Bearer $it") }
            c.outputStream.use { it.write(Json.write(body).toString().toByteArray()) }
            val s = c.responseCode
            val t = (if (s in 200..299) c.inputStream else c.errorStream)?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
            return Answer(s, runCatching { Json.parse(t) }.getOrNull().asMap())
        } finally { c.disconnect() }
    }

    /**
     * Every item of [path] (a list, with a query), page by page as the site counts them (X-Pagination-Page-Count: a request
     * without a page gets the first hundred only). [limit]: asked for each page, the site may give less.
     */
    internal fun pages(path: String, limit: Int, token: String, each: (List<*>) -> Unit) {
        var page = 1
        while (true) {
            val c = URL(DevApi.base("trakt", API) + path + "&page=$page&limit=$limit").openConnection() as HttpURLConnection
            val (l, of) = try {
                c.connectTimeout = 8_000; c.readTimeout = 60_000
                c.setRequestProperty("User-Agent", MetaCache.userAgent)
                c.setRequestProperty("trakt-api-version", "2")
                c.setRequestProperty("trakt-api-key", ApiKeys.traktId)
                c.setRequestProperty("Authorization", "Bearer $token")
                if (c.responseCode != 200) throw IOException("HTTP ${c.responseCode}")
                (Json.parse(c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }) as? List<*>).orEmpty() to (c.getHeaderField("X-Pagination-Page-Count")?.toIntOrNull() ?: 1)
            } finally { c.disconnect() }
            each(l)
            if (l.isEmpty() || page++ >= of) return
        }
    }

    // ---- the account

    /** Asks for a code, then waits for the viewer to type it on the site; [changed] runs on the UI thread at each step. */
    fun connect(changed: () -> Unit) {
        val me = ++attempt
        error = null
        Thread({
            try {
                val a = post("/oauth/device/code", mapOf("client_id" to ApiKeys.traktId))
                val dev = a.body?.text("device_code") ?: throw IOException("HTTP ${a.code}")
                code = Code(a.body.text("verification_url") ?: "https://trakt.tv/activate", a.body.text("user_code").orEmpty())
                App.main.post(changed)
                var wait = a.body.text("interval")?.toDoubleOrNull()?.toLong()?.coerceIn(1, 60) ?: 5
                val until = System.currentTimeMillis() + (a.body.text("expires_in")?.toDoubleOrNull()?.toLong() ?: 600) * 1000
                while (me == attempt) {
                    Thread.sleep(wait * 1000)
                    if (me != attempt) break
                    if (System.currentTimeMillis() > until) throw IOException("the code is too old")
                    val r = post("/oauth/device/token", mapOf("code" to dev, "client_id" to ApiKeys.traktId, "client_secret" to ApiKeys.traktSecret))
                    when (r.code) {
                        200 -> { if (me == attempt) keep(r.body); break }
                        400 -> {}            // not typed yet
                        429 -> wait += 2     // asked too often
                        else -> throw IOException("HTTP ${r.code}")
                    }
                }
            } catch (t: Throwable) { if (me == attempt) error = t.message ?: t.javaClass.simpleName }
            if (me == attempt) { code = null; App.main.post(changed) }
        }, "trakt").start()
    }

    fun cancel() { attempt++; code = null }

    fun disconnect() {
        cancel()
        val t = tokens()
        Secrets.setText(TOKENS, "")
        if (t != null) App.net.execute { try { post("/oauth/revoke", mapOf("token" to t.first, "client_id" to ApiKeys.traktId, "client_secret" to ApiKeys.traktSecret)) } catch (_: Throwable) {} }
    }

    private fun keep(m: Map<String, Any?>?) {
        val a = m?.text("access_token") ?: throw IOException("no token")
        val life = m.text("expires_in")?.toDoubleOrNull()?.toLong() ?: 86_400L
        Secrets.setText(TOKENS, listOf(a, m.text("refresh_token").orEmpty(), System.currentTimeMillis() + life * 1000).joinToString("\n"))
    }

    private fun tokens(): Triple<String, String, Long>? = Secrets.text(TOKENS).split('\n').takeIf { it.size == 3 }?.let { Triple(it[0], it[1], it[2].toLongOrNull() ?: 0) }

    /** The token, made new an hour before its end; null when the account is to be connected again. */
    @Synchronized internal fun token(): String? {
        val (a, refresh, end) = tokens() ?: return null
        if (System.currentTimeMillis() < end - 3_600_000L) return a
        val r = post("/oauth/token", mapOf("refresh_token" to refresh, "client_id" to ApiKeys.traktId, "client_secret" to ApiKeys.traktSecret,
            "redirect_uri" to "urn:ietf:wg:oauth:2.0:oob", "grant_type" to "refresh_token"))
        // refused for good: the account no longer trusts this app
        if (r.code == 400 || r.code == 401) { Secrets.setText(TOKENS, ""); return null }
        if (r.code !in 200..299) throw IOException("HTTP ${r.code}")
        keep(r.body)
        return tokens()?.first
    }

    /** one after the other, in order: a "stop" never passes the "start" before it */
    private val line by lazy { java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "trakt").apply { isDaemon = true } } }

    private fun send(path: String, body: Map<String, Any?>) {
        if (!mine) return
        line.execute {
            try {
                val a = post(path, body, token() ?: return@execute)
                // 409: told already
                if (a.code !in 200..299 && a.code != 409) Journal.add("trakt", "$path: HTTP ${a.code}")
            } catch (t: Throwable) { Journal.add("trakt", "$path: ${t.javaClass.simpleName}") }
        }
    }

    // ---- what is told

    /** a film, or the series of an episode, as the site looks it up: by its numbers when known, else by name and year */
    private fun title(r: VodRef): Map<String, Any?> {
        val year = r.year?.take(4)?.toIntOrNull()
        val ids = listOfNotNull(r.imdbId?.takeIf { it.startsWith("tt") }?.let { "imdb" to it }, r.tmdbId?.toIntOrNull()?.let { "tmdb" to it }).toMap()
        return listOfNotNull("title" to OnlineMeta.cleanTitle(com.thoxy.teluma.data.Vod.shortName(r.name, r.year)).first, year?.let { "year" to it }, if (ids.isEmpty()) null else "ids" to ids).toMap()
    }

    /** an M3U film named as an episode has no number: it is a film for the site */
    private fun isEpisode(r: VodRef) = r.season > 0 || r.episode > 0

    internal fun scrobble(r: VodRef, percent: Double): Map<String, Any?> =
        (if (isEpisode(r)) mapOf("show" to title(r), "episode" to mapOf("season" to r.season, "number" to r.episode)) else mapOf("movie" to title(r))) +
            ("progress" to Math.round(percent * 100) / 100.0)

    /** films and episodes for /sync/history, the episodes under their series and season */
    internal fun history(l: List<VodRef>): Map<String, Any?> {
        val (eps, films) = l.partition { isEpisode(it) }
        return mapOf("movies" to films.map { title(it) }, "shows" to eps.groupBy { title(it) }.map { (show, e) ->
            show + ("seasons" to e.groupBy { it.season }.map { (s, n) -> mapOf("number" to s, "episodes" to n.map { mapOf("number" to it.episode) }) })
        })
    }

    private var now: VodRef? = null

    /** What plays, at [pos] of [dur] ms; [step]: start, pause or stop (past 80 % the site counts it as seen). */
    fun playing(r: VodRef?, step: String, pos: Long, dur: Long) {
        if (r == null || dur <= 0 || !mine || Incognito.hides(vod = true)) return
        // a stop without its start (asked twice when a film is left) tells nothing
        if (step != "start" && now !== r) return
        now = if (step == "stop") null else r
        send("/scrobble/$step", scrobble(r, (pos * 100.0 / dur).coerceIn(0.0, 100.0)))
    }

    fun seen(l: List<VodRef>, on: Boolean) { if (l.isNotEmpty() && mine) send(if (on) "/sync/history" else "/sync/history/remove", history(l)) }

    fun listed(r: VodRef, film: Boolean, on: Boolean) {
        if (mine) send(if (on) "/sync/watchlist" else "/sync/watchlist/remove", mapOf((if (film) "movies" else "shows") to listOf(title(r))))
    }
}
