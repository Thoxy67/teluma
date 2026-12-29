package com.thoxy.teluma.feature.link

import com.thoxy.teluma.data.Json
import com.thoxy.teluma.data.Playlist
import java.util.concurrent.ConcurrentHashMap

/**
 * What [LinkCore] needs of the device it runs on. [Link] gives it the real one; the tests (LinkSimTest) give each
 * simulated device its own, over a simulated network and clock.
 */
internal interface LinkEnv {
    /** this device's id in the group, its name, its signing key, what the others may do here */
    val id: String
    val name: String
    val key: DeviceKey
    val rights: LinkRights
    /** this device is in a group */
    val enabled: Boolean

    /** what is kept across starts, by name */
    fun text(k: String): String
    fun setText(k: String, v: String)

    /** the one thread everything here runs on: now, or [ms] later (a device in standby runs nothing) */
    fun post(run: Runnable)
    fun later(ms: Long, run: Runnable)
    fun cancel(run: Runnable)
    /** the group, the devices or what they play changed */
    fun changed()

    /** the playlists that are on, the limit this device knows for one ([com.thoxy.teluma.data.Connections]), whether it was set by hand */
    fun playlists(): Collection<Playlist>
    fun known(pl: Playlist): Int?
    fun byHand(pl: Playlist): Boolean
    /** the place of a device in the group's priorities, null: not in the list */
    fun rankOf(id: String): Int?

    /** [then] once this device's connections being closed are closed */
    fun quiet(then: () -> Unit)
    /** what this device's status says of itself besides its streams (name, addresses, key, rights, priorities) */
    fun said(): Map<String, Any?>
    /** straight to an address of this network, whoever is there */
    fun postTo(addr: String, sealed: ByteArray)

    /** a place is asked for: the group's ways open if they were not */
    fun wanted()
    /** nothing on this device needs the group's ways any more */
    fun idle(): Boolean
    /** the paths of the network this device was on are dead; a new network is there; say who we are on it */
    fun networkLost()
    fun networkUp()
    fun announce()
    /** "ip:port", an address said by a device, is one of a network this device is on */
    fun near(addr: String?): Boolean = false

    /** a status of [peer], for what it says of rights, of its addresses, and once it was taken in */
    fun onRights(peer: Link.Peer, m: Map<*, *>, auth: Auth, fresh: Boolean)
    fun onAddresses(peer: Link.Peer, m: Map<*, *>)
    fun onServer(peer: Link.Peer, m: Map<*, *>)
    fun onStatusTaken(peer: Link.Peer)
    /** may [peer] order [t] here; it may not, and is told */
    fun may(peer: Link.Peer, right: Right, auth: Auth, t: Any?, m: Map<*, *>): Boolean
    fun refused(peer: Link.Peer, right: Right, t: Any?, m: Map<*, *>)
    /** a message that is not about the places: proven, and allowed when it needs a right */
    fun onOrder(peer: Link.Peer, t: Any?, m: Map<*, *>)
    /** whether [peer]'s app is gone, asked of the network itself */
    fun probeGone(peer: Link.Peer, then: (Boolean) -> Unit)
    /** the streams of this device stopped because the group cannot be reached */
    fun cutOff()
}

/** The account of a playlist as the group names it: a hash of its login and password ([Slots.account]), never them. */
internal fun acctOf(pl: Playlist): String = Slots.fromStreams(pl) ?: hashed(Slots.account(pl.type, pl.url, pl.user, pl.pass))
internal fun hashed(s: String) = LinkCrypto.hex(LinkCrypto.sha256(s.toByteArray(Charsets.UTF_8))).take(20)

/** The same as 1.2 named it ([Slots.accountV1]). */
internal fun acctV1Of(pl: Playlist): String = LinkCrypto.hex(LinkCrypto.sha256(Slots.accountV1(pl.type, pl.url, pl.user).toByteArray(Charsets.UTF_8))).take(20)

/**
 * What the linked devices decide, without Android: the messages that are fresh, the devices and what they hold, the
 * claims, the places, the take-overs, the fence. One instance is one device ([Link] holds this device's; LinkSimTest
 * runs several at once). What is around it (sockets, screens, relays of a channel, rights shown to the user) is
 * [LinkEnv] and the ways ([LinkTransport]). Everything here runs on one thread.
 *
 * The wire and the rules are described in [Link] and docs/link.md.
 */
internal class LinkCore(private val env: LinkEnv) {
    val peers = ConcurrentHashMap<String, Link.Peer>()
    @Volatile var keys: Link.Keys? = null
    /** the ways the messages go ([LinkTransport]) */
    @Volatile var ways: List<LinkTransport> = emptyList()

    private val session = LinkCrypto.hex(LinkCrypto.randomBytes(4))
    private var counter = 0L
    val inbox = LinkInbox()

    /** when the group's keys came up (monotonic, 0: not yet) */
    @Volatile var upAt = 0L
    /**
     * When everyone's status was last asked for on a way that had just come up (0: never): the answers take
     * [Link.SYNC_MS], and until then nobody knows what the others hold.
     */
    @Volatile var syncAt = 0L
    private var lastStatus = 0L
    /** the limits said in the last status: said again as soon as one changes */
    private var saidLimits: List<Map<String, Any?>> = emptyList()
    /** when the timers last ran (monotonic: that clock goes on during standby, the timers do not; 0: never) */
    var tickAt = 0L
    /** the ways are closed because nothing needs them; the group and its keys stay */
    var parked = false
    /** when this device last woke ([woke], monotonic): a claim made before it is made again */
    private var wokeAt = 0L
    /** when this device last changed network, or woke from standby (monotonic): addresses learnt before mean nothing */
    var netAt = 0L; private set

    private fun changed() = env.changed()

    // ---- the timers, standby, the network

    /** The timers, every [Link.TICK_MS]; false: nothing needs the ways any more. */
    fun beat(): Boolean {
        woke()
        tickAt = LinkClock.now()
        if (env.idle()) return false
        if (LinkClock.since(lastStatus) >= Link.STATUS_MS) { publishNow(); prune() }
        // a limit learnt or set since: the others count with it now, not at the next status
        else if (limitsSaid() != saidLimits) publishNow()
        fence()
        return true
    }

    /**
     * After standby ([Link.slept]): as at a start, what the others hold is asked for and heard again before any place is
     * given ([ready] is false until then), and the streams nobody heard of for too long are let go ([fence]).
     */
    fun woke() {
        if (keys == null || parked || !Link.slept(tickAt, LinkClock.now())) return
        LinkLog.i { "awake after ${LinkClock.since(tickAt) / 1000} s" }
        tickAt = LinkClock.now(); wokeAt = tickAt
        forgetGreetings()
        syncAt = 0
        waking = true
        // (posted: this may run inside a request of the player, which a lost place would call back)
        env.post {
            // The streams of before are let go first, and only then is anything said: a status that still names one,
            // older than what another device plays by now, would make that device stop.
            fence()
            waking = false
            networkChanged(true)
            // the devices of this network, at the address each had
            for (peer in peers.values) peer.lan?.let { greet(it) }
            publishNow(ask = true)
        }
    }
    /** awake, the streams of before standby not looked at yet: no status leaves */
    private var waking = false

