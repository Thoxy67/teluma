package com.thoxy.teluma.data

import com.thoxy.teluma.App
import com.thoxy.teluma.R

/**
 * The account's simultaneous connections (Teluma addition): an Xtream account says how many streams it allows at once
 * (user_info.max_connections). Multiview screens and recordings, which each open a stream of their own, stop at that
 * number with a message instead of making the provider cut another stream. M3U and Stalker playlists are not limited.
 */
object Connections {
    /** Who holds a stream of which playlist: pure bookkeeping, tested on its own. */
    class Ledger {
        private val holders = LinkedHashMap<String, Long>()
        fun hold(id: String, pl: Long) { holders[id] = pl }
        fun release(id: String) { holders.remove(id) }
        /** streams of [pl] in use, [except] left out (the holder that changes its channel) */
        fun count(pl: Long, except: String? = null) = holders.count { it.value == pl && it.key != except }
        /** one more stream for [id] stays within [limit] (0 or less: no limit), counting [extra] streams held elsewhere */
        fun allows(limit: Int, pl: Long, id: String, extra: Int = 0) = limit <= 0 || count(pl, id) + extra + 1 <= limit
    }

    private val ledger = Ledger()
    private val INFO = Regex("⇄\\s*(\\d+)")

    /** Connections the account allows; 0 = no limit known or none applies (M3U, Stalker, Jellyfin). */
    fun limit(pl: Playlist?): Int {
        if (pl == null || pl.type != Playlist.TYPE_XTREAM) return 0
        val stored = App.prefs.plInt(pl.id, "max_conn", -1)
        if (stored >= 0) return stored
        // playlists updated before this was stored: the account line shown in Settings carries it ("⇄ 2")
        return INFO.find(pl.info)?.groupValues?.get(1)?.toIntOrNull() ?: 0
    }

    fun limit(plId: Long): Int = limit(Repo.active[plId] ?: Repo.playlists().firstOrNull { it.id == plId })

    /** Takes a stream for [id] if the account has room; false = refused (the caller says [refusal]). */
    fun tryHold(id: String, pl: Long, limit: Int, extra: Int = 0): Boolean = synchronized(ledger) {
        if (!ledger.allows(limit, pl, id, extra)) return false
        ledger.hold(id, pl); true
    }

    fun release(id: String) = synchronized(ledger) { ledger.release(id) }

    /** Streams of [pl] held by multiview screens and recordings. */
    fun inUse(pl: Long, except: String? = null) = synchronized(ledger) { ledger.count(pl, except) }

    /** "Connection limit reached (account maximum: N)" */
    fun refusal(limit: Int): String = App.app.getString(R.string.conn_limit, limit)
}
