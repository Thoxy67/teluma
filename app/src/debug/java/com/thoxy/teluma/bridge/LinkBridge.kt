package com.thoxy.teluma.bridge

import com.thoxy.teluma.App
import com.thoxy.teluma.bridge.Bridge.arg
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.feature.link.Link
import com.thoxy.teluma.feature.link.LinkClock
import com.thoxy.teluma.feature.link.LinkInbox
import com.thoxy.teluma.feature.link.LinkTransport
import com.thoxy.teluma.player.ConnGate
import com.thoxy.teluma.feature.link.Party
import com.thoxy.teluma.feature.link.RelayHub
import com.thoxy.teluma.ui.MainActivity
import com.thoxy.teluma.feature.link.Answer
import com.thoxy.teluma.feature.link.Choice
import com.thoxy.teluma.feature.link.LinkRights
import com.thoxy.teluma.feature.link.Right

/*
 * Linked devices, the connection gate, relays and the party, as the bridge sees them (wired against `audit-fixes`):
 *  - the ways ([LinkTransport]: lan, mqtt): name, up, room, and per device whether it reaches it;
 *  - the inbox's verdicts so far (fresh / unproven / stale / dup) and per device its acks and ages ([LinkClock]);
 *  - ConnGate: generation, connections open per host and generation, tracked sources, waitMs, what is closing;
 *  - link.claim (Link.acquire), link.anyway (Link.acquireAnyway), link.server (Link.setServer), link.direct (Direct.reach).
 * Most of it reads through reflection and [Inspect.dump] (debug builds are not minified), so it keeps working when
 * private shapes move. Inspect roots: Link, Party, RelayHub, Gate (the ExoPlayer's ConnGate).
 */
interface LinkProbe {
    fun state(reveal: Boolean): Map<String, Any?>
    fun gate(): Map<String, Any?>
    fun invariants(): List<Audit.Finding>
}

object LinkBridge : LinkProbe {
    private fun f(o: Any?, name: String): Any? = o?.let { try { Inspect.fieldOf(it, name) } catch (_: Throwable) { null } }

    private fun holdJson(h: Any?): Map<String, Any?>? = h?.let {
        linkedMapOf("acct" to f(it, "acct"), "ch" to f(it, "ch"), "title" to f(it, "title"), "id" to (f(it, "id") as? String)?.ifEmpty { null },
            "vod" to (f(it, "vod") == true).takeIf { b -> b }, "pending" to (f(it, "pending") == true).takeIf { b -> b }, "ts" to f(it, "ts"))
    }

    /** this device's places: the streams it holds (mine) and the ones it is asking for (claims) */
    fun own(): Map<String, Any?> {
        val mine = Link.core.mine.mapValues { (_, o) -> holdJson(o.hold) }
        val claims = Link.core.claims.entries.associate { (id, c) -> id.toString() to (holdJson(c.hold) ?: linkedMapOf("acct" to c.acct, "ch" to c.ch)) }
        return linkedMapOf("mine" to mine, "claims" to claims)
    }

    /** seconds since a monotonic stamp of the link ([LinkClock]), null when never */
    private fun ageS(t: Any?): Long? = (t as? Long)?.takeIf { it != 0L }?.let { LinkClock.since(it) / 1000 }

    private fun ways(): List<LinkTransport> = Link.core.ways

    fun waysJson(): List<Map<String, Any?>> = ways().map { w ->
        val m = linkedMapOf<String, Any?>("name" to w.name, "up" to w.up, "room" to w.room,
            "reaches" to Link.peers.values.associate { p -> (p.name.ifEmpty { p.id }) to w.reaches(p) }.ifEmpty { null })
        m
    }

