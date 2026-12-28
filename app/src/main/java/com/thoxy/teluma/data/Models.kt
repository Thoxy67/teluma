package com.thoxy.teluma.data

import com.thoxy.teluma.App

class Playlist(
    val id: Long,
    var name: String,
    val type: Int,          // TYPE_M3U, TYPE_XTREAM, TYPE_STALKER or TYPE_JELLYFIN
    val url: String,        // M3U url/uri, Xtream server, Stalker portal or Jellyfin server
    val user: String,       // Stalker: MAC address of the box; Jellyfin: user name
    val pass: String,       // Stalker: optional login, device ids and serial number (Stalker.Options.pack); Jellyfin: Jellyfin.Account.pack
    var epg: String,        // extra EPG urls from the user, separated by spaces/newlines
    var epgAuto: String,    // EPG url advertised by the playlist (url-tvg) or xmltv.php
    var updated: Long,
    var epgUpdated: Long,
    var info: String,       // account info (Xtream expiry...)
    val opts: Int = 3,      // OPT_LIVE | OPT_VOD
) {
    val withLive get() = (opts and OPT_LIVE) != 0
    val withVod get() = (opts and OPT_VOD) != 0

    /** the account, with the time zone of its panel and the live format chosen for it (see Xtream.login) */
    val xtream get() = if (type == TYPE_XTREAM) Xtream(url, user, pass, App.prefs.xtZone(id),
        Xtream.pickFormat(App.prefs.xtFormat(id), App.prefs.xtAllowed(id))) else null
    val stalker get() = if (type == TYPE_STALKER) Stalker.of(url, user, pass) else null
    val isJellyfin get() = type == TYPE_JELLYFIN
    /** it brings TV channels: every kind of playlist but a Jellyfin account whose server has no live TV (see JellyfinSync.live) */
    val hasTv get() = !isJellyfin || App.prefs.plInt(id, "jf_tv", 0) > 0

    /** the playlist's own guide address(es) (url-tvg, xmltv.php) */
    fun autoSources(): List<String> = epgAuto.split(' ', ',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    /** addresses the user assigned to this playlist */
    fun userSources(): List<String> = epg.split(' ', '\n', ',', ';').map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    /**
     * Sources assigned to this playlist, by priority: its own guide (unless switched off in its EPG sources) and the
     * ones the user assigned; Change sources priority reorders them.
     */
    fun epgSources(): List<String> {
        val off = App.prefs.plStr(id, "epg_off").split('\n').toSet()
        val l = (userSources() + autoSources().filter { it !in off }).distinct()
        val pos = App.prefs.plStr(id, "epg_order").split('\n').withIndex().associate { it.value to it.index }
        return l.sortedBy { pos[it] ?: Int.MAX_VALUE }
    }

    companion object {
        const val TYPE_M3U = 0
        const val TYPE_XTREAM = 1
        const val TYPE_STALKER = 2
        /** a Jellyfin account (Teluma addition): its movie and series libraries, see JellyfinSync */
        const val TYPE_JELLYFIN = 3
        const val OPT_LIVE = 1
        const val OPT_VOD = 2
    }
}

/** The categories a panel lists a channel or a title in beside the first one, as the "also" column keeps them. */
internal object Also {
    /** the ASCII unit separator: no category name holds one */
    private const val SEP = '\u001F'
    fun pack(groups: List<String>): String? = if (groups.isEmpty()) null else groups.joinToString(SEP.toString())
    fun unpack(s: String?): List<String> = if (s.isNullOrEmpty()) emptyList() else s.split(SEP)
}

class Channel(
    val id: Long,
    val num: Int,
    var name: String,       // as shown: the playlist's name, or the one given in the channel options
    /** logo given by the playlist (tvg-logo, stream_icon...) */
    val playlistLogo: String?,
    var group: String,      // key of its group: the playlist's, or the one it was moved to
    val url: String,
    var epg: String,        // lowercased XMLTV channel id ("" = none)
    var catchup: String?,   // default / append / shift / flussonic / xc / stalker
    var catchupDays: Int,
    val catchupSrc: String?,
    val sid: String?,       // Xtream stream id, Stalker channel id
    val key: String,        // stable key for favorites / recents across refreshes
    /** "ua" column: a user agent, or the playlist's stream options as JSON ([StreamOpts.encode]) */
    stored: String?,
    /** tvg-name of an M3U channel: the guide matches it before [name] (often decorated: "FR | TF1 FHD") */
    val tvgName: String? = null,
    /** the other categories the panel lists it in, after [group]; none once it was moved to a group by hand */
    var also: List<String> = emptyList(),
) {
    /** headers, DRM, manifest type and tvg-shift the playlist gives the channel */
    var opts: StreamOpts? = StreamOpts.decode(stored); private set
    val ua: String? get() = opts?.userAgent
    @JvmField var fav = false
    /** id of the playlist it comes from (several playlists can be on at once) */
    @JvmField var pl = 0L
    /** logo drawn everywhere: the playlist's, the EPG's or the logos folder's, as Appearance > Logos asks (see Logos) */
    @JvmField var logo: String? = playlistLogo
    /** name in the playlist */
    val origName: String = name
    /** minutes added to the programme times (channel options, else group options) */
    @JvmField var epgOffset = 0
    val hasCatchup get() = catchupDays > 0 && catchup != null
    /** every group it is in, the one it is filed under first */
    val groups: List<String> get() = if (also.isEmpty()) listOf(group) else listOf(group) + also
    /** one of its groups at least is [test] */
    inline fun anyGroup(test: (String) -> Boolean): Boolean = test(group) || also.any(test)

    /** The channel as the playlist gives it, once more: what the user's options change of one is not in the other. */
    fun fresh() = Channel(id, num, origName, playlistLogo, group, url, epg, catchup, catchupDays, catchupSrc, sid, key, null, tvgName, also)
        .also { it.opts = opts; it.pl = pl }
    /** the same channel of the same playlist, whichever read of the lists each comes from ([key] alone may be in two playlists) */
    fun same(o: Channel?) = o != null && (o === this || o.key == key && o.pl == pl)
}

class Program(@JvmField val start: Long, @JvmField val stop: Long, @JvmField val title: String) {
    fun isNow(now: Long) = start <= now && now < stop
    fun progress(now: Long) = ((now - start).toFloat() / (stop - start).coerceAtLeast(1)).coerceIn(0f, 1f)
}

/**
 * [key] names the group in what is stored about it (flags, options): the playlist's group name, "*all" / "*fav" / "*recent"
 * for the categories. [name] is what is shown (the user may rename a group). [created] = made by the user.
 */
class Group(val name: String, val channels: List<Channel>, val special: Int = 0, val key: String = name, val created: Boolean = false,
            /** playlist it belongs to; [ALL_PLAYLISTS] for the section of all of them */
            val pl: Long = 0) {
    val isHeader get() = special == HEADER
    companion object {
        /** the heading of a playlist (or of "All playlists") in the lists of groups when several playlists are on */
        const val HEADER = 4
        const val ALL_PLAYLISTS = -2L
        const val KEY_ALL = "*all"
        const val KEY_FAV = "*fav"
        const val KEY_RECENT = "*recent"
        const val ALL = 1
        const val FAV = 2
        const val RECENT = 3
    }
}

/** A movie, a series (kind 1) or an episode of an M3U series (kind 2). */
class Vod(
    val id: Long,
    val kind: Int,
    val name: String,
    val img: String?,
    val group: String,
    val url: String?,
    val sid: String?,
    val ext: String?,       // Xtream: container extension; Stalker: the details that came with the list (JSON)
    val rating: String?,
    val year: String?,
    val series: String?,
    val season: Int,
    val episode: Int,
    /** the other categories the panel lists it in, after [group] */
    val also: List<String> = emptyList(),
) {
    val key get() = "v:" + (sid ?: url ?: name)
    /** every category it is in, the first one first */
    val groups: List<String> get() = if (also.isEmpty()) listOf(group) else listOf(group) + also
    /** playlist it comes from */
    @JvmField var pl = 0L
    /** when the provider added it (seconds), 0 when it does not say */
    @JvmField var added = 0L
    /** its genres when the list names them, as the source writes them ([VodFilter.genresOf]) */
    @JvmField var genre: String? = null
    /** its number at TMDB when the list says it (0: not), which tells two films of one name apart ([Versions]) */
    @JvmField var tmdb = 0
    val tmdbId: String? get() = if (tmdb > 0) tmdb.toString() else null
    /** stored by the list update ([FilmName]); null on a list stored before, and on a title kept in My list */
    @JvmField var fk: String? = null
    val filmKey: String get() = fk ?: FilmName.parse(series ?: name, year?.trim()?.take(4)?.toIntOrNull() ?: 0).key.also { fk = it }
    /** picked on a wall that shows one card per film: its page may open on another version ([Versions]) */
    @JvmField var film = false

    companion object {
        /** the last added first; a list without dates grows at its end */
        fun lastAdded(l: List<Vod>): List<Vod> = if (l.any { it.added > 0 }) l.sortedByDescending { it.added } else l.asReversed()

        const val MOVIE = 0
        const val SERIES = 1
        const val EPISODE = 2

        private val trailingYear = Regex("""^(.*?\S)\s*(?:[(\[]\s*((?:19|20)\d{2})\s*[)\]]|[-\u2013|]\s*((?:19|20)\d{2}))\s*$""")

        /**
         * [name] without the year it ends with ("Dune (2021)", "Dune [2021]", "Dune - 2021") when that year is [year]:
         * for the cards and pages that show the year beside the name, where it was written twice and cut the name short.
         */
        fun shortName(name: String, year: String?): String {
            if (year.isNullOrBlank()) return name
            val m = trailingYear.find(name) ?: return name
            val y = m.groupValues[2].ifEmpty { m.groupValues[3] }
            return if (y == year.trim().take(4)) m.groupValues[1].trimEnd('-', '\u2013', '|', ' ').ifBlank { name } else name
        }
    }
}

class Episode(val id: String, val season: Int, val num: Int, val title: String, val url: String, val plot: String?, val img: String?, val durationSec: Int) {
    val key get() = "e:$url"
}

class VodInfo(val plot: String?, val genre: String?, val cast: String?, val director: String?, val duration: String?, val backdrop: String?, val year: String?, val rating: String?,
    /** length in seconds when the server gives it (0 = unknown), YouTube id or URL of the trailer */
    val durationSec: Int = 0, val trailer: String? = null,
    /** ratings of other sites ("IMDb 8.8  •  RT 87%"), from the viewer's own OMDb key (Teluma addition) */
    val ratings: String? = null,
    /** the title's ids at IMDb ("tt0903747") and TMDB when the source gives them: a series' own for a series */
    val imdbId: String? = null, val tmdbId: String? = null,
    /** languages of the audio and subtitle tracks, "Français, English" (Jellyfin) */
    val audio: String? = null, val subs: String? = null)

class SeriesInfo(val info: VodInfo, val seasons: Map<Int, List<Episode>>)

class Progress(val key: String, val pos: Long, val dur: Long, val title: String, val img: String?, val url: String,
               /** the playlist it is kept under (0: not read from the database) */
               val pl: Long = 0) {
    /** less than 3 minutes left: seen (the reference then offers the next episode, and no "Resume") */
    val watched get() = dur > 0 && dur - pos < 180_000
    /** "Resume" is offered: past the first 40 seconds and not seen */
    val resumable get() = pos >= 40_000 && !watched
    /** minutes left to watch, of a title that can be resumed; 0 when that is not known */
    val minutesLeft get() = if (dur > 0 && resumable) ((dur - pos + 59_999) / 60_000).toInt() else 0
    /** how far, for the bar of an episode card; -1 when the length is unknown */
    val fraction get() = if (dur > 0) (pos.toFloat() / dur).coerceIn(0f, 1f) else -1f
}
