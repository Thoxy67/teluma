package com.thoxy.teluma.feature.link

import com.thoxy.teluma.App
import com.thoxy.teluma.data.Connections
import com.thoxy.teluma.data.Json
import com.thoxy.teluma.data.Playlist
import java.util.concurrent.ConcurrentHashMap

/**
 * Linked devices (Teluma addition): the Teluma devices of one household, joined in a group by a code, that know what
 * each other plays.
 *
 * - The provider's connection limit is shared, and never gone over: every stream of an account with a limit (the
 *   player's, a multiview screen's, a recording's) takes its place through [acquire] before it opens, among the
 *   streams of all the devices ([Slots]). A device that finds no place offers to take the stream over from the one
 *   that holds it (that one stops and says who took it), or to watch through it on the same network. A device that
 *   cannot reach the group opens nothing, and lets go of what it plays before the others stop counting it.
 * - A live channel can be served again on the local network ([RelaySession]): one connection, several screens.
 *
 * Messages (small JSON, sealed with the group key) go both ways at once: straight to the devices of the same network
 * ([LinkLan]) and through Nostr relays ([Nostr]) for the ones away from home. The video only ever goes over the local
 * network. See docs/link.md.
 *
 * Wire: `{v:1, t, from, s, n, at, ...}` (`s` the sender's session, `n` its counter: a message seen by both ways is
 * handled once; `at` the sender's clock: a status older than the last one heard, come late by the slower way, and an
 * order far older than what its sender said last, are dropped). Types:
 * - `st {name, lan?, holds:[{a, c?, ti, k, i, ts, p?}], lim:[{a, n, u}], via?, tv, q?}`: a device's status, every
 *   [STATUS_MS] and on each change: its streams (`i` which one, `ts` when its place was asked for, `p` asked for and
 *   not opened yet: see [Slots]), the limits of the accounts it knows, and `q` when it wants everyone's status now
 *   (it has just come, or come back).
 * - `take {to, a, rid}` → `took {to, rid, ok}`: let one stream of account `a` go.
 * - `rq {to, a, c, rid}` → `rs {to, rid, ok, path?}`: serve me channel `c` on the local network.
 * - `re {c}`: the relay of channel `c` ended. `bye {}`: leaving the group.
 * - `plq {to, rid, pub}` → `pls {to, rid, ok, pub?, data?}`: a device's playlists, given only once someone accepts on
 *   it, sealed a second time with a key of this transfer alone (ECDH of two fresh P-256 keys: what a relay kept cannot
 *   be opened later, even with the group's code).
 * - `cast {to, rid, item, pos}` → `casted {to, rid, how}`: play this here (a phone sending its channel or film to a TV):
 *   `how` own (found in the TV's playlists), relay (through the sender's relay), none.
 * - `key {to, k, long?}`, `text {to, s}`: a phone or tablet used as the remote of a TV of the group (straight over the
 *   local network when the TV is on it, else through Nostr).
 */
object Link {
    const val STATUS_MS = 25_000L
    /** a device not heard from for this long is away */
    const val ONLINE_MS = 70_000L
    /**
     * The streams of a device not heard from still count for this long: longer than [FENCE_MS], after which that
     * device, if it is only cut off from the group, has let them go by itself.
     */
    const val HOLD_MS = 100_000L
    /** a device whose status reached nobody for this long lets its streams go (the others are about to stop counting them) */
    const val FENCE_MS = 70_000L
    /** after asking everyone's status (the group's ways just came up), the answers are waited for this long */
    const val SYNC_MS = 1_500L
    /** a claim stands this long before the stream opens: the time for another device's claim to cross it */
    const val CLAIM_MS = 1_200L
    /** the same when every other device is on this network (messages go straight) */
    const val CLAIM_LAN_MS = 400L
    /** how long a stream waits for the group's ways to come up before it is refused */
    const val READY_MS = 8_000L
    /**
     * a message older than this (by its sender's clock) is not news, whatever it says; it is also how far behind ours
     * the clock of a device may be and still be heard (phones and boxes keep theirs within a second)
     */
    const val MAX_AGE_MS = 30_000L

    /** how long the devices wait for a relay that moves to another device to be served there */
    const val MOVE_MS = 20_000L

    /** an order (take, cast, key...) this much older than what its sender said last is not followed */
    const val STALE_MS = 120_000L
    /** the player's stream, among this device's ([acquire]) */
    const val PLAYER = "player"
    /** the place of a stream handed to an external player ([handOverExternal]) */
    const val EXTERNAL = "ext"

    class Peer(val id: String) {
        @Volatile var name = ""
        /** "ip:port" of its server on our network, as it announced itself there lately */
        @Volatile var lan: String? = null
        @Volatile var lanSeen = 0L
        @Volatile var seen = 0L
        @Volatile var holds: List<Slots.Hold> = emptyList()
        /** the limits it knows: account -> (streams, set by hand) */
        @Volatile var limits: Map<String, Pair<Int, Boolean>> = emptyMap()
        /** its last status: session, counter, its clock then; and the latest of its clock heard */
        internal var stS: String? = null
        internal var stN = 0L
        internal var stAt = 0L
        internal var at = 0L
        /** it watches through the relay of that device */
        @Volatile var via: String? = null
        /** it is a TV (its remote can be a phone of the group) */
        @Volatile var tv = false
        val online get() = System.currentTimeMillis() - seen < ONLINE_MS
        val onLan get() = lan != null && System.currentTimeMillis() - lanSeen < ONLINE_MS
        /** its streams count ([HOLD_MS]) */
        val holding get() = System.currentTimeMillis() - seen < HOLD_MS
    }

    val peers = ConcurrentHashMap<String, Peer>()
    /** told (main thread) when the group, the devices or what they play change */
    val listeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    // ---- what is stored: the group code, this device's id, name and Nostr key

    private val p get() = App.prefs
    val code: String? get() = p.text("link_code").ifBlank { null }
    val enabled get() = code != null
    val deviceId: String get() = p.text("link_id").ifBlank { LinkCrypto.hex(LinkCrypto.randomBytes(8)).also { p.setText("link_id", it) } }
    var deviceName: String
        get() = p.text("link_name").ifBlank { android.os.Build.MODEL ?: "Teluma" }
        set(v) { p.setText("link_name", v.trim().take(40)); publish() }
    private val nostrSecret: ByteArray get() {
        val s = p.text("link_nostr")
        if (s.length == 64) return LinkCrypto.unhex(s)
        while (true) { val d = LinkCrypto.randomBytes(32); if (Schnorr.validSecret(d)) { p.setText("link_nostr", LinkCrypto.hex(d)); return d } }
    }