    /**
     * This device changed network ([up]: a new one is there; else the last one went): the server's connection
     * over the old one is dead without knowing it, the addresses learnt on it mean nothing on the next one (a
     * device that was "at home" is not any more), and the devices of the new one are found at once.
     */
    fun networkChanged(up: Boolean) {
        if (parked) return
        LinkLog.i { "network ${if (up) "changed" else "lost"}" }
        netAt = LinkClock.now()
        env.networkLost()
        for (peer in peers.values) peer.lanSeen = 0
        if (!up) { changed(); return }
        env.networkUp()
        syncAt = 0
        // the new interface may take a moment to have its address
        for (d in longArrayOf(0, 1_500, 5_000)) env.later(d) { env.announce(); if (d > 0) publishNow(ask = true) }
        changed()
    }

    /** The group's keys are there: it starts to count. */
    fun up(k: Link.Keys) { keys = k; upAt = LinkClock.now() }

    /** The group is left: nothing of it stays but the streams of this device, on its own count ([resume]). */
    fun down() {
        parked = false; tickAt = 0; waking = false
        ways = emptyList()
        keys = null; upAt = 0; syncAt = 0
        ending.clear(); onFree.clear(); forgetGreetings()
        peers.clear()
        inbox.clear()
    }

    /** What waited for the group goes on with this device's own count. */
    fun resume() = claims.values.toList().forEach { step(it) }

    /**
     * A way to the group has just come up (the server answered, a device of this network was found): everyone's status
     * is asked for. After a moment without any way, what the others hold has to be heard again before a stream opens.
     */
    fun wayUp(first: Boolean = false) {
        if (keys == null) return
        // [first]: the server was not connected before (what was said meanwhile was missed, unless the network carried it)
        if (syncAt == 0L || first && !allLinked) syncAt = LinkClock.now()
        publishNow(ask = true)
    }

    private val greeted = HashMap<String, Long>()
    /** when a status went back to each address of this network whose message was not proven ([answerHere]) */
    private val answered = HashMap<String, Long>()
    fun forgetGreetings() { greeted.clear(); answered.clear(); greetedFar.clear() }

    /** [key] may go now: its last time in [last] is [ms] ago (then noted). Made-up addresses do not pile up in it. */
    private fun pace(last: HashMap<String, Long>, key: String, ms: Long): Boolean {
        val now = LinkClock.now()
        last[key]?.let { if (now - it < ms) return false }
        if (last.size >= 128) { last.values.removeAll { now - it >= ms }; if (last.size >= 128) return false }
        last[key] = now
        return true
    }

    /** whoever is at [where] may be greeted now (not too often) */
    fun greetNow(where: String) = pace(greeted, where, 5_000)

    /** A device of the group announced itself at [addr] on this network: our status (asking for its own) goes straight there. */
    fun greet(addr: String) { if (keys != null && greetNow(addr)) statusTo(addr) }

    /**
     * A device heard through the server says an address of a network like this one's: it may be here, where a router or an
     * access point drops the broadcasts it would be found by. Asked there once a minute; only its own answer, from that
     * address, makes it a device of this network (another home may use the same addresses).
     */
    private fun greetFar(addr: String) { if (keys != null && pace(greetedFar, addr, 60_000)) statusTo(addr) }
    private val greetedFar = HashMap<String, Long>()

    /**
     * A status that is not proven fresh came from [addr] on this network: ours goes straight back there. It echoes the
     * nonce of the one received (this device is then proven there) and says one of its own (whose echo proves the other
     * here): only then is that address taken as the device's. (Not under [greet]'s pace: both sides may just have greeted.)
     */
    private fun answerHere(addr: String) { if (keys != null && pace(answered, addr, 1_000)) statusTo(addr) }

    private fun statusTo(addr: String) {
        env.postTo(addr, sealedStatus() ?: return)
        asked()
    }

    /** this device's status, sealed, asking for the others' (null: no group) */
    fun sealedStatus(): ByteArray? = keys?.takeIf { !waking }?.let { LinkCrypto.seal(it.key, frame(statusBody(ask = true))) }

    /** a status without streams, for the server this device leaves ([Link.setServer]) */
    fun farewell(): ByteArray? = keys?.let { LinkCrypto.seal(it.key, frame(statusBody(ask = false) + ("holds" to emptyList<Any>()))) }

    /** a status that asks for the others' has gone: the answers are waited for */
    fun asked() { if (syncAt == 0L) syncAt = LinkClock.now() }

    // ---- sending

    /** a message as sent: the envelope and the body, signed with this device's key ([LinkSig]) */
    private fun frame(body: Map<String, Any?>): String = LinkSig.sign(LinkSig.filled(Json.write(Link.envelope(body, env.id, session, ++counter, LinkClock.wall())).toString()), env.key)

    fun send(body: Map<String, Any?>, kept: Boolean = false) {
        val k = keys ?: return
        val sealed = LinkCrypto.seal(k.key, frame(body))
        for (w in ways) {
            if (w.room) { if (kept) w.status(sealed) else w.broadcast(sealed) {} }
            else if (w.both) for (peer in peers.values) if (w.reaches(peer)) w.direct(peer, sealed) { ok -> if (ok) env.post { peer.ackedAt = LinkClock.now() } }
        }
    }

    /**
     * One message for one device: by the first way that reaches it on its own (this network), and
     * when that fails (an address gone stale: the device changed network, its server another port), by the next one,
     * then the same message through the room ways (the receiver handles it once, by its counter). See [pick]. [every]: by
     * all of them at once, as the statuses (a take-over and its answer: someone waits for them, and a way that takes a
     * message without delivering it is only noticed seconds later).
     */
    fun sendTo(peer: Link.Peer, body: Map<String, Any?>, kind: LinkTransport.Kind = LinkTransport.Kind.RELIABLE, every: Boolean = false) {
        val k = keys ?: return
        val sealed = LinkCrypto.seal(k.key, frame(body))
        val order = pick(ways, peer)
        if (every) {
            for (w in order) w.direct(peer, sealed, kind) { ok ->
                if (!w.room) env.post { if (ok) peer.ackedAt = LinkClock.now() else if (w.name == "lan") peer.lanSeen = 0 }
            }
            return
        }
        fun from(i: Int) {
            val w = order.getOrNull(i) ?: return
            // the rooms last, all at once
            if (w.room) { order.drop(i).forEach { it.direct(peer, sealed, kind) {} }; return }
            var over = false
            fun next() { if (!over) { over = true; from(i + 1) } }
            w.direct(peer, sealed, kind) { ok ->
                env.post {
                    if (ok) { peer.ackedAt = LinkClock.now(); over = true }
                    else {
                        LinkLog.i { "${w.name} to ${peer.name} failed" }
                        if (w.name == "lan") peer.lanSeen = 0
                        next()
                    }
                }
            }
            // no word of it yet: the next way carries it too, without waiting for this one to give up (whoever gets it twice
            // follows it once)
            env.later(SLOW_MS) { next() }
        }
        from(0)
    }

