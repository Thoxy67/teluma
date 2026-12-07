package com.thoxy.teluma.feature.link

/**
 * The streams of an account among the devices of the group: the rules alone, without clocks or network (SlotsTest).
 *
 * A device that wants one more stream of an account first says so ([Hold.pending], a claim), waits a moment, and only
 * opens it if the claim still stands; a stream that plays is a hold. Every device applies the same order to what it
 * knows, so two of them never both keep the last place:
 * - a claim gives way to every stream that plays, and to the claims made before it;
 * - a stream that plays gives way only to streams that play and were taken before it (two devices that opened at the
 *   same moment without hearing each other: the later one lets go).
 * "Before" is the stamp of the claim ([Hold.ts], a clock that only moves forward and follows the group's: a device
 * that has heard a hold always stamps later than it), then the device's id, then the hold's.
 */
object Slots {
    /** One stream a device holds or asks for: account (hashed), channel key, what it is. */
    class Hold(val acct: String, val ch: String?, val title: String, val vod: Boolean = false,
               /** which of the device's streams: the player, a multiview screen, a recording */
               val id: String = "",
               /** when its place was asked for */
               val ts: Long = 0,
               /** asked for, not opened yet */
               val pending: Boolean = false)

    private fun before(a: Hold, aDev: String, b: Hold, bDev: String): Boolean =
        if (a.ts != b.ts) a.ts < b.ts else if (aDev != bDev) aDev < bDev else a.id < b.id

    /** [o], of device [dev], comes before [h], of device [me], for the account's places */
    private fun ahead(o: Hold, dev: String, h: Hold, me: String): Boolean =
        o.acct == h.acct && if (h.pending) !o.pending || before(o, dev, h, me) else !o.pending && before(o, dev, h, me)

    /**
     * Whether [h], a stream or a claim of device [me], has a place among the [limit] the account allows (0 or less:
     * no limit), with this device's other streams and claims ([own]) and what the other devices say ([others]).
     */
    fun keeps(limit: Int, me: String, h: Hold, own: Collection<Hold>, others: Map<String, List<Hold>>): Boolean {
        if (limit <= 0) return true
        var n = own.count { it !== h && ahead(it, me, h, me) }
        for ((dev, list) in others) n += list.count { ahead(it, dev, h, me) }
        return n < limit
    }

    /** Streams and claims of [acct], here ([own]) and on the other devices. */
    fun count(acct: String, own: Collection<Hold>, others: Map<String, List<Hold>>): Int =
        own.count { it.acct == acct } + others.values.sumOf { l -> l.count { it.acct == acct } }

    /**
     * The limit of an account as the group knows it: this device's ([own], [ownByHand]: set in the playlist's
     * settings) and what the others say (streams, set by hand). A limit set by hand wins over what a provider says
     * (the smallest of them); else the smallest known. 0: none known.
     */
    fun limit(own: Int, ownByHand: Boolean, said: Collection<Pair<Int, Boolean>>): Int {
        val all = said + (own to ownByHand)
        return all.filter { it.second && it.first > 0 }.minOfOrNull { it.first } ?: all.filter { it.first > 0 }.minOfOrNull { it.first } ?: 0
    }

    /**
     * What names an account: its server and its login, whatever the kind of playlist (the same Xtream account added
     * as an M3U address on another device is the same account); without a login, the playlist's address.
     */
    fun account(type: Int, url: String, user: String): String {
        val u = url.trim()
        val host = u.substringAfter("://").substringBefore('/').substringBefore('?').substringAfterLast('@').lowercase()
        val login = user.trim().ifEmpty { USERNAME.find(u)?.groupValues?.get(1).orEmpty() }
        return if (login.isNotEmpty() && host.isNotEmpty()) "$host|$login" else "$type|${u.trimEnd('/').lowercase()}"
    }

    private val USERNAME = Regex("[?&]username=([^&#]+)")

    private fun hostOf(u: String) = u.trim().substringAfter("://").substringBefore('/').substringBefore('?').substringAfterLast('@').lowercase()

    /**
     * Whether the stream address [stream] is one of the playlist at [plUrl] with login [plUser]: the same server and that
     * login in its path (/user/pass/) or its query (username=). Without a login, never (no account told apart).
     */
    fun streamOf(plUrl: String, plUser: String, stream: String): Boolean {
        val host = hostOf(stream)
        if (host.isEmpty() || hostOf(plUrl) != host) return false
        val login = plUser.trim().ifEmpty { USERNAME.find(plUrl)?.groupValues?.get(1).orEmpty() }
        return login.isNotEmpty() && ("/$login/" in stream || "username=$login&" in "$stream&")
    }
}
