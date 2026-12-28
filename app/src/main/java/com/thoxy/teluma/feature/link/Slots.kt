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
 * "Before" is first the group's priority ([Hold.rank], when both devices are in the list), then the stamp of the claim
 * ([Hold.ts], a clock that only moves forward and follows the group's: a device that has heard a hold always stamps
 * later than it), then the device's id, then the hold's. A claim still gives way to every stream that plays, whatever
 * the priority: a device above takes a stream over (it is let go first), it never opens beside it.
 */
object Slots {
    /** One stream a device holds or asks for: account (hashed), channel key, what it is. */
    class Hold(val acct: String, val ch: String?, val title: String, val vod: Boolean = false,
               /** which of the device's streams: the player, a multiview screen, a recording */
               val id: String = "",
               /** when its place was asked for */
               val ts: Long = 0,
               /** asked for, not opened yet */
               val pending: Boolean = false,
               /** the place of its device in the group's priority list as that device has it ([Prio]); null: not listed */
               val rank: Int? = null,
               /**
                * said by a status that is not proven (a wrong signature, perhaps an old copy): it counts against every
                * new stream, but stops none that plays (anyone who knows the group's code could else cut a stream)
                */
               val unsure: Boolean = false) {
        fun asUnsure() = Hold(acct, ch, title, vod, id, ts, pending, rank, unsure = true)
    }

    /** the streams of one device kept at most: what unproven statuses add piles up no further */
    const val MAX_HOLDS = 32

    /** What a device is known to hold ([known]) with what an unproven status of it says ([said]): added, never replacing. */
    fun withUnsure(known: List<Hold>, said: List<Hold>): List<Hold> =
        (known + said.filter { h -> known.none { it.acct == h.acct && it.id == h.id } }.map { it.asUnsure() }).take(MAX_HOLDS)

    /**
     * [a] of device [aDev] comes before [b] of [bDev]: two devices both in the priority list, the one above first (its
     * claim stands, its stream stays: the one below gives way when they crossed); else the stamp, the device, the hold.
     */
    private fun before(a: Hold, aDev: String, b: Hold, bDev: String): Boolean {
        if (aDev != bDev) Prio.above(a.rank, b.rank)?.let { return it }
        return if (a.ts != b.ts) a.ts < b.ts else if (aDev != bDev) aDev < bDev else a.id < b.id
    }

    /** [o], of device [dev], comes before [h], of device [me], for the account's places */
    private fun ahead(o: Hold, dev: String, h: Hold, me: String): Boolean =
        o.acct == h.acct && if (h.pending) !o.pending || before(o, dev, h, me) else !o.pending && !o.unsure && before(o, dev, h, me)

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

    /** the limit taken when nobody knows it (no provider said it, nobody set it): one stream, the safe guess */
    const val UNKNOWN = 1

    /**
     * The limit of an account as the group knows it: this device's ([own], null: not known; [ownByHand]: set in the
     * playlist's settings) and what the others say (streams, set by hand). A limit set by hand wins over what a
     * provider says (the smallest of them; 0 set by hand is "no limit", chosen by the user); else the smallest a
     * provider said; else [UNKNOWN]. 0: no limit.
     */
    fun limit(own: Int?, ownByHand: Boolean, said: Collection<Pair<Int, Boolean>>): Int {
        val all = said + listOfNotNull(own?.let { it to ownByHand })
        val hand = all.filter { it.second && it.first >= 0 }
        if (hand.isNotEmpty()) return hand.filter { it.first > 0 }.minOfOrNull { it.first } ?: 0
        return all.filter { it.first > 0 }.minOfOrNull { it.first } ?: UNKNOWN
    }