    /** One message for a device of this network, that goes no other way, whatever becomes of it. */
    fun sendHere(peer: Link.Peer, body: Map<String, Any?>) {
        val k = keys ?: return
        val sealed = LinkCrypto.seal(k.key, frame(body))
        ways.firstOrNull { it.name == "lan" && it.reaches(peer) }?.direct(peer, sealed, LinkTransport.Kind.RELIABLE) {}
    }

    // ---- questions and their answers

    private val waiting = HashMap<String, (Any?) -> Unit>()
    /** answers that come in parts ([Chunks]) */
    private val chunks = Chunks()

    fun ask(body: Map<String, Any?>, timeoutMs: Long, then: (Any?) -> Unit) {
        val rid = LinkCrypto.hex(LinkCrypto.randomBytes(6))
        waiting[rid] = then
        val to = (body["to"] as? String)?.let { peers[it] }
        if (to != null) sendTo(to, body + ("rid" to rid), every = body["t"] == "take") else send(body + ("rid" to rid))
        env.later(timeoutMs) { waiting.remove(rid)?.invoke(null) }
    }

    private fun answer(rid: String?, value: Any?) { rid ?: return; waiting.remove(rid)?.invoke(value) }

    // ---- receiving

    /** a message of the group, and the way it came */
    fun receive(text: String, way0: LinkTransport.From) {
        // the first message after standby may come before the timers: nothing is answered with the streams of before
        woke()
        // the sender's signature ([LinkSig]): only what it signed is read
        val (signedText, sig) = LinkSig.split(text)
        val m = runCatching { Json.parse(signedText) }.getOrNull() as? Map<*, *> ?: return
        val from = m["from"] as? String ?: return
        if (from == env.id) return
        val t = m["t"]
        // the key its status says (this message's own, for a status), checked against the one pinned when it was approved
        val said = (if (t == "st") m["dk"] as? String else null) ?: peers[from]?.dk
        val auth = LinkRights.authOf(env.rights.keyOf(from), said, sig != null) { k -> sig != null && LinkSig.verify(k, signedText, sig) }
        if (auth == Auth.FORGED || auth == Auth.UNKNOWN) {
            // before the inbox: a message that is not its device's cannot use up that device's counter. A status still
            // counts what it holds (more streams can only keep a place from opening); nothing else of it is followed
            val to0 = m["to"] as? String
            if (to0 != null && to0 != env.id) return
            val peer = if (t == "st") peerOf(from) else peers[from]
            if (auth == Auth.FORGED) { LinkLog.i { "$t under the name of ${peer?.name ?: from}: wrong signature" }; peer?.forgedAt = LinkClock.now() }
            if (t == "st" && peer != null) {
                // the invariant first: counted like any status of the group (a device whose key changed still holds its streams)
                if (!way0.stored) peer.seen = LinkClock.now()
                onStatus(peer, m, false, true, way0, Link.sessionOf(m), 0L, null, auth); changed()
            } else if (auth == Auth.UNKNOWN && peer != null) askFresh(peer)
            return
        }
        val s = Link.sessionOf(m)
        val n = (m["n"] as? Number)?.toLong() ?: 0L
        val at = (m["at"] as? Number)?.toLong() ?: 0L
        val echo = (m["echo"] as? Map<*, *>)?.get(env.id) as? String
        val to = m["to"] as? String
        // over the local network: anyone on it can post again a message it read there, so only a device of 1.2 (it echoes
        // nothing, it could never be proven) is taken at its word
        val way = if (way0.lan != null) LinkTransport.From(way0.way, lan = way0.lan, direct = LinkInbox.lanProves((m["v"] as? Number)?.toInt(), env.rights.keyOf(from) != null))
        else way0
        val verdict = inbox.judge(from, s, n, at, way.direct, echo)
        if (verdict == LinkInbox.Verdict.DUP) { if (t == "st" && way.lan != null) alsoHere(peers[from] ?: return, m, way.lan, s, n); return }
        if (to != null && to != env.id) return
        val fresh = verdict == LinkInbox.Verdict.FRESH
        val known = peers.containsKey(from)
        val peer = peerOf(from) ?: return
        val now = LinkClock.now()
        if (t == "st" && !way.stored || fresh) peer.seen = now
        if (fresh) peer.heardBy[way.way] = now
        // an answer to a question of this device (a random id it is waiting for) cannot be an old copy; anything else that
        // could be one is not followed
        val answer = t == "took" || t == "rs" || t == "mvok" || t == "casted" || t == "pls" || t == "ra" || t == "ado" || t == "dcr"
        if (t != "st" && !fresh && !answer) {
            LinkLog.i { "$t of ${peer.name} not followed ($verdict, ${way.way}, s=$s st=${peer.stS})" }
            askFresh(peer)
            return
        }
        if (fresh && t != "bye") remember(from)
        // what it asks of this device needs a right here ([LinkRights]): checked on this side, whatever the sender's screen showed
        val right = LinkRights.rightFor(t, m)
        if (right != null && !env.may(peer, right, auth, t, m)) {
            LinkLog.i { "$t of ${peer.name} refused: no ${right.code} ($auth)" }
            env.refused(peer, right, t, m)
            return
        }
        when (t) {
            "st" -> onStatus(peer, m, fresh, known, way, s, n, echo, auth)
            "bye" -> { peers.remove(from); forget(from) }
            "take" -> onTake(peer, m)
            "took", "rs", "mvok", "ra", "ado", "dcr" -> answer(m["rid"] as? String, m)
            "casted" -> answer(m["rid"] as? String, m["how"])
            "pls" -> {
                val rid = m["rid"] as? String
                val of = (m["of"] as? Number)?.toInt()
                if (of == null || of <= 1) answer(rid, m)
                // a part of the answer: the whole once every part came (the question's own timeout bounds the wait)
                else if (rid != null && rid in waiting) chunks.add(rid, (m["i"] as? Number)?.toInt() ?: -1, of, m["data"] as? String)?.let { answer(rid, m + ("data" to it)) }
            }
            // a remote's presses change nothing the panels show; one that came late (the slow way) is not pressed
            "key" -> { if (age(from, s, at) < Link.KEY_AGE_MS) env.onOrder(peer, t, m); return }
            "text" -> { env.onOrder(peer, t, m); return }
            else -> env.onOrder(peer, t, m)
        }
        changed()
    }

