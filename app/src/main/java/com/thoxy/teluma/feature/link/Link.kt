package com.thoxy.teluma.feature.link

import com.thoxy.teluma.App
import com.thoxy.teluma.util.MqttAddress
import com.thoxy.teluma.data.Connections
import com.thoxy.teluma.data.Json
import com.thoxy.teluma.data.Playlist
import com.thoxy.teluma.data.Secrets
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
 * the same network ([LanTransport]) and, for the ones away from home, through an MQTT server ([MqttTransport]).
 * The video and the playlists never go through that server, not even sealed: over the local network, or over a direct
 * link between the two devices ([Direct]); without one, nowhere. See docs/link.md.
 *
 * Time: every interval here is on this device's monotonic clock ([LinkClock]); the clocks of two devices are never
 * compared ([LinkInbox] tells what is fresh).
 *
 * Wire: `{v:2, t, from, s, n, at, ...}` (`s` the sender's session, `n` its counter: a message seen by several ways is
 * handled once; `at` the sender's clock, read only against that sender's own clock). Fields a version does not know are
 * ignored. Types:
 * - `st {name, lan?, holds:[{a, a2?, c?, ti, k, i, ts, p?}], lim:[{a, a2?, n, u}], via?, tv, q?, qn, echo, ck}`:
 *   a device's status, every [STATUS_MS] and on each change: its streams (`i` which one, `ts` when its place was asked
 *   for, `p` asked for and not opened yet: see [Slots]; `a` the account as 1.2 names it, `a2` as it is named now), the
 *   limits of the accounts it knows, `q` when it wants everyone's status now (it has just come, or come back), `qn` a
 *   nonce that the others echo in `echo {device: nonce}` (what proves a status fresh, and that a device hears this
 *   one), `ck` the claims of the others it has heard (`[device, stream, ts]`: what a claim waits for), `mq`
 *   the name of the server it listens to, `sv {v, u}` the server the group was moved to ([setServer]), `dp` it can make
 *   direct links ([Direct]).
 * - `take {to, a, rid}` → `took {to, rid, ok}`: let one stream of account `a` go.
 * - `rq {to, a, c, rid}` → `rs {to, rid, ok, path?}`: serve me channel `c`, on the local network or over the direct link.
 * - `dc {to, rid, pub, ways}` → `dcr {to, rid, ok, pub, ways}`: a direct link ([Direct]): a fresh key, the addresses to try.
 * - `re {c}`: the relay of channel `c` ended. `bye {}`: leaving the group.
 * - `plq {to, rid, pub}` → `pls {to, rid, ok, pub?, path?}`: a device's playlists, given only once someone accepts on
 *   it: read once at `path` over the local network or the direct link, sealed with a key of this transfer alone (ECDH
 *   of two fresh P-256 keys).
 * - `cast {to, rid, item, pos}` → `casted {to, rid, how}`: play this here (a phone sending its channel or film to a TV):
 *   `how` own (found in the TV's playlists), relay (through the sender's relay), none.
 * - `key {to, k, long?}`, `text {to, s}`: a phone or tablet used as the remote of a TV of the group (straight over the
 *   local network when the TV is on it, else through the server).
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
    /** the places of the downloads ("dl:<number>"), which give them to any other stream of this device ([LinkCore.yieldDownload]) */
    const val DOWNLOAD = "dl:"

    class Peer(val id: String) {
        @Volatile var name = ""
        /** how each way reaches it ([LinkTransport.name] → address), learnt from its sealed messages only */
        val addrs = ConcurrentHashMap<String, String>()
        /** "ip:port" of its server on our network, as a sealed message from that address said lately */
        var lan: String?
            get() = addrs["lan"]
            set(v) { if (v == null) addrs.remove("lan") else addrs["lan"] = v }
        /** when each way last brought a fresh message of it (monotonic) */
        internal val heardBy = ConcurrentHashMap<String, Long>()
        /** the server it moved the group to, not followed by itself (offered in the settings): its version, its address ("": Teluma's) */
        @Volatile internal var server: Pair<Long, String>? = null
        /** it can serve its stream away from home ([Direct]) */
        @Volatile var direct = false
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
        /** what it plays can be watched here: on this network, or over a direct link */
        val watchable get() = onLan || direct && online
        /** its streams count ([HOLD_MS]) */
        val holding get() = LinkClock.since(seen) < HOLD_MS
    }

    /**
     * What the devices decide together (claims, places, statuses, the fence): apart, without Android, so that the tests
     * can run several devices at once ([LinkCore]). What this device is, and what surrounds the decisions, is given here.
     */
    internal val core: LinkCore = LinkCore(object : LinkEnv {
        override val id get() = deviceId
        override val name get() = deviceName
        override val key get() = deviceKey
        override val rights get() = Link.rights
        override val enabled get() = Link.enabled
        override fun text(k: String) = p.text(k)
        override fun setText(k: String, v: String) = p.setText(k, v)
        override fun post(run: Runnable) { App.main.post(run) }
        override fun later(ms: Long, run: Runnable) { App.main.postDelayed(run, ms) }
        override fun cancel(run: Runnable) = App.main.removeCallbacks(run)
        override fun changed() = Link.changed()
        override fun playlists(): Collection<Playlist> = try { com.thoxy.teluma.data.Repo.active.values } catch (_: Throwable) { emptyList() }
        override fun known(pl: Playlist) = Connections.known(pl)
        override fun byHand(pl: Playlist) = Connections.byHand(pl)
        override fun rankOf(id: String) = Link.rankOf(id)
        override fun quiet(then: () -> Unit) {
            linkThread("link-release") {
                try { com.thoxy.teluma.player.ConnGate.quiet() } finally { App.main.post { then() } }
            }.start()
        }
        override fun said(): Map<String, Any?> = linkedMapOf("name" to deviceName, "lan" to LinkLan.address(), "tv" to isTv,
            // the server it listens to; the one the group was moved to (when, where: "" for Teluma's); it can serve away from home
            "mq" to serverName, "sv" to serverV.takeIf { it > 0 }?.let { linkedMapOf("v" to it, "u" to serverText) }, "dp" to 1L,
            // rights (docs/link.md): this device's key, its model, what each device may do here, the group's priorities
            "dk" to deviceKey.said, "md" to (android.os.Build.MODEL ?: "").take(40), "rv" to 1L, "rg" to Link.rights.said(), "pr" to prio?.toMap())
        override fun postTo(addr: String, sealed: ByteArray) { LinkLan.post(addr, sealed) }
        override fun wanted() {
            if (Link.enabled && !started) start()
            unpark()
        }
        override fun idle() = Link.idle()
        override fun networkLost() { Direct.networkChanged() }
        override fun networkUp() {
            mqtt?.reconnect()
        }
        override fun announce() { LinkLan.announce() }
        override fun near(addr: String?) = LinkLan.near(addr)
        override fun onRights(peer: Peer, m: Map<*, *>, auth: Auth, fresh: Boolean) = Link.onRights(peer, m, auth, fresh)
        override fun onAddresses(peer: Peer, m: Map<*, *>) {
            servers.learn(peer.id, m["mq"] as? String)
            peer.direct = m["dp"] != null
        }
        override fun onServer(peer: Peer, m: Map<*, *>) = serverSaid(peer, m["sv"] as? Map<*, *>)
        // a relay moving to that device: it serves now
        override fun onStatusTaken(peer: Peer) { if (await?.host == peer.id) App.main.post { checkAwait() } }
        override fun may(peer: Peer, right: Right, auth: Auth, t: Any?, m: Map<*, *>) = mayOrder(peer, right, auth, t, m)
        override fun refused(peer: Peer, right: Right, t: Any?, m: Map<*, *>) = Link.refused(peer, right, t, m)
        override fun onOrder(peer: Peer, t: Any?, m: Map<*, *>) = Link.onOrder(peer, t, m)
        override fun probeGone(peer: Peer, then: (Boolean) -> Unit) = Link.probeGone(peer, then)
        override fun cutOff() { onUnreachable?.invoke() }
    })
    val peers: ConcurrentHashMap<String, Peer> get() = core.peers
    /** told (main thread) when the group, the devices or what they play change */
    val listeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    // ---- what is stored: the group code, this device's id and name

    private val p get() = App.prefs
    val code: String? get() = Secrets.text("link_code").ifBlank { null }
    val enabled get() = code != null
    val deviceId: String get() = p.text("link_id").ifBlank { LinkCrypto.hex(LinkCrypto.randomBytes(8)).also { p.setText("link_id", it) } }
    var deviceName: String
        get() = p.text("link_name").ifBlank { android.os.Build.MODEL ?: "Teluma" }
        set(v) { p.setText("link_name", v.trim().take(40)); publish() }

    /** this device's signing key ([DeviceKey], `link_dk`): made once, kept across groups */
    internal val deviceKey: DeviceKey by lazy {
        DeviceKey.read(Secrets.text("link_dk")) ?: DeviceKey.create().also { Secrets.setText("link_dk", it.write()) }
    }

    /**
     * What the other devices may do here ([LinkRights], `link_rights`). The first start with rights: the devices
     * already known keep working as home devices, and the user is told once (`link_rights_note`).
     */
    val rights: LinkRights by lazy {
        LinkRights({ p.text("link_rights") }, { p.setText("link_rights", it) }).also { r ->
            if (r.fresh && r.migrate(core.knownDevices)) p.setText("link_rights_note", "1")
        }
    }

    /** the one-time notice of the rights (devices known before them became home devices) is still to be shown */
    var rightsNotice: Boolean
        get() = p.text("link_rights_note") == "1"
        set(v) { p.setText("link_rights_note", if (v) "1" else "") }

    /** A group code: 12 characters without the easily confused ones, shown as K7QM-2XVD-9RTA. */
    fun newCode(): String = String(CharArray(12) { ALPHABET[LinkCrypto.random.nextInt(ALPHABET.length)] })
    fun display(code: String) = "${code.substring(0, 4)}-${code.substring(4, 8)}-${code.substring(8)}"
    /** the code in what was typed (any case, dashes or spaces), null when it is not one */
    fun parse(text: String): String? = text.uppercase().filter { it.isLetterOrDigit() }.takeIf { it.length == 12 && it.all { c -> c in ALPHABET } }
    const val ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"

    // ---- keys and ways

    internal class Keys(val key: ByteArray, val tag: String, val lanHint: String)
    internal val keys: Keys? get() = core.keys
    private var mqtt: Mqtt? = null

    /** Settings > Linked devices > Internet server: the address the user typed, "" for Teluma's (a secret: it may hold a password) */
    val serverText: String get() = Secrets.text("link_mqtt")
    /** when the group was last moved to another server (0: never): the latest move is the one that counts */
    private val serverV: Long get() = p.text("link_mqtt_v").toLongOrNull() ?: 0L
    /** the server in use */
    internal val server: MqttAddress get() = MqttAddress.parse(serverText.ifEmpty { Mqtt.DEFAULT }) ?: MqttAddress.parse(Mqtt.DEFAULT)!!
    /** as the devices of the group name it */
    private val serverName: String get() = serverId ?: Mqtt.nameOf(server).also { serverId = it }
    @Volatile private var serverId: String? = null
    /** the server answers */
    val serverUp get() = mqtt?.up == true

    /**
     * Moves the group's messages to the server [typed] ("": Teluma's). The devices that let this one do so follow it
     * ([serverSaid]). False: not the address of a server, nothing changes.
     */
    fun setServer(typed: String): Boolean {
        val a = if (typed.isBlank()) null else MqttAddress.parse(typed) ?: return false
        val v = a?.text?.takeIf { it != Mqtt.DEFAULT }.orEmpty()
        if (v != serverText) useServer(v, maxOf(LinkClock.wall(), serverV + 1))
        return true
    }

    private fun useServer(u: String, v: Long) {
        Secrets.setText("link_mqtt", u); p.setText("link_mqtt_v", v.toString()); p.setText("link_mqtt_join", ""); serverId = null
        for (peer in peers.values) if (peer.server?.let { it.first <= v } == true) peer.server = null
        // where this device goes is left where it was, for those that listen there now and those that come later
        core.farewell()?.let { mqtt?.leaveNote(deviceId, it) }
        core.publishNow()
        App.main.postDelayed({ if (!core.parked) reopenWays() }, 1_000)
        changed()
    }

    /**
     * A device of the group says the group moved to another server ([sv]: when, where). Followed at once when that
     * device is one of the home (or an admin), or when this device has just joined; else offered in the settings.
     */
    private fun serverSaid(peer: Peer, sv: Map<*, *>?) {
        val v = (sv?.get("v") as? Number)?.toLong() ?: return
        if (v <= serverV || v > LinkClock.wall() + 366L * 86_400_000) return
        val said = sv["u"] as? String ?: return
        val u = if (said.isEmpty()) "" else MqttAddress.parse(said)?.text ?: return
        if (p.text("link_mqtt_join") == "1" || rights.atHome(peer.id)) {
            LinkLog.i { "server: following ${peer.name}" }
            App.main.post { if (v > serverV) useServer(u, v) }
        } else peer.server = v to u
    }

    /** Settings: goes to the server [peer] moved to */
    fun followServer(peer: Peer) { peer.server?.let { (v, u) -> useServer(u, v) } }

    /** which device listens to which server (`link_servers`) */
    internal val servers: Servers by lazy { Servers(p.text("link_servers")) { p.setText("link_servers", it) } }

    internal fun derive(code: String): Keys {
        val seed = LinkCrypto.scrypt(code.toByteArray(Charsets.UTF_8), "teluma-link-v1".toByteArray(Charsets.UTF_8), 1 shl 14, 8, 1, 32)
        return Keys(LinkCrypto.labelled("link-key", seed), LinkCrypto.hex(LinkCrypto.labelled("link-tag", seed)),
            LinkCrypto.hex(LinkCrypto.labelled("link-lan", seed)).take(16))
    }

    /**
     * The group's keys (scrypt takes seconds on a small box): kept beside the code once derived, derived again only when
     * the code changes, and as secret as it ([Secrets]).
     */
    private fun keysFor(code: String): Keys {
        val tag = LinkCrypto.hex(LinkCrypto.sha256(("teluma-link-cache|" + code).toByteArray(Charsets.UTF_8))).take(16)
        val c = Secrets.text("link_keys").split(':')
        if (c.size == 4 && c[0] == tag) runCatching { return Keys(LinkCrypto.unhex(c[1]), c[2], c[3]) }
        return derive(code).also { k -> Secrets.setText("link_keys", listOf(tag, LinkCrypto.hex(k.key), k.tag, k.lanHint).joinToString(":")) }
    }

    @Volatile private var started = false
    /**
     * Which start of the ways the background threads work for: what one of them made for a start that is over (the group
     * left and joined again at once, the server changed) is dropped. Main thread.
     */
    private var gen = 0
    private val tick = object : Runnable {
        override fun run() {
            if (!core.beat()) { park(); return }
            App.main.postDelayed(this, TICK_MS)
        }
    }

    /**
     * The timers stopped for much longer than their period ([last] to [now]): the device was in standby, or the system
     * froze the app. What the others hold may have changed, and they may have stopped counting this device.
     */
    internal fun slept(last: Long, now: Long): Boolean = last != 0L && now - last > SLEPT_MS
    private const val SLEPT_MS = 10_000L

    // ---- at rest: a phone or tablet nobody uses keeps no socket and no multicast lock (its battery)

    /** when a screen of the app was last there (monotonic) */
    private var frontAt = 0L
    private const val PARK_MS = 60_000L

    /** a TV box: always on power, and the device the others reach (its remote, its relay): never at rest */
    private val tvBox by lazy {
        App.app.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK) ||
            App.app.getSystemService(android.app.UiModeManager::class.java)?.currentModeType == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION
    }

    private fun idle(): Boolean {
        val busy = com.thoxy.teluma.ui.MainActivity.current?.isStartedNow == true || core.busy || Party.code != null
        if (busy) frontAt = LinkClock.now()
        return !busy && LinkClock.since(frontAt) > PARK_MS && !tvBox
    }

    private fun park() {
        LinkLog.i { "at rest: the ways close" }
        core.parked = true; gen++
        App.main.removeCallbacks(tick); core.quietDown()
        closeServer()
        core.ways = emptyList(); core.syncAt = 0
        for (peer in peers.values) peer.lanSeen = 0
        LinkLan.stop()
        changed()
    }

    /** A screen opens, or a place is asked for (a recording): the ways open again, as at a start. */
    private fun unpark() {
        frontAt = LinkClock.now()
        if (!core.parked) return
        core.parked = false
        LinkLog.i { "awake: the ways open" }
        core.forgetGreetings()
        LinkLan.start()
        reopenWays()
        core.tickAt = LinkClock.now()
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
        // what the ways of 1.3 kept (Nostr, iroh)
        for (k in listOf("link_iroh", "link_iroh_peers", "link_iroh_way", "link_nostr", "link_relays")) {
            if (p.text(k).isNotEmpty()) p.setText(k, "")
            if (Secrets.text(k).isNotEmpty()) Secrets.setText(k, "")
        }
        linkThread("link-keys", failed = { App.main.post { if (gen == g) started = false } }) {
            val p0 = LinkClock.now()
            val k = keysFor(c)
            LinkLog.i { "keys ${LinkClock.now() - p0} ms" }
            App.main.post {
                if (gen != g || !started || code != c) return@post
                core.up(k)
                openWays(k)
                // the devices of the group already heard on this network
                LinkLan.announce()
                LinkLan.adopt()
                watchNetwork()
                watchScreens()
                frontAt = LinkClock.now(); core.tickAt = LinkClock.now()
                App.main.removeCallbacks(tick); App.main.postDelayed(tick, TICK_MS)
                changed()
            }
        }.start()
    }

    private fun closeServer() { mqtt?.close(); mqtt = null; Direct.closeAll() }

    private fun openWays(k: Keys) {
        val m = Mqtt(server, k.tag, k.key,
            receive = { text, stored -> App.main.post { receive(text, LinkTransport.From(MqttTransport.NAME, stored = stored)) } },
            opened = { App.main.post { wayUp(true); changed() } })
        mqtt = m
        core.ways = listOf(LanTransport, DirectTransport, MqttTransport(m, deviceId) { id -> servers.same(id, serverName) })
        m.start()
    }

    /** Closes the way to the Internet and opens it again (another server, back from rest). */
    private fun reopenWays() {
        val k = keys ?: return
        closeServer()
        core.syncAt = 0
        openWays(k)
        LinkLan.announce()
        changed()
    }

    private var netCallback: android.net.ConnectivityManager.NetworkCallback? = null

    /** A new network (Wi-Fi to mobile data, back home): the connections of the old one are dead without knowing it. */
    private fun watchNetwork() {
        if (netCallback != null) return
        val cm = App.app.getSystemService(android.net.ConnectivityManager::class.java) ?: return
        val cb = object : android.net.ConnectivityManager.NetworkCallback() {
            private var current: android.net.Network? = null
            override fun onAvailable(network: android.net.Network) {
                if (current != null && current != network) App.main.post { core.networkChanged(true) }
                current = network
            }
            override fun onLost(network: android.net.Network) { if (network == current) App.main.post { core.networkChanged(false) } }
        }
        try { cm.registerDefaultNetworkCallback(cb); netCallback = cb } catch (_: Throwable) {}
    }

    internal fun wayUp(first: Boolean = false) = core.wayUp(first)

    /** A device of the group announced itself at [addr] on this network: our status (asking for its own) goes straight there. */
    internal fun greet(addr: String) = core.greet(addr)

    private fun stopGroup() {
        started = false; gen++
        App.main.removeCallbacks(tick)
        closeServer()
        core.down()
        LinkHoldService.stop()
        RelayHub.closeAll()
        // what waited for the group goes on with this device's own count
        core.resume()
        changed()
    }

    private val made = HashSet<String>()
    fun create() { join(newCode().also { made += it }) }

    /** [server]: where the group meets, when an invitation says it ([invitation]) */
    fun join(code: String, server: String? = null) {
        if (this.code == code) return
        if (enabled) leave()
        if (server != null) MqttAddress.parse(server)?.let { Secrets.setText("link_mqtt", it.text); p.setText("link_mqtt_v", ""); serverId = null }
        Secrets.setText("link_code", code)
        // a server of the group's own is learnt from the first device heard (on this network, or by the server typed here before)
        if (code !in made) p.setText("link_mqtt_join", "1")
        start()
    }

    /** What a device far away needs to join: the group's code and, when it is not Teluma's, the server. As secret as the code. */
    fun invitation(): String? = code?.let { c -> "teluma://link/${display(c)}?from=" + java.net.URLEncoder.encode(deviceName, "UTF-8") +
        serverText.ifEmpty { null }?.let { "&m=" + java.net.URLEncoder.encode(it, "UTF-8") }.orEmpty() }

    /** the code and the server in what was typed or pasted: a code alone, or an invitation */
    fun invited(text: String): Pair<String, String?>? {
        val i = text.indexOf("teluma://link/")
        if (i < 0) return parse(text)?.let { it to null }
        val u = text.substring(i + 14).trim().takeWhile { !it.isWhitespace() }
        val code = parse(u.substringBefore('?')) ?: return null
        val m = u.substringAfter('?', "").split('&').firstOrNull { it.startsWith("m=") }?.let { runCatching { java.net.URLDecoder.decode(it.drop(2), "UTF-8") }.getOrNull() }
        return code to m?.let { MqttAddress.parse(it)?.text }
    }

    fun leave() {
        // what plays of an account with a limit stops first: the others stop counting it at the goodbye
        for (o in mine.values.toList()) if (limitOf(o.hold.acct, o.pl) > 0) core.lose(o, null)
        if (keys != null) send(mapOf("t" to "bye"))
        mqtt?.clear(deviceId)
        servers.clear()
        Secrets.setText("link_code", "")
        core.forgetAll()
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
        servers.forget(id)
        core.forget(id)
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

    /** Presses [key] on [tv] (see [onRemoteKey]): on this network, else over a direct link, else through the server. */
    fun remoteKey(tv: Peer, key: String, long: Boolean = false) {
        nearer(tv)
        sendTo(tv, mapOf("t" to "key", "to" to tv.id, "k" to key, "long" to long), LinkTransport.Kind.QUICK)
    }

    /** This device is about to be the remote of [tv]: when it is away, a direct link is looked for meanwhile. */
    fun nearer(tv: Peer) = Direct.warm(tv)

    fun remoteText(tv: Peer, text: String) = sendTo(tv, mapOf("t" to "text", "to" to tv.id, "s" to text))

    /** One message for one device ([LinkCore.sendTo]). */
    private fun sendTo(peer: Peer, body: Map<String, Any?>, kind: LinkTransport.Kind = LinkTransport.Kind.RELIABLE) = core.sendTo(peer, body, kind)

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
    val SHARED_PREFS = mapOf("ua" to "s", "xt_format" to "s", "conn_user" to "i", "hours" to "i", "cu_type" to "i", "srv" to "s")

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
        baseOf(peer) { base -> if (base == null) then(null) else askPlaylists(peer, base, then) }
    }

    private fun askPlaylists(peer: Peer, base: String, then: (List<Shared>?) -> Unit) {
        val mine = JoinKeys()
        // "dl": this device reads the answer at an address; "ch": in parts, from a device of 1.3 (on this network)
        ask(mapOf("t" to "plq", "to" to peer.id, "ch" to 1L, "dl" to 1L, "pub" to java.util.Base64.getEncoder().encodeToString(mine.publicKey)), 95_000) { r ->
            val m = r as? Map<*, *>
            if (m == null || m["ok"] != true) { then(null); return@ask }
            linkThread("link-lists", failed = { App.main.post { then(null) } }) {
                val key = mine.agree(java.util.Base64.getDecoder().decode(m["pub"] as String)).second
                val sealed = (m["path"] as? String)?.takeIf { it.startsWith("/p/") }?.let { LinkLan.fetch("http://$base$it") }
                    ?: java.util.Base64.getDecoder().decode(m["data"] as String)
                val list = sharedList(LinkCrypto.unseal(key, sealed))
                App.main.post { then(list) }
            }.start()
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
        // the sign-ins never go through the server, even sealed: on this network, or straight to that device
        fun near() = peer.onLan || m["dl"] != null && Direct.linked(peer.id)
        if (pub == null || ask == null || !near()) return no()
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
                    val sealed = LinkCrypto.seal(key, Json.write(list).toString())
                    val pubText = java.util.Base64.getEncoder().encodeToString(mine.publicKey)
                    LinkLog.i { "playlists to ${peer.name}: ${sealed.size} bytes" }
                    App.main.post {
                        if (!near()) return@post no()
                        if (m["dl"] != null) {
                            sendTo(peer, mapOf("t" to "pls", "to" to peer.id, "rid" to rid, "ok" to true, "pub" to pubText, "path" to LinkLan.gift(sealed)))
                            return@post
                        }
                        // a device of 1.3 or before: in parts the LAN server takes (64 KiB), to one that assembles them
                        val data = java.util.Base64.getEncoder().encodeToString(sealed)
                        val parts = if (m["ch"] != null) Chunks.split(data) else listOf(data)
                        parts.forEachIndexed { i, part ->
                            core.sendHere(peer, linkedMapOf("t" to "pls", "to" to peer.id, "rid" to rid, "ok" to true, "pub" to pubText, "data" to part)
                                .apply { if (parts.size > 1) { put("i", i.toLong()); put("of", parts.size.toLong()) } })
                        }
                    }
                } catch (_: Throwable) { App.main.post { no() } }
            }
        }
    }

    internal fun changed() { App.main.post { listeners.forEach { it() } } }

    // ---- sending and receiving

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

    internal fun send(body: Map<String, Any?>) = core.send(body)

    /** a message of the group (main thread), and the way it came */
    internal fun receive(text: String, way: LinkTransport.From) = core.receive(text, way)

    /** What a device asks of this one that is not about the places ([LinkEnv.onOrder]): proven, and allowed when it needs a right. */
    private fun onOrder(peer: Peer, t: Any?, m: Map<*, *>) {
        when (t) {
            "rq" -> onRelayAsk(peer, m)
            "dc" -> onDirectAsk(peer, m)
            "re" -> onRelayEnd(peer, m)
            "plq" -> onPlaylistsAsk(peer, m)
            "mv" -> onMoveAsk(peer, m)
            "be" -> (m["host"] as? String)?.let { becomeRelay(it) }
            "cast" -> onCastAsk(peer, m)
            "key" -> (m["k"] as? String)?.let { k -> onRemoteKey?.invoke(k, m["long"] == true) }
            "text" -> (m["s"] as? String)?.let { x -> onRemoteText?.invoke(x.take(500)) }
            "rr" -> rightAsked(peer, m)
            "nr" -> onRefusedThere(peer, m)
            "adm" -> onAdmin(peer, m)
            "pinv" -> partyInvited(peer, m)
        }
    }

    /** the devices of the group this one remembers (ids), for the settings */
    val knownDevices: Set<String> get() = core.knownDevices

    /** Calls [then] (main thread) once what the others play is known, or after [timeoutMs] (the first screen, at launch). */
    fun whenSynced(timeoutMs: Long = 3_000, then: () -> Unit) {
        val end = LinkClock.now() + timeoutMs
        fun check() { if (!enabled || core.ready || LinkClock.now() >= end) then() else App.main.postDelayed({ check() }, 200) }
        check()
    }

    /** the devices of the group this one's server does not reach, and that are not on this network either */
    fun uncovered(): List<String> = core.knownDevices.filter { id -> !servers.same(id, serverName) && peers[id]?.onLan != true }
        .map { id -> rights.entry(id)?.let { it.alias.ifBlank { it.name } }?.ifBlank { null } ?: peers[id]?.name?.ifBlank { null } ?: "?" }

    // ---- this device's status

    /** the streams of this device that have their place ([LinkCore.mine]) */
    private val mine get() = core.mine

    fun publish() = core.publish()
    private fun publishNow() = core.publishNow()

    /** Two playlists are the same source: the same account ([Slots.account]), whether given as Xtream or as an M3U link. */
    fun sameSource(t1: Int, u1: String, user1: String, pass1: String, t2: Int, u2: String, user2: String, pass2: String): Boolean {
        fun kind(t: Int) = if (t == Playlist.TYPE_XTREAM) Playlist.TYPE_M3U else t
        if (kind(t1) != kind(t2)) return false
        return Slots.account(t1, u1, user1, pass1).let { a -> a == Slots.account(t2, u2, user2, pass2) && !a.startsWith("${t1}|") } ||
            Slots.normHost(u1) + u1.substringAfter("://").substringAfter('/', "").trimEnd('/') == Slots.normHost(u2) + u2.substringAfter("://").substringAfter('/', "").trimEnd('/') && user1 == user2
    }

    /** The account of a playlist as the group names it: a hash of its login and password ([Slots.account]), never them. */
    fun acct(pl: Playlist): String = acctOf(pl)

    /** The same as 1.2 named it ([Slots.accountV1]). */
    fun acctV1(pl: Playlist): String = acctV1Of(pl)

    // ---- the account's streams: a place for each, before it opens

    /** What [acquire] answers: the stream may open; the account's streams are all taken; the group cannot be asked. */
    enum class Grant { OK, FULL, UNREACHABLE }

    /** The streams account [acct] allows at once, as this device ([pl]) and the group know it; 0: no limit. */
    fun limitOf(acct: String, pl: Playlist?): Int = core.limitOf(acct, pl)

    /** the limit of [pl]'s account is only assumed: nobody, here or in the group, knows it */
    fun limitAssumed(pl: Playlist): Boolean = Connections.assumed(pl) && !core.limitHeard(acct(pl))

    /**
     * A place among the streams of [pl]'s account for the stream [id] of this device ([PLAYER], a multiview screen, a
     * recording), before it opens (main thread). [then] gets the answer, at once or after a moment: the group is
     * asked first (its ways coming up, then the claim standing until the others said they heard it); nothing may open
     * on anything but [Grant.OK]. A stream that already has its place for the same account keeps it (a change of
     * channel). [lost] is called when the place is lost later (taken over by a device, whose name it gets; or null: the
     * group could no longer be reached, or another stream of this device took it): the stream must stop. [pl] null
     * (nothing of a provider: a file, another device's relay): the place [id] had is let go.
     */
    fun acquire(id: String, pl: Playlist?, ch: String?, title: String, vod: Boolean = false, lost: (String?) -> Unit, then: (Grant) -> Unit) =
        core.acquire(id, pl, ch, title, vod, lost, then)

    /**
     * "Play anyway", asked by the user when the group cannot be reached and no device of it is known to watch this
     * account: one stream, on this device's own count, that the fence leaves alone (logged). A device of the group
     * heard again then sorts it out as any two streams that opened without hearing each other.
     */
    fun acquireAnyway(id: String, pl: Playlist, ch: String?, title: String, vod: Boolean = false, lost: (String?) -> Unit): Boolean =
        core.acquireAnyway(id, pl, ch, title, vod, lost)

    /**
     * [acquire] from a thread of its own (a recording), which waits for the answer. With [yielded], the player of
     * this device gives its own place when it holds the last one (it stops, and [yielded] says so). A wait that runs
     * out leaves nothing behind: a place given after it is let go at once.
     */
    fun acquireBlocking(id: String, pl: Playlist?, ch: String?, title: String, vod: Boolean = false, lost: (String?) -> Unit, yielded: (() -> Unit)? = null): Grant {
        // the scrypt of the group's keys alone takes seconds on a small box
        val latch = java.util.concurrent.CountDownLatch(1)
        val got = java.util.concurrent.atomic.AtomicReference(Grant.UNREACHABLE)
        val abandoned = java.util.concurrent.atomic.AtomicBoolean(false)
        App.main.post {
            fun go(first: Boolean) {
                if (abandoned.get()) return
                acquire(id, pl, ch, title, vod, lost) { g ->
                    if (abandoned.get()) { if (g == Grant.OK) release(id); return@acquire }
                    // the last place is the player's of this very device: it gives it (a recording comes first)
                    val o = mine[PLAYER]
                    if (g == Grant.FULL && first && yielded != null && pl != null && o != null && o.hold.acct == acct(pl)) { core.lose(o, null); yielded(); go(false) }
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
     * ([LinkCore.ending]).
     */
    fun release(id: String) = core.release(id)

    /** the stream [id] of this device has its place among the streams of [pl]'s account */
    fun has(id: String, pl: Playlist): Boolean = mine[id]?.hold?.acct == acct(pl)

    /** One more stream of [pl]'s account would fit beside all those open (the player may open the next channel before the last one closed). */
    fun spare(pl: Playlist): Boolean = core.spare(pl)

    /**
     * The player opens the next channel of [pl]'s account before the last one's connection closed (an account with a
     * connection to spare): for that moment it holds two, so the overlap takes a place of its own ([ZAP]), said to the
     * group at once, until [release]. False (and nothing held): no place to spare, the zap waits for the old connection.
     */
    fun holdSpare(pl: Playlist, ch: String?, title: String): Boolean = core.holdSpare(pl, ch, title)

    /** A recording of [pl]'s account could start now: a place is free, or the player of this device holds one to give. */
    fun room(pl: Playlist): Boolean = core.room(pl)

    /**
     * When this device last reached [ackedAt] a device it last heard at [seen], for the fence: a message taken counts
     * only while that device is heard too. A link cut without a word (a Wi-Fi gone) may keep
     * saying "sent" for a while: counted, the fence came 85 to 92 s after the cut, against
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
        val changed = core.playing(channel, title, relayedBy, vod)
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
        val o = core.handOver(id) ?: return
        if (enabled && limitOf(o.hold.acct, o.pl) > 0) LinkHoldService.start(o.hold.title)
    }

    /** This app is on screen again: the stream handed to an external player is over. */
    fun backFromExternal() { LinkHoldService.stop(); release(EXTERNAL) }

    /** The player stopped. */
    fun stopped() {
        val was = core.stopped()
        RelayHub.keepOnly(null)
        // said at once: a device waiting for this stream (a cast, a take-over) takes its place
        if (was) publishNow()
    }

    /** [h], a stream of another device, is one it can serve again: what its player plays (not a recording, not a claim) */
    fun relayable(h: Slots.Hold) = h.ch != null && !h.pending && (h.id == PLAYER || h.id.isEmpty())

    /** what the others know a film or an episode by: its [key] here, or its address, without the account's sign-in ([ShareKey]) */
    fun sharedKey(key: String?, url: String): String = ShareKey.hide(key ?: ("u:" + url.hashCode()))
    fun sharedTitle(t: String): String = ShareKey.title(t)

    /** Devices of the group that hold (or ask for) a stream of [acct] now. */
    fun holders(acct: String): List<Peer> = core.holders(acct)

    // ---- requests and their answers

    private fun ask(body: Map<String, Any?>, timeoutMs: Long, then: (Any?) -> Unit) = core.ask(body, timeoutMs, then)

    /**
     * Asks [peer] to let a stream of [acct] go; [then] true once it did (false: it holds none it can give, or no
     * answer after 6 s). The place is then asked for like any other ([acquire]): never taken for granted.
     */
    fun takeOver(peer: Peer, acct: String, then: (Boolean) -> Unit) = core.takeOver(peer, acct, then)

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
        if (lan == null || peer.lanHeard == 0L || peer.lanHeard < core.netAt || LinkClock.since(peer.lanHeard) < GONE_QUIET_MS ||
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
    /** a direct link that was in use is over: its "127.0.0.1:port" (main thread) */
    @Volatile var onDirectLost: ((String) -> Unit)? = null

    /** Asks [peer] (on this network) to serve channel [ch] of [acct]; [then] gets the address to play, or null. */
    fun askRelay(peer: Peer, acct: String, ch: String, then: (String?) -> Unit) = askRelayAt(peer, acct, ch) { url, _ -> then(url) }

    /** The same, with where [peer] is in it (a film or an episode, ms; 0 for a channel). */
    fun askRelayAt(peer: Peer, acct: String, ch: String, then: (String?, Long) -> Unit) {
        baseOf(peer) { base -> if (base == null) then(null, 0) else askRelayAt(base, peer, acct, ch, then) }
    }

    /** "ip:port" where [peer]'s server answers this device: on this network, else over a direct link; null: nowhere */
    private fun baseOf(peer: Peer, then: (String?) -> Unit) {
        peer.lan?.takeIf { peer.onLan }?.let { return then(it) }
        if (peer.direct && peer.online) Direct.reach(peer, then) else then(null)
    }

    /**
     * The relay of [peer], away from home, can be asked for again now: this device is on the server (it introduces the two),
     * or a link is there. On this network: always.
     */
    fun mayAskAgain(peer: Peer) = peer.onLan || Direct.baseOf(peer.id) != null || serverUp

    /** no link to [peer] now: what failed is the way to it, not its answer */
    fun wayless(peer: Peer) = !peer.onLan && Direct.baseOf(peer.id) == null

    /** No direct link to [peer], away from home, could be made the last time: nothing else carries the video. */
    fun noDirect(peer: Peer) = !peer.onLan && (!peer.direct || Direct.failed(peer.id))

    internal fun askDirect(peer: Peer, offer: Map<String, Any?>, then: (Map<*, *>?) -> Unit) =
        ask(offer + mapOf("t" to "dc", "to" to peer.id), 10_000) { r -> then((r as? Map<*, *>)?.takeIf { it["ok"] == true }) }

    private fun onDirectAsk(peer: Peer, m: Map<*, *>) {
        val say = { a: Map<String, Any?>? -> sendTo(peer, a.orEmpty() + mapOf("t" to "dcr", "to" to peer.id, "rid" to m["rid"], "ok" to (a != null))) }
        // this device's addresses are for the devices approved here (what they may have over the link has its own rights)
        val e = rights.entry(peer.id)
        if (e?.state != LinkRights.State.APPROVED || e.choice(Right.RELAY) == Choice.REFUSE && e.choice(Right.PARTY) == Choice.REFUSE) return say(null)
        Direct.asked(peer, m, say)
    }

    private fun askRelayAt(lan: String, peer: Peer, acct: String, ch: String, then: (String?, Long) -> Unit) {
        // the address came with the end of the last relay (a channel: nothing to know of where it is)
        offered.remove("${peer.id}/$ch")?.takeIf { LinkClock.since(it.second) < 5_000 }?.let { return then("http://$lan${it.first}", 0) }
        ask(mapOf("t" to "rq", "to" to peer.id, "a" to core.acctFor(peer, acct), "c" to ch), 15_000) { r ->
            val m = r as? Map<*, *>
            val path = (m?.takeIf { it["ok"] == true }?.get("path") as? String)?.takeIf { it.startsWith("/r/") }
            then(path?.let { "http://$lan$it" }, (m?.get("pos") as? Number)?.toLong() ?: 0L)
        }
    }

    private fun onRelayAsk(peer: Peer, m: Map<*, *>) {
        val rid = m["rid"]
        val c = m["c"] as? String
        val no = { sendTo(peer, mapOf("t" to "rs", "to" to peer.id, "rid" to rid, "ok" to false)) }
        // the stream the player holds, for a device of this network or linked straight to this one
        val o = mine[PLAYER]
        val h = o?.hold
        if (c == null || h == null || h.ch != c || !core.same(h.acct, m["a"], o.pl) || !peer.onLan && !Direct.linked(peer.id)) return no()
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
        if (core.via != peer.id) return
        // the relay moves to another device of the group: followed once that one serves the stream
        // (this very device being the new one: it opens the stream itself, see becomeRelay)
        (m["host"] as? String)?.let { host -> if (host == deviceId) return; awaitRelay(host, m["a"] as? String, m["next"] as? String, (m["ti"] as? String).orEmpty().take(80), m["k"] == "vod"); return }
        // the old relay closing while it moves: nothing to say, the new one is awaited
        if (relayMoving) return
        val next = m["next"] as? String; val a = m["a"] as? String
        (m["p"] as? String)?.takeIf { next != null && it.startsWith("/r/") }?.let { offered["${peer.id}/$next"] = it to LinkClock.now() }
        val follow = onRelayFollow
        if (next != null && a != null && follow != null && peer.watchable) follow(peer, a, next, (m["ti"] as? String).orEmpty().take(80), m["k"] == "vod")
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
        core.whenFree { sendTo(peer, mapOf("t" to "mvok", "to" to peer.id, "rid" to rid, "ok" to true, "pos" to pos)) }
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
    var takenByPriority: String?
        get() = core.takenByPriority
        set(v) { core.takenByPriority = v }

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
        return peers.values.firstOrNull { it.lan == hostPort } ?: Direct.peerAt(hostPort)?.let { peers[it] }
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
