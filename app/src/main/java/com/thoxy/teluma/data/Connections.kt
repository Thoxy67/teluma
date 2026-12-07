package com.thoxy.teluma.data

import com.thoxy.teluma.App
import com.thoxy.teluma.R

/**
 * The account's simultaneous connections (Teluma addition): an Xtream account says how many streams it allows at once
 * (user_info.max_connections); any playlist can be given a limit by hand in its settings. Every stream that counts
 * (the player's, a multiview screen's, a recording's) takes its place before it opens, among this device's streams
 * and those of the linked devices: [com.thoxy.teluma.feature.link.Link.acquire]. This is what the limit is.
 */
object Connections {
    private val INFO = Regex("⇄\\s*(\\d+)")

    /** Connections the account allows; 0 = no limit known or none applies (M3U, Stalker, Jellyfin). */
    fun limit(pl: Playlist?): Int {
        // Jellyfin: as many streams as wanted
        if (pl == null || pl.type == Playlist.TYPE_JELLYFIN) return 0
        // set by hand in the playlist's settings (any kind of playlist: an M3U account has a limit too, unsaid)
        App.prefs.plInt(pl.id, "max_conn_user", 0).takeIf { it > 0 }?.let { return it }
        if (pl.type != Playlist.TYPE_XTREAM) return 0
        val stored = App.prefs.plInt(pl.id, "max_conn", -1)
        if (stored >= 0) return stored
        // playlists updated before this was stored: the account line shown in Settings carries it ("⇄ 2")
        return INFO.find(pl.info)?.groupValues?.get(1)?.toIntOrNull() ?: 0
    }

    /** the limit of [pl] was set by hand in its settings (it wins over what a provider says, for every linked device) */
    fun byHand(pl: Playlist): Boolean = App.prefs.plInt(pl.id, "max_conn_user", 0) > 0

    /** "Connection limit reached (account maximum: N)" */
    fun refusal(limit: Int): String = App.app.getString(R.string.conn_limit, limit)
}
