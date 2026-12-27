package com.thoxy.teluma.feature

import com.thoxy.teluma.App
import com.thoxy.teluma.data.Episode
import com.thoxy.teluma.data.MediaSegment
import com.thoxy.teluma.data.Progress

// Teluma additions to movies and series (not in the reference): Skip intro, the next episode on the series page,
// "New episodes" on the posters, "Still watching?" after a few episodes that came on by themselves.

/** Small text values by key: the app's preferences, a map in the tests. */
interface KeyStore {
    fun get(k: String): String?
    /** null removes the value */
    fun put(k: String, v: String?)
}

object PrefsStore : KeyStore {
    override fun get(k: String): String? = App.prefs.sv(k)
    override fun put(k: String, v: String?) = App.prefs.setSv(k, v)
}

/** Name of a series in what is kept about it: its playlist and its key ([com.thoxy.teluma.data.Vod.key]). */
fun seriesId(pl: Long, vodKey: String) = "$pl|$vodKey"

/** Where the intro of an episode is, in ms of the file; [endMs] < 0 while only its start was marked. */
class IntroMark(val startMs: Long, val endMs: Long) {
    val complete get() = startMs >= 0 && endMs - startMs >= MIN_MS && endMs - startMs <= MAX_MS

    /** "Skip intro" is offered at [pos]: inside the intro, not in its last second (skipping would gain nothing). */
    fun offers(pos: Long) = complete && pos >= startMs && pos < endMs - 1_000

    fun encode() = "$startMs,$endMs"

    override fun equals(other: Any?) = other is IntroMark && other.startMs == startMs && other.endMs == endMs
    override fun hashCode() = (startMs * 31 + endMs).toInt()
    override fun toString() = "IntroMark($startMs, $endMs)"

    companion object {
        /** shorter than this is no intro (a slip of the key) */
        const val MIN_MS = 3_000L
        /** longer than this is not an intro either (a whole chapter) */
        const val MAX_MS = 15 * 60_000L

        fun decode(s: String?): IntroMark? {
            val p = s?.split(',') ?: return null
            if (p.size != 2) return null
            val a = p[0].toLongOrNull() ?: return null
            val b = p[1].toLongOrNull() ?: return null
            return IntroMark(a, b)
        }
    }
}

/** What "Skip" offers during an episode. */
object Skips {
    /**
     * The segment offered at [pos]: the sources' (Jellyfin MediaSegments / the Intro Skipper plugin, then IntroDB), else the
     * viewer's intro mark of the series when the server knows no intro for this episode.
     */
    fun at(pos: Long, server: List<MediaSegment>, user: IntroMark?, absent: Set<Int> = emptySet()): MediaSegment? {
        server.firstOrNull { it.offers(pos) }?.let { return it }
        // a source that confirmed "no intro" in this episode (IntroDB) wins over the series' mark (a cold open...)
        if (server.any { it.type == MediaSegment.INTRO } || MediaSegment.INTRO in absent || user?.complete != true) return null
        return MediaSegment(MediaSegment.INTRO, user.startMs, user.endMs).takeIf { it.offers(pos) }
    }

    /** Skipped without asking: intros, recaps, previews and ads when [others]; the credits by a choice of their own. */
    fun auto(s: MediaSegment, others: Boolean, credits: Boolean) = if (s.type == MediaSegment.CREDITS) credits else others

    /** The credits run to the end of a film of [durMs]: the next episode follows. Else a scene or a preview comes after them. */
    fun last(s: MediaSegment, durMs: Long) = durMs <= 0 || durMs - s.endMs < AFTER_MS

    /** Where skipping [s] by itself goes: its end, or the film's when nothing is left after the credits (it then ends as usual). */
    fun target(s: MediaSegment, durMs: Long) = if (s.type == MediaSegment.CREDITS && durMs > 0 && last(s, durMs)) maxOf(s.startMs, durMs - 500) else s.endMs

    /** less than this after the credits is no scene (black, a logo) */
    private const val AFTER_MS = 10_000L
}

/** The intro marked by the viewer, once per series ([seriesId]), offered on every episode. */
class IntroMarks(private val store: KeyStore) {
    private fun k(series: String) = "intro|$series"

    fun of(series: String): IntroMark? = IntroMark.decode(store.get(k(series)))

    /** "Intro starts here" at [pos]: an end marked before stays when it still comes after. */
    fun markStart(series: String, pos: Long): IntroMark {
        val old = of(series)
        val end = old?.endMs?.takeIf { it - pos >= IntroMark.MIN_MS } ?: -1
        return IntroMark(pos.coerceAtLeast(0), end).also { store.put(k(series), it.encode()) }
    }