    /**
     * The device [id], new or known. Past [MAX_PEERS] (made-up ids: no household has that many) the one silent for longest
     * gives its place, never one whose streams still count; null: they all do.
     */
    private fun peerOf(id: String): Link.Peer? {
        peers[id]?.let { return it }
        if (peers.size >= MAX_PEERS) peers.remove((peers.values.filter { !it.holding }.minByOrNull { it.seen } ?: return null).id)
        return Link.Peer(id).also { peers[id] = it }
    }

    /** the age of a message of a proven session, by its sender's clock set right (0 when that cannot be told) */
    private fun age(from: String, s: String?, at: Long): Long = inbox.age(from, s, at) ?: 0L

    /** a device said something that cannot be proven fresh: its status is asked for (it then echoes ours), not too often */
    private fun askFresh(peer: Link.Peer) {
        if (LinkClock.since(peer.askedAt) < 5_000) return
        peer.askedAt = LinkClock.now()
        publishNow(ask = true)
    }

    private fun parseHolds(m: Map<*, *>): List<Slots.Hold> = (m["holds"] as? List<*>)?.take(Slots.MAX_HOLDS)?.mapNotNull { h -> (h as? Map<*, *>)?.let {
        val a = ownAcct(it["a2"] as? String, it["a"] as? String) ?: return@mapNotNull null
        Slots.Hold(a, it["c"] as? String, (it["ti"] as? String).orEmpty().take(80), it["k"] == "vod",
            (it["i"] as? String).orEmpty().take(40), (it["ts"] as? Number)?.toLong() ?: 0L, it["p"] == true,
            (it["r"] as? Number)?.toInt()?.takeIf { r -> r in 0 until Prio.MAX })
    } }.orEmpty()

    /**
     * An account as another device names it: the name of now ([a2]) when it said one; else (a device of 1.2) the old
     * name, turned into the new one when it is one of this device's playlists.
     */
    private fun ownAcct(a2: String?, a: String?): String? {
        if (!a2.isNullOrEmpty()) return a2
        if (a.isNullOrEmpty()) return null
        return v1Names()[a] ?: a
    }

    private fun v1Names(): Map<String, String> = env.playlists().associate { acctV1Of(it) to acctOf(it) }

    private fun onStatus(peer: Link.Peer, m: Map<*, *>, fresh: Boolean, known: Boolean, way: LinkTransport.From, s: String?, n: Long, echo: String?, auth: Auth) {
        val now = LinkClock.now()
        val holds = parseHolds(m)
        if (auth == Auth.FORGED || auth == Auth.UNKNOWN) {
            // not that device's (or not proven yet): what it holds is added to what is counted, nothing else is taken
            // (against new streams only: it stops none that plays here, [Slots.Hold.unsure])
            if (peer.holding) peer.holds = Slots.withUnsure(peer.holds, holds)
            askFresh(peer)
            return
        }
        env.onRights(peer, m, auth, fresh)
        // where the group's messages went, signed by its device: true however old (a version tells the last)
        if (auth == Auth.SIGNED || auth == Auth.NEW_KEY) env.onServer(peer, m)
        val lanPort = (m["lan"] as? String)?.substringAfterLast(':')?.toIntOrNull()?.takeIf { it in 1..65535 }
        if (fresh) {
            // the ways do not keep the order: a status older than the last one heard of this session says nothing new
            if (s == peer.stS && n <= peer.stN) return
            peer.stS = s; peer.stN = n; peer.statusAt = now
            peer.holds = holds
            peer.limits = (m["lim"] as? List<*>)?.take(32)?.mapNotNull { l -> (l as? Map<*, *>)?.let {
                (ownAcct(it["a2"] as? String, it["a"] as? String) ?: return@mapNotNull null) to (((it["n"] as? Number)?.toInt() ?: 0) to (it["u"] == true))
            } }?.toMap().orEmpty()
            learn(peer.limits)
            peer.via = m["via"] as? String
            peer.tv = m["tv"] == true
            env.onAddresses(peer, m)
            // it echoes a nonce of ours: it heard this device then
            inbox.issuedAt(echo)?.let { if (it > peer.hearsUsAt) peer.hearsUsAt = it }
            // heard over a way that never went down (a link that outlived a network change): the group is there again
            if (syncAt == 0L) wayUp()
        } else {
            // perhaps an old copy (a server's), perhaps a device whose clock is far off: its streams count, none is let go
            // of on its word, and its status is asked for (the answer echoes ours and proves it)
            // (an ephemeral status a relay kept and hands back at the subscription may be an hour old: only asked about;
            // a device's kept record, latest only and expiring, counts)
            val keep = if (peer.holding) peer.holds else emptyList()
            if (!way.stored) peer.holds = Slots.withUnsure(keep, holds)
            if (peer.name.isEmpty()) peer.name = (m["name"] as? String)?.take(40).orEmpty()
            peer.qn = (m["qn"] as? String)?.take(16)
            if (way.lan != null && lanPort != null) answerHere("${way.lan}:$lanPort") else askFresh(peer)
        }
        peer.name = (m["name"] as? String)?.take(40) ?: peer.name
        // the name the user gave it here
        env.rights.entry(peer.id)?.alias?.ifEmpty { null }?.let { peer.name = it }
        peer.qn = (m["qn"] as? String)?.take(16)
        if (m.containsKey("ck")) peer.acks = true
        // its address on our network: only from a message that came that way (an address said through the server may be
        // another home's 192.168.1.x), and proven fresh (an old one posted again would send what is for it elsewhere)
        if (way.lan != null) { if (fresh && lanPort != null) { peer.lan = "${way.lan}:$lanPort"; peer.lanSeen = now; peer.lanHeard = now } }
        // said fresh by another way: a device whose server is elsewhere now has left this network
        else if (fresh && !peer.onLan && env.near(m["lan"] as? String)) greetFar(m["lan"] as String)
        else if (fresh && peer.onLan && Link.movedAway(peer.lan, m["lan"] as? String)) { LinkLog.i { "${peer.name} left this network" }; peer.lanSeen = 0 }
        peer.holds.forEach { if (it.ts > lamport) lamport = it.ts }
        // the claims of this device it has heard
        (m["ck"] as? List<*>)?.forEach { e ->
            val l = e as? List<*> ?: return@forEach
            if (l.size >= 3 && l[0] == env.id) claims[l[1] as? String]?.let { c -> if (c.hold?.ts == (l[2] as? Number)?.toLong()) { c.acked += peer.id; settle(c) } }
        }
        env.onStatusTaken(peer)
        // a claim of its, not yet acknowledged here: said at once (it waits for it); a device new to us has not heard
        // us either; one that asks has just come (back)
        val claimsNew = holds.any { it.pending && "${peer.id}/${it.id}/${it.ts}" !in acknowledged }
        // (asked: at once, a claim of that device may wait for what this one holds)
        if (claimsNew || m["q"] == true) publishNow() else if (!known) publish()
        review()
        // the last answer awaited: what waits for the group goes on now, not at its next look
        if (fresh && ready) claims.values.filter { it.hold == null }.toList().forEach { step(it) }
    }

