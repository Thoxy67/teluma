package com.thoxy.teluma.feature

import com.thoxy.teluma.App
import com.thoxy.teluma.data.Jellyfin
import com.thoxy.teluma.data.JellyfinSync
import com.thoxy.teluma.data.Json
import com.thoxy.teluma.data.MediaSegment
import com.thoxy.teluma.player.Playing
import com.thoxy.teluma.player.VodRef
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** What is known about the parts of an episode to skip: the segments, and the types confirmed absent ("no intro"). */
class SegmentSet(val segments: List<MediaSegment>, val absent: Set<Int> = emptySet()) {
    val isEmpty get() = segments.isEmpty() && absent.isEmpty()
    companion object { val NONE = SegmentSet(emptyList()) }
}

/**
 * introdb.app (Teluma addition, behind Settings > Other > VOD > search segments online, off by default): the
 * community's intro / recap / credits timestamps of an episode or a movie, by IMDb id. Reads need no key; sharing
 * the viewer's own mark needs their IntroDB API key (X-API-Key) and is only done when they ask for it.
 */
object IntroDb {
    const val API = "https://api.introdb.app"

    fun url(imdbId: String, season: Int, episode: Int): String =
        DevApi.base("introdb", API) + "/segments?imdb_id=" + com.thoxy.teluma.util.Http.enc(imdbId) +
            (if (season > 0 || episode > 0) "&season=$season&episode=$episode" else "&is_movie=true")

    private fun seg(type: Int, o: Map<String, Any?>?): MediaSegment? {
        o ?: return null
        val a = (o["start_ms"] as? Number)?.toLong() ?: (o["start_sec"] as? Number)?.let { (it.toDouble() * 1000).toLong() } ?: return null
        val b = (o["end_ms"] as? Number)?.toLong() ?: (o["end_sec"] as? Number)?.let { (it.toDouble() * 1000).toLong() } ?: return null
        return MediaSegment(type, a, b).takeIf { b > a }
    }

    /**
     * A /segments answer: intro, recap, outro (credits) and post_credits (the scene after the credits: also ends the
     * episode, offered like the credits). A no_* flag says the community confirmed there is none.
     */
    fun parse(m: Map<String, Any?>?): SegmentSet {
        m ?: return SegmentSet.NONE
        val absent = HashSet<Int>()
        if (m["no_intro"] == true) absent += MediaSegment.INTRO
        if (m["no_recap"] == true) absent += MediaSegment.RECAP
        if (m["no_outro"] == true) absent += MediaSegment.CREDITS
        val l = listOfNotNull(
            seg(MediaSegment.INTRO, m["intro"].asMap()).takeIf { MediaSegment.INTRO !in absent },
            seg(MediaSegment.RECAP, m["recap"].asMap()).takeIf { MediaSegment.RECAP !in absent },
            seg(MediaSegment.CREDITS, m["outro"].asMap()).takeIf { MediaSegment.CREDITS !in absent },
            seg(MediaSegment.CREDITS, m["post_credits"].asMap()),
        ).sortedBy { it.startMs }
        return SegmentSet(l, absent)
    }

    /** The body of a submission of the viewer's intro mark (seconds), as the API takes it. */
    fun submission(ref: VodRef, imdbId: String, startMs: Long, endMs: Long): Map<String, Any?> = linkedMapOf<String, Any?>(
        "segment_type" to "intro", "imdb_id" to imdbId,
    ).apply {
        if (ref.season > 0 || ref.episode > 0) { put("season", ref.season); put("episode", ref.episode) } else put("is_movie", true)
        put("start_sec", startMs / 1000.0); put("end_sec", endMs / 1000.0)
        ref.tmdbId?.toLongOrNull()?.let { put("tmdb_id", it) }
    }

    /** Shares the viewer's intro mark (network, off the UI thread); throws with the server's words when refused. */
    fun submit(ref: VodRef, imdbId: String, startMs: Long, endMs: Long) {
        val key = ApiKeys.introDb
        if (key.isEmpty()) throw IOException("no key")
        val c = URL(DevApi.base("introdb", API) + "/submit").openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 8_000; c.readTimeout = 15_000
            c.setRequestProperty("X-API-Key", key); c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("Accept", "application/json"); c.setRequestProperty("User-Agent", MetaCache.userAgent)
            c.outputStream.use { it.write(Json.write(submission(ref, imdbId, startMs, endMs)).toString().toByteArray()) }
            val code = c.responseCode
            if (code !in 200..299) {
                val body = c.errorStream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
                val msg = runCatching { Json.parse(body).asMap()?.let { it.text("error") ?: it.text("message") } }.getOrNull()
                throw IOException(msg ?: "HTTP $code")
            }
        } finally { c.disconnect() }
    }
}

/** Where the skip segments of what plays come from, in order: the Jellyfin server, then IntroDB (the viewer's mark is the player's last resort). */
object SkipSources {
    /** Settings > Other > VOD: look the segments up on IntroDB (sends the title's IMDb id there), off by default */
    var online: Boolean
        get() = App.prefs.b("vod_seg_online", false)
        set(v) = App.prefs.setB("vod_seg_online", v)

    /** The segments of [p] (network: off the UI thread). */
    fun find(p: Playing): SegmentSet {
        if (Jellyfin.isUrl(p.url)) JellyfinSync.segments(p.url).takeIf { it.isNotEmpty() }?.let { return SegmentSet(it) }
        val ref = p.vod ?: return SegmentSet.NONE
        if (!online) return SegmentSet.NONE
        val imdb = imdbOf(ref) ?: return SegmentSet.NONE
        return try { IntroDb.parse(MetaCache.json(IntroDb.url(imdb, ref.season, ref.episode), emptyMap())) } catch (_: Throwable) { SegmentSet.NONE }
    }

    /** The IMDb id of the movie or series of [ref] (network). */
    fun imdbOf(ref: VodRef): String? = ref.imdbId
        ?: OnlineMeta.resolveImdb(ref.season > 0 || ref.episode > 0, ref.name, ref.year, ref.tmdbId)
}