    override fun state(reveal: Boolean): Map<String, Any?> {
        val inbox = Link.core.inbox
        return linkedMapOf(
            "enabled" to Link.enabled, "code" to if (reveal) Link.code else Mask.hide(Link.code), "id" to Link.deviceId, "name" to Link.deviceName, "tv" to Link.isTv,
            "server" to Link.server.shown, "serverUp" to Link.serverUp, "ownServer" to Link.serverText.isNotEmpty(), "serversOf" to Link.knownDevices.associateWith { Link.servers.of(it) }.ifEmpty { null }, "uncovered" to Link.uncovered().ifEmpty { null },
            "ways" to waysJson(),
            "reachable" to Link.core.reachable, "ready" to Link.core.ready, "allLinked" to Link.core.allLinked, 
            "inbox" to LinkInbox.Verdict.entries.associate { it.name.lowercase() to inbox.tally[it.ordinal] },
            "lanPort" to com.thoxy.teluma.feature.link.LinkLan.port.takeIf { it > 0 }, "watched" to Link.watched.takeIf { it },
            "own" to own(),
            "peers" to Link.peers.values.map { p ->
                linkedMapOf("id" to p.id, "name" to p.name, "online" to p.online, "holding" to p.holding, "onLan" to p.onLan.takeIf { it }, "tv" to p.tv.takeIf { it },
                    "seenS" to ageS(p.seen), "statusS" to ageS(p.statusAt), "ackedS" to ageS(p.ackedAt), "hearsUsS" to ageS(p.hearsUsAt), "lanSeenS" to ageS(p.lanSeen),
                    "acks" to f(p, "acks"), "proven" to inbox.proven(p.id, f(p, "stS") as? String),
                    "via" to p.via, "addrs" to p.addrs.ifEmpty { null }, "direct" to p.direct, "linkedDirect" to com.thoxy.teluma.feature.link.Direct.linked(p.id),
                    "holds" to p.holds.map { holdJson(it) }.ifEmpty { null },
                    "limits" to p.limits.mapValues { "${it.value.first}${if (it.value.second) " (by hand)" else ""}" }.ifEmpty { null },
                    "model" to p.model.ifEmpty { null }, "dk" to p.dk?.take(12), "rank" to Link.rankOf(p.id),
                    "forgedS" to ageS(p.forgedAt),
                    // what this device may do there (its status said; null: a version without rights), and what it lets each device do
                    "mineThere" to (if (p.rightsHere == null) "legacy: everything" else Right.entries.associate { it.code to Link.mayDo(p, it).name.lowercase() }),
                    "theirRg" to p.rg.ifEmpty { null })
            },
            "rights" to rightsJson(),
            "prio" to Link.prio?.let { linkedMapOf("v" to it.v, "by" to it.by, "order" to it.order, "myRank" to Link.myRank()) },
            "accounts" to accounts(),
            "relaysServed" to (f(RelayHub, "sessions") as? Map<*, *>)?.map { (k, s) -> linkedMapOf("ch" to k, "viewers" to f(s, "viewers"), "closed" to f(s, "closed"), "path" to f(s, "path")) },
        )
    }

    /** per account of the playlists that are on: its limit, the places held here and by each device */
    fun accounts(): List<Map<String, Any?>> = Repo.playlists().filter { !it.isJellyfin }.map { pl ->
        val acct = Link.acct(pl)
        @Suppress("UNCHECKED_CAST") val ownHolds = (own()["mine"] as? Map<String, Map<String, Any?>?>)?.values?.filter { it?.get("acct") == acct }.orEmpty()
        val others = Link.peers.values.filter { it.holding }.associate { it.name.ifEmpty { it.id } to it.holds.count { h -> h.acct == acct } }.filterValues { it > 0 }
        linkedMapOf("pl" to pl.id, "name" to pl.name, "acct" to acct, "limit" to Link.limitOf(acct, pl), "here" to ownHolds.size, "others" to others.ifEmpty { null },
            "used" to ownHolds.size + others.values.sum())
    }