    /**
     * The last status taken from [peer], here again by the local network: the server's copy came first (a server of the same
     * network is often the faster one). It is on this network all the same, which nothing else would say. Only from the
     * address the status itself says (signed): the same message posted again from another one moves nothing.
     */
    private fun alsoHere(peer: Link.Peer, m: Map<*, *>, ip: String, s: String?, n: Long) {
        val said = m["lan"] as? String ?: return
        if (s != peer.stS || n != peer.stN || said.substringBeforeLast(':') != ip || said.substringAfterLast(':').toIntOrNull() !in 1..65535) return
        val was = peer.onLan
        val now = LinkClock.now()
        peer.lan = said; peer.lanSeen = now; peer.lanHeard = now
        if (!was) changed()
    }

    private fun prune() {
        peers.values.removeAll { LinkClock.since(it.seen) > 24 * 3600_000L && !it.onLan }
        changed()
    }

    // ---- the devices of the group as this one remembers them (their ids alone, kept)

    /**
     * The other devices heard in this group, with the day each was last heard: what tells a group of one (nobody to
     * ask before a stream opens) from a group that cannot be reached. One not heard for [Link.KNOWN_DAYS] is forgotten.
     * (Days of the date: a wrong date at worst forgets or keeps a device a while longer.)
     */
    private val known: LinkedHashMap<String, Long> by lazy {
        val m = LinkedHashMap<String, Long>()
        val today = LinkClock.wall() / DAY
        for (e in env.text("link_known").split(',')) {
            val id = e.substringBefore(':'); val day = e.substringAfter(':', "").toLongOrNull() ?: continue
            if (id.isNotEmpty() && today - day in -1..Link.KNOWN_DAYS.toLong()) m[id] = day
        }
        m
    }

    private fun saveKnown() = env.setText("link_known", known.entries.joinToString(",") { "${it.key}:${it.value}" })

    private fun remember(id: String) {
        val today = LinkClock.wall() / DAY
        if (known[id] == today) return
        known[id] = today
        while (known.size > 32) known.remove(known.keys.first())
        saveKnown()
    }

    fun forget(id: String) { if (known.remove(id) != null) saveKnown() }

    /** the devices of the group this one remembers (ids) */
    val knownDevices: Set<String> get() = known.keys.toSet()

    /** Leaving the group: neither its devices nor the limits they said are kept. */
    fun forgetAll() { known.clear(); saveKnown(); learned.clear(); env.setText("link_limits", "") }

    /** there are other devices in the group */
    private val others get() = known.isNotEmpty()

    /**
     * every other device of the group is reached right now by a way of its own (this network): messages
     * reach them without the server
     */
    val allLinked get() = others && known.keys.all { linked(it) }
    private fun linked(id: String) = peers[id]?.let { p -> ways.any { !it.room && it.both && it.reaches(p) } } == true

    /**
     * a way to each of the other devices works: a room it listens to answers (the server), or
     * it is reached on its own (or there is nobody else, and a way works)
     */
    val reachable get() = if (!others) ways.any { it.up } else ways.toList().let { all ->
        known.keys.all { id -> all.any { it.room && it.up && it.covers(id) } || linked(id) } }

    /** the group is up and what the others hold has been heard */
    val ready get() = keys != null && syncAt != 0L && (LinkClock.since(syncAt) >= Link.SYNC_MS || allAnswered) && reachable

    /** every other device of the group said its status since everyone's was asked for: no need to wait [Link.SYNC_MS] */
    private val allAnswered get() = others && known.keys.all { id -> peers[id]?.let { it.statusAt != 0L && it.statusAt >= syncAt } == true }

    // ---- this device's status

    /** a stream of this device: its place, the playlist it counts against, what to do when its place is lost */
    class Own(var hold: Slots.Hold, val pl: Playlist, var lost: (String?) -> Unit, val forced: Boolean = false)
    /** a stream that waits for its place */
    class Claim(val id: String, val pl: Playlist, val acct: String, val ch: String?, val title: String, val vod: Boolean,
                val lost: (String?) -> Unit, val then: (Link.Grant) -> Unit) {
        var born = LinkClock.now()
        /** said to the group (pending) once the group is up, and when */
        var hold: Slots.Hold? = null
        var claimedAt = 0L
        /** the devices that said they heard it */
        val acked = HashSet<String>()
    }
    val mine = LinkedHashMap<String, Own>()
    val claims = LinkedHashMap<String?, Claim>()
    /** the claims of the other devices this one has said it heard ("device/stream/ts") */
    private val acknowledged = LinkedHashSet<String>()
    /** the stamp of the last claim made or heard: the next one is later ([Slots]) */
    private var lamport = 0L
    /** the device this one watches through */
    @Volatile var via: String? = null
    private val publishLater = Runnable { publishNow() }
    /** the last status kept on the server listed streams (an empty one replaces it once) */
    private var keptHolds = false

    /** a stream, a claim, a question or a relay of this device needs the group */
    val busy get() = mine.isNotEmpty() || claims.isNotEmpty() || ending.isNotEmpty() || waiting.isNotEmpty() || via != null

    fun publish() { env.cancel(publishLater); env.later(300, publishLater) }
    /** nothing is said any more (the ways close) */
    fun quietDown() = env.cancel(publishLater)

    private fun statusBody(ask: Boolean): Map<String, Any?> {
        // (one that already plays again under the same name is the same place, not two)
        val now = ownHolds()
        val holds = now + ending.filter { e -> now.none { it.acct == e.acct && it.id == e.id } }
        // (the 1.2 names of this device's accounts, said beside the new ones for older devices)
        val v1 = env.playlists().associate { acctOf(it) to acctV1Of(it) }
        val limits = limitsSaid().also { saidLimits = it }
        val body = linkedMapOf<String, Any?>("t" to "st")
        body.putAll(env.said())
        body["holds"] = holds.map { h -> linkedMapOf("a" to (v1[h.acct] ?: h.acct), "a2" to h.acct, "c" to h.ch, "ti" to h.title, "k" to if (h.vod) "vod" else "live", "i" to h.id, "ts" to h.ts, "p" to h.pending)
            .apply { h.rank?.let { put("r", it.toLong()) } } }
        body["lim"] = limits
        body["via"] = via
        body["qn"] = inbox.issue()
        body["echo"] = peers.values.filter { it.online && it.qn != null }.associate { it.id to it.qn }
        body["ck"] = othersClaims().map { (dev, h) -> acknowledged += "$dev/${h.id}/${h.ts}"; listOf(dev, h.id, h.ts) }
        while (acknowledged.size > 256) acknowledged.remove(acknowledged.first())
        if (ask) body["q"] = true
        return body
    }

