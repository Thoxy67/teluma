package com.thoxy.teluma.player

import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Group
import com.thoxy.teluma.data.Program

/** What is playing: a live channel, a catch-up programme or a movie/episode. */
class Playing(
    val kind: Int,
    val title: String,
    val url: String,
    val channel: Channel? = null,
    val program: Program? = null,
    val group: Group? = null,
    val resumeKey: String? = null,
    val img: String? = null,
    val subtitle: String? = null,
    var startMs: Long = 0,
    val next: (() -> Playing?)? = null,
    /** an episode: the one before it (null for a movie or a channel) */
    val prev: (() -> Playing?)? = null,
    /** catch-up: where in the programme (ms) the archive stream starts; the position on screen is this plus the engine's */
    val base: Long = 0,
    /** Teluma addition: a live channel played in place of [fallbackOf], whose playlist failed (the same channel elsewhere) */
    val fallbackOf: Channel? = null,
    /** "<playlist>/<key>" of the sources tried for [fallbackOf] so far */
    val tried: Set<String> = emptySet(),
    /** catch-up: the other plausible archive addresses, tried in turn when [url] fails */
    val alternates: List<String> = emptyList(),
    /** a movie or an episode: what names it outside the playlist (intro of its series, online subtitles) */
    val vod: VodRef? = null,
    /** touch player: the episodes of the season of this episode, each ready to play (null for a movie or a channel) */
    val episodes: (() -> List<Playing>)? = null,
    /** touch player: what is known of a movie (plot, cast) to show under the video held upright */
    val about: String? = null,
    /** linked devices: the name of the device whose relay this channel is watched through (null: straight from the provider) */
    val via: String? = null,
    /**
     * a movie or an episode: the playlist it comes from (its account takes the stream's place: an address on another
     * server than the playlist's says nothing of it)
     */
    val pl: Long? = null,
    /**
     * a film or an episode watched through a relay ([via]): what its device knows it by, which is this device's own key
     * for it when [pl] is the same account (its resume point, and the way to play it here)
     */
    val relayKey: String? = null,
) {
    /** the parental PIN was given for it, or not needed (see [Playback.play]): its retries do not ask again */
    var admitted = false
    /** played here as it is: not sent to a TV (remote mode) nor asked of the device whose relay plays (see Host.redirect) */
    var direct = false
    /** A catch-up whose address failed: the same programme at its next plausible address, null when none is left. */
    fun nextArchive(): Playing? =
        if (kind != CATCHUP || alternates.isEmpty()) null
        else Playing(kind, title, alternates[0], channel, program, group, base = base, alternates = alternates.drop(1))

    companion object {
        const val LIVE = 0
        const val CATCHUP = 1
        const val VOD = 2
    }
}

/**
 * A movie or an episode as the Teluma additions need it: [series] names the series ([com.thoxy.teluma.feature.seriesId],
 * null for a movie), [name] is the movie's or the series' name, [season] / [episode] 0 for a movie.
 */
class VodRef(val series: String?, val name: String, val year: String?, val season: Int = 0, val episode: Int = 0,
    /** the movie's or the series' IMDb / TMDB ids when known (skip segments of IntroDB, subtitles) */
    val imdbId: String? = null, val tmdbId: String? = null)