    /** the connections ExoPlayer's gate has open, per host, and its generation */
    override fun gate(): Map<String, Any?> {
        val e = MainActivity.current?.engine
        val g = e?.let { f(it, "gate") } ?: return linkedMapOf("engine" to e?.name, "gate" to null)
        val open = (f(g, "open") as? Map<*, *>)?.mapKeys { it.key.toString() }?.mapValues { (_, m) -> (m as? Map<*, *>)?.values?.sumOf { (it as? Number)?.toInt() ?: 0 } }
        val now = System.currentTimeMillis()
        return linkedMapOf("engine" to e.name, "generation" to f(g, "generation"), "floor" to f(g, "floor"), "open" to open,
            "openByGen" to (f(g, "open") as? Map<*, *>)?.mapKeys { it.key.toString() }?.mapValues { (_, m) -> (m as? Map<*, *>)?.mapKeys { it.key.toString() } },
            "sources" to (f(g, "sources") as? Map<*, *>)?.values?.groupingBy { it.toString() }?.eachCount(),
            "free" to f(g, "free"), "waitMs" to f(g, "waitMs"), "abortStalled" to ConnGate.abortStalled,
            "closing" to (f(g, "closing") as? Map<*, *>)?.mapKeys { it.key.toString() },
            "closingForMs" to (f(g, "closingUntil") as? Map<*, *>)?.mapKeys { it.key.toString() }?.mapValues { ((it.value as Long) - now).coerceAtLeast(0) },
            "lingeringMs" to (f(g, "lingering") as? Map<*, *>)?.mapKeys { it.key.toString() }?.mapValues { ((it.value as Long) - now).coerceAtLeast(0) }?.filterValues { it > 0 })
    }

    /**
     * The invariant: an account never has more places used (this device + the others) than its limit, and this device
     * never has more connections open to the provider than places it holds.
     */
    override fun invariants(): List<Audit.Finding> {
        val out = ArrayList<Audit.Finding>()
        for (a in accounts()) {
            val limit = a["limit"] as Int; val used = a["used"] as Int
            if (limit > 0 && used > limit) out += Audit.Finding("gate", "warn", "account ${a["name"]}: $used places used for a limit of $limit (${a["others"] ?: "none elsewhere"})")
            else out += Audit.Finding("gate", "info", "account ${a["name"]}: $used/${if (limit > 0) limit else "∞"} places (here ${a["here"]})")
        }
        val g = gate()
        @Suppress("UNCHECKED_CAST") val open = (g["open"] as? Map<String, Int?>).orEmpty().values.sumOf { it ?: 0 }
        val held = ((own()["mine"] as? Map<*, *>)?.size ?: 0)
        val playing = MainActivity.current?.playing
        if (open > 1 && open > held) out += Audit.Finding("gate", "warn", "$open connections open to providers for $held places held (${g["open"]})")
        if (playing != null && Link.enabled && held == 0 && playing.via == null && playing.channel != null) out += Audit.Finding("gate", "warn", "a channel plays without a place held in the group")
        return out
    }

    private fun waitGrant(id: String, plId: String?, ch: String?, vod: Boolean, timeoutMs: Long): Map<String, Any?> {
        val pl = Manage.pl(Bridge.Req("link.claim", mapOf("id" to plId), true))
        val l = java.util.concurrent.CountDownLatch(1)
        var grant: String? = null; var lost: String? = null
        val t0 = System.currentTimeMillis()
        App.main.post {
            Link.acquire(id, pl, ch, ch ?: "bridge", vod, lost = { by -> lost = by ?: "(group unreachable)"; Events.event("linkLost", mapOf("id" to id, "by" to by)) }) { g -> grant = g.name; l.countDown() }
        }
        l.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        return linkedMapOf("grant" to (grant ?: "TIMEOUT"), "ms" to System.currentTimeMillis() - t0, "lost" to lost, "account" to accounts().firstOrNull { it["pl"] == pl.id })
    }