    private fun othersClaims(): List<Pair<String, Slots.Hold>> =
        peers.values.filter { it.holding }.flatMap { peer -> peer.holds.filter { it.pending }.map { peer.id to it } }

    fun publishNow(ask: Boolean = false) {
        if (keys == null || parked || waking) return
        env.cancel(publishLater)
        lastStatus = LinkClock.now()
        val holds = ownHolds().isNotEmpty() || ending.isNotEmpty()
        send(statusBody(ask), kept = holds || keptHolds)
        keptHolds = holds
    }

    /**
     * The limits of the accounts of the playlists that are on, for the devices that have the same account without one:
     * those a provider said or the user set (0 set by hand: no limit); a limit only assumed is not said.
     */
    private fun limitsSaid(): List<Map<String, Any?>> = env.playlists().mapNotNull { pl ->
        if (pl.type == Playlist.TYPE_JELLYFIN) return@mapNotNull null
        val n = env.known(pl) ?: return@mapNotNull null
        val hand = env.byHand(pl)
        if (n > 0 || hand) linkedMapOf<String, Any?>("a" to acctV1Of(pl), "a2" to acctOf(pl), "n" to n.toLong(), "u" to hand) else null
    }.distinctBy { it["a2"] }

    /** [said], an account named by another device, is [mine] (named now, or as 1.2 did) */
    fun same(mine: String, said: Any?, pl: Playlist?): Boolean = said == mine || pl != null && said == acctV1Of(pl)

    // ---- the account's streams: a place for each, before it opens

    fun ownHolds(): List<Slots.Hold> = mine.values.map { it.hold } + claims.values.mapNotNull { it.hold }

    fun othersHolds(): Map<String, List<Slots.Hold>> {
        val m = HashMap<String, List<Slots.Hold>>()
        for (peer in peers.values) if (peer.holding && peer.holds.isNotEmpty()) m[peer.id] = peer.holds
        return m
    }

    fun limitOf(acct: String, pl: Playlist?): Int {
        if (pl?.type == Playlist.TYPE_JELLYFIN) return 0
        return Slots.limit(pl?.let { env.known(it) }, pl != null && env.byHand(pl),
            peers.values.mapNotNull { it.limits[acct] }.ifEmpty { listOfNotNull(learned[acct]) })
    }

    /** another device said a limit for [acct] */
    fun limitHeard(acct: String): Boolean = peers.values.any { it.limits[acct] != null } || learned[acct] != null