    /** A group code: 12 characters without the easily confused ones, shown as K7QM-2XVD-9RTA. */
    fun newCode(): String = String(CharArray(12) { ALPHABET[LinkCrypto.random.nextInt(ALPHABET.length)] })
    fun display(code: String) = "${code.substring(0, 4)}-${code.substring(4, 8)}-${code.substring(8)}"
    /** the code in what was typed (any case, dashes or spaces), null when it is not one */
    fun parse(text: String): String? = text.uppercase().filter { it.isLetterOrDigit() }.takeIf { it.length == 12 && it.all { c -> c in ALPHABET } }
    const val ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"

    // ---- keys and ways

    internal class Keys(val key: ByteArray, val tag: String, val lanHint: String)
    @Volatile internal var keys: Keys? = null; private set
    private var nostr: Nostr? = null
    private val session = LinkCrypto.hex(LinkCrypto.randomBytes(4))
    private var counter = 0L
    private val seen = object : LinkedHashMap<String, Boolean>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?) = size > 1024
    }

    internal fun derive(code: String): Keys {
        val seed = LinkCrypto.scrypt(code.toByteArray(Charsets.UTF_8), "teluma-link-v1".toByteArray(Charsets.UTF_8), 1 shl 14, 8, 1, 32)
        return Keys(LinkCrypto.labelled("link-key", seed), LinkCrypto.hex(LinkCrypto.labelled("link-tag", seed)),
            LinkCrypto.hex(LinkCrypto.labelled("link-lan", seed)).take(16))
    }

    @Volatile private var started = false
    /** when the group's keys came up (0: not yet) */
    @Volatile private var upAt = 0L
    /**
     * When everyone's status was last asked for on a way that had just come up (0: never): the answers take
     * [SYNC_MS], and until then nobody knows what the others hold.
     */
    @Volatile private var syncAt = 0L
    private var lastStatus = 0L
    private val tick = object : Runnable {
        override fun run() {
            if (System.currentTimeMillis() - lastStatus >= STATUS_MS) { publishNow(); prune() }
            fence()
            App.main.postDelayed(this, 5_000)
        }
    }

    /** Starts the group's ways (the keys take a moment: scrypt, off the main thread). LAN discovery runs either way. */
    fun start() {
        LinkLan.start()
        val c = code ?: return
        if (started) return
        started = true
        RelayHub.clean()
        Thread({
            val k = derive(c)
            App.main.post {
                if (!started || code != c) return@post
                keys = k; upAt = System.currentTimeMillis()
                nostr = Nostr(Nostr.PUBLIC, k.tag, k.key, nostrSecret, receive = { text -> App.main.post { receive(text, lan = null) } },
                    history = MAX_AGE_MS / 1000, opened = { first -> App.main.post { wayUp(first) } }).also { it.start() }
                LinkLan.announce()
                // the devices of the group already heard on this network
                LinkLan.adopt()
                App.main.removeCallbacks(tick); App.main.postDelayed(tick, 5_000)
                changed()
            }
        }, "link-keys").apply { isDaemon = true }.start()
    }

    /**
     * A way to the group has just come up (a relay answered, a device of this network was found): everyone's status
     * is asked for. After a moment without any way, what the others hold has to be heard again before a stream opens.
     */
    internal fun wayUp(first: Boolean = false) {
        if (keys == null) return
        // [first]: no relay was connected before this one (what was said meanwhile was missed, unless the network carried it)
        if (syncAt == 0L || first && !allHere) syncAt = System.currentTimeMillis()
        publishNow(ask = true)
    }

    private fun stopGroup() {
        started = false
        App.main.removeCallbacks(tick)
        nostr?.close(); nostr = null
        keys = null; upAt = 0; syncAt = 0
        peers.clear()
        RelayHub.closeAll()
        // what waited for the group goes on with this device's own count
        claims.values.toList().forEach { step(it) }
        changed()
    }

    fun create() { join(newCode()) }

    fun join(code: String) {
        if (this.code == code) return
        if (enabled) leave()
        p.setText("link_code", code)
        start()
    }

    fun leave() {
        if (keys != null) send(mapOf("t" to "bye"))
        p.setText("link_code", "")
        known.clear(); saveKnown()
        learned.clear(); p.setText("link_limits", "")
        stopGroup()
        // nothing left to do on the local network (a device looking for a group to join starts it again)
        LinkLan.stop()
    }

    /** the activity whose screens the callbacks below belong to (it alone unsets them when it goes) */
    @Volatile var owner: Any? = null

    /** this device is a TV (said in its status: phones of the group offer to be its remote) */
    @Volatile var isTv = false

    // ---- remote control

    /** a key pressed on a phone used as this TV's remote (main thread): its name and whether it is held */
    @Volatile var onRemoteKey: ((String, Boolean) -> Unit)? = null
    /** text typed on that phone, for the field that has the focus */
    @Volatile var onRemoteText: ((String) -> Unit)? = null

    /** Presses [key] on [tv] (see [onRemoteKey]): straight to it on this network, else through the relays. */
    fun remoteKey(tv: Peer, key: String, long: Boolean = false) = sendTo(tv, mapOf("t" to "key", "to" to tv.id, "k" to key, "long" to long))

    fun remoteText(tv: Peer, text: String) = sendTo(tv, mapOf("t" to "text", "to" to tv.id, "s" to text))

    /** One message for one device: only over the local network when it is on it (a remote's presses, many and quick). */
    private fun sendTo(peer: Peer, body: Map<String, Any?>) {
        val k = keys ?: return
        if (!peer.onLan) { send(body); return }
        LinkLan.post(peer.lan!!, LinkCrypto.seal(k.key, frame(body)))
    }

    // ---- casting

    /**
     * Something cast to this device (main thread): the item ([Party]'s format), where it is (ms) and who sends it;
     * [reply] says how it plays ("own", "relay") or "none".
     */
    @Volatile var onCast: ((Peer, Map<*, *>, Long, (String) -> Unit) -> Unit)? = null

    /** Sends [item] at [pos] to [peer] to play there; [then] gets "own", "relay", or null (none, no answer). */
    fun cast(peer: Peer, item: Map<String, Any?>, pos: Long, then: (String?) -> Unit) =
        ask(mapOf("t" to "cast", "to" to peer.id, "item" to item, "pos" to pos), 25_000) { how -> then((how as? String)?.takeIf { it != "none" }) }

    private fun onCastAsk(peer: Peer, m: Map<*, *>) {
        val rid = m["rid"]
        val reply = { how: String -> sendTo(peer, mapOf("t" to "casted", "to" to peer.id, "rid" to rid, "how" to how)) }
        val item = m["item"] as? Map<*, *> ?: return reply("none")
        val cast = onCast ?: return reply("none")
        cast(peer, item, (m["pos"] as? Number)?.toLong() ?: 0L, reply)
    }

    // ---- sharing playlists

    /** A playlist as another device of the group gives it (with its sign-in: what makes it work). */
    class Shared(val name: String, val type: Int, val url: String, val user: String, val pass: String, val epg: String, val opts: Int)

    /**
     * Asks someone at this device whether [peer] may have its playlists (main thread); the answer, true or false.
     * Unset (no screen to ask on), nothing is given.
     */
    @Volatile var onPlaylistsAsk: ((Peer, (Boolean) -> Unit) -> Unit)? = null

    /**
     * The playlists of [peer], once someone accepted on it (it has 90 s): [then] gets them, or null (refused, no answer,
     * or nothing could be opened).
     */
    fun askPlaylists(peer: Peer, then: (List<Shared>?) -> Unit) {
        val mine = JoinKeys()
        ask(mapOf("t" to "plq", "to" to peer.id, "pub" to java.util.Base64.getEncoder().encodeToString(mine.publicKey)), 95_000) { r ->
            val m = r as? Map<*, *>
            if (m == null || m["ok"] != true) { then(null); return@ask }
            then(runCatching {
                val pub = java.util.Base64.getDecoder().decode(m["pub"] as String)
                val key = mine.agree(pub).second
                val list = Json.parse(LinkCrypto.unseal(key, java.util.Base64.getDecoder().decode(m["data"] as String))) as List<*>
                list.mapNotNull { e -> (e as? Map<*, *>)?.let { x ->
                    Shared((x["name"] as? String).orEmpty().take(200), (x["type"] as? Number)?.toInt() ?: return@let null,
                        (x["url"] as? String)?.take(2048) ?: return@let null, (x["user"] as? String).orEmpty().take(2048),
                        (x["pass"] as? String).orEmpty().take(4096), (x["epg"] as? String).orEmpty().take(4096), (x["opts"] as? Number)?.toInt() ?: 3)
                } }
            }.getOrNull())
        }
    }

    private fun onPlaylistsAsk(peer: Peer, m: Map<*, *>) {
        val rid = m["rid"]
        val pub = (m["pub"] as? String)?.let { runCatching { java.util.Base64.getDecoder().decode(it) }.getOrNull() }
        val no = { sendTo(peer, mapOf("t" to "pls", "to" to peer.id, "rid" to rid, "ok" to false)) }
        val ask = onPlaylistsAsk
        if (pub == null || ask == null) return no()
        ask(peer) { ok ->
            if (!ok) return@ask no()
            App.io.execute {
                try {
                    // a file on this device (content://) means nothing elsewhere
                    val list = App.db.playlists().filter { !it.url.startsWith("content://") && !it.url.startsWith("file:") }.map { p ->
                        linkedMapOf("name" to p.name, "type" to p.type.toLong(), "url" to p.url, "user" to p.user, "pass" to p.pass, "epg" to p.epg, "opts" to p.opts.toLong())
                    }
                    val mine = JoinKeys()
                    val key = mine.agree(pub).second
                    val data = java.util.Base64.getEncoder().encodeToString(LinkCrypto.seal(key, Json.write(list).toString()))
                    App.main.post { sendTo(peer, mapOf("t" to "pls", "to" to peer.id, "rid" to rid, "ok" to true,
                        "pub" to java.util.Base64.getEncoder().encodeToString(mine.publicKey), "data" to data)) }
                } catch (_: Throwable) { App.main.post { no() } }
            }
        }
    }

    /** relays connected (0: none reachable yet) */
    val relays get() = nostr?.connected ?: 0

    internal fun changed() { App.main.post { listeners.forEach { it() } } }

    // ---- sending and receiving

    private fun frame(body: Map<String, Any?>): String {
        val m = LinkedHashMap<String, Any?>()
        m["v"] = 1L; m["from"] = deviceId; m["s"] = session; m["n"] = ++counter; m["at"] = System.currentTimeMillis()
        m.putAll(body)
        return Json.write(m).toString()
    }

    internal fun send(body: Map<String, Any?>) {
        val k = keys ?: return
        val text = frame(body)
        nostr?.send(text)
        val sealed = LinkCrypto.seal(k.key, text)
        for (peer in peers.values) if (peer.onLan) LinkLan.post(peer.lan!!, sealed)
    }

    /** a message of the group (main thread), from Nostr or from [lan] ("ip") */
    internal fun receive(text: String, lan: String?) {
        val m = runCatching { Json.parse(text) }.getOrNull() as? Map<*, *> ?: return
        val from = m["from"] as? String ?: return
        if (from == deviceId) return
        val s = m["s"] as? String
        val n = (m["n"] as? Number)?.toLong() ?: 0L
        if (seen.put("$from/$s/$n", true) != null) return
        val to = m["to"] as? String
        if (to != null && to != deviceId) return
        val t = m["t"]
        val at = (m["at"] as? Number)?.toLong() ?: 0L
        val now = System.currentTimeMillis()
        // what a relay kept and hands again (some keep these "ephemeral" events for minutes): a status of a device that
        // has stopped since, a take-over long done. Not news: it would bring back a stream let go, or stop this one
        if (now - at > MAX_AGE_MS) { LinkLog.i { "old ${m["t"]} dropped (${(now - at) / 1000} s)" }; return }
        val known = peers.containsKey(from)
        val peer = peers.getOrPut(from) { Peer(from) }
        if (t == "st") {
            // the two ways do not keep the order: a status older than the last one heard says nothing new (and would
            // bring back a stream let go, or hide one just taken)
            if (s == peer.stS) { if (n <= peer.stN) return }
            else if (at < peer.stAt && now - peer.seen < ONLINE_MS) return
            peer.stS = s; peer.stN = n; peer.stAt = at
        } else if (at != 0L && at < peer.at - STALE_MS) return
        if (at > peer.at) peer.at = at
        peer.seen = now
        if (t != "bye") remember(from)
        when (t) {
            "st" -> {
                peer.name = (m["name"] as? String)?.take(40) ?: peer.name
                // its address on our network: only from a message that came that way (an address said through Nostr
                // may be another home's 192.168.1.x)
                if (lan != null) (m["lan"] as? String)?.substringAfterLast(':')?.toIntOrNull()?.let { port -> peer.lan = "$lan:$port"; peer.lanSeen = now }
                peer.holds = (m["holds"] as? List<*>)?.take(32)?.mapNotNull { h -> (h as? Map<*, *>)?.let {
                    Slots.Hold(it["a"] as? String ?: return@mapNotNull null, it["c"] as? String, (it["ti"] as? String).orEmpty().take(80), it["k"] == "vod",
                        (it["i"] as? String).orEmpty().take(40), (it["ts"] as? Number)?.toLong() ?: 0L, it["p"] == true)
                } }.orEmpty()
                peer.limits = (m["lim"] as? List<*>)?.take(32)?.mapNotNull { l -> (l as? Map<*, *>)?.let {
                    (it["a"] as? String ?: return@mapNotNull null) to (((it["n"] as? Number)?.toInt() ?: 0) to (it["u"] == true))
                } }?.toMap().orEmpty()
                learn(peer.limits)
                peer.via = m["via"] as? String
                peer.tv = m["tv"] == true
                peer.holds.forEach { if (it.ts > lamport) lamport = it.ts }
                // a relay moving to this device: it serves now
                if (await?.host == from) App.main.post { checkAwait() }
                // a device new to us has not heard us either; one that asks has just come (back)
                if (!known || m["q"] == true) publish()
                review()
            }
            "bye" -> { peers.remove(from); forget(from) }
            "take" -> onTake(peer, m)
            "took" -> answer(m["rid"] as? String, m)
            "rq" -> onRelayAsk(peer, m)
            "rs" -> answer(m["rid"] as? String, m)
            "re" -> onRelayEnd(peer, m)
            "plq" -> onPlaylistsAsk(peer, m)
            "mv" -> onMoveAsk(peer, m)
            "mvok" -> answer(m["rid"] as? String, m)
            "be" -> (m["host"] as? String)?.let { becomeRelay(it) }
            "cast" -> onCastAsk(peer, m)
            "casted" -> answer(m["rid"] as? String, m["how"])
            "pls" -> answer(m["rid"] as? String, m)
            // a remote's presses change nothing the panels show
            "key" -> { (m["k"] as? String)?.let { k -> onRemoteKey?.invoke(k, m["long"] == true) }; return }
            "text" -> { (m["s"] as? String)?.let { x -> onRemoteText?.invoke(x.take(500)) }; return }
        }
        changed()
    }

    private fun prune() {
        val now = System.currentTimeMillis()
        peers.values.removeAll { now - it.seen > 24 * 3600_000L && !it.onLan }
        changed()
    }

    // ---- the devices of the group as this one remembers them (their ids alone, kept)

    /**
     * The other devices heard in this group, with the day each was last heard: what tells a group of one (nobody to
     * ask before a stream opens) from a group that cannot be reached. One not heard for a month is forgotten.
     */
    private val known: LinkedHashMap<String, Long> by lazy {
        val m = LinkedHashMap<String, Long>()
        val today = System.currentTimeMillis() / DAY
        for (e in p.text("link_known").split(',')) {
            val id = e.substringBefore(':'); val day = e.substringAfter(':', "").toLongOrNull() ?: continue
            if (id.isNotEmpty() && today - day <= 30) m[id] = day
        }
        m
    }
    private const val DAY = 86_400_000L

    private fun saveKnown() = p.setText("link_known", known.entries.joinToString(",") { "${it.key}:${it.value}" })

    private fun remember(id: String) {
        val today = System.currentTimeMillis() / DAY
        if (known[id] == today) return
        known[id] = today
        while (known.size > 32) known.remove(known.keys.first())
        saveKnown()
    }

    private fun forget(id: String) { if (known.remove(id) != null) saveKnown() }

    /** there are other devices in the group */
    private val others get() = known.isNotEmpty()

    /** every other device of the group is on this network right now: messages reach them without the Internet */
    private val allHere get() = others && known.keys.all { peers[it]?.onLan == true }

    /** a way to the other devices works: a relay is connected, or they are all on this network */
    private val reachable get() = (nostr?.connected ?: 0) > 0 || allHere

    /** the group is up and what the others hold has been heard */
    private val ready get() = keys != null && syncAt != 0L && System.currentTimeMillis() - syncAt >= SYNC_MS && reachable

    // ---- this device's status

    /** a stream of this device: its place, the playlist it counts against, what to do when its place is lost */
    private class Own(var hold: Slots.Hold, val pl: Playlist, var lost: (String?) -> Unit)
    /** a stream that waits for its place */
    private class Claim(val id: String, val pl: Playlist, val acct: String, val ch: String?, val title: String, val vod: Boolean,
                        val lost: (String?) -> Unit, val then: (Grant) -> Unit) {
        val born = System.currentTimeMillis()
        /** said to the group (pending) once the group is up */
        var hold: Slots.Hold? = null
    }
    private val mine = LinkedHashMap<String, Own>()
    private val claims = LinkedHashMap<String, Claim>()
    /** the stamp of the last claim made or heard: the next one is later ([Slots]) */
    private var lamport = 0L
    /** when a place was last given here */
    private var granted = 0L
    @Volatile private var via: String? = null
    private val publishLater = Runnable { publishNow() }

    fun publish() { App.main.removeCallbacks(publishLater); App.main.postDelayed(publishLater, 300) }

    private fun publishNow(ask: Boolean = false) {
        if (keys == null) return
        App.main.removeCallbacks(publishLater)
        lastStatus = System.currentTimeMillis()
        val body = linkedMapOf<String, Any?>("t" to "st", "name" to deviceName, "lan" to LinkLan.address(),
            "holds" to ownHolds().map { h -> linkedMapOf("a" to h.acct, "c" to h.ch, "ti" to h.title, "k" to if (h.vod) "vod" else "live", "i" to h.id, "ts" to h.ts, "p" to h.pending) },
            "lim" to limitsSaid(), "via" to via, "tv" to isTv)
        if (ask) body["q"] = true
        send(body)
    }

    /** The limits of the accounts of the playlists that are on, for the devices that have the same account without one. */
    private fun limitsSaid(): List<Map<String, Any?>> = try {
        com.thoxy.teluma.data.Repo.active.values.mapNotNull { pl ->
            val n = Connections.limit(pl)
            if (n > 0) linkedMapOf<String, Any?>("a" to acct(pl), "n" to n.toLong(), "u" to Connections.byHand(pl)) else null
        }.distinctBy { it["a"] }
    } catch (_: Throwable) { emptyList() }

    /** The account of a playlist as the group names it: a hash, never the address or the login. */
    fun acct(pl: Playlist): String = LinkCrypto.hex(LinkCrypto.sha256(Slots.account(pl.type, pl.url, pl.user).toByteArray(Charsets.UTF_8))).take(20)

    // ---- the account's streams: a place for each, before it opens

    /** What [acquire] answers: the stream may open; the account's streams are all taken; the group cannot be asked. */
    enum class Grant { OK, FULL, UNREACHABLE }

    private fun ownHolds(): List<Slots.Hold> = mine.values.map { it.hold } + claims.values.mapNotNull { it.hold }

    private fun othersHolds(): Map<String, List<Slots.Hold>> {
        val m = HashMap<String, List<Slots.Hold>>()
        for (peer in peers.values) if (peer.holding && peer.holds.isNotEmpty()) m[peer.id] = peer.holds
        return m
    }

    /** The streams account [acct] allows at once, as this device ([pl]) and the group know it; 0: no limit known. */
    fun limitOf(acct: String, pl: Playlist?): Int =
        Slots.limit(Connections.limit(pl), pl != null && Connections.byHand(pl), peers.values.mapNotNull { it.limits[acct] }.ifEmpty { listOfNotNull(learned[acct]) })

    /**
     * The limits the other devices said, kept: a device that has the account without its limit (an M3U list of an
     * Xtream account) still knows it when the app starts and the group cannot be heard yet.
     */
    private val learned: ConcurrentHashMap<String, Pair<Int, Boolean>> by lazy {
        val m = ConcurrentHashMap<String, Pair<Int, Boolean>>()
        for (e in p.text("link_limits").split(',')) {
            val f = e.split(':')
            if (f.size == 3) f[1].toIntOrNull()?.let { n -> m[f[0]] = n to (f[2] == "1") }
        }
        m
    }

    private fun learn(limits: Map<String, Pair<Int, Boolean>>) {
        var changed = false
        for ((a, l) in limits) if (learned[a] != l) { learned[a] = l; changed = true }
        if (!changed) return
        while (learned.size > 32) learned.remove(learned.keys.first())
        p.setText("link_limits", learned.entries.joinToString(",") { "${it.key.filter { c -> c.isLetterOrDigit() }}:${it.value.first}:${if (it.value.second) 1 else 0}" })
    }

    private fun stamp(): Long = maxOf(System.currentTimeMillis(), lamport + 1).also { lamport = it }

    /** how long a claim stands before its stream opens: no time when nobody else is there to cross it */
    private fun claimMs(): Long {
        val on = peers.values.filter { it.online }
        return if (on.isEmpty()) 0 else if (on.all { it.onLan }) CLAIM_LAN_MS else CLAIM_MS
    }

    /**
     * A place among the streams of [pl]'s account for the stream [id] of this device ([PLAYER], a multiview screen, a
     * recording), before it opens (main thread). [then] gets the answer, at once or after a moment: the group is
     * asked first (its ways coming up, then the claim standing [CLAIM_MS]); nothing may open on anything but
     * [Grant.OK]. A stream that already has its place for the same account keeps it (a change of channel). [lost] is
     * called when the place is lost later (taken over by a device, whose name it gets; or null: the group could no
     * longer be reached, or another stream of this device took it): the stream must stop. [pl] null (nothing of a
     * provider: a file, another device's relay): the place [id] had is let go.
     */
    fun acquire(id: String, pl: Playlist?, ch: String?, title: String, vod: Boolean = false, lost: (String?) -> Unit, then: (Grant) -> Unit) {
        // what [id] was waiting for is not wanted any more
        claims.remove(id)?.let { if (it.hold != null) publish() }
        if (pl == null) { release(id); then(Grant.OK); return }
        val acct = acct(pl)
        val cur = mine[id]
        if (cur != null && cur.hold.acct == acct) {
            cur.hold = Slots.Hold(acct, ch, title, vod, id, cur.hold.ts); cur.lost = lost
            publish(); then(Grant.OK); return
        }
        val c = Claim(id, pl, acct, ch, title, vod, lost, then)
        claims[id] = c
        step(c)
    }

    private fun step(c: Claim) {
        if (claims[c.id] !== c) return
        LinkLog.i { "step ${c.id} ready=$ready limit=${limitOf(c.acct, c.pl)} count=${Slots.count(c.acct, ownHolds(), othersHolds())} others=${othersHolds().mapValues { e -> e.value.map { "${it.id}:${it.ch}:${it.pending}" } }}" }
        // a recording that starts with no screen open: the group comes up for it
        if (enabled && !started) start()
        val limit = limitOf(c.acct, c.pl)
        // this device's own streams alone decide: no group, or no limit known
        val alone = { if (limit > 0 && ownHolds().count { it.acct == c.acct } >= limit) finish(c, Grant.FULL) else grant(c) }
        if (!enabled) return alone()
        if (!ready) {
            // the group's ways are coming up: what the others hold, and the limits they know, are heard first
            if (System.currentTimeMillis() - c.born < READY_MS) { App.main.postDelayed({ step(c) }, 250); return }
            // nobody else was ever heard in this group: nothing to ask. Else the others may hold the account's streams
            return if (limit > 0 && others) finish(c, Grant.UNREACHABLE) else alone()
        }
        if (limit <= 0) return alone()
        if (Slots.count(c.acct, ownHolds(), othersHolds()) >= limit) return finish(c, Grant.FULL)
        c.hold = Slots.Hold(c.acct, c.ch, c.title, c.vod, c.id, stamp(), pending = true)
        val wait = claimMs()
        if (wait == 0L) return settle(c)
        publishNow()
        App.main.postDelayed({ settle(c) }, wait)
    }

    /** The claim has stood its time: the stream opens if no other claim or stream came before it. */
    private fun settle(c: Claim) {
        if (claims[c.id] !== c) return
        val h = c.hold ?: return
        LinkLog.i { "settle ${c.id} reachable=$reachable keeps=${Slots.keeps(limitOf(c.acct, c.pl), deviceId, h, ownHolds(), othersHolds())}" }
        if (others && !reachable) return finish(c, Grant.UNREACHABLE)
        if (Slots.keeps(limitOf(c.acct, c.pl), deviceId, h, ownHolds(), othersHolds())) grant(c) else finish(c, Grant.FULL)
    }

    private fun grant(c: Claim) {
        LinkLog.i { "grant ${c.id} ${c.ch}" }
        claims.remove(c.id)
        mine[c.id] = Own(Slots.Hold(c.acct, c.ch, c.title, c.vod, c.id, c.hold?.ts ?: stamp()), c.pl, c.lost)
        granted = System.currentTimeMillis()
        publishNow()
        c.then(Grant.OK)
    }

    private fun finish(c: Claim, g: Grant) {
        LinkLog.i { "finish ${c.id} $g" }
        claims.remove(c.id)
        if (c.hold != null) publishNow()
        c.then(g)
    }

    /**
     * [acquire] from a thread of its own (a recording), which waits for the answer. With [yielded], the player of
     * this device gives its own place when it holds the last one (it stops, and [yielded] says so).
     */
    fun acquireBlocking(id: String, pl: Playlist?, ch: String?, title: String, lost: (String?) -> Unit, yielded: (() -> Unit)? = null): Grant {
        // the scrypt of the group's keys alone takes seconds on a small box
        val latch = java.util.concurrent.CountDownLatch(1)
        val got = java.util.concurrent.atomic.AtomicReference(Grant.UNREACHABLE)
        App.main.post {
            fun go(first: Boolean) {
                acquire(id, pl, ch, title, false, lost) { g ->
                    // the last place is the player's of this very device: it gives it (a recording comes first)
                    val o = mine[PLAYER]
                    if (g == Grant.FULL && first && yielded != null && pl != null && o != null && o.hold.acct == acct(pl)) { lose(o, null); yielded(); go(false) }
                    else { got.set(g); latch.countDown() }
                }
            }
            go(true)
        }
        if (!latch.await(READY_MS + CLAIM_MS + 5_000, java.util.concurrent.TimeUnit.MILLISECONDS)) App.main.post { if (latch.count > 0) release(id) }
        return got.get()
    }

    /** The stream [id] of this device ended: its place (or its claim) is free. */
    fun release(id: String) {
        val c = claims.remove(id)
        val o = mine.remove(id)
        if (o != null || c?.hold != null) publish()
    }

    /** the stream [id] of this device has its place among the streams of [pl]'s account */
    fun has(id: String, pl: Playlist): Boolean = mine[id]?.hold?.acct == acct(pl)

    /** One more stream of [pl]'s account would fit beside all those open (the player may open the next channel before the last one closed). */
    fun spare(pl: Playlist): Boolean {
        val a = acct(pl)
        val limit = limitOf(a, pl)
        return limit > 0 && Slots.count(a, ownHolds(), othersHolds()) + 1 <= limit
    }

    /** A recording of [pl]'s account could start now: a place is free, or the player of this device holds one to give. */
    fun room(pl: Playlist): Boolean {
        val a = acct(pl)
        val limit = limitOf(a, pl)
        return limit <= 0 || Slots.count(a, ownHolds(), othersHolds()) - (if (mine[PLAYER]?.hold?.acct == a) 1 else 0) < limit
    }

    private fun lose(o: Own, by: String?) {
        LinkLog.i { "lose ${o.hold.id} ${o.hold.ch} by=$by" }
        if (mine[o.hold.id] === o) mine.remove(o.hold.id)
        publishNow()
        o.lost(by)
    }

    /**
     * What the others say was heard: a claim of this device that another claim or stream comes before is given up;
     * a stream of this device that plays beside one taken before it, over the limit (two devices that opened without
     * hearing each other), stops.
     */
    private fun review() {
        if (mine.isEmpty() && claims.isEmpty()) return
        val o = othersHolds()
        for (c in claims.values.toList()) {
            val h = c.hold ?: continue
            if (claims[c.id] === c && !Slots.keeps(limitOf(c.acct, c.pl), deviceId, h, ownHolds(), o)) finish(c, Grant.FULL)
        }
        var said = false
        for (w in mine.values.toList()) {
            val a = w.hold.acct
            val limit = limitOf(a, w.pl)
            if (limit <= 0 || mine[w.hold.id] !== w) continue
            if (!Slots.keeps(limit, deviceId, w.hold, ownHolds(), o)) lose(w, peers.values.firstOrNull { it.holding && it.holds.any { h -> h.acct == a && !h.pending } }?.name)
            // a device asks for a stream of this account: it must know of this one before its claim has stood its time
            else if (!said && o.values.any { l -> l.any { it.acct == a && it.pending } }) { said = true; publish() }
        }
    }

    /**
     * The other devices stop counting the streams of a device they do not hear ([HOLD_MS]): one that plays on while
     * its status reaches nobody would then be one stream too many. So when nothing took this device's status for
     * [FENCE_MS] (no relay accepted it, and the other devices are not all on this network), its streams of the
     * accounts with a limit stop.
     */
    private fun fence() {
        if (keys == null || mine.isEmpty() || !others || delivered()) return
        val cut = mine.values.filter { limitOf(it.hold.acct, it.pl) > 0 }
        if (cut.isEmpty()) return
        cut.forEach { lose(it, null) }
        onUnreachable?.invoke()
    }

    private fun delivered(): Boolean {
        if (allHere) return true
        val n = nostr ?: return false
        // what a relay said it took (NIP-01 "OK"), or the moment the group was last asked and heard
        return System.currentTimeMillis() - maxOf(n.accepted, granted, upAt) < FENCE_MS
    }

    /** Said (main thread) when the streams of this device stopped because the group cannot be reached ([fence]). */
    @Volatile var onUnreachable: (() -> Unit)? = null

    /** What the player plays now, in the place it took ([acquire]): the channel or film, and the device whose relay it comes through. */
    fun playing(channel: String?, title: String, relayedBy: String?, vod: Boolean = false) {
        val o = mine[PLAYER]
        val changed = via != relayedBy || o != null && (o.hold.ch != channel || o.hold.title != title)
        if (o != null) o.hold = Slots.Hold(o.hold.acct, channel, title, vod, PLAYER, o.hold.ts)
        via = relayedBy
        // the channels this device served and plays no more: their relays end
        RelayHub.keepOnly(if (relayedBy == null) channel else null)
        if (changed) publish()
    }

    /**
     * The player handed its stream to another app (an external player): that app now holds a connection of the
     * account, which this app cannot see end. The place stays taken, as [EXTERNAL], until this app is on screen again
     * ([backFromExternal]); no take-over gives it (this app could not stop that other app).
     */
    fun handOverExternal() {
        val o = mine.remove(PLAYER) ?: return
        o.hold = Slots.Hold(o.hold.acct, null, o.hold.title, o.hold.vod, EXTERNAL, o.hold.ts)
        mine[EXTERNAL] = o
        publishNow()
    }

    /** This app is on screen again: the stream handed to an external player is over. */
    fun backFromExternal() = release(EXTERNAL)

    /** The player stopped. */
    fun stopped() {
        val was = via != null || mine.containsKey(PLAYER) || claims[PLAYER]?.hold != null
        via = null
        release(PLAYER)
        RelayHub.keepOnly(null)
        // said at once: a device waiting for this stream (a cast, a take-over) takes its place
        if (was) publishNow()
    }

    /** [h], a stream of another device, is one it can serve again: what its player plays (not a recording, not a claim) */
    fun relayable(h: Slots.Hold) = h.ch != null && !h.pending && (h.id == PLAYER || h.id.isEmpty())

    /** Devices of the group that hold (or ask for) a stream of [acct] now. */
    fun holders(acct: String): List<Peer> = peers.values.filter { it.holding && it.holds.any { h -> h.acct == acct } }

    // ---- requests and their answers

    private val waiting = HashMap<String, (Any?) -> Unit>()

    private fun ask(body: Map<String, Any?>, timeoutMs: Long, then: (Any?) -> Unit) {
        val rid = LinkCrypto.hex(LinkCrypto.randomBytes(6))
        waiting[rid] = then
        send(body + ("rid" to rid))
        App.main.postDelayed({ waiting.remove(rid)?.invoke(null) }, timeoutMs)
    }

    private fun answer(rid: String?, value: Any?) { rid ?: return; waiting.remove(rid)?.invoke(value) }

    /**
     * Asks [peer] to let a stream of [acct] go; [then] true once it did (false: it holds none it can give, or no
     * answer after 6 s). The place is then asked for like any other ([acquire]): never taken for granted.
     */
    fun takeOver(peer: Peer, acct: String, then: (Boolean) -> Unit) =
        ask(mapOf("t" to "take", "to" to peer.id, "a" to acct, "by" to deviceName), 6_000) { LinkLog.i { "take answer $it" }; then((it as? Map<*, *>)?.let { m -> m["ok"] != false } == true) }

    /** What the player does when the relay it watches ends. */
    @Volatile var onRelayEnded: ((String) -> Unit)? = null

    private fun onTake(peer: Peer, m: Map<*, *>) {
        val a = m["a"] as? String ?: return
        LinkLog.i { "take asked by ${peer.name}" }
        // one stream is let go: the player's, else the last screen of a multiview (a recording goes on to its end)
        val o = mine.values.filter { it.hold.acct == a && !it.hold.id.startsWith("rec:") && it.hold.id != EXTERNAL }.let { l -> l.firstOrNull { it.hold.id == PLAYER } ?: l.lastOrNull() }
        if (o != null) lose(o, (m["by"] as? String)?.take(40) ?: peer.name)
        sendTo(peer, mapOf("t" to "took", "to" to peer.id, "rid" to m["rid"], "ok" to (o != null)))
    }

    /** Asks [peer] (on this network) to serve channel [ch] of [acct]; [then] gets the address to play, or null. */
    fun askRelay(peer: Peer, acct: String, ch: String, then: (String?) -> Unit) = askRelayAt(peer, acct, ch) { url, _ -> then(url) }

    /** The same, with where [peer] is in it (a film or an episode, ms; 0 for a channel). */
    fun askRelayAt(peer: Peer, acct: String, ch: String, then: (String?, Long) -> Unit) {
        val lan = peer.lan?.takeIf { peer.onLan } ?: return then(null, 0)
        ask(mapOf("t" to "rq", "to" to peer.id, "a" to acct, "c" to ch), 15_000) { r ->
            val m = r as? Map<*, *>
            val path = (m?.takeIf { it["ok"] == true }?.get("path") as? String)?.takeIf { it.startsWith("/r/") }
            then(path?.let { "http://$lan$it" }, (m?.get("pos") as? Number)?.toLong() ?: 0L)
        }
    }

    private fun onRelayAsk(peer: Peer, m: Map<*, *>) {
        val rid = m["rid"]
        val c = m["c"] as? String
        val no = { send(mapOf("t" to "rs", "to" to peer.id, "rid" to rid, "ok" to false)) }
        // the stream the player holds, for a device of this network (the video never leaves it)
        val h = mine[PLAYER]?.hold
        if (c == null || h == null || h.ch != c || h.acct != m["a"] || !peer.onLan) return no()
        RelayHub.share(c) { path ->
            if (path == null) no()
            else sendTo(peer, mapOf("t" to "rs", "to" to peer.id, "rid" to rid, "ok" to true, "path" to path, "pos" to (if (h.vod) RelayHub.player?.position ?: 0L else 0L)))
        }
    }

    /** devices of the group watch through a relay of this one */
    val watched get() = peers.values.any { it.online && it.via == deviceId }

    /**
     * The relay of [ch] ended. [next]: what this device plays now and can serve too: the devices that watched [ch]
     * through it ask for that one and go on (each asks: the relay opens once, for all of them and the player).
     */
    internal fun relayEnded(ch: String, next: String?) {
        val h = mine[PLAYER]?.hold?.takeIf { next != null && it.ch == next }
        send(if (h == null) mapOf("t" to "re", "c" to ch)
            else mapOf("t" to "re", "c" to ch, "next" to h.ch, "a" to h.acct, "ti" to h.title, "k" to if (h.vod) "vod" else "live"))
    }

    /**
     * What the player does when the device it watches through moves on to something it serves too (main thread): the
     * device, the account, the key, the title and whether it is a film. Unset, or nothing to follow: [onRelayEnded].
     */
    @Volatile var onRelayFollow: ((Peer, String, String, String, Boolean) -> Unit)? = null

    private fun onRelayEnd(peer: Peer, m: Map<*, *>) {
        if (via != peer.id) return
        // the relay moves to another device of the group: followed once that one serves the stream
        // (this very device being the new one: it opens the stream itself, see becomeRelay)
        (m["host"] as? String)?.let { host -> if (host == deviceId) return; awaitRelay(host, m["a"] as? String, m["next"] as? String, (m["ti"] as? String).orEmpty().take(80), m["k"] == "vod"); return }
        // the old relay closing while it moves: nothing to say, the new one is awaited
        if (relayMoving) return
        val next = m["next"] as? String; val a = m["a"] as? String
        val follow = onRelayFollow
        if (next != null && a != null && follow != null && peer.onLan) follow(peer, a, next, (m["ti"] as? String).orEmpty().take(80), m["k"] == "vod")
        else onRelayEnded?.invoke(peer.name)
    }

    // ---- moving the relay to another device

    /** a device that is to serve the stream soon (a relay moving to it): followed once its status shows it */
    private class Await(val host: String, val acct: String, val key: String, val title: String, val vod: Boolean, val until: Long)
    @Volatile private var await: Await? = null

    /** the relay this device watches is moving to another device: the end of the old one is no loss to say */
    val relayMoving get() = await?.let { System.currentTimeMillis() < it.until } == true

    private fun awaitRelay(host: String, acct: String?, key: String?, title: String, vod: Boolean) {
        if (acct == null || key == null) return
        await = Await(host, acct, key, title, vod, System.currentTimeMillis() + MOVE_MS)
        App.main.postDelayed({
            val w = await ?: return@postDelayed
            // the new device never served it: the relay is over, said as such (and the stream offered here)
            if (System.currentTimeMillis() >= w.until) { await = null; onRelayEnded?.invoke(peers[w.host]?.name ?: "") }
        }, MOVE_MS + 200)
        checkAwait()
    }

    /** a status was heard: the device the relay moves to may serve it now */
    private fun checkAwait() {
        val w = await ?: return
        val p = peers[w.host] ?: return
        if (!p.holds.any { relayable(it) && it.ch == w.key }) return
        await = null
        onRelayFollow?.invoke(p, w.acct, w.key, w.title, w.vod)
    }

    /**
     * Makes [target] the device that serves the stream [host] serves now ([host] may be this device, [target] too):
     * [target] asks [host] to hand it over, [host] lets its stream go and tells its viewers to follow [target], which
     * then opens it (one stream at every instant: the old one closes before the new one opens).
     */
    fun moveRelay(host: Peer?, target: Peer?) {
        val hostId = host?.id ?: deviceId
        val targetId = target?.id ?: deviceId
        if (hostId == targetId) return
        if (targetId == deviceId) becomeRelay(hostId) else send(mapOf("t" to "be", "to" to targetId, "host" to hostId))
    }

    /** What the device that becomes the relay plays once [hostId] let its stream go (main thread): the item to open here. */
    @Volatile var onBecomeRelay: ((acct: String, key: String, title: String, vod: Boolean, at: Long) -> Unit)? = null

    private fun becomeRelay(hostId: String) {
        if (hostId == deviceId) return
        val peer = peers[hostId] ?: return
        val h = peer.holds.firstOrNull { relayable(it) } ?: return
        ask(mapOf("t" to "mv", "to" to hostId, "new" to deviceId), 8_000) { r ->
            val m = r as? Map<*, *> ?: return@ask
            if (m["ok"] != true) return@ask
            LinkLog.i { "relay moves here from ${peer.name}" }
            onBecomeRelay?.invoke(h.acct, h.ch ?: return@ask, h.title, h.vod, (m["pos"] as? Number)?.toLong() ?: 0L)
        }
    }

    /** the stream of this device moves to [m]'s device: let go, the viewers (and this device) follow it */
    private fun onMoveAsk(peer: Peer, m: Map<*, *>) {
        val rid = m["rid"]
        val h = mine[PLAYER]?.hold
        if (h == null || !relayable(h) || h.ch == null) { sendTo(peer, mapOf("t" to "mvok", "to" to peer.id, "rid" to rid, "ok" to false)); return }
        val pos = if (h.vod) RelayHub.player?.position ?: 0L else 0L
        // the viewers are told first, where to go
        send(mapOf("t" to "re", "c" to h.ch, "host" to peer.id, "next" to h.ch, "a" to h.acct, "ti" to h.title, "k" to if (h.vod) "vod" else "live"))
        // this device watches on, through the new relay, once it serves
        onRelayHandOver?.invoke()
        awaitRelay(peer.id, h.acct, h.ch, h.title, h.vod)
        sendTo(peer, mapOf("t" to "mvok", "to" to peer.id, "rid" to rid, "ok" to true, "pos" to pos))
    }

    /** What this device's player does when its stream moves to another device: stop (its place is let go). */
    @Volatile var onRelayHandOver: (() -> Unit)? = null

    /** the device whose relay an address of the local network is ("http://ip:port/r/..."), if one of the group */
    fun relayPeer(url: String): Peer? {
        if (!url.startsWith("http://") || "/r/" !in url) return null
        val hostPort = url.removePrefix("http://").substringBefore('/')
        return peers.values.firstOrNull { it.lan == hostPort }
    }
}