    /**
     * What names an account: its login and its password, whatever the server's name, port or kind of playlist (a
     * provider hands out several names for one server; the same Xtream account added as an M3U address on another
     * device is the same account). Without a password, the server (its default port dropped) and the login; without a
     * login, the playlist's address. It is hashed before it leaves the device ([Link.acct]).
     */
    fun account(type: Int, url: String, user: String, pass: String = ""): String {
        val u = url.trim()
        // a portal's or a server's "password" field holds other things (a box's options, a sign-in): not an account's
        val cred = credentials(u, user, if (type == 0 || type == 1) pass else "")
        if (cred != null && cred.second.isNotEmpty()) return "cred|${cred.first}|${cred.second}"
        val host = normHost(u)
        val login = cred?.first.orEmpty()
        return if (login.isNotEmpty() && host.isNotEmpty()) "$host|$login" else "$type|${u.trimEnd('/').lowercase()}"
    }

    /** The name an account had before 1.3 ([account] then hashed): still said beside the new one, for older devices of the group. */
    fun accountV1(type: Int, url: String, user: String): String {
        val u = url.trim()
        val host = u.substringAfter("://").substringBefore('/').substringBefore('?').substringAfterLast('@').lowercase()
        val login = user.trim().ifEmpty { USERNAME.find(u)?.groupValues?.get(1).orEmpty() }
        return if (login.isNotEmpty() && host.isNotEmpty()) "$host|$login" else "$type|${u.trimEnd('/').lowercase()}"
    }

    /**
     * The account ([acctOf]) of a list that names none itself (a plain M3U file or link), as its stream addresses say
     * it: set by [com.thoxy.teluma.data.StreamLogin]. The same account given as Xtream on another device is then the same one.
     */
    @Volatile var fromStreams: (com.thoxy.teluma.data.Playlist) -> String? = { null }

    /** login and password of a playlist: its own fields, else what its address says (get.php?username=, /playlist/U/P), decoded */
    fun credentials(url: String, user: String, pass: String): Pair<String, String>? {
        val u = user.trim()
        if (u.isNotEmpty()) return u to pass
        val a = com.thoxy.teluma.data.XtreamDetect.parse(url)?.takeIf { "get.php" in url.lowercase() || "/playlist/" in url.lowercase() }
        if (a != null) return a.user to a.pass
        return USERNAME.find(url)?.groupValues?.get(1)?.let { dec(it) to "" }
    }

    private val USERNAME = Regex("[?&]username=([^&#]+)")

    private fun dec(s: String) = try { java.net.URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") } catch (_: Exception) { s }

    private fun hostOf(u: String) = u.trim().substringAfter("://").substringBefore('/').substringBefore('?').substringAfterLast('@').lowercase()

    /** the server of an address, lower-case, without the port its scheme takes anyway */
    fun normHost(u: String): String {
        val h = hostOf(u)
        val scheme = u.trim().substringBefore("://", "").lowercase()
        return when {
            scheme == "http" && h.endsWith(":80") -> h.removeSuffix(":80")
            scheme == "https" && h.endsWith(":443") -> h.removeSuffix(":443")
            else -> h
        }
    }

    /**
     * Whether the stream address [stream] is one of the playlist at [plUrl] with login [plUser] (and password
     * [plPass]): its login and password in the stream's path (/user/pass/) or query (username=, password=), on any
     * server; with no password known, the same server and the login. Without a login, never (no account told apart).
     */
    fun streamOf(plUrl: String, plUser: String, stream: String, plPass: String = ""): Boolean {
        val cred = credentials(plUrl, plUser, plPass) ?: return false
        val (login, pass) = cred
        if (login.isEmpty()) return false
        val path = stream.substringAfter("://", "").substringAfter('/', "").substringBefore('?').substringBefore('#')
        val segs = path.split('/').map { dec(it) }
        val q = stream.substringAfter('?', "").split('&').associate { kv -> dec(kv.substringBefore('=')).lowercase() to dec(kv.substringAfter('=', "")) }
        val inPath = (0 until segs.size - 1).any { segs[it] == login && (pass.isEmpty() || segs[it + 1] == pass) }
        val inQuery = q["username"] == login && (pass.isEmpty() || q["password"] == pass)
        if (!inPath && !inQuery) return false
        return pass.isNotEmpty() || normHost(stream) == normHost(plUrl)
    }
}