    /**
     * The limits the other devices said, kept: a device that has the account without its limit (an M3U list of an
     * Xtream account) still knows it when the app starts and the group cannot be heard yet.
     */
    private val learned: ConcurrentHashMap<String, Pair<Int, Boolean>> by lazy {
        val m = ConcurrentHashMap<String, Pair<Int, Boolean>>()
        for (e in env.text("link_limits").split(',')) {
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
        env.setText("link_limits", learned.entries.joinToString(",") { "${it.key.filter { c -> c.isLetterOrDigit() }}:${it.value.first}:${if (it.value.second) 1 else 0}" })
    }

    private fun stamp(): Long = maxOf(LinkClock.wall(), lamport + 1).also { lamport = it }
    private fun myRank() = env.rankOf(env.id)

    /**
     * How long a claim stands at least before its stream opens: no time when nobody else is there to cross it, or when
     * every device there acknowledges claims (it then waits for their word, [Link.ACK_MS] at most).
     */
    private fun claimMs(): Long {
        val on = peers.values.filter { it.online && !it.acks }
        return if (on.isEmpty()) 0 else if (on.all { it.onLan }) Link.CLAIM_LAN_MS else Link.CLAIM_MS
    }

    /** See [Link.acquire]. */
    fun acquire(id: String, pl: Playlist?, ch: String?, title: String, vod: Boolean = false, lost: (String?) -> Unit, then: (Link.Grant) -> Unit) {
        woke()
        // what [id] was waiting for is not wanted any more
        claims.remove(id)?.let { if (it.hold != null) publish() }
        if (pl == null) { release(id); then(Link.Grant.OK); return }
        val acct = acctOf(pl)
        val cur = mine[id]
        if (cur != null && cur.hold.acct == acct) {
            cur.hold = Slots.Hold(acct, ch, title, vod, id, cur.hold.ts, rank = cur.hold.rank); cur.lost = lost
            publish(); then(Link.Grant.OK); return
        }
        val c = Claim(id, pl, acct, ch, title, vod, lost, then)
        claims[id] = c
        step(c)
    }

    /** See [Link.acquireAnyway]. */
    fun acquireAnyway(id: String, pl: Playlist, ch: String?, title: String, vod: Boolean = false, lost: (String?) -> Unit): Boolean {
        val acct = acctOf(pl)
        if (holders(acct).isNotEmpty() || mine.values.any { it.forced }) return false
        val limit = limitOf(acct, pl)
        if (limit > 0 && ownHolds().count { it.acct == acct && it.id != id } >= limit) return false
        claims.remove(id); mine.remove(id)
        LinkLog.i { "play anyway $id $ch: the group cannot be reached" }
        mine[id] = Own(Slots.Hold(acct, ch, title, vod, id, stamp(), rank = myRank()), pl, lost, forced = true)
        publishNow()
        return true
    }

    private fun step(c: Claim) {
        if (claims[c.id] !== c) return
        LinkLog.i { "step ${c.id} ready=$ready limit=${limitOf(c.acct, c.pl)} count=${Slots.count(c.acct, ownHolds(), othersHolds())} others=${othersHolds().mapValues { e -> e.value.map { "${it.id}:${it.ch}:${it.pending}" } }}" }
        // a recording that starts with no screen open: the group comes up for it
        env.wanted()
        // standby between the question and now: the group is asked again, as for a new one
        woke()
        if (c.born < wokeAt) c.born = LinkClock.now()
        val limit = limitOf(c.acct, c.pl)
        // this device's own streams alone decide: no group, or no limit
        val alone = { if (limit > 0 && ownHolds().count { it.acct == c.acct } >= limit) { if (!yieldDownload(c, limit)) finish(c, Link.Grant.FULL) } else grant(c) }
        if (!env.enabled) return alone()
        if (!ready) {
            // the group's ways are coming up: what the others hold, and the limits they know, are heard first
            if (LinkClock.since(c.born) < Link.READY_MS) { env.later(250) { if (c.hold == null) step(c) }; return }
            // nobody else was ever heard in this group: nothing to ask. Else the others may hold the account's streams
            return if (limit > 0 && others) finish(c, Link.Grant.UNREACHABLE) else alone()
        }
        if (limit <= 0) return alone()
        if (Slots.count(c.acct, ownHolds(), othersHolds()) >= limit) { if (!yieldDownload(c, limit)) finish(c, Link.Grant.FULL); return }
        val h = Slots.Hold(c.acct, c.ch, c.title, c.vod, c.id, stamp(), pending = true, rank = myRank())
        c.hold = h
        c.claimedAt = LinkClock.now()
        val wait = claimMs()
        if (wait == 0L && waitingFor(c).isEmpty()) return settle(c)
        publishNow()
        // (the claim may be made again meanwhile, after standby: these are for this one)
        if (wait > 0) env.later(wait) { if (c.hold === h) settle(c) }
        env.later(Link.ACK_MS) { if (c.hold === h) settle(c, last = true) }
    }

    /**
     * The account's streams are all taken, one of them by a download of this device: it stops (it goes on afterwards), and
     * [c] is looked at again once its connection is closed. False: that would not make room, or [c] is a download too.
     */
    private fun yieldDownload(c: Claim, limit: Int): Boolean {
        if (c.id.startsWith(Link.DOWNLOAD)) return false
        val asked = claims.values.filter { it.acct == c.acct && it.hold != null && it.id.startsWith(Link.DOWNLOAD) }
        val open = mine.values.filter { it.hold.acct == c.acct && it.hold.id.startsWith(Link.DOWNLOAD) }
        if (asked.isEmpty() && open.isEmpty()) return false
        if (Slots.count(c.acct, ownHolds(), if (env.enabled) othersHolds() else emptyMap()) - asked.size - open.size >= limit) return false
        LinkLog.i { "${c.id}: the download gives its place" }
        asked.forEach { finish(it, Link.Grant.FULL) }
        open.forEach { lose(it, null) }
        whenFree { step(c) }
        return true
    }

    /** the devices online that acknowledge claims and have not said they heard [c] */
    private fun waitingFor(c: Claim) = peers.values.filter { it.online && it.acks && it.id !in c.acked }

    /** The claim has stood its time: the stream opens if no other claim or stream came before it. */
    private fun settle(c: Claim, last: Boolean = false) {
        if (claims[c.id] !== c) return
        val h = c.hold ?: return
        // standby while the claim stood: what was heard before it says nothing of now
        woke()
        if (c.claimedAt < wokeAt) { c.hold = null; c.acked.clear(); step(c); return }
        if (!last && (LinkClock.since(c.claimedAt) < claimMs() || waitingFor(c).isNotEmpty())) return
        LinkLog.i { "settle ${c.id} reachable=$reachable acked=${c.acked.size} waiting=${waitingFor(c).map { it.name }} keeps=${Slots.keeps(limitOf(c.acct, c.pl), env.id, h, ownHolds(), othersHolds())}" }
        if (others && !reachable) return finish(c, Link.Grant.UNREACHABLE)
        if (Slots.keeps(limitOf(c.acct, c.pl), env.id, h, ownHolds(), othersHolds())) grant(c) else finish(c, Link.Grant.FULL)
    }

    private fun grant(c: Claim) {
        LinkLog.i { "grant ${c.id} ${c.ch}" }
        claims.remove(c.id)
        val old = mine[c.id]?.hold
        mine[c.id] = Own(Slots.Hold(c.acct, c.ch, c.title, c.vod, c.id, c.hold?.ts ?: stamp(), rank = c.hold?.rank ?: myRank()), c.pl, c.lost)
        // the stream this one replaces, of another account, still has its connection until this one opens
        val open = { publishNow(); c.then(Link.Grant.OK) }
        if (old != null && old.acct != c.acct) ended(old, open) else open()
    }

    private fun finish(c: Claim, g: Link.Grant) {
        LinkLog.i { "finish ${c.id} $g" }
        claims.remove(c.id)
        if (c.hold != null) publishNow()
        c.then(g)
    }

    /** See [Link.release]. */
    fun release(id: String) {
        val c = claims.remove(id)
        val o = mine.remove(id)
        if (o != null) ended(o.hold)
        else if (c?.hold != null) publish()
    }

    /** the streams of this device that ended while their connections are being closed: the others still count them */
    val ending = ArrayList<Slots.Hold>()
    /** what waits for them ([whenFree]) */
    private val onFree = ArrayList<() -> Unit>()

    /** [h] is over ([stop]: what closes it, if not done yet): its place is said free once its connection is closed. */
    private fun ended(h: Slots.Hold, stop: () -> Unit = {}) {
        if (keys == null) return stop()
        // (no channel said: nobody can watch it through this device any more)
        val e = Slots.Hold(h.acct, null, h.title, h.vod, h.id, h.ts, rank = h.rank)
        ending += e
        stop()
        env.quiet {
            if (ending.remove(e)) publishNow()
            if (ending.isEmpty()) { val l = onFree.toList(); onFree.clear(); l.forEach { it() } }
        }
    }

    /** [then] once the streams that ended here are really closed, and said so (at once when there are none) */
    fun whenFree(then: () -> Unit) { if (ending.isEmpty()) then() else onFree += then }

    /** See [Link.spare]. */
    fun spare(pl: Playlist): Boolean {
        val a = acctOf(pl)
        val limit = limitOf(a, pl)
        return limit == 0 || Slots.count(a, ownHolds(), othersHolds()) + 1 <= limit && othersClaims().none { it.second.acct == a }
    }

    /** See [Link.holdSpare]. */
    fun holdSpare(pl: Playlist, ch: String?, title: String): Boolean {
        if (!spare(pl)) return false
        if (!env.enabled) return true
        mine[Link.ZAP] = Own(Slots.Hold(acctOf(pl), ch, title, false, Link.ZAP, stamp(), rank = myRank()), pl, lost = {})
        publishNow()
        return true
    }

    /** See [Link.room]. */
    fun room(pl: Playlist): Boolean {
        val a = acctOf(pl)
        val limit = limitOf(a, pl)
        // (a download gives its place too)
        val gives = (if (mine[Link.PLAYER]?.hold?.acct == a) 1 else 0) + ownHolds().count { it.acct == a && it.id.startsWith(Link.DOWNLOAD) }
        return limit <= 0 || Slots.count(a, ownHolds(), othersHolds()) - gives < limit
    }

    fun lose(o: Own, by: String?) {
        LinkLog.i { "lose ${o.hold.id} ${o.hold.ch} by=$by" }
        if (mine[o.hold.id] === o) mine.remove(o.hold.id)
        ended(o.hold) { o.lost(by) }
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
            if (claims[c.id] === c && !Slots.keeps(limitOf(c.acct, c.pl), env.id, h, ownHolds(), o)) finish(c, Link.Grant.FULL)
        }
        for (w in mine.values.toList()) {
            val a = w.hold.acct
            val limit = limitOf(a, w.pl)
            // (a stream in another app cannot be stopped from here: letting its place go would only hide it)
            if (limit <= 0 || mine[w.hold.id] !== w || w.hold.id == Link.EXTERNAL) continue
            if (!Slots.keeps(limit, env.id, w.hold, ownHolds(), o)) lose(w, peers.values.firstOrNull { it.holding && it.holds.any { h -> h.acct == a && !h.pending } }?.name)
        }
    }

