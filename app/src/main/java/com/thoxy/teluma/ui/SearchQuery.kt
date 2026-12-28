package com.thoxy.teluma.ui

import android.os.CancellationSignal
import com.thoxy.teluma.App
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Epg
import com.thoxy.teluma.data.Playlist
import com.thoxy.teluma.data.Program
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.data.SearchMatch
import com.thoxy.teluma.data.Vod
import com.thoxy.teluma.util.Time

/**
 * One search of the channels, the guide and the films of every playlist that is on, for the TV and the touch search
 * screens. Made on the UI thread (it copies what it needs of [Repo]), its functions run on App.io. A channel locked
 * behind the PIN is left out with its programmes, and so are the films of the hidden categories.
 */
class SearchQuery(text: String, private val signal: CancellationSignal) {
    private val terms = SearchMatch.words(text)
    private val now = Time.now()
    private val primary = Repo.playlist?.id ?: 0L
    private val chans = Repo.channels
    private val barred: Set<Channel> = chans.filterTo(HashSet()) { Repo.isLocked(it) }
    /** the primary playlist first */
    private val playlists: List<Playlist> = (listOfNotNull(Repo.playlist) + Repo.active.values).distinctBy { it.id }

    private fun plOf(c: Channel) = if (c.pl != 0L) c.pl else primary

    /** The channels found by name, the favourites first when the setting asks. */
    fun channels(limit: Int = 60): List<Channel> {
        val found = chans.filter { it !in barred && SearchMatch.matches(it.name, terms) }.sortedBy { it.name.lowercase() }
        return (if (App.prefs.searchFavFirst) found.sortedByDescending { it.fav } else found).take(limit)
    }

    /** The programme each of [l] shows now, from the database: the [Epg] cache belongs to the UI thread. */
    fun onAir(l: List<Channel>): Map<Channel, Program> {
        val out = HashMap<Channel, Program>()
        for ((pl, cs) in l.filter { it.epg.isNotEmpty() }.groupBy { plOf(it) }) {
            val shift = Epg.maxShift(cs)
            val guide = App.db.programs(pl, cs.map { it.epg }.distinct(), now - shift - 1, now + shift + 1)
            for (c in cs) {
                val p = guide[c.epg]?.let { Epg.find(Epg.tidy(it), now - c.epgOffset * 60_000L) } ?: continue
                out[c] = Epg.shifted(p, c)
            }
        }
        return out
    }

    /** The programmes found, by channel in the order of their names; past ones where they can still be watched, or all when the setting asks. */
    fun programs(limit: Int = 3000): List<Pair<Channel, List<Program>>> {
        val found = LinkedHashMap<Channel, ArrayList<Program>>()
        val byPl = chans.groupBy { plOf(it) }
        for (pl in playlists) {
            if (!pl.hasTv) continue
            val own = byPl[pl.id] ?: continue
            // a guide shared by a locked and an open channel shows under the open one
            val byEpg = own.filter { it.epg.isNotEmpty() && it !in barred }.groupBy { it.epg }
            for ((key, raw) in App.db.searchProgramsWords(pl.id, terms, now - 7 * DAY - Epg.maxShift(own), now, limit, signal)) {
                val c = Epg.ownerOf(byEpg[key]) ?: continue
                // the times the guide shows, and the hour the archive is asked for
                val p = Epg.shifted(raw, c)
                if (shown(p, c, now, App.prefs.searchPastNoCatchup)) found.getOrPut(c) { ArrayList() } += p
            }
        }
        return found.entries.sortedBy { it.key.name.lowercase() }.map { it.key to it.value.sortedBy { p -> p.start } }
    }

    /** Films and series (or the episodes of an M3U series) found. */
    fun vods(limit: Int = 1000): List<Vod> = playlists.flatMap { pl ->
        val hidden = App.db.flags(pl.id, "hide")
        App.db.searchVodWords(pl.id, terms, limit, signal).filter { !hiddenVod(it, hidden) && !(com.thoxy.teluma.data.Adult.hidden && it.groups.any(com.thoxy.teluma.data.Adult::isAdult)) }
    }

    companion object {
        private const val DAY = 86_400_000L

        /** in the archive of [c]: a past programme that can be played */
        fun archived(p: Program, c: Channel, now: Long) = p.stop <= now && c.hasCatchup && p.start >= now - c.catchupDays * DAY

        internal fun shown(p: Program, c: Channel, now: Long, pastToo: Boolean) =
            p.stop > now || archived(p, c, now) || (pastToo && !c.hasCatchup)

        /** the sections of the programmes found (the reference 6.0): 0 on now, 1 to come, 2 past */
        const val NOW = 0; const val NEXT = 1; const val PAST = 2
        fun part(p: Program, now: Long) = if (p.stop <= now) PAST else if (p.start <= now) NOW else NEXT
        /** by section; those to come from the nearest, the past ones from the latest */
        fun order(now: Long): Comparator<Program> = compareBy<Program> { part(it, now) }.thenBy { if (it.stop <= now) -it.start else it.start }
        val PARTS = listOf(com.thoxy.teluma.R.string.sr_now, com.thoxy.teluma.R.string.sr_next, com.thoxy.teluma.R.string.catchup)

        /** Every category of the film is hidden; [hidden]: the "hide" flags of its playlist (see Repo.vodCategories) */
        internal fun hiddenVod(v: Vod, hidden: Set<String>) = hidden.isNotEmpty() && v.groups.all { "vg${if (v.kind == Vod.MOVIE) 0 else 1}:$it" in hidden }
    }
}
