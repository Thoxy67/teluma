package com.thoxy.teluma.data

import com.thoxy.teluma.App
import com.thoxy.teluma.R

/**
 * The account's simultaneous connections (Teluma addition): an Xtream account says how many streams it allows at once
 * (user_info.max_connections, also read for an M3U address of an Xtream account); any playlist can be given a limit by
 * hand, when it is added or in its settings, 0 meaning "no limit" (the user's choice alone). A limit nobody knows is
 * taken as one stream ([com.thoxy.teluma.feature.link.Slots.UNKNOWN]): a provider's limit is never gone over by a
 * guess. Every stream that counts (the player's, a multiview screen's, a recording's) takes its place before it
 * opens, among this device's streams and those of the linked devices:
 * [com.thoxy.teluma.feature.link.Link.acquire]. This is what the limit is.
 *
 * Stored per playlist: `conn_user` (set by hand: absent or -1 none, 0 no limit, n) and `max_conn` (what the provider
 * said, only ever a positive number: an answer without it keeps what was known).
 */
object Connections {
    private val INFO = Regex("⇄\\s*(\\d+)")

    /** set by hand in the playlist's settings: null none, 0 no limit, n */
    fun hand(pl: Playlist): Int? = App.prefs.plInt(pl.id, "conn_user", -1).takeIf { it >= 0 }

    fun setHand(pl: Long, n: Int?) = App.prefs.plPut(pl, "conn_user", n?.coerceIn(0, 99) ?: -1)

    /** what the provider said (positive), null when it said nothing usable */
    fun said(pl: Playlist): Int? = said(App.prefs.plInt(pl.id, "max_conn", -1), pl.info)

    /** The limit this device knows for [pl] (null: nobody said it; 0: none). */
    fun known(pl: Playlist?): Int? {
        // Jellyfin: as many streams as wanted
        if (pl == null || pl.type == Playlist.TYPE_JELLYFIN) return 0
        return hand(pl) ?: said(pl)
    }

    /** Connections the account allows, as this device knows it; 0 = no limit (set so by hand, or Jellyfin). */
    fun limit(pl: Playlist?): Int = known(pl) ?: com.thoxy.teluma.feature.link.Slots.UNKNOWN

    /** the limit of [pl] was set by hand in its settings (it wins over what a provider says, for every linked device) */
    fun byHand(pl: Playlist): Boolean = hand(pl) != null

    /** nobody knows the limit of [pl]: one stream is assumed */
    fun assumed(pl: Playlist): Boolean = known(pl) == null

    /** what the provider said: the stored value, else the account line of playlists updated before it was stored ("⇄ 2") */
    internal fun said(stored: Int, info: String): Int? = stored.takeIf { it > 0 } ?: INFO.find(info)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }

    /**
     * user_info.max_connections as a panel writes it ("1", 1, 1.0, "1.0", " 2 "): a positive count, else null (missing,
     * null, empty, garbage, 0 or below: not said; a panel's "0" is not taken as "no limit", only the user decides that).
     */
    fun parse(v: Any?): Int? {
        val t = Json.text(v)?.trim() ?: return null
        val n = t.toIntOrNull() ?: t.toDoubleOrNull()?.takeIf { !it.isNaN() && it < 1000 }?.toInt() ?: return null
        return n.takeIf { it > 0 }
    }

    /** What to keep after an update whose answer said [said]: a known limit is never replaced by nothing. */
    fun next(old: Int?, said: Int?): Int? = said ?: old

    /** Stores what an update read ([parse]); nothing when it read nothing. */
    fun store(pl: Long, said: Int?) { if (said != null) App.prefs.plPut(pl, "max_conn", said) }

    /** "Connection limit reached (account maximum: N)" */
    fun refusal(limit: Int): String = App.app.getString(R.string.conn_limit, limit)
}