    /** "Intro ends here" at [pos]: from the start marked before, else from the beginning of the file. */
    fun markEnd(series: String, pos: Long): IntroMark {
        val old = of(series)
        val start = old?.startMs?.takeIf { it >= 0 && pos - it >= IntroMark.MIN_MS } ?: 0
        return IntroMark(start, pos).also { store.put(k(series), it.encode()) }
    }

    fun clear(series: String) = store.put(k(series), null)
}

/** The episode the series page offers to go on with. */
object NextUp {
    /**
     * The one played last, or the one after it once it is watched (under 3 minutes left, [Progress.watched]); the first
     * when none was played. [episodes] in the order of the series, [progress] the latest first. After the last episode,
     * the last one (watch it again) until the provider adds more.
     */
    fun of(episodes: List<Episode>, progress: Collection<Progress>): Episode? {
        if (episodes.isEmpty()) return null
        val byKey = episodes.withIndex().associateBy { it.value.key }
        val last = progress.firstOrNull { it.key in byKey } ?: return episodes.first()
        val (i, e) = byKey.getValue(last.key)
        return if (last.watched) episodes.getOrNull(i + 1) ?: e else e
    }

    /** What an episode that played to its end leaves: watched (its whole length), so that the next one is offered. */
    fun ended(key: String, durationMs: Long, title: String, img: String?, url: String) =
        Progress(key, durationMs.coerceAtLeast(1), durationMs.coerceAtLeast(1), title, img, url)
}

/**
 * "New episodes" on the poster of a series the viewer watches: the provider lists more episodes than when the viewer
 * last played one of them. Counts are learnt whenever the series' details are read (page, wall, background check).
 */
class NewEpisodes(private val store: KeyStore) {
    private class State(val seen: Int, val known: Int, val checked: Long)

    private fun k(series: String) = "neweps|$series"
    private fun read(series: String): State {
        val p = store.get(k(series))?.split(',')
        return State(p?.getOrNull(0)?.toIntOrNull() ?: 0, p?.getOrNull(1)?.toIntOrNull() ?: 0, p?.getOrNull(2)?.toLongOrNull() ?: 0)
    }
    private fun write(series: String, s: State) = store.put(k(series), "${s.seen},${s.known},${s.checked}")

    /** An episode of the series plays: what it has now is what the viewer knows. */
    fun watched(series: String, count: Int) {
        if (count <= 0) return
        val s = read(series)
        write(series, State(count, maxOf(count, s.known), s.checked))
    }

    /**
     * The provider has [count] episodes now ([now]: when it was asked). [watching]: the series is in the viewer's
     * history; a series watched before this was kept starts from what it has now (no badge for old episodes).
     */
    fun known(series: String, count: Int, watching: Boolean, now: Long) {
        if (count <= 0) return
        val s = read(series)
        val seen = if (s.seen == 0 && watching) count else s.seen
        write(series, State(seen, count, now))
    }

    fun hasNew(series: String): Boolean = read(series).let { it.seen > 0 && it.known > it.seen }

    /** The background check of a watched series asks the provider again at most every [CHECK_MS]. */
    fun due(series: String, now: Long): Boolean = now - read(series).checked >= CHECK_MS

    fun forget(series: String) = store.put(k(series), null)

    companion object {
        const val CHECK_MS = 6 * 3_600_000L
        /** at most this many watched series are checked in the background when Series opens */
        const val CHECK_MAX = 20
    }
}

/**
 * "Still watching?": after [limit] episodes in a row that started by themselves (autoplay of the next episode) with
 * no key pressed, the next one waits for an answer. Any key resets the count.
 */
class StillWatching(val limit: Int = 3) {
    var autoplays = 0; private set

    fun userActivity() { autoplays = 0 }

    /** An episode ended and the next one would start by itself: true = ask first. */
    fun mustAsk(enabled: Boolean) = enabled && autoplays >= limit

    /** The next episode started by itself. */
    fun autoplayed() { autoplays++ }

    /** The viewer answered "Continue": the count starts again. */
    fun answered() { autoplays = 0 }
}

/** The app's single instances. */
object VodComfort {
    val intros by lazy { IntroMarks(PrefsStore) }
    val newEpisodes by lazy { NewEpisodes(PrefsStore) }
    val stillWatching = StillWatching()
    /** Settings > Other > VOD: intros, recaps, previews and ads skipped without asking (off by default) */
    var autoSkip: Boolean
        get() = App.prefs.b("vod_autoskip", false)
        set(v) = App.prefs.setB("vod_autoskip", v)
    /** Settings > Other > VOD: the credits (endings) too, up to the scene after them or the next episode (off by default) */
    var autoSkipCredits: Boolean
        get() = App.prefs.b("vod_autoskip_credits", false)
        set(v) = App.prefs.setB("vod_autoskip_credits", v)
    /** Settings > Other > VOD > "Still watching?" */
    var askStillWatching: Boolean
        get() = App.prefs.b("vod_still", true)
        set(v) = App.prefs.setB("vod_still", v)
}