    /** what the other devices may do here: each device's state, key, rights (allow / ask / refuse, once), history; requests waiting */
    fun rightsJson(): Map<String, Any?> {
        val r = Link.rights
        return linkedMapOf(
            "myKey" to Link.deviceKey.said.take(12),
            "devices" to r.all().map { e ->
                linkedMapOf("id" to e.id, "name" to e.name, "alias" to e.alias.ifEmpty { null }, "model" to e.model.ifEmpty { null }, "state" to e.state.name.lowercase(),
                    "legacy" to e.legacy.takeIf { it }, "key" to e.key?.take(12), "said" to e.said?.take(12),
                    "rights" to Right.entries.associate { x -> x.code to e.choice(x).name.lowercase() + (if (r.hasOnce(e.id, x)) "+once" else "") },
                    "history" to e.history.takeLast(8).map { h -> "${h.right?.code ?: "-"} ${h.what}" })
            },
            "pending" to r.pending().map { p -> linkedMapOf("req" to p.key, "id" to p.id, "right" to p.right.code, "yield" to p.yieldOnly.takeIf { it }, "rids" to p.rids.size,
                "ageS" to LinkClock.since(p.since) / 1000, "expiresS" to (p.until - LinkClock.now()) / 1000) },
            "approvals" to Link.approvals().map { it.id },
            "notice" to Link.rightsNotice.takeIf { it })
    }

    /** rights as the bridge says them: a preset (home, guest), letters ("aakka"), or {rm: allow|ask|refuse, ...} over the current ones */
    private fun rightsArg(r: Bridge.Req, id: String): Map<Right, Choice> {
        r.str("preset")?.let { return when (it.lowercase()) { "home" -> LinkRights.HOME; "guest" -> LinkRights.GUEST; "custom", "ask" -> Right.entries.associateWith { Choice.ASK }
            else -> throw Bridge.Fail("bad_args", "preset: home, guest or custom") } }
        val cur = Right.entries.associateWith { Link.rights.entry(id)?.choice(it) ?: Choice.ASK }.toMutableMap()
        val v = r.args["rights"] ?: r.args["set"] ?: throw Bridge.Fail("bad_args", "needs preset, rights or set")
        if (v is String) return LinkRights.decode(v) ?: throw Bridge.Fail("bad_args", "letters: 5 of a/k/r in order rm tk rl pt ad")
        (v as? Map<*, *>)?.forEach { (k, c) ->
            val right = Right.of(k) ?: Right.entries.firstOrNull { it.name.equals(k as? String, true) } ?: throw Bridge.Fail("bad_args", "unknown right $k (rm tk rl pt ad)")
            cur[right] = when ((c as? String)?.lowercase()) { "allow", "a" -> Choice.ALLOW; "ask", "k" -> Choice.ASK; "refuse", "r" -> Choice.REFUSE; else -> throw Bridge.Fail("bad_args", "allow, ask or refuse") }
        } ?: throw Bridge.Fail("bad_args", "rights: a map or letters")
        return cur
    }

    private fun peerOf(r: Bridge.Req): Link.Peer = r.need("id").let { id -> Link.peers[id] ?: Link.peers.values.firstOrNull { it.name.equals(id, true) } ?: throw Bridge.Fail("not_found", "no device $id") }
    private fun idOf(r: Bridge.Req): String = r.need("id").let { id -> if (Link.rights.entry(id) != null || Link.peers.containsKey(id)) id else
        Link.peers.values.firstOrNull { it.name.equals(id, true) }?.id ?: Link.rights.all().firstOrNull { it.name.equals(id, true) }?.id ?: throw Bridge.Fail("not_found", "no device $id") }

