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
 * Messages (small JSON, sealed with the group key) go every way at once ([LinkTransport]): straight to the devices of
 * the same network ([LanTransport]), over a direct QUIC link to each device ([IrohTransport], when the build has it),
 * and through Nostr relays ([NostrTransport]) for the ones away from home. The video only ever goes over the local
 * network. See docs/link.md.
 *
 * Time: every interval here is on this device's monotonic clock ([LinkClock]); the clocks of two devices are never
 * compared ([LinkInbox] tells what is fresh).
 *
 * Wire: `{v:2, t, from, s, n, at, ...}` (`s` the sender's session, `n` its counter: a message seen by several ways is
 * handled once; `at` the sender's clock, read only against that sender's own clock). Fields a version does not know are
 * ignored. Types:
 * - `st {name, lan?, nk?, holds:[{a, a2?, c?, ti, k, i, ts, p?}], lim:[{a, a2?, n, u}], via?, tv, q?, qn, echo, ck}`:
 *   a device's status, every [STATUS_MS] and on each change: its streams (`i` which one, `ts` when its place was asked
 *   for, `p` asked for and not opened yet: see [Slots]; `a` the account as 1.2 names it, `a2` as it is named now), the
 *   limits of the accounts it knows, `q` when it wants everyone's status now (it has just come, or come back), `qn` a
 *   nonce that the others echo in `echo {device: nonce}` (what proves a status fresh, and that a device hears this
 *   one), `ck` the claims of the others it has heard (`[device, stream, ts]`: what a claim waits for), `nk` its Nostr
 *   key of this session, `ik` its iroh endpoint id and `ia` that endpoint's address as text ([IrohTransport]).
 * - `take {to, a, rid}` → `took {to, rid, ok}`: let one stream of account `a` go.
 * - `rq {to, a, c, rid}` → `rs {to, rid, ok, path?}`: serve me channel `c` on the local network.
 * - `re {c}`: the relay of channel `c` ended. `bye {}`: leaving the group.
 * - `plq {to, rid, pub}` → `pls {to, rid, ok, pub?, data?}`: a device's playlists, given only once someone accepts on
 *   it, sealed a second time with a key of this transfer alone (ECDH of two fresh P-256 keys: what a relay kept cannot
 *   be opened later, even with the group's code).
 * - `cast {to, rid, item, pos}` → `casted {to, rid, how}`: play this here (a phone sending its channel or film to a TV):
 *   `how` own (found in the TV's playlists), relay (through the sender's relay), none.
 * - `key {to, k, long?}`, `text {to, s}`: a phone or tablet used as the remote of a TV of the group (straight over the
 *   local network when the TV is on it, else over the iroh link, as a datagram, else through Nostr).
 * - Rights ([LinkRights], docs/link.md "Rights"): every frame signed with the device's key (`sg`, [LinkSig]); `st` adds
 *   `dk md rv rg pr`; `rr {to, rid, r}` → `ra {to, rid, ok}` (a right asked on demand), `nr {to, r, why, rid?}` (an
 *   order refused for want of a right), `adm {to, rid, op, id, set}` → `ado`, `pinv {to, code}` (a party invitation).
 *   Each order is checked here against what its sender may do ([mayOrder]); statuses and holds always count.
 */
object Link {
    const val STATUS_MS = 15_000L
    /** how often the timers are looked at */
    const val TICK_MS = 2_000L
    /** a device not heard from for this long is away */
    const val ONLINE_MS = 70_000L
    /**
     * The streams of a device not heard from still count for this long: longer than [FENCE_MS] plus a status period, a
     * tick and a margin, after which that device, if it is only cut off from the group, has let them go by itself
     * (its fence counts from the last time it both reached and heard each device: [reachedAt]).
     */
    const val HOLD_MS = 100_000L
    /** a device whose status reached nobody for this long lets its streams go (the others are about to stop counting them) */
    const val FENCE_MS = 60_000L
    /** after asking everyone's status (the group's ways just came up), the answers are waited for this long */
    const val SYNC_MS = 1_500L
    /** a claim stands this long before the stream opens, for devices of a version that does not acknowledge claims */
    const val CLAIM_MS = 1_200L
    /** the same when every other device is on this network (messages go straight) */
    const val CLAIM_LAN_MS = 400L
    /**
     * the longest a claim waits for the devices that acknowledge claims to say they heard it: past that, it stands on
     * what is known (a device that never answers may open beside it for the time their messages take to cross; the
     * later one then stops)
     */
    const val ACK_MS = 3_000L
    /** how long a stream waits for the group's ways to come up before it is refused */
    const val READY_MS = 8_000L
    /** a message older than this, by its sender's clock set right ([LinkInbox]), is not news */
    const val MAX_AGE_MS = 30_000L
    /** after a network change, an iroh link that said nothing for this long is dialed again ([IrohTransport.recheck]) */
    const val RECHECK_MS = 4_000L
    /** a remote's key press later than this is not pressed (it came the slow way) */
    const val KEY_AGE_MS = 3_000L
    /** a device of the group not heard for this many days is forgotten (it no longer keeps this one from playing) */
    const val KNOWN_DAYS = 7

    /** a device of this network not announced for this long may be probed as gone ([probeGone]) */
    const val GONE_QUIET_MS = 20_000L

    /** how long the devices wait for a relay that moves to another device to be served there */
    const val MOVE_MS = 20_000L

    /** the player's stream, among this device's ([acquire]) */
    const val PLAYER = "player"
    /** the second place of the player while an overlapping zap has two connections open ([holdSpare]) */
    const val ZAP = "zap"
    /** the place of a stream handed to an external player ([handOverExternal]) */
    const val EXTERNAL = "ext"

    class Peer(val id: String) {
        @Volatile var name = ""
        /** how each way reaches it ([LinkTransport.name] → address), learnt from its sealed messages only */
        val addrs = ConcurrentHashMap<String, String>()
        /** "ip:port" of its server on our network, as a sealed message from that address said lately */
        var lan: String?
            get() = addrs["lan"]
            set(v) { if (v == null) addrs.remove("lan") else addrs["lan"] = v }
        /** monotonic times: last sealed message from it on this network, last message, last message of ours it took */
        @Volatile var lanSeen = 0L
        /** the same as [lanSeen], never set back to "not here" (a send that failed, a network change) */
        internal var lanHeard = 0L
        @Volatile var seen = 0L
        @Volatile var ackedAt = 0L
        /** when this device said the nonce that device echoed last (monotonic): the last time it is known to hear us */
        @Volatile var hearsUsAt = 0L
        /** its last fresh status (monotonic) */
        @Volatile var statusAt = 0L
        @Volatile var holds: List<Slots.Hold> = emptyList()
        /** the limits it knows: account -> (streams, set by hand) */
        @Volatile var limits: Map<String, Pair<Int, Boolean>> = emptyMap()
        /** its last status: session, counter */
        internal var stS: String? = null
        internal var stN = 0L
        /** the last nonce it put in its status (echoed in ours) */
        internal var qn: String? = null
        /** its statuses acknowledge claims ([ACK_MS]) */
        internal var acks = false
        /** when its status was last asked for after a message that could not be proven fresh */
        internal var askedAt = 0L
        /** it watches through the relay of that device */
        @Volatile var via: String? = null
        /** it is a TV (its remote can be a phone of the group) */
        @Volatile var tv = false
        /** its device key as its status says it (`dk`, [DeviceKey]), its model (`md`) */
        @Volatile var dk: String? = null
        @Volatile var model = ""
        /**
         * What it lets this device do (`rg`, this device's letters, [LinkRights.mine]); null: a device of a version
         * without rights, which enforces none. [rg]: what it lets each device do (what an admin of it sees).
         */
        @Volatile var rightsHere: String? = null
        @Volatile var rg: Map<String, String> = emptyMap()
        /** rights it said yes to lately ([requestRight]), before its next status says so: right -> when (monotonic) */
        internal val granted = ConcurrentHashMap<Right, Long>()
        /** when a message under its name came with a wrong signature (monotonic, 0: never) */
        @Volatile var forgedAt = 0L
        val online get() = LinkClock.since(seen) < ONLINE_MS
        val onLan get() = lan != null && LinkClock.since(lanSeen) < ONLINE_MS
        /** its streams count ([HOLD_MS]) */
        val holding get() = LinkClock.since(seen) < HOLD_MS
    }

    val peers = ConcurrentHashMap<String, Peer>()
    /** told (main thread) when the group, the devices or what they play change */
    val listeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    // ---- what is stored: the group code, this device's id and name

    private val p get() = App.prefs
    val code: String? get() = p.text("link_code").ifBlank { null }
    val enabled get() = code != null
    val deviceId: String get() = p.text("link_id").ifBlank { LinkCrypto.hex(LinkCrypto.randomBytes(8)).also { p.setText("link_id", it) } }
    var deviceName: String
        get() = p.text("link_name").ifBlank { android.os.Build.MODEL ?: "Teluma" }
        set(v) { p.setText("link_name", v.trim().take(40)); publish() }

    /** this device's signing key ([DeviceKey], `link_dk`): made once, kept across groups */
    internal val deviceKey: DeviceKey by lazy {
        DeviceKey.read(p.text("link_dk")) ?: DeviceKey.create().also { p.setText("link_dk", it.write()) }
    }

    /**
     * What the other devices may do here ([LinkRights], `link_rights`). The first start with rights: the devices
     * already known keep working as home devices, and the user is told once (`link_rights_note`).
     */
    val rights: LinkRights by lazy {
        LinkRights({ p.text("link_rights") }, { p.setText("link_rights", it) }).also { r ->
            if (r.fresh && r.migrate(known.keys)) p.setText("link_rights_note", "1")
        }
    }

    /** the one-time notice of the rights (devices known before them became home devices) is still to be shown */
    var rightsNotice: Boolean
        get() = p.text("link_rights_note") == "1"
        set(v) { p.setText("link_rights_note", if (v) "1" else "") }

    /** Settings > Linked devices > Relays: the Nostr relays, one wss:// address a line (empty: the default ones) */
    var relayList: String
        get() = p.text("link_relays")
        set(v) { p.setText("link_relays", v.trim()); restartWays() }

    /** A group code: 12 characters without the easily confused ones, shown as K7QM-2XVD-9RTA. */
    fun newCode(): String = String(CharArray(12) { ALPHABET[LinkCrypto.random.nextInt(ALPHABET.length)] })
    fun display(code: String) = "${code.substring(0, 4)}-${code.substring(4, 8)}-${code.substring(8)}"
    /** the code in what was typed (any case, dashes or spaces), null when it is not one */
    fun parse(text: String): String? = text.uppercase().filter { it.isLetterOrDigit() }.takeIf { it.length == 12 && it.all { c -> c in ALPHABET } }
    const val ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"

    // ---- keys and ways

    internal class Keys(val key: ByteArray, val tag: String, val lanHint: String)
    @Volatile internal var keys: Keys? = null; private set
    /** the ways the messages go ([LinkTransport]) */
    @Volatile private var ways: List<LinkTransport> = emptyList()
    private var nostr: Nostr? = null
    @Volatile internal var iroh: IrohTransport? = null; private set
    private var multicast: android.net.wifi.WifiManager.MulticastLock? = null

    /**
     * The Internet ways that are on (advanced, and for trials: "iroh and the local network only"): Nostr's relays
     * (`link_nostr`), iroh's links (`link_iroh_way`, when the build has iroh). Either alone keeps the group working.
     */
    val nostrOn get() = p.text("link_nostr") != "off"
    val irohOn get() = p.text("link_iroh_way") != "off" && com.thoxy.teluma.feature.link.iroh.Iroh.available
    fun setWays(nostr: Boolean, iroh: Boolean) {
        p.setText("link_nostr", if (nostr) "" else "off"); p.setText("link_iroh_way", if (iroh) "" else "off")
        restartWays()
    }
    private val session = LinkCrypto.hex(LinkCrypto.randomBytes(4))
    private var counter = 0L
    private val inbox = LinkInbox()

    internal fun derive(code: String): Keys {
        val seed = LinkCrypto.scrypt(code.toByteArray(Charsets.UTF_8), "teluma-link-v1".toByteArray(Charsets.UTF_8), 1 shl 14, 8, 1, 32)
        return Keys(LinkCrypto.labelled("link-key", seed), LinkCrypto.hex(LinkCrypto.labelled("link-tag", seed)),
            LinkCrypto.hex(LinkCrypto.labelled("link-lan", seed)).take(16))
    }

    /**
     * The group's keys (scrypt takes seconds on a small box): kept beside the code once derived, derived again only when
     * the code changes. The code itself is stored in clear, so this keeps nothing more secret than it.
     */
    private fun keysFor(code: String): Keys {
        val tag = LinkCrypto.hex(LinkCrypto.sha256(("teluma-link-cache|" + code).toByteArray(Charsets.UTF_8))).take(16)
        val c = p.text("link_keys").split(':')
        if (c.size == 4 && c[0] == tag) runCatching { return Keys(LinkCrypto.unhex(c[1]), c[2], c[3]) }
        return derive(code).also { k -> p.setText("link_keys", listOf(tag, LinkCrypto.hex(k.key), k.tag, k.lanHint).joinToString(":")) }
    }

    @Volatile private var started = false
    /** when the group's keys came up (monotonic, 0: not yet) */
    @Volatile private var upAt = 0L
    /**
     * When everyone's status was last asked for on a way that had just come up (0: never): the answers take
     * [SYNC_MS], and until then nobody knows what the others hold.
     */
    @Volatile private var syncAt = 0L
    private var lastStatus = 0L
    /**
     * Which start of the ways the background threads work for: what one of them made for a start that is over (the group
     * left and joined again at once, the relays changed) is dropped. Main thread.
     */
    private var gen = 0
    /** the limits said in the last status: said again as soon as one changes */
    private var saidLimits: List<Map<String, Any?>> = emptyList()
    /** when the timers last ran (monotonic: that clock goes on during standby, the timers do not; 0: never) */
    private var tickAt = 0L
    private val tick = object : Runnable {
        override fun run() {
            woke()
            tickAt = LinkClock.now()
            if (idle()) { park(); return }
            if (LinkClock.since(lastStatus) >= STATUS_MS) { publishNow(); prune() }
            // a limit learnt or set since: the others count with it now, not at the next status
            else if (limitsSaid() != saidLimits) publishNow()
            fence()
            room()
            // a link gone quiet (its device froze, or changed network unseen) is dialed again
            iroh?.recheck(LinkClock.now() - IrohTransport.QUIET_MS)
            App.main.postDelayed(this, TICK_MS)
        }
    }

    /**
     * The timers stopped for much longer than their period ([last] to [now]): the device was in standby, or the system
     * froze the app. What the others hold may have changed, and they may have stopped counting this device.
     */
    internal fun slept(last: Long, now: Long): Boolean = last != 0L && now - last > SLEPT_MS
    private const val SLEPT_MS = 10_000L

    /**
     * After standby ([slept]): as at a start, what the others hold is asked for and heard again before any place is
     * given ([ready] is false until then), and the streams nobody heard of for too long are let go ([fence]).
     */
    private fun woke() {
        if (keys == null || parked || !slept(tickAt, LinkClock.now())) return
        LinkLog.i { "awake after ${LinkClock.since(tickAt) / 1000} s" }
        tickAt = LinkClock.now(); wokeAt = tickAt
        greeted.clear(); answered.clear()
        networkChanged(true)
        // the devices of this network, at the address each had
        for (peer in peers.values) peer.lan?.let { greet(it) }
        // (posted: this may run inside a request of the player, which a lost place would call back)
        App.main.post { fence() }
    }
    /** when this device last woke ([woke], monotonic): a claim made before it is made again */
    private var wokeAt = 0L

    // ---- at rest: a phone or tablet nobody uses keeps no socket and no multicast lock (its battery)

    /** the ways are closed because nothing needs them ([idle]); the group and its keys stay */
    private var parked = false
    /** when a screen of the app was last there (monotonic) */
    private var frontAt = 0L
    private const val PARK_MS = 60_000L

    /** a TV box: always on power, and the device the others reach (its remote, its relay): never at rest */
    private val tvBox by lazy {
        App.app.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK) ||
            App.app.getSystemService(android.app.UiModeManager::class.java)?.currentModeType == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION
    }

    private fun idle(): Boolean {
        val busy = com.thoxy.teluma.ui.MainActivity.current?.isStartedNow == true || mine.isNotEmpty() || claims.isNotEmpty() ||
            ending.isNotEmpty() || waiting.isNotEmpty() || via != null || Party.code != null
        if (busy) frontAt = LinkClock.now()
        return !busy && LinkClock.since(frontAt) > PARK_MS && !tvBox
    }

    private fun park() {
        LinkLog.i { "at rest: the ways close" }
        parked = true; gen++
        App.main.removeCallbacks(tick); App.main.removeCallbacks(publishLater)
        nostr?.close(); nostr = null; nostrMade = null
        closeIroh()
        ways = emptyList(); syncAt = 0
        for (peer in peers.values) peer.lanSeen = 0
        LinkLan.stop()
        changed()
    }

    /** A screen opens, or a place is asked for (a recording): the ways open again, as at a start. */
    private fun unpark() {
        frontAt = LinkClock.now()
        if (!parked) return
        parked = false
        LinkLog.i { "awake: the ways open" }
        greeted.clear(); answered.clear()
        LinkLan.start()
        reopenWays()
        tickAt = LinkClock.now()
        App.main.removeCallbacks(tick); App.main.postDelayed(tick, TICK_MS)
    }

    private var watchingScreens = false
    private fun watchScreens() {
        if (watchingScreens) return
        watchingScreens = true
        App.app.registerActivityLifecycleCallbacks(object : android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(a: android.app.Activity) = unpark()
            override fun onActivityCreated(a: android.app.Activity, b: android.os.Bundle?) {}
            override fun onActivityResumed(a: android.app.Activity) {}
            override fun onActivityPaused(a: android.app.Activity) {}
            override fun onActivityStopped(a: android.app.Activity) {}
            override fun onActivitySaveInstanceState(a: android.app.Activity, b: android.os.Bundle) {}
            override fun onActivityDestroyed(a: android.app.Activity) {}
        })
    }

    /** when the group's room was last wanted ([IrohTransport.roomWanted]); when the ways were opened */
    private var roomWantedAt = 0L
    private var waysAt = 0L

    /** The iroh room: joined in the background when wanted, left a while after it is no longer. */
    private fun room() {
        val t = iroh ?: return
        val missing = known.keys.count { id -> peers[id]?.let { it.addrs[IrohTransport.NAME] != null && !t.reaches(it) } == true }
        if (IrohTransport.roomWanted(nostrOn, nostr?.up == true, LinkClock.since(waysAt), t.links, missing)) { roomWantedAt = LinkClock.now(); t.room(true) }
        else if (t.inRoom && LinkClock.since(roomWantedAt) > IrohTransport.ROOM_KEEP_MS) t.room(false)
    }

    /** Starts the group's ways (the keys take a moment: scrypt, off the main thread). LAN discovery runs either way. */
    fun start() {
        LinkLan.start()
        val c = code ?: return
        if (started) return
        started = true
        val g = ++gen
        // the rights are read (and the devices known before them made home devices) before any device is heard
        rights.all()
        RelayHub.clean()
        linkThread("link-keys", failed = { App.main.post { if (gen == g) started = false } }) {
            val p0 = LinkClock.now()
            val k = keysFor(c)
            val p1 = LinkClock.now()
            // the relays' signing key on a thread of its own (secp256k1 in Kotlin: most of a second on a small box): the
            // relays join the ways when it is there
            if (nostrOn) linkThread("link-nostr") {
                val n = newNostr(k)
                App.main.post {
                    if (gen != g || !started || code != c || !nostrOn || nostr != null) return@post
                    if (keys == null) nostrMade = n
                    else if (keys === k) { nostr = n; ways = ways + NostrTransport(n); n.start() }
                }
            }.start()
            // iroh's endpoint starts here, and dials the devices it knows, without waiting for the main thread (busy with
            // the first screen at launch)
            val early = if (irohOn) runCatching { preIroh(k) }.getOrNull() else null
            LinkLog.i { "keys ${p1 - p0} ms, iroh ${LinkClock.now() - p1} ms" }
            App.main.post {
                if (gen != g || !started || code != c) { early?.drop(); return@post }
                keys = k; upAt = LinkClock.now()
                openWays(k, early)
                // the devices of the group already heard on this network
                LinkLan.announce()
                LinkLan.adopt()
                watchNetwork()
                watchScreens()
                frontAt = LinkClock.now(); tickAt = LinkClock.now()
                App.main.removeCallbacks(tick); App.main.postDelayed(tick, TICK_MS)
                changed()
            }
        }.start()
    }

    /** The relays' way, not started (any thread): a signing key of this start alone, so what the relays see of this device changes with each start. */
    private fun newNostr(k: Keys): Nostr {
        var secret: ByteArray
        do { secret = LinkCrypto.randomBytes(32) } while (!Schnorr.validSecret(secret))
        return Nostr(Nostr.list(relayList), k.tag, k.key, secret, receive = { text, pk, stored -> App.main.post { receive(text, LinkTransport.From("nostr", key = pk, stored = stored)) } },
            opened = { first -> App.main.post { wayUp(first) } })
    }

    /** the relays' way made before the others were opened ([start], [reopenWays]) */
    private var nostrMade: Nostr? = null

    /** Opens the ways with what was made off the main thread: iroh's endpoint ([early]), the relays' way ([nostrMade]). */
    private fun openWays(k: Keys, early: Early?) {
        val list = mutableListOf<LinkTransport>(LanTransport)
        // iroh first: its endpoint binds and dials the devices it knows while the relays' sockets open
        val i = if (irohOn && early != null) openIroh(k, early) else null
        if (i != null) list += i else early?.drop()
        val n = nostrMade.also { nostrMade = null }?.takeIf { nostrOn }
        if (n != null) list += NostrTransport(n)
        nostr = n; iroh = i
        ways = list; waysAt = LinkClock.now()
        i?.start()
        n?.start()
        // what the endpoint said before the way was there, in order, then the rest as it comes (main thread)
        irohEarly?.let { e -> e.way = i; e.events.toList().also { e.events.clear() }.forEach { i?.onEvent(it) } }
        irohEarly = null
    }

    /**
     * The iroh way ([IrohTransport]): this device's endpoint (its key kept as `link_iroh`), the endpoints of the group
     * it knows (`link_iroh_peers`), dialed as soon as it is up. mDNS only with the local network allowed, under a
     * multicast lock while it runs.
     */
    /** An endpoint started off the main thread, the addresses it dials already, and its events until the way takes it. */
    private class Early(val node: IrohNode, val dialed: Set<String>, val events: ArrayList<com.thoxy.teluma.feature.link.iroh.Iroh.Event>,
                        /** held while the endpoint listens for others on this network */
                        val lock: android.net.wifi.WifiManager.MulticastLock?) {
        @Volatile var way: IrohTransport? = null
        /** the endpoint is not wanted any more */
        fun drop() { node.close(); runCatching { lock?.release() } }
    }

    /** messages of an endpoint that do not open with the group's key before its link is closed */
    private const val IROH_STRIKES = 8

    /**
     * Starts this device's endpoint (any thread) and dials the devices of the group it knows. Its messages are opened
     * with [k] on its own thread: anyone may open a link and send, and what is not of the group must cost the main
     * thread nothing (it is dropped here, and an endpoint that sends nothing else is cut off).
     */
    private fun preIroh(k: Keys): Early? {
        val secret = IrohTransport.secret(p.text("link_iroh")) { p.setText("link_iroh", it) }
        val mdns = com.thoxy.teluma.util.LocalNet.granted(App.app)
        val events = ArrayList<com.thoxy.teluma.feature.link.iroh.Iroh.Event>()
        var e: Early? = null
        val t0 = LinkClock.now()
        if (!com.thoxy.teluma.feature.link.iroh.Iroh.init(App.app)) return null
        val t1 = LinkClock.now()
        val strikes = HashMap<String, Int>()
        val node = try {
            com.thoxy.teluma.feature.link.iroh.Iroh.start(App.app, secret, com.thoxy.teluma.feature.link.iroh.Iroh.Options(mdns = mdns), { r -> r.run() }) { ev0 ->
                // the endpoint's own thread
                val ev = if (ev0 !is com.thoxy.teluma.feature.link.iroh.Iroh.Event.Message) ev0 else {
                    val text = runCatching { LinkCrypto.unseal(k.key, ev0.data) }.getOrNull()
                    if (text == null) {
                        if (strikes.size > 256) strikes.clear()
                        val n = (strikes[ev0.peer] ?: 0) + 1; strikes[ev0.peer] = n
                        if (n >= IROH_STRIKES) { strikes.remove(ev0.peer); LinkLog.i { "iroh ${ev0.peer.take(8)}: not of the group, cut off" }; e?.node?.disconnect(ev0.peer) }
                        return@start
                    }
                    strikes.remove(ev0.peer)
                    com.thoxy.teluma.feature.link.iroh.Iroh.Event.Message(ev0.peer, text.toByteArray(Charsets.UTF_8), ev0.reliable)
                }
                App.main.post {
                    // to the way once it is there, kept until then
                    val w = e?.way
                    if (w != null) w.onEvent(ev) else events += ev
                }
            }
        } catch (t: Throwable) { LinkLog.i { "iroh: $t" }; return null }
        val lock = if (!mdns) null else runCatching {
            (App.app.applicationContext.getSystemService(android.content.Context.WIFI_SERVICE) as? android.net.wifi.WifiManager)
                ?.createMulticastLock("teluma-iroh")?.apply { setReferenceCounted(false); acquire() }
        }.getOrNull()
        val dial = IrohTransport.plan(IrohTransport.readKnown(p.text("link_iroh_peers")))
        dial.forEach { node.connect(it) }
        LinkLog.i { "iroh started (library ${t1 - t0} ms, start ${LinkClock.now() - t1} ms), dialing ${dial.size}" }
        return Early(IrohNode.native(node), dial.toSet(), events, lock).also { e = it }
    }

    private fun openIroh(k: Keys, pre: Early): IrohTransport {
        multicast = pre.lock
        val t = IrohTransport(
            node = { pre.node },
            dialed = pre.dialed,
            roomKey = IrohTransport.roomSecret(k.key),
            // (opened already, see preIroh)
            onMessage = { data, ep -> receive(String(data, Charsets.UTF_8), LinkTransport.From(IrohTransport.NAME, key = ep)) },
            // (a link of an endpoint nobody of the group said is its own: greeted, but no reason to ask everyone)
            onUp = { first, ep ->
                if (ep != null) greetIroh(ep)
                if (first || ep == null || peers.values.any { it.addrs[IrohTransport.NAME] == ep }) wayUp(first)
            },
            onNeighbor = { ep -> greetIroh(ep) },
            onAddr = { publish() })
        t.seed(IrohTransport.readKnown(p.text("link_iroh_peers")))
        irohEarly = pre
        return t
    }
    private var irohEarly: Early? = null

    private fun closeIroh() {
        iroh?.close(); iroh = null
        runCatching { multicast?.release() }; multicast = null
    }

    /** the endpoints of the group's devices, kept for the next start (those of the devices this one remembers) */
    private fun saveIroh() {
        val t = iroh ?: return
        val text = IrohTransport.writeKnown(t.known().filterKeys { it in known })
        if (text != p.text("link_iroh_peers")) p.setText("link_iroh_peers", text)
    }

    /** The relays were changed in the settings (or a way turned on or off): the Internet ways open again. */
    private fun restartWays() { if (!parked) reopenWays() }

    /** Closes the Internet ways and opens them again; what takes a moment (a signing key, an endpoint) off the main thread. */
    private fun reopenWays() {
        val k = keys ?: return
        nostr?.close(); nostr = null; nostrMade = null
        closeIroh()
        ways = listOf(LanTransport)
        syncAt = 0
        val g = ++gen
        linkThread("link-ways") {
            val n = if (nostrOn) newNostr(k) else null
            val early = if (irohOn) runCatching { preIroh(k) }.getOrNull() else null
            App.main.post {
                if (gen != g || keys !== k) { early?.drop(); return@post }
                nostrMade = n
                openWays(k, early)
                LinkLan.announce()
                changed()
            }
        }.start()
        changed()
    }

    /** when this device last changed network, or woke from standby (monotonic): addresses learnt before mean nothing */
    private var netAt = 0L
    private var netCallback: android.net.ConnectivityManager.NetworkCallback? = null

    /** A new network (Wi-Fi to mobile data, back home): the relays' sockets of the old one are dead without knowing it. */
    private fun watchNetwork() {
        if (netCallback != null) return
        val cm = App.app.getSystemService(android.net.ConnectivityManager::class.java) ?: return
        val cb = object : android.net.ConnectivityManager.NetworkCallback() {
            private var current: android.net.Network? = null
            override fun onAvailable(network: android.net.Network) {
                if (current != null && current != network) App.main.post { networkChanged(true) }
                current = network
            }
            override fun onLost(network: android.net.Network) { if (network == current) App.main.post { networkChanged(false) } }
        }
        try { cm.registerDefaultNetworkCallback(cb); netCallback = cb } catch (_: Throwable) {}
    }

    /**
     * This device changed network ([up]: a new one is there; else the last one went): the relays' sockets and iroh's
     * paths of the old one are dead without knowing it, the addresses learnt on it mean nothing on the next one (a
     * device that was "at home" is not any more), and the devices of the new one are found at once.
     */
    private fun networkChanged(up: Boolean) {
        if (parked) return
        LinkLog.i { "network ${if (up) "changed" else "lost"}" }
        netAt = LinkClock.now()
        iroh?.networkChange()
        for (peer in peers.values) peer.lanSeen = 0
        if (!up) { changed(); return }
        nostr?.reconnect()
        syncAt = 0
        // the links that do not answer the status asked for below are dialed again
        val at = LinkClock.now()
        App.main.postDelayed({ iroh?.recheck(at) }, RECHECK_MS)
        // the new interface may take a moment to have its address
        for (d in longArrayOf(0, 1_500, 5_000)) App.main.postDelayed({ LinkLan.announce(); if (d > 0) publishNow(ask = true) }, d)
        changed()
    }

    /**
     * A way to the group has just come up (a relay answered, a device of this network was found): everyone's status
     * is asked for. After a moment without any way, what the others hold has to be heard again before a stream opens.
     */
    internal fun wayUp(first: Boolean = false) {
        if (keys == null) return
        // [first]: no relay was connected before this one (what was said meanwhile was missed, unless the network carried it)
        if (syncAt == 0L || first && !allLinked) syncAt = LinkClock.now()
        publishNow(ask = true)
    }

    /**
     * An endpoint that has just linked to this one, or a member of the group's room: our status (asking for its own)
     * goes straight to it. Nothing is trusted of it until a message it sends opens with the group key.
     */
    internal fun greetIroh(ep: String) {
        val k = keys ?: return
        val t = iroh ?: return
        if (!pace(greeted, "iroh:$ep", 5_000)) return
        t.sendTo(ep, LinkCrypto.seal(k.key, frame(statusBody(ask = true))))
        if (syncAt == 0L) syncAt = LinkClock.now()
    }

    private val greeted = HashMap<String, Long>()
    /** when a status went back to each address of this network whose message was not proven ([answerHere]) */
    private val answered = HashMap<String, Long>()

    /** [key] may go now: its last time in [last] is [ms] ago (then noted). Made-up addresses do not pile up in it. */
    private fun pace(last: HashMap<String, Long>, key: String, ms: Long): Boolean {
        val now = LinkClock.now()
        last[key]?.let { if (now - it < ms) return false }
        if (last.size >= 128) { last.values.removeAll { now - it >= ms }; if (last.size >= 128) return false }
        last[key] = now
        return true
    }

    /** A device of the group announced itself at [addr] on this network: our status (asking for its own) goes straight there. */
    internal fun greet(addr: String) { if (keys != null && pace(greeted, addr, 5_000)) statusTo(addr) }

    /**
     * A status that is not proven fresh came from [addr] on this network: ours goes straight back there. It echoes the
     * nonce of the one received (this device is then proven there) and says one of its own (whose echo proves the other
     * here): only then is that address taken as the device's. (Not under [greet]'s pace: both sides may just have greeted.)
     */
    private fun answerHere(addr: String) { if (keys != null && pace(answered, addr, 1_000)) statusTo(addr) }

    private fun statusTo(addr: String) {
        val k = keys ?: return
        LinkLan.post(addr, LinkCrypto.seal(k.key, frame(statusBody(ask = true))))
        if (syncAt == 0L) syncAt = LinkClock.now()
    }

    private fun stopGroup() {
        started = false; gen++; parked = false; tickAt = 0
        App.main.removeCallbacks(tick)
        nostr?.close(); nostr = null; ways = emptyList()
        closeIroh()
        keys = null; upAt = 0; syncAt = 0; nostrMade = null
        ending.clear(); onFree.clear(); greeted.clear(); answered.clear()
        LinkHoldService.stop()
        peers.clear()
        inbox.clear()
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
        // what plays of an account with a limit stops first: the others stop counting it at the goodbye
        for (o in mine.values.toList()) if (limitOf(o.hold.acct, o.pl) > 0) lose(o, null)
        if (keys != null) send(mapOf("t" to "bye"))
        p.setText("link_code", "")
        known.clear(); saveKnown()
        learned.clear(); p.setText("link_limits", "")
        p.setText("link_iroh_peers", "")
        // what the devices of that group may do here, and its priorities: nothing of it is kept
        rights.clear(); prio = null; prioBase = null
        stopGroup()
        // nothing left to do on the local network (a device looking for a group to join starts it again)
        LinkLan.stop()
    }

    /** Settings > Linked devices > a device > Forget: it no longer counts as one of the group until it is heard again. */
    fun forgetDevice(id: String) {
        rights.forget(id)
        peers.remove(id)
        iroh?.forget(id)
        forget(id)
        saveIroh()
        changed()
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

    /** Presses [key] on [tv] (see [onRemoteKey]): straight to it on this network, else over its iroh link (a datagram), else through the relays. */
    fun remoteKey(tv: Peer, key: String, long: Boolean = false) =
        sendTo(tv, mapOf("t" to "key", "to" to tv.id, "k" to key, "long" to long), LinkTransport.Kind.QUICK)

    fun remoteText(tv: Peer, text: String) = sendTo(tv, mapOf("t" to "text", "to" to tv.id, "s" to text))

    /**
     * One message for one device: by the first way that reaches it on its own (this network, then its iroh link), and
     * when that fails (an address gone stale: the device changed network, its server another port), by the next one,
     * then the same message through the room ways (the receiver handles it once, by its counter). See [pick]. [every]: by
     * all of them at once, as the statuses (a take-over and its answer: someone waits for them, and a way that takes a
     * message without delivering it is only noticed seconds later).
     */
    private fun sendTo(peer: Peer, body: Map<String, Any?>, kind: LinkTransport.Kind = LinkTransport.Kind.RELIABLE, every: Boolean = false) {
        val k = keys ?: return
        val sealed = LinkCrypto.seal(k.key, frame(body))
        val order = pick(ways, peer)
        if (every) {
            for (w in order) w.direct(peer, sealed, kind) { ok ->
                if (!w.room) App.main.post { if (ok) peer.ackedAt = LinkClock.now() else if (w === LanTransport) peer.lanSeen = 0 }
            }
            return
        }
        fun from(i: Int) {
            val w = order.getOrNull(i) ?: return
            // the rooms last, all at once
            if (w.room) { order.drop(i).forEach { it.direct(peer, sealed, kind) {} }; return }
            w.direct(peer, sealed, kind) { ok ->
                App.main.post {
                    if (ok) { peer.ackedAt = LinkClock.now(); return@post }
                    LinkLog.i { "${w.name} to ${peer.name} failed" }
                    if (w === LanTransport) peer.lanSeen = 0
                    from(i + 1)
                }
            }
        }
        from(0)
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

    /**
     * A playlist as another device of the group gives it (with its sign-in: what makes it work), and the per-playlist
     * settings that make it play ([SHARED_PREFS]: its user agent, its limit set by hand...).
     */
    class Shared(val name: String, val type: Int, val url: String, val user: String, val pass: String, val epg: String, val opts: Int,
                 val prefs: Map<String, Any> = emptyMap())

    /** the per-playlist settings given with a playlist (anything else a device sends is ignored) */
    val SHARED_PREFS = mapOf("ua" to "s", "xt_format" to "s", "conn_user" to "i", "hours" to "i", "cu_type" to "i")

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
        // "ch": this device takes the answer in parts (SHARE-04); a device that does not know it sends one message
        ask(mapOf("t" to "plq", "to" to peer.id, "ch" to 1L, "pub" to java.util.Base64.getEncoder().encodeToString(mine.publicKey)), 95_000) { r ->
            val m = r as? Map<*, *>
            if (m == null || m["ok"] != true) { then(null); return@ask }
            then(runCatching {
                val pub = java.util.Base64.getDecoder().decode(m["pub"] as String)
                val key = mine.agree(pub).second
                sharedList(LinkCrypto.unseal(key, java.util.Base64.getDecoder().decode(m["data"] as String)))
            }.getOrNull())
        }
    }

    /**
     * The playlists in a transfer, as far as they can be trusted: the four known kinds, an address of the network
     * (http/https; a portal or a server name for Stalker and Jellyfin as the sending device has them), lengths bounded.
     */
    internal fun sharedList(json: String): List<Shared> = (Json.parse(json) as List<*>).mapNotNull { e -> (e as? Map<*, *>)?.let { x ->
        val type = (x["type"] as? Number)?.toInt()?.takeIf { it in 0..3 } ?: return@let null
        val url = (x["url"] as? String)?.trim()?.take(2048)?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) } ?: return@let null
        val prefs = (x["prefs"] as? Map<*, *>)?.mapNotNull { (k, v) ->
            when (SHARED_PREFS[k]) { "s" -> (v as? String)?.take(400)?.let { k as String to it }; "i" -> (v as? Number)?.toInt()?.let { k as String to it }; else -> null }
        }?.toMap().orEmpty()
        Shared((x["name"] as? String).orEmpty().take(200), type, url, (x["user"] as? String).orEmpty().take(2048),
            (x["pass"] as? String).orEmpty().take(4096), (x["epg"] as? String).orEmpty().take(4096), (x["opts"] as? Number)?.toInt() ?: 3, prefs)
    } }

    private fun onPlaylistsAsk(peer: Peer, m: Map<*, *>) {
        val rid = m["rid"]
        val pub = (m["pub"] as? String)?.let { runCatching { java.util.Base64.getDecoder().decode(it) }.getOrNull() }
        val no = { sendTo(peer, mapOf("t" to "pls", "to" to peer.id, "rid" to rid, "ok" to false)) }
        // the sign-ins leave this device only after a yes here: the one just given to its request (allowed once), else asked now
        val ask = if (lastVerdict == LinkRights.Verdict.ONCE) { _, yes -> yes(true) } else onPlaylistsAsk
        if (pub == null || ask == null) return no()
        ask(peer) { ok ->
            if (!ok) return@ask no()
            App.io.execute {
                try {
                    // a file on this device (content://, file:, a path) means nothing elsewhere
                    val list = App.db.playlists().filter { it.url.startsWith("http://", true) || it.url.startsWith("https://", true) }.map { pl ->
                        val prefs = linkedMapOf<String, Any?>()
                        for ((k, kind) in SHARED_PREFS) when (kind) {
                            "s" -> p.plStr(pl.id, k).ifEmpty { null }?.let { prefs[k] = it }
                            "i" -> p.plInt(pl.id, k, Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }?.let { prefs[k] = it.toLong() }
                        }
                        linkedMapOf("name" to pl.name, "type" to pl.type.toLong(), "url" to pl.url, "user" to pl.user, "pass" to pl.pass, "epg" to pl.epg,
                            "opts" to pl.opts.toLong(), "prefs" to prefs)
                    }
                    val mine = JoinKeys()
                    val key = mine.agree(pub).second
                    val data = java.util.Base64.getEncoder().encodeToString(LinkCrypto.seal(key, Json.write(list).toString()))
                    val pubText = java.util.Base64.getEncoder().encodeToString(mine.publicKey)
                    // in parts small enough for any way (the LAN server takes 64 KiB, relays often less), to an asker that
                    // assembles them; one message to an older one
                    val parts = if (m["ch"] != null) Chunks.split(data) else listOf(data)
                    LinkLog.i { "playlists to ${peer.name}: ${data.length} chars in ${parts.size} part(s)" }
                    App.main.post {
                        parts.forEachIndexed { i, part ->
                            sendTo(peer, linkedMapOf("t" to "pls", "to" to peer.id, "rid" to rid, "ok" to true, "pub" to pubText, "data" to part)
                                .apply { if (parts.size > 1) { put("i", i.toLong()); put("of", parts.size.toLong()) } })
                        }
                    }
                } catch (_: Throwable) { App.main.post { no() } }
            }
        }
    }

    /** relays that work (they give back what is sent) */
    val relays get() = nostr?.healthy ?: 0
    /** relays in the list */
    val relaysTotal get() = Nostr.list(relayList).size
    /** relays that must work for the Internet way to count ([Nostr.quorum]) */
    val relaysNeeded get() = Nostr.list(relayList).size / 2 + 1

    internal fun changed() { App.main.post { listeners.forEach { it() } } }

    // ---- sending and receiving

    /** a message as sent: the envelope and the body, signed with this device's key ([LinkSig]) */
    private fun frame(body: Map<String, Any?>): String = LinkSig.sign(Json.write(envelope(body, deviceId, session, ++counter, LinkClock.wall())).toString(), deviceKey)

    /**
     * A message: the envelope, then the body. A body that has an `s` of its own (`text`, as 1.2 named it) overwrites
     * the session there: the session is then also said as `ss`, which [sessionOf] reads first.
     */
    internal fun envelope(body: Map<String, Any?>, from: String, session: String, n: Long, at: Long): Map<String, Any?> {
        val m = LinkedHashMap<String, Any?>()
        m["v"] = 2L; m["from"] = from; m["s"] = session; m["n"] = n; m["at"] = at
        if (body.containsKey("s")) m["ss"] = session
        m.putAll(body)
        return m
    }

    /**
     * A device's own address on its network ([said], "ip:port", or none) is not the one it had on ours ([lan]): it is
     * on another network now.
     */
    internal fun movedAway(lan: String?, said: String?): Boolean =
        lan != null && (said == null || said.substringBeforeLast(':') != lan.substringBeforeLast(':'))

    /** the sender's session of a message ([envelope]) */
    internal fun sessionOf(m: Map<*, *>): String? = (m["ss"] ?: m["s"]) as? String

    internal fun send(body: Map<String, Any?>, kept: Boolean = false) {
        val k = keys ?: return
        val sealed = LinkCrypto.seal(k.key, frame(body))
        for (w in ways) {
            if (w.room) w.broadcast(sealed) {}
            else for (peer in peers.values) {
                if (w.reaches(peer)) w.direct(peer, sealed) { ok -> if (ok) App.main.post { peer.ackedAt = LinkClock.now() } }
                else if (w.knows(peer)) w.nudge(peer)
            }
        }
        // a status is also kept on the relays (the streams it lists, for a device that comes and cannot ask)
        if (kept) nostr?.keep(deviceId, sealed, KEPT_S)
    }

    /** how long a status kept on the relays lasts there (s) */
    private const val KEPT_S = 120L

    /** a message of the group (main thread), and the way it came */
    internal fun receive(text: String, way0: LinkTransport.From) {
        // the sender's signature ([LinkSig]): only what it signed is read
        val (signedText, sig) = LinkSig.split(text)
        val m = runCatching { Json.parse(signedText) }.getOrNull() as? Map<*, *> ?: return
        val from = m["from"] as? String ?: return
        if (from == deviceId) return
        val t0 = m["t"]
        // the key its status says (this message's own, for a status), checked against the one pinned when it was approved
        val said = (if (t0 == "st") m["dk"] as? String else null) ?: peers[from]?.dk
        val auth = LinkRights.authOf(rights.keyOf(from), said, sig != null) { k -> sig != null && LinkSig.verify(k, signedText, sig) }
        if (auth == Auth.FORGED || auth == Auth.UNKNOWN) {
            // before the inbox: a message that is not its device's cannot use up that device's counter. A status still
            // counts what it holds (more streams can only keep a place from opening); nothing else of it is followed
            val to0 = m["to"] as? String
            if (to0 != null && to0 != deviceId) return
            val peer = if (t0 == "st") peerOf(from) else peers[from]
            if (auth == Auth.FORGED) { LinkLog.i { "$t0 under the name of ${peer?.name ?: from}: wrong signature" }; peer?.forgedAt = LinkClock.now() }
            if (t0 == "st" && peer != null) {
                // the invariant first: counted like any status of the group (a device whose key changed still holds its streams)
                if (!way0.stored) peer.seen = LinkClock.now()
                onStatus(peer, m, false, true, way0, sessionOf(m), 0L, null, auth); changed()
            } else if (auth == Auth.UNKNOWN && peer != null) askFresh(peer)
            return
        }
        val s = sessionOf(m)
        val n = (m["n"] as? Number)?.toLong() ?: 0L
        val t = m["t"]
        val at = (m["at"] as? Number)?.toLong() ?: 0L
        val echo = (m["echo"] as? Map<*, *>)?.get(deviceId) as? String
        val to = m["to"] as? String
        // over an iroh link: straight from the device only when the link is that device's endpoint ([IrohTransport.bound])
        val way = if (way0.way == IrohTransport.NAME) LinkTransport.From(way0.way, key = way0.key,
            direct = IrohTransport.bound(way0.key, m["ik"], peers[from]?.addrs?.get(IrohTransport.NAME)))
        // over the local network: anyone on it can post again a message it read there, so only a device of 1.2 (it echoes
        // nothing, it could never be proven) is taken at its word
        else if (way0.lan != null) LinkTransport.From(way0.way, lan = way0.lan, direct = LinkInbox.lanProves((m["v"] as? Number)?.toInt(), rights.keyOf(from) != null))
        else way0
        val verdict = inbox.judge(from, s, n, at, way.direct, echo)
        if (verdict == LinkInbox.Verdict.DUP) return
        if (to != null && to != deviceId) return
        val fresh = verdict == LinkInbox.Verdict.FRESH
        val known = peers.containsKey(from)
        val peer = peerOf(from) ?: return
        // a session's Nostr key (an endpoint's id), as its own status said it: an event of that session signed by another
        // key (a message on another endpoint's link) is someone else's, unless it is a status that names that key (the
        // device opened its ways again: new relays, a way turned on)
        val names = t == "st" && (if (way.way == IrohTransport.NAME) m["ik"] else m["nk"]) == way.key
        if (way.key != null && s == peer.stS && !names && peer.addrs[way.way].let { it != null && it != way.key }) { LinkLog.i { "$t of ${peer.name}: not its key" }; return }
        val now = LinkClock.now()
        if (t == "st" && !way.stored || fresh) peer.seen = now
        // an answer to a question of this device (a random id it is waiting for) cannot be an old copy; anything else that
        // could be one is not followed
        val answer = t == "took" || t == "rs" || t == "mvok" || t == "casted" || t == "pls" || t == "ra" || t == "ado"
        if (t != "st" && !fresh && !answer) {
            LinkLog.i { "$t of ${peer.name} not followed ($verdict, ${way.way}, s=$s st=${peer.stS})" }
            askFresh(peer)
            return
        }
        if (fresh && t != "bye") remember(from)
        // what it asks of this device needs a right here ([LinkRights]): checked on this side, whatever the sender's screen showed
        val right = LinkRights.rightFor(t, m)
        if (right != null && !mayOrder(peer, right, auth, t, m)) {
            LinkLog.i { "$t of ${peer.name} refused: no ${right.code} ($auth)" }
            refused(peer, right, t, m)
            return
        }
        when (t) {
            "st" -> onStatus(peer, m, fresh, known, way, s, n, echo, auth)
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
            "pls" -> {
                val rid = m["rid"] as? String
                val of = (m["of"] as? Number)?.toInt()
                if (of == null || of <= 1) answer(rid, m)
                // a part of the answer: the whole once every part came (the question's own timeout bounds the wait)
                else if (rid != null && rid in waiting) chunks.add(rid, (m["i"] as? Number)?.toInt() ?: -1, of, m["data"] as? String)?.let { answer(rid, m + ("data" to it)) }
            }
            // a remote's presses change nothing the panels show; one that came late (the slow way) is not pressed
            "key" -> { if (age(from, s, at) < KEY_AGE_MS) (m["k"] as? String)?.let { k -> onRemoteKey?.invoke(k, m["long"] == true) }; return }
            "text" -> { (m["s"] as? String)?.let { x -> onRemoteText?.invoke(x.take(500)) }; return }
            "rr" -> rightAsked(peer, m)
            "ra" -> answer(m["rid"] as? String, m)
            "nr" -> onRefusedThere(peer, m)
            "adm" -> onAdmin(peer, m)
            "ado" -> answer(m["rid"] as? String, m)
            "pinv" -> partyInvited(peer, m)
        }
        changed()
    }

    private const val MAX_PEERS = 64

    /**
     * The device [id], new or known. Past [MAX_PEERS] (made-up ids: no household has that many) the one silent for longest
     * gives its place, never one whose streams still count; null: they all do.
     */
    private fun peerOf(id: String): Peer? {
        peers[id]?.let { return it }
        if (peers.size >= MAX_PEERS) peers.remove((peers.values.filter { !it.holding }.minByOrNull { it.seen } ?: return null).id)
        return Peer(id).also { peers[id] = it }
    }

    /** the age of a message of a proven session, by its sender's clock set right (0 when that cannot be told) */
    private fun age(from: String, s: String?, at: Long): Long = inbox.age(from, s, at) ?: 0L

    /** a device said something that cannot be proven fresh: its status is asked for (it then echoes ours), not too often */
    private fun askFresh(peer: Peer) {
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

    private fun v1Names(): Map<String, String> = try {
        com.thoxy.teluma.data.Repo.active.values.associate { acctV1(it) to acct(it) }
    } catch (_: Throwable) { emptyMap() }

    private fun onStatus(peer: Peer, m: Map<*, *>, fresh: Boolean, known: Boolean, way: LinkTransport.From, s: String?, n: Long, echo: String?, auth: Auth) {
        val now = LinkClock.now()
        val holds = parseHolds(m)
        if (auth == Auth.FORGED || auth == Auth.UNKNOWN) {
            // not that device's (or not proven yet): what it holds is added to what is counted, nothing else is taken
            // (against new streams only: it stops none that plays here, [Slots.Hold.unsure])
            if (peer.holding) peer.holds = Slots.withUnsure(peer.holds, holds)
            askFresh(peer)
            return
        }
        onRights(peer, m, auth, fresh)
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
            (m["nk"] as? String)?.takeIf { it.length == 64 }?.let { peer.addrs["nostr"] = it }
            // its iroh endpoint: dialed now if no link is up, kept for the next start
            IrohTransport.parse(m)?.let { (ik, ia) -> iroh?.let { it.learn(peer, ik, ia); saveIroh() } }
            // it echoes a nonce of ours: it heard this device then
            inbox.issuedAt(echo)?.let { if (it > peer.hearsUsAt) peer.hearsUsAt = it }
            // heard over a way that never went down (a link that outlived a network change): the group is there again
            if (syncAt == 0L) wayUp()
        } else {
            // perhaps an old copy (a relay's), perhaps a device whose clock is far off: its streams count, none is let go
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
        rights.entry(peer.id)?.alias?.ifEmpty { null }?.let { peer.name = it }
        peer.qn = (m["qn"] as? String)?.take(16)
        if (m.containsKey("ck")) peer.acks = true
        // its address on our network: only from a message that came that way (an address said through Nostr may be
        // another home's 192.168.1.x), and proven fresh (an old one posted again would send what is for it elsewhere)
        if (way.lan != null) { if (fresh && lanPort != null) { peer.lan = "${way.lan}:$lanPort"; peer.lanSeen = now; peer.lanHeard = now } }
        // said fresh by another way: a device whose server is elsewhere now has left this network
        else if (fresh && peer.onLan && movedAway(peer.lan, m["lan"] as? String)) { LinkLog.i { "${peer.name} left this network" }; peer.lanSeen = 0 }
        peer.holds.forEach { if (it.ts > lamport) lamport = it.ts }
        // the claims of this device it has heard
        (m["ck"] as? List<*>)?.forEach { e ->
            val l = e as? List<*> ?: return@forEach
            if (l.size >= 3 && l[0] == deviceId) claims[l[1] as? String]?.let { c -> if (c.hold?.ts == (l[2] as? Number)?.toLong()) { c.acked += peer.id; settle(c) } }
        }
        // a relay moving to this device: it serves now
        if (await?.host == peer.id) App.main.post { checkAwait() }
        // a claim of its, not yet acknowledged here: said at once (it waits for it); a device new to us has not heard
        // us either; one that asks has just come (back)
        val claimsNew = holds.any { it.pending && "${peer.id}/${it.id}/${it.ts}" !in acknowledged }
        // (asked: at once, a claim of that device may wait for what this one holds)
        if (claimsNew || m["q"] == true) publishNow() else if (!known) publish()
        review()
        // the last answer awaited: what waits for the group goes on now, not at its next look
        if (fresh && ready) claims.values.filter { it.hold == null }.toList().forEach { step(it) }
    }

    private fun prune() {
        peers.values.removeAll { LinkClock.since(it.seen) > 24 * 3600_000L && !it.onLan }
        changed()
    }

    // ---- the devices of the group as this one remembers them (their ids alone, kept)

    /**
     * The other devices heard in this group, with the day each was last heard: what tells a group of one (nobody to
     * ask before a stream opens) from a group that cannot be reached. One not heard for [KNOWN_DAYS] is forgotten.
     * (Days of the date: a wrong date at worst forgets or keeps a device a while longer.)
     */
    private val known: LinkedHashMap<String, Long> by lazy {
        val m = LinkedHashMap<String, Long>()
        val today = LinkClock.wall() / DAY
        for (e in p.text("link_known").split(',')) {
            val id = e.substringBefore(':'); val day = e.substringAfter(':', "").toLongOrNull() ?: continue
            if (id.isNotEmpty() && today - day in -1..KNOWN_DAYS.toLong()) m[id] = day
        }
        m
    }
    private const val DAY = 86_400_000L

    private fun saveKnown() = p.setText("link_known", known.entries.joinToString(",") { "${it.key}:${it.value}" })

    private fun remember(id: String) {
        val today = LinkClock.wall() / DAY
        if (known[id] == today) return
        known[id] = today
        while (known.size > 32) known.remove(known.keys.first())
        saveKnown()
    }

    private fun forget(id: String) { if (known.remove(id) != null) saveKnown() }

    /** the devices of the group this one remembers (ids), for the settings */
    val knownDevices: Set<String> get() = known.keys.toSet()

    /** there are other devices in the group */
    private val others get() = known.isNotEmpty()

    /** every other device of the group is on this network right now: messages reach them without the Internet */
    private val allHere get() = others && known.keys.all { peers[it]?.onLan == true }

    /**
     * every other device of the group is reached right now by a way of its own (this network, an iroh link): messages
     * reach them without the relays
     */
    private val allLinked get() = others && known.keys.all { id -> peers[id]?.let { p -> ways.any { !it.room && it.reaches(p) } } == true }

    /**
     * a way to the other devices works: a majority of the relays answer, or each of them is reached on its own (or there
     * is nobody else, and a way works)
     */
    private val reachable get() = ways.any { it.room && it.up } || allLinked || !others && ways.any { it.up }

    /** the group is up and what the others hold has been heard */
    private val ready get() = keys != null && syncAt != 0L && (LinkClock.since(syncAt) >= SYNC_MS || allAnswered) && reachable

    /** every other device of the group said its status since everyone's was asked for: no need to wait [SYNC_MS] */
    private val allAnswered get() = others && known.keys.all { id -> peers[id]?.let { it.statusAt != 0L && it.statusAt >= syncAt } == true }

    /** Calls [then] (main thread) once what the others play is known, or after [timeoutMs] (the first screen, at launch). */
    fun whenSynced(timeoutMs: Long = 3_000, then: () -> Unit) {
        val end = LinkClock.now() + timeoutMs
        fun check() { if (!enabled || ready || LinkClock.now() >= end) then() else App.main.postDelayed({ check() }, 200) }
        check()
    }

    /** Why the group cannot be reached, for the user: no way at all, or too few relays answer (n of m). */
    fun whyUnreachable(): Pair<Int, Int>? = if (reachable) null else (nostr?.healthy ?: 0) to relaysTotal

    // ---- this device's status

    /** a stream of this device: its place, the playlist it counts against, what to do when its place is lost */
    private class Own(var hold: Slots.Hold, val pl: Playlist, var lost: (String?) -> Unit, val forced: Boolean = false)
    /** a stream that waits for its place */
    private class Claim(val id: String, val pl: Playlist, val acct: String, val ch: String?, val title: String, val vod: Boolean,
                        val lost: (String?) -> Unit, val then: (Grant) -> Unit) {
        var born = LinkClock.now()
        /** said to the group (pending) once the group is up, and when */
        var hold: Slots.Hold? = null
        var claimedAt = 0L
        /** the devices that said they heard it */
        val acked = HashSet<String>()
    }
    private val mine = LinkedHashMap<String, Own>()
    private val claims = LinkedHashMap<String?, Claim>()
    /** the claims of the other devices this one has said it heard ("device/stream/ts") */
    private val acknowledged = LinkedHashSet<String>()
    /** the stamp of the last claim made or heard: the next one is later ([Slots]) */
    private var lamport = 0L
    @Volatile private var via: String? = null
    private val publishLater = Runnable { publishNow() }
    /** the last status kept on the relays listed streams (an empty one replaces it once) */
    private var keptHolds = false

    fun publish() { App.main.removeCallbacks(publishLater); App.main.postDelayed(publishLater, 300) }

    private fun statusBody(ask: Boolean): Map<String, Any?> {
        // (one that already plays again under the same name is the same place, not two)
        val now = ownHolds()
        val holds = now + ending.filter { e -> now.none { it.acct == e.acct && it.id == e.id } }
        val v1 = v1Of()
        val limits = limitsSaid().also { saidLimits = it }
        val body = linkedMapOf<String, Any?>("t" to "st", "name" to deviceName, "lan" to LinkLan.address(), "nk" to nostr?.pubkey,
            "ik" to iroh?.id, "ia" to iroh?.addr?.take(IrohTransport.ADDR_MAX),
            "holds" to holds.map { h -> linkedMapOf("a" to (v1[h.acct] ?: h.acct), "a2" to h.acct, "c" to h.ch, "ti" to h.title, "k" to if (h.vod) "vod" else "live", "i" to h.id, "ts" to h.ts, "p" to h.pending)
                .apply { h.rank?.let { put("r", it.toLong()) } } },
            "lim" to limits, "via" to via, "tv" to isTv, "qn" to inbox.issue(),
            // rights (docs/link.md): this device's key, its model, what each device may do here, the group's priorities
            "dk" to deviceKey.said, "md" to (android.os.Build.MODEL ?: "").take(40), "rv" to 1L, "rg" to rights.said(), "pr" to prio?.toMap(),
            "echo" to peers.values.filter { it.online && it.qn != null }.associate { it.id to it.qn },
            "ck" to othersClaims().map { (dev, h) -> acknowledged += "$dev/${h.id}/${h.ts}"; listOf(dev, h.id, h.ts) })
        while (acknowledged.size > 256) acknowledged.remove(acknowledged.first())
        if (ask) body["q"] = true
        return body
    }

    private fun othersClaims(): List<Pair<String, Slots.Hold>> =
        peers.values.filter { it.holding }.flatMap { peer -> peer.holds.filter { it.pending }.map { peer.id to it } }

    private fun publishNow(ask: Boolean = false) {
        if (keys == null || parked) return
        App.main.removeCallbacks(publishLater)
        lastStatus = LinkClock.now()
        val holds = ownHolds().isNotEmpty() || ending.isNotEmpty()
        send(statusBody(ask), kept = holds || keptHolds)
        keptHolds = holds
    }

    /** the 1.2 names of this device's accounts (said beside the new ones, for older devices) */
    private fun v1Of(): Map<String, String> = try {
        com.thoxy.teluma.data.Repo.active.values.associate { acct(it) to acctV1(it) }
    } catch (_: Throwable) { emptyMap() }

    /**
     * The limits of the accounts of the playlists that are on, for the devices that have the same account without one:
     * those a provider said or the user set (0 set by hand: no limit); a limit only assumed is not said.
     */
    private fun limitsSaid(): List<Map<String, Any?>> = try {
        com.thoxy.teluma.data.Repo.active.values.mapNotNull { pl ->
            if (pl.type == Playlist.TYPE_JELLYFIN) return@mapNotNull null
            val n = Connections.known(pl) ?: return@mapNotNull null
            val hand = Connections.byHand(pl)
            if (n > 0 || hand) linkedMapOf<String, Any?>("a" to acctV1(pl), "a2" to acct(pl), "n" to n.toLong(), "u" to hand) else null
        }.distinctBy { it["a2"] }
    } catch (_: Throwable) { emptyList() }

    /** Two playlists are the same source: the same account ([Slots.account]), whether given as Xtream or as an M3U link. */
    fun sameSource(t1: Int, u1: String, user1: String, pass1: String, t2: Int, u2: String, user2: String, pass2: String): Boolean {
        fun kind(t: Int) = if (t == Playlist.TYPE_XTREAM) Playlist.TYPE_M3U else t
        if (kind(t1) != kind(t2)) return false
        return Slots.account(t1, u1, user1, pass1).let { a -> a == Slots.account(t2, u2, user2, pass2) && !a.startsWith("${t1}|") } ||
            Slots.normHost(u1) + u1.substringAfter("://").substringAfter('/', "").trimEnd('/') == Slots.normHost(u2) + u2.substringAfter("://").substringAfter('/', "").trimEnd('/') && user1 == user2
    }

    /** The account of a playlist as the group names it: a hash of its login and password ([Slots.account]), never them. */
    fun acct(pl: Playlist): String = LinkCrypto.hex(LinkCrypto.sha256(Slots.account(pl.type, pl.url, pl.user, pl.pass).toByteArray(Charsets.UTF_8))).take(20)

    /** The same as 1.2 named it ([Slots.accountV1]). */
    fun acctV1(pl: Playlist): String = LinkCrypto.hex(LinkCrypto.sha256(Slots.accountV1(pl.type, pl.url, pl.user).toByteArray(Charsets.UTF_8))).take(20)

    /** [said], an account named by another device, is [mine] (named now, or as 1.2 did) */
    private fun same(mine: String, said: Any?, pl: Playlist?): Boolean = said == mine || pl != null && said == acctV1(pl)

    // ---- the account's streams: a place for each, before it opens

    /** What [acquire] answers: the stream may open; the account's streams are all taken; the group cannot be asked. */
    enum class Grant { OK, FULL, UNREACHABLE }

    private fun ownHolds(): List<Slots.Hold> = mine.values.map { it.hold } + claims.values.mapNotNull { it.hold }

    private fun othersHolds(): Map<String, List<Slots.Hold>> {
        val m = HashMap<String, List<Slots.Hold>>()
        for (peer in peers.values) if (peer.holding && peer.holds.isNotEmpty()) m[peer.id] = peer.holds
        return m
    }

    /** The streams account [acct] allows at once, as this device ([pl]) and the group know it; 0: no limit. */
    fun limitOf(acct: String, pl: Playlist?): Int {
        if (pl?.type == Playlist.TYPE_JELLYFIN) return 0
        return Slots.limit(pl?.let { Connections.known(it) }, pl != null && Connections.byHand(pl),
            peers.values.mapNotNull { it.limits[acct] }.ifEmpty { listOfNotNull(learned[acct]) })
    }

    /** the limit of [pl]'s account is only assumed: nobody, here or in the group, knows it */
    fun limitAssumed(pl: Playlist): Boolean = Connections.assumed(pl) && peers.values.none { it.limits[acct(pl)] != null } && learned[acct(pl)] == null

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

    private fun stamp(): Long = maxOf(LinkClock.wall(), lamport + 1).also { lamport = it }

    /**
     * How long a claim stands at least before its stream opens: no time when nobody else is there to cross it, or when
     * every device there acknowledges claims (it then waits for their word, [ACK_MS] at most).
     */
    private fun claimMs(): Long {
        val on = peers.values.filter { it.online && !it.acks }
        return if (on.isEmpty()) 0 else if (on.all { it.onLan }) CLAIM_LAN_MS else CLAIM_MS
    }

    /**
     * A place among the streams of [pl]'s account for the stream [id] of this device ([PLAYER], a multiview screen, a
     * recording), before it opens (main thread). [then] gets the answer, at once or after a moment: the group is
     * asked first (its ways coming up, then the claim standing until the others said they heard it); nothing may open
     * on anything but [Grant.OK]. A stream that already has its place for the same account keeps it (a change of
     * channel). [lost] is called when the place is lost later (taken over by a device, whose name it gets; or null: the
     * group could no longer be reached, or another stream of this device took it): the stream must stop. [pl] null
     * (nothing of a provider: a file, another device's relay): the place [id] had is let go.
     */
    fun acquire(id: String, pl: Playlist?, ch: String?, title: String, vod: Boolean = false, lost: (String?) -> Unit, then: (Grant) -> Unit) {
        woke()
        // what [id] was waiting for is not wanted any more
        claims.remove(id)?.let { if (it.hold != null) publish() }
        if (pl == null) { release(id); then(Grant.OK); return }
        val acct = acct(pl)
        val cur = mine[id]
        if (cur != null && cur.hold.acct == acct) {
            cur.hold = Slots.Hold(acct, ch, title, vod, id, cur.hold.ts, rank = cur.hold.rank); cur.lost = lost
            publish(); then(Grant.OK); return
        }
        val c = Claim(id, pl, acct, ch, title, vod, lost, then)
        claims[id] = c
        step(c)
    }

    /**
     * "Play anyway", asked by the user when the group cannot be reached and no device of it is known to watch this
     * account: one stream, on this device's own count, that the fence leaves alone (logged). A device of the group
     * heard again then sorts it out as any two streams that opened without hearing each other ([review]).
     */
    fun acquireAnyway(id: String, pl: Playlist, ch: String?, title: String, vod: Boolean = false, lost: (String?) -> Unit): Boolean {
        val acct = acct(pl)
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
        if (enabled && !started) start()
        unpark()
        // standby between the question and now: the group is asked again, as for a new one
        woke()
        if (c.born < wokeAt) c.born = LinkClock.now()
        val limit = limitOf(c.acct, c.pl)
        // this device's own streams alone decide: no group, or no limit
        val alone = { if (limit > 0 && ownHolds().count { it.acct == c.acct } >= limit) finish(c, Grant.FULL) else grant(c) }
        if (!enabled) return alone()
        if (!ready) {
            // the group's ways are coming up: what the others hold, and the limits they know, are heard first
            if (LinkClock.since(c.born) < READY_MS) { App.main.postDelayed({ if (c.hold == null) step(c) }, 250); return }
            // nobody else was ever heard in this group: nothing to ask. Else the others may hold the account's streams
            return if (limit > 0 && others) finish(c, Grant.UNREACHABLE) else alone()
        }
        if (limit <= 0) return alone()
        if (Slots.count(c.acct, ownHolds(), othersHolds()) >= limit) return finish(c, Grant.FULL)
        val h = Slots.Hold(c.acct, c.ch, c.title, c.vod, c.id, stamp(), pending = true, rank = myRank())
        c.hold = h
        c.claimedAt = LinkClock.now()
        val wait = claimMs()
        if (wait == 0L && waitingFor(c).isEmpty()) return settle(c)
        publishNow()
        // (the claim may be made again meanwhile, after standby: these are for this one)
        if (wait > 0) App.main.postDelayed({ if (c.hold === h) settle(c) }, wait)
        App.main.postDelayed({ if (c.hold === h) settle(c, last = true) }, ACK_MS)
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
        LinkLog.i { "settle ${c.id} reachable=$reachable acked=${c.acked.size} waiting=${waitingFor(c).map { it.name }} keeps=${Slots.keeps(limitOf(c.acct, c.pl), deviceId, h, ownHolds(), othersHolds())}" }
        if (others && !reachable) return finish(c, Grant.UNREACHABLE)
        if (Slots.keeps(limitOf(c.acct, c.pl), deviceId, h, ownHolds(), othersHolds())) grant(c) else finish(c, Grant.FULL)
    }

    private fun grant(c: Claim) {
        LinkLog.i { "grant ${c.id} ${c.ch}" }
        claims.remove(c.id)
        val old = mine[c.id]?.hold
        mine[c.id] = Own(Slots.Hold(c.acct, c.ch, c.title, c.vod, c.id, c.hold?.ts ?: stamp(), rank = c.hold?.rank ?: myRank()), c.pl, c.lost)
        // the stream this one replaces, of another account, still has its connection until this one opens
        val open = { publishNow(); c.then(Grant.OK) }
        if (old != null && old.acct != c.acct) ended(old, open) else open()
    }

    private fun finish(c: Claim, g: Grant) {
        LinkLog.i { "finish ${c.id} $g" }
        claims.remove(c.id)
        if (c.hold != null) publishNow()
        c.then(g)
    }

    /**
     * [acquire] from a thread of its own (a recording), which waits for the answer. With [yielded], the player of
     * this device gives its own place when it holds the last one (it stops, and [yielded] says so). A wait that runs
     * out leaves nothing behind: a place given after it is let go at once.
     */
    fun acquireBlocking(id: String, pl: Playlist?, ch: String?, title: String, lost: (String?) -> Unit, yielded: (() -> Unit)? = null): Grant {
        // the scrypt of the group's keys alone takes seconds on a small box
        val latch = java.util.concurrent.CountDownLatch(1)
        val got = java.util.concurrent.atomic.AtomicReference(Grant.UNREACHABLE)
        val abandoned = java.util.concurrent.atomic.AtomicBoolean(false)
        App.main.post {
            fun go(first: Boolean) {
                if (abandoned.get()) return
                acquire(id, pl, ch, title, false, lost) { g ->
                    if (abandoned.get()) { if (g == Grant.OK) release(id); return@acquire }
                    // the last place is the player's of this very device: it gives it (a recording comes first)
                    val o = mine[PLAYER]
                    if (g == Grant.FULL && first && yielded != null && pl != null && o != null && o.hold.acct == acct(pl)) { lose(o, null); yielded(); go(false) }
                    else { got.set(g); latch.countDown() }
                }
            }
            go(true)
        }
        val answered = try { latch.await(READY_MS + ACK_MS + 5_000, java.util.concurrent.TimeUnit.MILLISECONDS) } catch (e: InterruptedException) {
            // not wanted any more: the place asked for, or just given, is let go
            abandoned.set(true)
            App.main.post { release(id) }
            throw e
        }
        if (!answered) {
            abandoned.set(true)
            App.main.post { release(id) }
            return Grant.UNREACHABLE
        }
        return got.get()
    }

    /**
     * The stream [id] of this device ended: its place (or its claim) is free. A place is said free once this device's
     * connections being closed are closed (at most a few seconds, [com.thoxy.teluma.player.ConnGate.quiet]): a device
     * that takes it at once does not open beside the stream still closing here. Until then the statuses still list it
     * ([ending]).
     */
    fun release(id: String) {
        val c = claims.remove(id)
        val o = mine.remove(id)
        if (o != null) ended(o.hold)
        else if (c?.hold != null) publish()
    }

    /** the streams of this device that ended while their connections are being closed: the others still count them */
    private val ending = ArrayList<Slots.Hold>()
    /** what waits for them ([whenFree]) */
    private val onFree = ArrayList<() -> Unit>()

    /** [h] is over ([stop]: what closes it, if not done yet): its place is said free once its connection is closed. */
    private fun ended(h: Slots.Hold, stop: () -> Unit = {}) {
        if (keys == null) return stop()
        // (no channel said: nobody can watch it through this device any more)
        val e = Slots.Hold(h.acct, null, h.title, h.vod, h.id, h.ts, rank = h.rank)
        ending += e
        stop()
        val free = {
            if (ending.remove(e)) publishNow()
            if (ending.isEmpty()) { val l = onFree.toList(); onFree.clear(); l.forEach { it() } }
        }
        linkThread("link-release") {
            try { com.thoxy.teluma.player.ConnGate.quiet() } finally { App.main.post { free() } }
        }.start()
    }

    /** [then] once the streams that ended here are really closed, and said so (at once when there are none) */
    private fun whenFree(then: () -> Unit) { if (ending.isEmpty()) then() else onFree += then }

    /** the stream [id] of this device has its place among the streams of [pl]'s account */
    fun has(id: String, pl: Playlist): Boolean = mine[id]?.hold?.acct == acct(pl)

    /** One more stream of [pl]'s account would fit beside all those open (the player may open the next channel before the last one closed). */
    fun spare(pl: Playlist): Boolean {
        val a = acct(pl)
        val limit = limitOf(a, pl)
        return limit == 0 || Slots.count(a, ownHolds(), othersHolds()) + 1 <= limit && othersClaims().none { it.second.acct == a }
    }

    /**
     * The player opens the next channel of [pl]'s account before the last one's connection closed (an account with a
     * connection to spare): for that moment it holds two, so the overlap takes a place of its own ([ZAP]), said to the
     * group at once, until [release]. False (and nothing held): no place to spare, the zap waits for the old connection.
     */
    fun holdSpare(pl: Playlist, ch: String?, title: String): Boolean {
        if (!spare(pl)) return false
        if (!enabled) return true
        mine[ZAP] = Own(Slots.Hold(acct(pl), ch, title, false, ZAP, stamp(), rank = myRank()), pl, lost = {})
        publishNow()
        return true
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
            if (claims[c.id] === c && !Slots.keeps(limitOf(c.acct, c.pl), deviceId, h, ownHolds(), o)) finish(c, Grant.FULL)
        }
        for (w in mine.values.toList()) {
            val a = w.hold.acct
            val limit = limitOf(a, w.pl)
            // (a stream in another app cannot be stopped from here: letting its place go would only hide it)
            if (limit <= 0 || mine[w.hold.id] !== w || w.hold.id == EXTERNAL) continue
            if (!Slots.keeps(limit, deviceId, w.hold, ownHolds(), o)) lose(w, peers.values.firstOrNull { it.holding && it.holds.any { h -> h.acct == a && !h.pending } }?.name)
        }
    }

    /**
     * The other devices stop counting the streams of a device they do not hear ([HOLD_MS]): one that plays on while
     * its status reaches nobody would then be one stream too many. So when nothing took this device's status for
     * [FENCE_MS] ([delivered]), its streams of the accounts with a limit stop (not one the user started anyway).
     */
    private fun fence() {
        if (keys == null || mine.isEmpty() || !others || delivered()) return
        val cut = mine.values.filter { !it.forced && it.hold.id != EXTERNAL && limitOf(it.hold.acct, it.pl) > 0 }
        if (cut.isEmpty()) return
        LinkLog.i { "fence: ${cut.map { it.hold.id }} (relays ${nostr?.healthy}/${nostr?.quorum}, linked ${allLinked})" }
        cut.forEach { lose(it, null) }
        onUnreachable?.invoke()
    }

    /**
     * This device's status reached the group lately: a majority of the relays took one (any device that hears a
     * majority hears it), or every device of the group took one by a way of its own (this network, an iroh link);
     * and no device heard here
     * says it has not heard this one for [FENCE_MS] (what it echoes).
     */
    private fun delivered(): Boolean {
        // the group has just come up: nothing could be delivered yet
        if (LinkClock.since(upAt) < FENCE_MS) return true
        if (peers.values.any { deafTo(LinkClock.since(it.statusAt), it.hearsUsAt != 0L, LinkClock.since(it.hearsUsAt)) }) return false
        if (LinkClock.since(nostr?.quorumAt ?: 0L) < FENCE_MS) return true
        // (each device took one of our messages by a way of its own lately: being reached right now is not asked, a link
        // quiet for a moment is no reason to stop)
        return others && known.keys.all { id -> peers[id]?.let { LinkClock.since(reachedAt(it.ackedAt, it.seen)) < FENCE_MS } == true }
    }

    /**
     * When this device last reached [ackedAt] a device it last heard at [seen], for the fence: a message taken counts
     * only while that device is heard too. A link cut without a word (a QUIC link until its timeout, a Wi-Fi gone) keeps
     * saying "sent" for a while ([IrohTransport.QUIET_MS]): counted, the fence came 85 to 92 s after the cut, against
     * the [HOLD_MS] the others count its streams (GATE-09). Here it comes at most [FENCE_MS] + a tick after it.
     */
    internal fun reachedAt(ackedAt: Long, seen: Long): Long = minOf(ackedAt, seen)

    /**
     * A device does not hear this one (the fence's echo rule): its statuses still come ([sinceStatus] within two
     * periods), and the last nonce of ours it echoes is older than [FENCE_MS]. A device that says nothing (frozen,
     * asleep, switched off) proves nothing either way: it is left to the other rules. (Seen on a device: a viewer's
     * process stopped for a minute made the device serving it stop its own stream.)
     */
    internal fun deafTo(sinceStatus: Long, echoes: Boolean, sinceEcho: Long): Boolean =
        sinceStatus < 2 * STATUS_MS + TICK_MS && echoes && sinceEcho > FENCE_MS

    /** Said (main thread) when the streams of this device stopped because the group cannot be reached ([fence]). */
    @Volatile var onUnreachable: (() -> Unit)? = null

    /** What the player plays now, in the place it took ([acquire]): the channel or film, and the device whose relay it comes through. */
    fun playing(channel: String?, title: String, relayedBy: String?, vod: Boolean = false) {
        val o = mine[PLAYER]
        val changed = via != relayedBy || o != null && (o.hold.ch != channel || o.hold.title != title)
        if (o != null) o.hold = Slots.Hold(o.hold.acct, channel, title, vod, PLAYER, o.hold.ts, rank = o.hold.rank)
        via = relayedBy
        // the channels this device served and plays no more: their relays end
        RelayHub.keepOnly(if (relayedBy == null) channel else null)
        if (changed) publish()
    }

    /**
     * The player handed its stream to another app (an external player): that app now holds a connection of the
     * account, which this app cannot see end. The place stays taken, as [EXTERNAL], until this app is on screen again
     * ([backFromExternal]); no take-over gives it (this app could not stop that other app). This app is in the
     * background meanwhile: it is kept running ([LinkHoldService]), else the system freezes it, its statuses stop, and
     * the others take the place as free after [HOLD_MS].
     */
    fun handOverExternal(id: String = PLAYER) {
        val o = mine.remove(id) ?: return
        o.hold = Slots.Hold(o.hold.acct, null, o.hold.title, o.hold.vod, EXTERNAL, o.hold.ts, rank = o.hold.rank)
        mine[EXTERNAL] = o
        publishNow()
        if (enabled && limitOf(o.hold.acct, o.pl) > 0) LinkHoldService.start(o.hold.title)
    }

    /** This app is on screen again: the stream handed to an external player is over. */
    fun backFromExternal() { LinkHoldService.stop(); release(EXTERNAL) }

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
    /** answers that come in parts ([Chunks]) */
    private val chunks = Chunks()

    private fun ask(body: Map<String, Any?>, timeoutMs: Long, then: (Any?) -> Unit) {
        val rid = LinkCrypto.hex(LinkCrypto.randomBytes(6))
        waiting[rid] = then
        val to = (body["to"] as? String)?.let { peers[it] }
        if (to != null) sendTo(to, body + ("rid" to rid), every = body["t"] == "take") else send(body + ("rid" to rid))
        App.main.postDelayed({ waiting.remove(rid)?.invoke(null) }, timeoutMs)
    }

    private fun answer(rid: String?, value: Any?) { rid ?: return; waiting.remove(rid)?.invoke(value) }

    /**
     * Asks [peer] to let a stream of [acct] go; [then] true once it did (false: it holds none it can give, or no
     * answer after 6 s). The place is then asked for like any other ([acquire]): never taken for granted.
     */
    fun takeOver(peer: Peer, acct: String, then: (Boolean) -> Unit) =
        // "pr": this device is above that one in the group's priorities (it checks it on its side): no right needed there
        ask(mapOf("t" to "take", "to" to peer.id, "a" to acct, "by" to deviceName, "pr" to (Prio.above(myRank(), rankOf(peer.id)) == true)), 6_000) { r ->
            LinkLog.i { "take answer $r" }
            if (r != null) return@ask then((r as? Map<*, *>)?.let { m -> m["ok"] != false } == true)
            // no answer: a device of this network whose app died (a crash, a power cut) still counts for HOLD_MS
            probeGone(peer) { gone -> if (gone) { LinkLog.i { "take: ${peer.name} is gone (its server refuses)" }; peer.holds = emptyList(); peer.seen = 0L; changed() }; then(gone) }
        }

    /**
     * Whether [peer]'s app is gone (GATE-15): its server on this network refuses a connection twice, a second apart (the
     * listening socket dies with the process; a device switched off or out of reach answers nothing, and is left to
     * [HOLD_MS]). Only for a device not announced on this network for [GONE_QUIET_MS], whose address could otherwise be
     * another device's now. [then] on the main thread.
     */
    private fun probeGone(peer: Peer, then: (Boolean) -> Unit) {
        val lan = peer.lan
        val wall = System.currentTimeMillis()
        val here = LinkLan.nearby.values.filter { wall - it.at < 60_000 }.map { it.id to it.addr }
        val seen = peer.seen
        // (an address learnt on another network means nothing on this one)
        if (lan == null || peer.lanHeard == 0L || peer.lanHeard < netAt || LinkClock.since(peer.lanHeard) < GONE_QUIET_MS ||
            elsewhere(peer.id, lan, peer.lanHeard, seen, here)) return then(false)
        linkThread("link-probe", failed = { App.main.post { then(false) } }) {
            val tries = (0 until 2).map { i ->
                if (i > 0) Thread.sleep(1_000)
                try { java.net.Socket().use { it.connect(java.net.InetSocketAddress(lan.substringBeforeLast(':'), lan.substringAfterLast(':').toInt()), 1_500) }; null }
                catch (e: Throwable) { e }
            }
            // (heard meanwhile, by any way: it is there)
            App.main.post { then(goneBy(tries) && peer.seen == seen) }
        }.start()
    }

    /**
     * What refuses at [lan], where device [id] was, says nothing of that device: it was heard by another way after its
     * last message on this network ([lanHeard], [seen]: it went elsewhere), or the network's announces ([here]: device,
     * address) have it at another address, or another device at that one.
     */
    internal fun elsewhere(id: String, lan: String, lanHeard: Long, seen: Long, here: List<Pair<String, String>>): Boolean {
        val ip = lan.substringBeforeLast(':')
        // (one status goes by every way: its slower copies come a moment after the network's)
        return seen - lanHeard > 5_000 || here.any { (dev, addr) -> if (dev == id) addr != lan else addr.substringBeforeLast(':') == ip }
    }

    /** every try was refused outright (a timeout or an unreachable network says nothing of the app) */
    internal fun goneBy(tries: List<Throwable?>): Boolean = tries.isNotEmpty() && tries.all { it is java.net.ConnectException && (it.message ?: "").contains("refused", true) }

    /** What the player does when the relay it watches ends. */
    @Volatile var onRelayEnded: ((String) -> Unit)? = null

    private fun onTake(peer: Peer, m: Map<*, *>) {
        val a = m["a"]
        LinkLog.i { "take asked by ${peer.name}" }
        // one stream is let go: the player's, else the last screen of a multiview (a recording goes on to its end)
        val o = mine.values.filter { same(it.hold.acct, a, it.pl) && !it.hold.id.startsWith("rec:") && it.hold.id != EXTERNAL }.let { l -> l.firstOrNull { it.hold.id == PLAYER } ?: l.lastOrNull() }
        val by = (m["by"] as? String)?.take(40) ?: peer.name
        // taken by a device above this one in the priorities: the notice says so
        takenByPriority = if (m["pr"] == true && Prio.above(rankOf(peer.id), myRank()) == true) by else null
        // one that has just ended here will do as well (the user stopped it meanwhile)
        val ok = o != null || ending.any { it.acct == a }
        if (o != null) lose(o, by)
        // said once the stream's connection is closed (the taker opens on this answer): a stalled one is cut by the
        // player's gate, 5 s at most
        whenFree { sendTo(peer, mapOf("t" to "took", "to" to peer.id, "rid" to m["rid"], "ok" to ok), every = true) }
    }

    /** Asks [peer] (on this network) to serve channel [ch] of [acct]; [then] gets the address to play, or null. */
    fun askRelay(peer: Peer, acct: String, ch: String, then: (String?) -> Unit) = askRelayAt(peer, acct, ch) { url, _ -> then(url) }

    /** The same, with where [peer] is in it (a film or an episode, ms; 0 for a channel). */
    fun askRelayAt(peer: Peer, acct: String, ch: String, then: (String?, Long) -> Unit) {
        val lan = peer.lan?.takeIf { peer.onLan } ?: return then(null, 0)
        // the address came with the end of the last relay (a channel: nothing to know of where it is)
        offered.remove("${peer.id}/$ch")?.takeIf { LinkClock.since(it.second) < 5_000 }?.let { return then("http://$lan${it.first}", 0) }
        ask(mapOf("t" to "rq", "to" to peer.id, "a" to acct, "c" to ch), 15_000) { r ->
            val m = r as? Map<*, *>
            val path = (m?.takeIf { it["ok"] == true }?.get("path") as? String)?.takeIf { it.startsWith("/r/") }
            then(path?.let { "http://$lan$it" }, (m?.get("pos") as? Number)?.toLong() ?: 0L)
        }
    }

    private fun onRelayAsk(peer: Peer, m: Map<*, *>) {
        val rid = m["rid"]
        val c = m["c"] as? String
        val no = { sendTo(peer, mapOf("t" to "rs", "to" to peer.id, "rid" to rid, "ok" to false)) }
        // the stream the player holds, for a device of this network (the video never leaves it)
        val o = mine[PLAYER]
        val h = o?.hold
        if (c == null || h == null || h.ch != c || !same(h.acct, m["a"], o.pl) || !peer.onLan) return no()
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
        // the next one's address when its relay already runs: the followers open it at once, without asking (RELAY-PERF-10)
        send(if (h == null) mapOf("t" to "re", "c" to ch)
            else mapOf("t" to "re", "c" to ch, "next" to h.ch, "a" to h.acct, "ti" to h.title, "k" to if (h.vod) "vod" else "live", "p" to h.ch?.let { RelayHub.pathOf(it) }))
    }

    /** relay addresses a device gave with the end of the last one ("device/key" -> path, when): [askRelayAt] needs no question */
    private val offered = HashMap<String, Pair<String, Long>>()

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
        (m["p"] as? String)?.takeIf { next != null && it.startsWith("/r/") }?.let { offered["${peer.id}/$next"] = it to LinkClock.now() }
        val follow = onRelayFollow
        if (next != null && a != null && follow != null && peer.onLan) follow(peer, a, next, (m["ti"] as? String).orEmpty().take(80), m["k"] == "vod")
        else onRelayEnded?.invoke(peer.name)
    }

    // ---- moving the relay to another device

    /** a device that is to serve the stream soon (a relay moving to it): followed once its status shows it */
    private class Await(val host: String, val acct: String, val key: String, val title: String, val vod: Boolean, val until: Long)
    @Volatile private var await: Await? = null

    /** the relay this device watches is moving to another device: the end of the old one is no loss to say */
    val relayMoving get() = await?.let { LinkClock.now() < it.until } == true

    private fun awaitRelay(host: String, acct: String?, key: String?, title: String, vod: Boolean) {
        if (acct == null || key == null) return
        await = Await(host, acct, key, title, vod, LinkClock.now() + MOVE_MS)
        App.main.postDelayed({
            val w = await ?: return@postDelayed
            // the new device never served it: the relay is over, said as such (and the stream offered here)
            if (LinkClock.now() >= w.until) { await = null; onRelayEnded?.invoke(peers[w.host]?.name ?: "") }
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
        if (targetId == deviceId) becomeRelay(hostId) else target?.let { sendTo(it, mapOf("t" to "be", "to" to targetId, "host" to hostId)) }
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
        // it opens on this answer: once this device's connection is closed and its place said free
        whenFree { sendTo(peer, mapOf("t" to "mvok", "to" to peer.id, "rid" to rid, "ok" to true, "pos" to pos)) }
    }

    /** What this device's player does when its stream moves to another device: stop (its place is let go). */
    @Volatile var onRelayHandOver: (() -> Unit)? = null

    // ---- rights (docs/link.md, "Rights"): what each device may do here, decided here

    /**
     * A request for a right that waits for the user here (main thread): shown on screen. Unset (no screen), a
     * notification says it, and the screen shows it when it opens ([LinkRights.pending]).
     */
    @Volatile var onRightAsk: ((LinkRights.Pending) -> Unit)? = null
    /** a device heard for the first time, to approve (main thread; [LinkRights.Entry.said] null: a version without keys) */
    @Volatile var onApprovalAsk: ((LinkRights.Entry) -> Unit)? = null
    /** a device refused what this one asked of it, or it needs asking (`nr`): the device, the right, refused for good */
    @Volatile var onRefused: ((Peer, Right, Boolean) -> Unit)? = null
    /** a device of the group invites this one to its watch party: the device, the party's code */
    @Volatile var onPartyInvite: ((Peer, String) -> Unit)? = null
    /** the device above this one in the priorities that just took its stream over (what the notice says), until read */
    @Volatile var takenByPriority: String? = null

    /** what the last order allowed was allowed by ([mayOrder]): an allowance given once is not asked about again */
    private var lastVerdict: LinkRights.Verdict? = null

    private fun mayOrder(peer: Peer, right: Right, auth: Auth, t: Any?, m: Map<*, *>): Boolean {
        // a device above this one in the group's priorities takes a stream over without asking (signed: not a copy)
        if (t == "take" && m["pr"] == true && (auth == Auth.SIGNED || auth == Auth.NEW_KEY) && Prio.above(rankOf(peer.id), myRank()) == true) {
            lastVerdict = LinkRights.Verdict.ALLOW; return true
        }
        val v = rights.permits(peer.id, right, auth, yieldOnly = t == "take" && below(peer.id))
        lastVerdict = v
        return v.ok
    }

    /**
     * [id] is below this device in the group's priorities: it may only ask to take this device's stream over (its user
     * says yes here, for once), whatever its Take over right.
     */
    private fun below(id: String): Boolean = Prio.above(rankOf(id), myRank()) == false

    /** when this device last told each device it may not ("device/right" -> monotonic) */
    private val refusedAt = HashMap<String, Long>()

    /** [peer] may not do [t]: the answer it waits for says no, and it is told why (`nr`, not more than every 3 s) */
    private fun refused(peer: Peer, right: Right, t: Any?, m: Map<*, *>) {
        val rid = m["rid"]
        val no = when (t) {
            "take" -> "took"; "rq" -> "rs"; "plq" -> "pls"; "mv" -> "mvok"; "adm" -> "ado"; else -> null
        }
        if (no != null) sendTo(peer, mapOf("t" to no, "to" to peer.id, "rid" to rid, "ok" to false, "nr" to right.code))
        if (t == "cast") sendTo(peer, mapOf("t" to "casted", "to" to peer.id, "rid" to rid, "how" to "none", "nr" to right.code))
        val k = "${peer.id}/${right.code}"
        if (LinkClock.since(refusedAt[k] ?: 0L) < 3_000) return
        refusedAt[k] = LinkClock.now()
        val never = rights.entry(peer.id)?.choice(right) == Choice.REFUSE
        sendTo(peer, mapOf("t" to "nr", "to" to peer.id, "r" to right.code, "why" to if (never) "refuse" else "ask"))
        // what it believes it may do here is stale: our status says it again
        publish()
    }

    private fun onRefusedThere(peer: Peer, m: Map<*, *>) {
        val r = Right.of(m["r"]) ?: return
        peer.granted.remove(r)
        onRefused?.invoke(peer, r, m["why"] == "refuse")
    }

    /**
     * What this device may do on [peer], as its status said it (a yes heard since counts until its next status); a
     * device of a version without rights: everything; a device below this one in the priorities: taking over.
     */
    fun mayDo(peer: Peer, right: Right): Choice {
        if (right == Right.TAKE) Prio.above(myRank(), rankOf(peer.id))?.let { above ->
            if (above) return Choice.ALLOW
            // below it: only asked (a yes there is for once), never taken; a device of a version without rights enforces nothing
            if (peer.rightsHere != null) {
                if (LinkClock.since(peer.granted[right] ?: 0L) < GRANTED_MS) return Choice.ALLOW
                return if (LinkRights.mine(peer.rightsHere, right) == Choice.REFUSE) Choice.REFUSE else Choice.ASK
            }
        }
        val c = LinkRights.mine(peer.rightsHere, right)
        if (c != Choice.ALLOW && LinkClock.since(peer.granted[right] ?: 0L) < GRANTED_MS) return Choice.ALLOW
        return c
    }

    /** a yes to a request counts this long before the device's status says it */
    private const val GRANTED_MS = 20_000L

    /** Asks [peer] for [right] (its user answers there, [LinkRights.ASK_WAIT_MS] at most): [then] true when given. */
    fun requestRight(peer: Peer, right: Right, then: (Boolean) -> Unit) =
        ask(mapOf("t" to "rr", "to" to peer.id, "r" to right.code), LinkRights.ASK_WAIT_MS) { r ->
            val ok = (r as? Map<*, *>)?.get("ok") == true
            if (ok) peer.granted[right] = LinkClock.now()
            then(ok)
        }

    /**
     * [then] true once this device may do what needs [right] on [peer]: at once when allowed; after asking (with
     * [asking] meanwhile: a waiting state) when it is to be asked; false when refused or not given.
     */
    fun withRight(peer: Peer, right: Right, asking: () -> Unit = {}, then: (Boolean) -> Unit) {
        when (mayDo(peer, right)) {
            Choice.ALLOW -> then(true)
            Choice.REFUSE -> then(false)
            Choice.ASK -> { asking(); requestRight(peer, right, then) }
        }
    }

    private fun rightAsked(peer: Peer, m: Map<*, *>) {
        val right = Right.of(m["r"]) ?: return
        val rid = m["rid"] as? String
        when (rights.request(peer.id, right, rid, yieldOnly = right == Right.TAKE && below(peer.id))) {
            LinkRights.Request.GRANTED -> replyRight(peer, rid, true)
            LinkRights.Request.REFUSED -> replyRight(peer, rid, false)
            LinkRights.Request.WAITING -> {}
            LinkRights.Request.PROMPT -> rights.pending().firstOrNull { it.id == peer.id && it.right == right }?.let { promptRight(it) }
        }
    }

    private fun replyRight(peer: Peer, rid: String?, ok: Boolean) = sendTo(peer, mapOf("t" to "ra", "to" to peer.id, "rid" to rid, "ok" to ok))

    private fun promptRight(p: LinkRights.Pending) {
        val show = onRightAsk
        if (show != null) { show(p); return }
        val name = peers[p.id]?.name?.ifBlank { null } ?: rights.entry(p.id)?.name ?: "?"
        notifyRequest(askText(p, name))
    }

    /** what a prompt for [p] says: "<device> asks for <right>", or "Let <device> take over?" (a device below this one) */
    fun askText(p: LinkRights.Pending, name: String): String =
        if (p.yieldOnly) App.app.getString(com.thoxy.teluma.R.string.link_right_ask_yield, name)
        else App.app.getString(com.thoxy.teluma.R.string.link_right_ask, name, App.app.getString(rightName(p.right)))

    /** The user here answered the request [key] ([LinkRights.Pending.key]); false: there is no such request (any more). */
    fun answerRight(key: String, a: Answer): Boolean {
        val (p, ok) = rights.answer(key, a) ?: return false
        LinkLog.i { "request ${p.right.code} of ${p.id}: ${a.name}" }
        peers[p.id]?.let { peer -> (p.rids.ifEmpty { setOf(null) }).forEach { replyRight(peer, it, ok) } }
        cancelNotice()
        publishNow(); changed()
        return true
    }

    /** the name of a right, for the user */
    fun rightName(r: Right): Int = when (r) {
        Right.REMOTE -> com.thoxy.teluma.R.string.link_right_remote
        Right.TAKE -> com.thoxy.teluma.R.string.link_right_take
        Right.RELAY -> com.thoxy.teluma.R.string.link_right_relay
        Right.PARTY -> com.thoxy.teluma.R.string.link_right_party
        Right.ADMIN -> com.thoxy.teluma.R.string.link_right_admin
    }

    private const val NOTICE_ID = 47_833

    /** a request that waits for the user here, said in a notification (no screen to show it on: it shows when one opens) */
    fun notifyRequest(text: String) {
        val ctx = App.app
        val open = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
        com.thoxy.teluma.feature.AlarmReceiver.notify(ctx, NOTICE_ID, ctx.getString(com.thoxy.teluma.R.string.link_title), text, open)
        // a request nobody answered expires: its notification goes with it (unless another one still waits)
        App.main.removeCallbacks(noticeExpiry); App.main.postDelayed(noticeExpiry, LinkRights.REQUEST_TTL_MS + 1_000)
    }

    private val noticeExpiry = Runnable { cancelNotice() }

    private fun cancelNotice() {
        if (rights.pending().isNotEmpty() || approvals().isNotEmpty()) return
        runCatching { App.app.getSystemService(android.app.NotificationManager::class.java)?.cancel(NOTICE_ID) }
    }

    /** what a status says of rights: the device's key and model, what it lets each device do, the group's priorities */
    private fun onRights(peer: Peer, m: Map<*, *>, auth: Auth, fresh: Boolean) {
        val dk = (m["dk"] as? String)?.takeIf { it.length in 80..100 }
        if (dk != null) peer.dk = dk
        (m["md"] as? String)?.let { peer.model = it.take(40) }
        val rg = m["rg"] as? Map<*, *>
        // a device with rights that said nothing of this one: it has not decided (everything asked)
        peer.rightsHere = if (m["rv"] == null) null else (rg?.get(deviceId) as? String)?.take(8) ?: "kkkkk"
        peer.rg = rg?.entries?.take(64)?.mapNotNull { (k, v) -> (k as? String)?.let { id -> (v as? String)?.take(8)?.let { id to it } } }?.toMap().orEmpty()
        offerPrio(Prio.of(m["pr"]))
        if (!fresh) return
        if (rights.seen(peer.id, (m["name"] as? String)?.take(40).orEmpty(), peer.model, dk, auth)) {
            LinkLog.i { "new device ${peer.name} (${if (dk == null) "no key" else "key"})" }
            rights.entry(peer.id)?.let { askApproval(it) }
        }
    }

    /** the devices heard and not decided about yet (to approve or refuse) */
    fun approvals(): List<LinkRights.Entry> = rights.all().filter { it.state == LinkRights.State.PENDING }

    private fun askApproval(e: LinkRights.Entry) {
        val show = onApprovalAsk
        if (show != null) { show(e); return }
        notifyRequest(App.app.getString(com.thoxy.teluma.R.string.link_new_device, e.name.ifBlank { "?" }))
    }

    /** [id] approved with [set] (a preset, or one by one): its key pinned; at the end of the group's priorities when there are some. */
    fun approve(id: String, set: Map<Right, Choice>) {
        rights.approve(id, set, peers[id]?.dk)
        prio?.takeIf { it.order.isNotEmpty() }?.let { Prio.appended(it, id) }?.let { setPriority(it) }
        cancelNotice(); publishNow(); changed()
    }

    /** [id] refused: nothing it asks is followed (what it plays still counts) */
    fun refuseDevice(id: String) { rights.refuse(id); cancelNotice(); publishNow(); changed() }

    /** Settings > Linked devices > a device: one right Allow / Ask / Refuse */
    fun setRight(id: String, right: Right, choice: Choice) { rights.set(id, right, choice); publishNow(); changed() }

    /** "Revoke all rights" */
    fun revoke(id: String) { rights.revoke(id); publishNow(); changed() }

    /** Settings > Linked devices > a device > Rename: the name it goes by here (empty: its own) */
    fun rename(id: String, alias: String) {
        rights.rename(id, alias)
        peers[id]?.let { p0 -> p0.name = alias.trim().take(40).ifEmpty { rights.entry(id)?.name.orEmpty() } }
        changed()
    }

    // ---- an admin of another device: what the devices may do there

    /** As an admin of [peer], [op] (set, approve, refuse, revoke, forget) for device [id] there ([set]: the letters); [then] true once done there. */
    fun adminSet(peer: Peer, id: String, op: String, set: String? = null, then: (Boolean) -> Unit) =
        ask(mapOf("t" to "adm", "to" to peer.id, "op" to op, "id" to id, "set" to set), 15_000) { r -> then((r as? Map<*, *>)?.get("ok") == true) }

    private fun onAdmin(peer: Peer, m: Map<*, *>) {
        val id = m["id"] as? String
        val ok = id != null && id != deviceId && when (m["op"]) {
            "set", "approve" -> LinkRights.decode(m["set"] as? String)?.let { approve(id, it); true } ?: false
            "refuse" -> { refuseDevice(id); true }
            "revoke" -> { revoke(id); true }
            "forget" -> { forgetDevice(id); true }
            else -> false
        }
        LinkLog.i { "admin ${m["op"]} of $id by ${peer.name}: $ok" }
        sendTo(peer, mapOf("t" to "ado", "to" to peer.id, "rid" to m["rid"], "ok" to ok))
    }

    // ---- watch party invitations

    /** Invites [peer] to the watch party of [code] (its user is asked there). */
    fun inviteToParty(peer: Peer, code: String) = sendTo(peer, mapOf("t" to "pinv", "to" to peer.id, "code" to code))

    private fun partyInvited(peer: Peer, m: Map<*, *>) {
        val code = (m["code"] as? String)?.let { parse(it) } ?: return
        onPartyInvite?.invoke(peer, code) ?: notifyRequest(App.app.getString(com.thoxy.teluma.R.string.link_party_invited, peer.name.ifBlank { "?" }))
    }

    // ---- the group's priorities ([Prio], docs/link.md "Priorities")

    private var prioLoaded = false
    private var prio0: Prio? = null
    /** the priority list this device holds (`link_prio`), the best one heard */
    var prio: Prio?
        get() { if (!prioLoaded) { prioLoaded = true; prio0 = runCatching { Prio.of(Json.parse(p.text("link_prio"))) }.getOrNull() }; return prio0 }
        private set(v) { prioLoaded = true; prio0 = v; p.setText("link_prio", v?.let { Json.write(it.toMap()).toString() } ?: "") }
    private var prioBaseLoaded = false
    private var prioBase0: Prio? = null
    /**
     * The list [prio] replaced (`link_prio_base`, kept across restarts): what a list of the same version (written at the
     * same time) is checked against.
     */
    private var prioBase: Prio?
        get() { if (!prioBaseLoaded) { prioBaseLoaded = true; prioBase0 = runCatching { Prio.of(Json.parse(p.text("link_prio_base"))) }.getOrNull() }; return prioBase0 }
        set(v) { prioBaseLoaded = true; prioBase0 = v; p.setText("link_prio_base", v?.let { Json.write(it.toMap()).toString() } ?: "") }

    /** this device's place in the priorities (0 first), null: not in the list */
    fun myRank(): Int? = prio?.rank(deviceId)
    fun rankOf(id: String): Int? = prio?.rank(id)

    /** a priority list a device said: taken when newer, signed by its author, and written by an admin of every device it moves */
    private fun offerPrio(cand: Prio?) {
        cand ?: return
        val cur = prio
        if (cur != null && !Prio.newer(cand, cur)) return
        if (!Prio.accepts(cur, prioBase, cand, deviceId, ::prioSigned, ::adminOf)) { LinkLog.i { "priorities v${cand.v} of ${cand.by} not taken" }; return }
        if (cur == null || cand.v > cur.v) prioBase = cur
        prio = cand
        LinkLog.i { "priorities v${cand.v} by ${cand.by}: ${cand.order}" }
        publish()
    }

    private fun prioSigned(x: Prio): Boolean {
        val sig = x.sig ?: return false
        val key = if (x.by == deviceId) deviceKey.said else rights.keyOf(x.by) ?: peers[x.by]?.dk ?: return false
        return LinkSig.verifyData(key, Prio.data(x.v, x.by, x.order), sig)
    }

    /** [author] holds the Admin right on device [x] (itself: always), as this device knows it */
    internal fun adminOf(author: String, x: String): Boolean {
        if (x == author) return true
        if (x == deviceId) return rights.entry(author)?.let { it.state == LinkRights.State.APPROVED && it.choice(Right.ADMIN) == Choice.ALLOW } == true
        val px = peers[x] ?: return false
        // a device of a version without rights lets anyone do anything
        if (px.rightsHere == null) return true
        return LinkRights.mine(px.rg[author] ?: "kkkkk", Right.ADMIN) == Choice.ALLOW
    }

    /**
     * Settings > Linked devices > Priorities: the group's new order. Empty when done; else the devices this one lacks
     * the Admin right on, whose place the new order would change (nothing is changed).
     */
    fun setPriority(order: List<String>): List<String> {
        val cur = prio
        val o = order.distinct().take(Prio.MAX)
        val lacking = Prio.moved(cur?.order, o, deviceId).filter { !adminOf(deviceId, it) }
        if (lacking.isNotEmpty()) return lacking
        val v = (cur?.v ?: 0L) + 1
        prioBase = cur
        prio = Prio(v, deviceId, o, deviceKey.sign(Prio.data(v, deviceId, o)))
        LinkLog.i { "priorities v$v: $o" }
        publishNow(); changed()
        return emptyList()
    }

    /** the device whose relay an address of the local network is ("http://ip:port/r/..."), if one of the group */
    fun relayPeer(url: String): Peer? {
        if (!url.startsWith("http://") || "/r/" !in url) return null
        val hostPort = url.removePrefix("http://").substringBefore('/')
        return peers.values.firstOrNull { it.lan == hostPort }
    }
}

/**
 * A long answer (the playlists given to a device, SHARE-04) in parts: one message has to fit the LAN server's body
 * limit and the relays' event limits once sealed and encoded. [add] assembles them, in any order, by question.
 */
internal class Chunks {
    private val got = LinkedHashMap<String, Array<String?>>()

    /** part [i] of [of] of the answer to [rid]: the whole text once every part came, else null */
    @Synchronized fun add(rid: String, i: Int, of: Int, part: String?): String? {
        if (part == null || of !in 2..MAX_PARTS || i !in 0 until of) return null
        val a = got.getOrPut(rid) { arrayOfNulls(of) }.takeIf { it.size == of } ?: return null
        a[i] = part
        while (got.size > 8) got.remove(got.keys.first())
        if (a.any { it == null }) return null
        got.remove(rid)
        return a.joinToString("")
    }

    companion object {
        /** characters of a part: sealed and base64-encoded again it stays far under 64 KiB */
        const val SIZE = 12_000
        const val MAX_PARTS = 400

        fun split(text: String, size: Int = SIZE): List<String> = if (text.length <= size) listOf(text) else text.chunked(size)
    }
}