    /**
     * The other devices stop counting the streams of a device they do not hear ([Link.HOLD_MS]): one that plays on while
     * its status reaches nobody would then be one stream too many. So when nothing took this device's status for
     * [Link.FENCE_MS] ([delivered]), its streams of the accounts with a limit stop (not one the user started anyway).
     */
    private fun fence() {
        if (keys == null || mine.isEmpty() || !others || delivered()) return
        val cut = mine.values.filter { !it.forced && it.hold.id != Link.EXTERNAL && limitOf(it.hold.acct, it.pl) > 0 }
        if (cut.isEmpty()) return
        LinkLog.i { "fence: ${cut.map { it.hold.id }} (reachable $reachable, linked $allLinked)" }
        // (its place went to whoever asked since: while it closes it comes after them, not before)
        cut.forEach { it.hold = Slots.Hold(it.hold.acct, it.hold.ch, it.hold.title, it.hold.vod, it.hold.id, stamp(), rank = it.hold.rank); lose(it, null) }
        env.cutOff()
    }

    /**
     * This device's status reached each device of the group lately: a room it listens to took one (the server), or that device took one by a way of its own
     * (this network); and no device heard here
     * says it has not heard this one for [Link.FENCE_MS] (what it echoes).
     */
    private fun delivered(): Boolean {
        // the group has just come up: nothing could be delivered yet
        if (LinkClock.since(upAt) < Link.FENCE_MS) return true
        if (peers.values.any { Link.deafTo(LinkClock.since(it.statusAt), it.hearsUsAt != 0L, LinkClock.since(it.hearsUsAt)) }) return false
        // (each device took one of our messages by a way of its own lately: being reached right now is not asked, a link
        // quiet for a moment is no reason to stop)
        val took = ways.filter { it.room && it.tookAt != 0L && LinkClock.since(it.tookAt) < Link.FENCE_MS }
        return others && known.keys.all { id -> took.any { it.covers(id) } ||
            peers[id]?.let { LinkClock.since(Link.reachedAt(it.ackedAt, it.seen)) < Link.FENCE_MS } == true }
    }

    /** What the player plays now, in the place it took, and the device it comes through; true when that is news. */
    fun playing(channel: String?, title: String, relayedBy: String?, vod: Boolean): Boolean {
        val o = mine[Link.PLAYER]
        val changed = via != relayedBy || o != null && (o.hold.ch != channel || o.hold.title != title)
        if (o != null) o.hold = Slots.Hold(o.hold.acct, channel, title, vod, Link.PLAYER, o.hold.ts, rank = o.hold.rank)
        via = relayedBy
        return changed
    }

    /** The place of [id] becomes the one of a stream in another app ([Link.handOverExternal]). */
    fun handOver(id: String): Own? {
        val o = mine.remove(id) ?: return null
        o.hold = Slots.Hold(o.hold.acct, null, o.hold.title, o.hold.vod, Link.EXTERNAL, o.hold.ts, rank = o.hold.rank)
        mine[Link.EXTERNAL] = o
        publishNow()
        return o
    }

    /** The player stopped; true when the group has something to hear about it. */
    fun stopped(): Boolean {
        val was = via != null || mine.containsKey(Link.PLAYER) || claims[Link.PLAYER]?.hold != null
        via = null
        release(Link.PLAYER)
        return was
    }

    /** Devices of the group that hold (or ask for) a stream of [acct] now. */
    fun holders(acct: String): List<Link.Peer> = peers.values.filter { it.holding && it.holds.any { h -> h.acct == acct } }

    // ---- taking a stream over

    /** [acct] as [peer] names it: a device of 1.2 (it acknowledges no claim) knows the account by its old name only. */
    fun acctFor(peer: Link.Peer, acct: String): String =
        if (peer.acks) acct else env.playlists().firstOrNull { acctOf(it) == acct }?.let { acctV1Of(it) } ?: acct

    /** See [Link.takeOver]. */
    fun takeOver(peer: Link.Peer, acct: String, then: (Boolean) -> Unit) =
        // "pr": this device is above that one in the group's priorities (it checks it on its side): no right needed there
        ask(mapOf("t" to "take", "to" to peer.id, "a" to acctFor(peer, acct), "by" to env.name, "pr" to (Prio.above(myRank(), env.rankOf(peer.id)) == true)), 6_000) { r ->
            LinkLog.i { "take answer $r" }
            if (r != null) return@ask then((r as? Map<*, *>)?.let { m -> m["ok"] != false } == true)
            // no answer: a device of this network whose app died (a crash, a power cut) still counts for HOLD_MS
            env.probeGone(peer) { gone -> if (gone) { LinkLog.i { "take: ${peer.name} is gone (its server refuses)" }; peer.holds = emptyList(); peer.seen = 0L; changed() }; then(gone) }
        }

    /** the device above this one in the priorities that just took its stream over, until read */
    @Volatile var takenByPriority: String? = null

    private fun onTake(peer: Link.Peer, m: Map<*, *>) {
        val a = m["a"]
        LinkLog.i { "take asked by ${peer.name}" }
        // one stream is let go: a download's, else the player's, else the last screen of a multiview (a recording goes on to its end)
        val o = mine.values.filter { same(it.hold.acct, a, it.pl) && !it.hold.id.startsWith("rec:") && it.hold.id != Link.EXTERNAL }.let { l -> l.firstOrNull { it.hold.id.startsWith(Link.DOWNLOAD) } ?: l.firstOrNull { it.hold.id == Link.PLAYER } ?: l.lastOrNull() }
        val by = (m["by"] as? String)?.take(40) ?: peer.name
        // taken by a device above this one in the priorities: the notice says so
        takenByPriority = if (m["pr"] == true && Prio.above(env.rankOf(peer.id), myRank()) == true) by else null
        // one that has just ended here will do as well (the user stopped it meanwhile)
        val ok = o != null || ending.any { it.acct == a }
        if (o != null) lose(o, by)
        // said once the stream's connection is closed (the taker opens on this answer): a stalled one is cut by the
        // player's gate, 5 s at most
        whenFree { sendTo(peer, mapOf("t" to "took", "to" to peer.id, "rid" to m["rid"], "ok" to ok), every = true) }
    }

    private companion object {
        /** a message not taken for this long goes by the next way too */
        const val SLOW_MS = 700L
        const val MAX_PEERS = 64
        const val DAY = 86_400_000L
    }
}