    fun register() {
        Bridge.provide("link", "linked devices: on, this device, peers (online, holds, limits), places held / claimed here, accounts (limit vs used), relays served") { r -> state(r.reveal) }
        Bridge.provide("gate", "the player's connection gate: connections open per provider host, generation") { gate() }
        Bridge.provide("party", "watch party: code, host, members") { r ->
            linkedMapOf("active" to Party.active, "host" to Party.host.takeIf { Party.active }, "code" to if (r.reveal) Party.code else Mask.hide(Party.code), "serverUp" to Party.up.takeIf { Party.active },
                "members" to Party.members.mapValues { (_, m) -> Inspect.dump(m, 0, 10, r.reveal) }.ifEmpty { null })
        }
        Inspect.root("Link") { Link }; Inspect.root("Party") { Party }; Inspect.root("RelayHub") { RelayHub }
        Inspect.root("Gate") { MainActivity.current?.engine?.let { f(it, "gate") } }
        Audit.check("gate", "the connection-limit invariant: places used per account (here + the group) within the limit; open provider connections within the places held") { _ -> Ui.main { invariants() } }

        Bridge.command("link.claim", "asks a place among an account's streams as a stream of this device would (Link.acquire), and waits for the answer OK|FULL|UNREACHABLE",
            arg("id", "string", "which stream of this device (default 'bridge'; 'player' is the player's)"), arg("pl", "string", "playlist id or name (default: current)"), arg("ch", "string", "channel key"), arg("vod", "bool", "a film (default false)"), arg("timeout", "ms", "default 10000")) { r ->
            waitGrant(r.str("id") ?: "bridge", r.str("pl"), r.str("ch"), r.bool("vod") == true, r.long("timeout") ?: 10_000)
        }
        Bridge.command("link.anyway", "takes a place although the group cannot be reached (Link.acquireAnyway: the 'Play anyway' choice); refused when a device holds the account",
            arg("id", "string", "default 'bridge'"), arg("pl", "string", "playlist id or name (default: current)"), arg("ch", "string", "channel key")) { r ->
            val id = r.str("id") ?: "bridge"
            val pl = Manage.pl(Bridge.Req("link.anyway", mapOf("id" to r.str("pl")), true))
            val ok = Ui.main { Link.acquireAnyway(id, pl, r.str("ch"), r.str("ch") ?: "bridge", lost = { by -> Events.event("linkLost", mapOf("id" to id, "by" to by)) }) }
            linkedMapOf("taken" to ok, "own" to own())
        }
        Bridge.command("link.server", "the MQTT server (Settings > Linked devices > Internet server): set replaces it ('' = Teluma's)",
            arg("set", "string", "wss://, mqtts://, ws:// or mqtt:// address, user:password@ if it asks for them")) { r ->
            if (r.has("set") && !Ui.main { Link.setServer(r.str("set").orEmpty()) }) throw Bridge.Fail("bad_args", "not the address of an MQTT server")
            linkedMapOf("server" to Link.server.shown, "own" to Link.serverText.isNotEmpty(), "up" to Link.serverUp)
        }
        Bridge.command("link.direct", "makes a direct link to a device (feature/link/Direct), the way its video would come from outside the home, whether or not it is on this network",
            arg("id", "string", "the device (id or name)", required = true)) { r ->
            val peer = peerOf(r); val l = java.util.concurrent.CountDownLatch(1); var base: String? = null; val t0 = System.nanoTime()
            App.main.post { com.thoxy.teluma.feature.link.Direct.reach(peer) { base = it; l.countDown() } }
            l.await(40, java.util.concurrent.TimeUnit.SECONDS)
            linkedMapOf("device" to peer.name, "at" to base, "ms" to (System.nanoTime() - t0) / 1_000_000)
        }
        Bridge.command("link.pull", "watches what a device plays without a player: asks for its relay (home network, else a direct link), reads it for some seconds and measures it",
            arg("id", "string", "the device (id or name)", required = true), arg("seconds", "int", "default 10")) { r ->
            val peer = peerOf(r); val h = peer.holds.firstOrNull { Link.relayable(it) } ?: throw Bridge.Fail("nothing", "it plays nothing that can be watched")
            val l = java.util.concurrent.CountDownLatch(1); var url: String? = null; val t0 = System.nanoTime()
            App.main.post { Link.askRelay(peer, h.acct, h.ch!!) { url = it; l.countDown() } }
            l.await(40, java.util.concurrent.TimeUnit.SECONDS)
            val asked = (System.nanoTime() - t0) / 1_000_000
            val at = url ?: throw Bridge.Fail("refused", "no relay after $asked ms")
            val c = java.net.URL(at).openConnection() as java.net.HttpURLConnection; c.readTimeout = 10_000
            var n = 0L; var first = 0L; var gap = 0L; val b = ByteArray(65536); val t1 = System.nanoTime(); var last = t1
            val end = t1 + (r.int("seconds") ?: 10).coerceIn(1, 30) * 1_000_000_000L
            c.inputStream.use { i -> while (System.nanoTime() < end) {
                val k = i.read(b); if (k < 0) break
                val t = System.nanoTime(); if (n == 0L) first = (t - t1) / 1_000_000 else gap = maxOf(gap, (t - last) / 1_000_000)
                last = t; n += k
            } }
            linkedMapOf("url" to at, "askMs" to asked, "firstMs" to first, "bytes" to n, "mbits" to Math.round(n * 8 / ((last - t1) / 1e9) / 1e5) / 10.0, "longestGapMs" to gap, "type" to c.contentType)
        }
        Bridge.command("link.lists", "asks a device for its playlists (its user accepts there): how many came, nothing of their addresses",
            arg("id", "string", "the device (id or name)", required = true)) { r ->
            val peer = peerOf(r); val l = java.util.concurrent.CountDownLatch(1); var got: List<Link.Shared>? = null
            App.main.post { Link.askPlaylists(peer) { got = it; l.countDown() } }
            l.await(60, java.util.concurrent.TimeUnit.SECONDS)
            linkedMapOf("answered" to (l.count == 0L), "playlists" to got?.map { linkedMapOf("name" to it.name, "type" to it.type, "signIn" to it.user.isNotEmpty()) })
        }
        Bridge.command("link.release", "lets a place go (Link.release)", arg("id", "string", "default 'bridge'")) { r ->
            Ui.main { Link.release(r.str("id") ?: "bridge") }; linkedMapOf("released" to (r.str("id") ?: "bridge"), "own" to own())
        }
        Bridge.command("link.group", "creates, joins or leaves the group of linked devices; name renames this device",
            arg("create", "bool", ""), arg("join", "string", "a group code"), arg("leave", "bool", ""), arg("name", "string", "this device's name")) { r ->
            if (r.bool("leave") == true) BridgeMain.destructiveAllowed()
            Ui.main {
                r.str("name")?.let { Link.deviceName = it }
                when { r.bool("create") == true -> Link.create(); r.has("join") -> Link.join(Link.parse(r.need("join")) ?: throw Bridge.Fail("bad_args", "not a group code")); r.bool("leave") == true -> Link.leave() }
            }
            linkedMapOf("enabled" to Link.enabled, "code" to if (r.reveal) Link.code else Mask.hide(Link.code), "id" to Link.deviceId)
        }
        // ---- rights (docs/link.md "Rights"): this device's decisions (destructive: refused on the real package)
        Bridge.command("link.approve", "approves a device (as the new-device prompt): preset home|guest|custom, or rights {rm:'allow',...} / letters",
            arg("id", "string", "device id or name"), arg("preset", "string", "home, guest, custom"), arg("rights", "map", "{rm|tk|rl|pt|ad: allow|ask|refuse} or 5 letters a/k/r")) { r ->
            BridgeMain.destructiveAllowed()
            val id = idOf(r); val set = rightsArg(r, id)
            Ui.main { Link.approve(id, set) }; rightsJson()
        }
        Bridge.command("link.refuse", "refuses a device (every right Refuse, requests refused silently; its streams still count)", arg("id", "string", "device id or name")) { r ->
            BridgeMain.destructiveAllowed()
            val id = idOf(r); Ui.main { Link.refuseDevice(id) }; rightsJson()
        }
        Bridge.command("link.rights", "sets what a device may do here: set {rm|tk|rl|pt|ad: allow|ask|refuse} (or 5 letters)", arg("id", "string", "device id or name"), arg("set", "map", "the rights to change")) { r ->
            BridgeMain.destructiveAllowed()
            val id = idOf(r); val set = rightsArg(r, id)
            Ui.main { for ((k, v) in set) if (Link.rights.entry(id)?.choice(k) != v || Link.rights.entry(id)?.state != LinkRights.State.APPROVED) Link.setRight(id, k, v) }; rightsJson()
        }
        Bridge.command("link.revoke", "revokes every right of a device here (Settings: Revoke all rights)", arg("id", "string", "device id or name"), arg("forget", "bool", "forget it instead")) { r ->
            BridgeMain.destructiveAllowed()
            val id = idOf(r); Ui.main { if (r.bool("forget") == true) Link.forgetDevice(id) else Link.revoke(id) }; rightsJson()
        }
        Bridge.command("link.forget", "forgets a device (Settings: Forget): its rights and key go, heard again it is a new device to approve", arg("id", "string", "device id or name")) { r ->
            BridgeMain.destructiveAllowed()
            val id = idOf(r); Ui.main { Link.forgetDevice(id) }; rightsJson()
        }
        Bridge.command("link.rename", "the name a device goes by here (Settings: Rename; '' = its own)", arg("id", "string", "device id or name"), arg("name", "string", "")) { r ->
            BridgeMain.destructiveAllowed()
            val id = idOf(r); Ui.main { Link.rename(id, r.str("name").orEmpty()) }; rightsJson()
        }
        Bridge.command("link.answer", "answers a request waiting here (state link: rights.pending[].req): refuse | refuse_always | once | always",
            arg("req", "string", "the request (device/right), or the device id when it has one request"), arg("answer", "string", "refuse, refuse_always, once, always")) { r ->
            BridgeMain.destructiveAllowed()
            val a = when (r.need("answer").lowercase()) { "refuse" -> Answer.REFUSE; "refuse_always", "never" -> Answer.REFUSE_ALWAYS; "once" -> Answer.ONCE; "always" -> Answer.ALWAYS
                else -> throw Bridge.Fail("bad_args", "refuse, refuse_always, once, always") }
            val req = r.need("req").let { q -> if ('/' in q) q else Link.rights.pending().singleOrNull { it.id == q }?.key ?: throw Bridge.Fail("not_found", "no single request of $q") }
            val ok = Ui.main { Link.answerRight(req, a) }
            if (!ok) throw Bridge.Fail("not_found", "no request $req waiting (expired?)")
            rightsJson()
        }
        Bridge.command("link.ask", "asks a device for a right on it (the requester side: its user answers there), and waits for the answer (30 s)",
            arg("id", "string", "device id or name"), arg("right", "string", "rm tk rl pt ad (or remote, take, relay, party, admin)")) { r ->
            val peer = peerOf(r)
            val right = Right.of(r.need("right")) ?: Right.entries.firstOrNull { it.name.equals(r.need("right"), true) } ?: throw Bridge.Fail("bad_args", "rm tk rl pt ad")
            val before = Link.mayDo(peer, right)
            val l = java.util.concurrent.CountDownLatch(1); var got: Boolean? = null
            App.main.post { Link.requestRight(peer, right) { ok -> got = ok; l.countDown() } }
            l.await(LinkRights.ASK_WAIT_MS + 2_000, java.util.concurrent.TimeUnit.MILLISECONDS)
            linkedMapOf("device" to peer.name, "right" to right.code, "before" to before.name.lowercase(), "granted" to got, "now" to Link.mayDo(peer, right).name.lowercase())
        }
        Bridge.command("link.priority", "the group's priority list (first = highest): order [ids or names]; refused for devices whose place moves without the Admin right on them",
            arg("order", "list", "device ids or names, this device included ('me')")) { r ->
            BridgeMain.destructiveAllowed()
            val ids = r.list("order").orEmpty().map { x -> if (x == "me" || x == Link.deviceId || x.equals(Link.deviceName, true)) Link.deviceId else
                Link.peers[x]?.id ?: Link.peers.values.firstOrNull { it.name.equals(x, true) }?.id ?: Link.rights.entry(x)?.id ?: throw Bridge.Fail("not_found", "no device $x") }
            val lacking = Ui.main { Link.setPriority(ids) }
            linkedMapOf("lacking" to lacking.ifEmpty { null }, "prio" to Link.prio?.let { linkedMapOf("v" to it.v, "by" to it.by, "order" to it.order) })
        }
        Bridge.command("link.invite", "invites a device of the group to this device's watch party (needs the Party right there)", arg("id", "string", "device id or name")) { r ->
            val peer = peerOf(r); val code = Party.code ?: throw Bridge.Fail("bad_state", "no party here: party {start:true} first")
            Ui.main { Link.inviteToParty(peer, code) }; linkedMapOf("invited" to peer.name, "mayDo" to Link.mayDo(peer, Right.PARTY).name.lowercase())
        }
        Bridge.command("link.remote", "presses a key on a TV of the group as the phone remote does (Link.remoteKey; refused there without the Remote right)",
            arg("id", "string", "device id or name"), arg("key", "string", "up down left right ok back menu play chup chdown volup..."), arg("text", "string", "text to type instead")) { r ->
            val peer = peerOf(r)
            Ui.main { r.str("text")?.let { Link.remoteText(peer, it) } ?: Link.remoteKey(peer, r.need("key")) }
            linkedMapOf("sent" to peer.name, "mayDo" to Link.mayDo(peer, Right.REMOTE).name.lowercase())
        }
        Bridge.command("link.take", "asks a device to let its stream of an account go (Link.takeOver: allowed by the Take over right or by priority) and waits",
            arg("id", "string", "device id or name"), arg("pl", "string", "playlist id or name (default: current)")) { r ->
            val peer = peerOf(r)
            val pl = Manage.pl(Bridge.Req("link.take", mapOf("id" to r.str("pl")), true))
            val l = java.util.concurrent.CountDownLatch(1); var got: Boolean? = null
            App.main.post { Link.takeOver(peer, Link.acct(pl)) { ok -> got = ok; l.countDown() } }
            l.await(10_000, java.util.concurrent.TimeUnit.MILLISECONDS)
            linkedMapOf("device" to peer.name, "took" to got, "mayDo" to Link.mayDo(peer, Right.TAKE).name.lowercase(), "above" to com.thoxy.teluma.feature.link.Prio.above(Link.myRank(), Link.rankOf(peer.id)))
        }
        Bridge.command("link.cross", "simulates two claims (or two streams) of one account that crossed, this device's and another's, with the ranks of the priority list held here: who keeps its place (Slots.keeps; nothing is sent)",
            arg("id", "string", "device id or name"), arg("streams", "bool", "two streams that opened (default: two claims)"), arg("myTs", "long", "this one's stamp (default 200: the later one)"), arg("theirTs", "long", "default 100")) { r ->
            val peer = peerOf(r); val pending = r.bool("streams") != true
            val mine = com.thoxy.teluma.feature.link.Slots.Hold("sim", "a", "sim", id = "player", ts = r.long("myTs") ?: 200, pending = pending, rank = Link.myRank())
            val theirs = com.thoxy.teluma.feature.link.Slots.Hold("sim", "b", "sim", id = "player", ts = r.long("theirTs") ?: 100, pending = pending, rank = Link.rankOf(peer.id))
            val me = Link.deviceId
            linkedMapOf("myRank" to Link.myRank(), "theirRank" to Link.rankOf(peer.id),
                "iKeep" to com.thoxy.teluma.feature.link.Slots.keeps(1, me, mine, listOf(mine), mapOf(peer.id to listOf(theirs))),
                "theyKeep" to com.thoxy.teluma.feature.link.Slots.keeps(1, peer.id, theirs, listOf(theirs), mapOf(me to listOf(mine))))
        }
        Bridge.command("party", "watch party: start (host), join a code, leave", arg("start", "bool", ""), arg("join", "string", "code"), arg("leave", "bool", "")) { r ->
            Ui.main { when { r.bool("start") == true -> Party.start(); r.has("join") -> Party.join(Link.parse(r.need("join")) ?: throw Bridge.Fail("bad_args", "not a code")); r.bool("leave") == true -> Party.leave() } }
            linkedMapOf("active" to Party.active, "host" to Party.host, "code" to if (r.reveal) Party.code else Mask.hide(Party.code))
        }
    }
}
