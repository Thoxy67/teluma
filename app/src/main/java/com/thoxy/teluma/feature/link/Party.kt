package com.thoxy.teluma.feature.link

import com.thoxy.teluma.App
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Json
import com.thoxy.teluma.data.NameClean
import com.thoxy.teluma.data.Program
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.data.Vod
import com.thoxy.teluma.player.Playing
import com.thoxy.teluma.player.VodRef
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A watch party (Teluma addition): friends, at home or away, watching the same thing in step. One of them hosts: what
 * the host plays, the others play too, each from their own playlists (a channel found by its guide id or its name, a
 * film by its name and year, an episode by its series, season and number), or, for a device of the host's own group
 * on the same network, through the host's relay (one stream for both). Play, pause and seeks follow the host; a
 * guest's own presses go to the host, who applies them for everyone.
 *
 * Its messages go through Nostr relays like the linked devices', in a room of their own: the party's code (given to
 * the friends) derives its key. Wire: `{v:1, t, from, s, n, ...}`:
 * - `hello {name, host}`: every 15 s; a device unheard for a minute has left. `bye {}`.
 * - `item {seq, k, title, ...}` (host): what plays: `k` live / cu (catch-up) / mv (film) / ep (episode), with `nm`
 *   (channel or film name), `tvg`, `ps` / `pe` (programme), `y` (year), `ser` / `se` / `e` (episode), and `ld` / `a`
 *   / `c` (the host's linked device, account and channel: the relay).
 * - `state {seq, playing, pos, at}` (host): `pos` in ms (in the programme for a catch-up) read at `at` (host clock);
 *   on each change and every 5 s.
 * - `ctl {op: play | pause | seek, pos?}` (guest to host).
 * - `ping {to, t1}` (guest) → `pong {to, t1, t2}` (host): the guest measures how far the host's clock is from its own
 *   (the sample with the shortest round trip, off by half of it at most), so that `at` means something on the guest.
 *   An older host does not answer: the guest then takes the smallest delay a state ever came with ([Clock]).
 */
object Party {
    /** a guest further than this from the host is brought back to it (the host's clock measured, [Clock]) */
    const val SYNC_MS = 2_500L

    /**
     * The host's clock as a guest knows it: [offset] is the host's clock minus this device's, from the ping with the
     * shortest round trip; without any answer, the largest `at - received` a state came with (a state arrives after it
     * was written: that is at most the offset, and comes close to it).
     */
    internal class Clock {
        private var best = Long.MAX_VALUE
        var offset: Long? = null; private set
        private var low: Long? = null
        fun pong(t1: Long, t2: Long, t3: Long) {
            val rtt = t3 - t1
            if (rtt < 0 || rtt > best) return
            best = rtt; offset = t2 - (t1 + t3) / 2
        }
        fun state(at: Long, received: Long) { val d = at - received; if (low == null || d > low!!) low = d }
        /** host clock minus ours (0 when nothing is known yet) */
        val value get() = offset ?: low ?: 0L
    }

    /** Where the host is at [now] (this device's clock), by a state: [pos] read at [at] (host clock), still [playing] or not. */
    internal fun target(pos: Long, at: Long, playing: Boolean, now: Long, offset: Long): Long =
        if (playing) pos + (now + offset - at).coerceAtLeast(0) else pos

    class Member(val id: String) {
        @Volatile var name = ""
        @Volatile var host = false
        @Volatile var seen = 0L
    }

    /** What the party needs of the player (set by the interface). Times in ms; a catch-up's position is in its programme. */
    interface Player {
        val current: Playing?
        val position: Long
        val isPlaying: Boolean
        val buffering: Boolean
        fun pause()
        fun resume()
        fun seek(ms: Long)
        fun play(p: Playing)
        fun playCatchup(c: Channel, prog: Program, atMs: Long)
        /** a short notice ("X joined", "not in your playlists") */
        fun notify(text: String)
    }

    @Volatile var player: Player? = null
    val members = ConcurrentHashMap<String, Member>()
    val listeners = CopyOnWriteArrayList<() -> Unit>()
    /** what the interface says for the party's news: (kind, name or title) */
    @Volatile var onEvent: ((Event, String) -> Unit)? = null
    enum class Event { JOINED, LEFT, NOT_FOUND, ENDED }

    @Volatile var code: String? = null; private set
    @Volatile var host = false; private set
    val active get() = code != null
    /** relays connected */
    val relays get() = nostr?.connected ?: 0

    private val myId = LinkCrypto.hex(LinkCrypto.randomBytes(8))
    private val session = LinkCrypto.hex(LinkCrypto.randomBytes(4))
    private var counter = 0L
    private var nostr: Nostr? = null
    private var key: ByteArray? = null
    private var clock = Clock()
    private var lastPing = 0L
    private val seen = object : LinkedHashMap<String, Boolean>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?) = size > 512
    }

    // ---- joining and leaving

    /** Hosts a new party on what plays now; the code to give is [code]. */
    fun start() { open(Link.newCode(), true) }

    fun join(code: String) { open(code, false) }

    private fun open(c: String, asHost: Boolean) {
        if (active) leave()
        code = c; host = asHost
        sentItem = null; remoteItem = null; remoteState = null; itemFrom = null; mine = null; seq = 0; lastHello = 0; clock = Clock(); lastPing = 0
        linkThread("party-keys", failed = { App.main.post { if (code == c) leave() } }) {
            val seed = LinkCrypto.scrypt(c.toByteArray(Charsets.UTF_8), "teluma-party-v1".toByteArray(Charsets.UTF_8), 1 shl 14, 8, 1, 32)
            val key = LinkCrypto.labelled("party-key", seed)
            val tag = LinkCrypto.hex(LinkCrypto.labelled("party-tag", seed))
            var secret: ByteArray
            do { secret = LinkCrypto.randomBytes(32) } while (!Schnorr.validSecret(secret))
            App.main.post {
                if (code != c) return@post
                this.key = key
                // what was said before this device came is asked for too (two minutes): it is told from what is current
                // by the items' counts and the host's own states, not by the date
                nostr = Nostr(Nostr.list(Link.relayList), tag, key, secret, { text, _, _ -> App.main.post { receive(text) } }, history = 120).also { it.start() }
                // the host's party watches what already plays
                if (host) player?.current?.let { started(it) }
                App.main.removeCallbacks(tick); App.main.postDelayed(tick, 1000)
                changed()
            }
        }.start()
        changed()
    }

    fun leave() {
        if (!active) return
        send(mapOf("t" to "bye"))
        val n = nostr
        // the goodbye a moment to leave before the sockets close
        App.main.postDelayed({ n?.close() }, 1500)
        nostr = null; code = null; host = false
        members.clear()
        App.main.removeCallbacks(tick)
        changed()
    }

    fun display(): String? = code?.let { Link.display(it) }

    private fun changed() { App.main.post { listeners.forEach { it() } } }

    // ---- messages

    private fun send(body: Map<String, Any?>) {
        val m = LinkedHashMap<String, Any?>()
        m["v"] = 1L; m["from"] = myId; m["s"] = session; m["n"] = ++counter
        m.putAll(body)
        val k = key ?: return
        nostr?.send(LinkCrypto.seal(k, Json.write(m).toString()))
    }

    private fun receive(text: String) {
        if (!active) return
        val m = runCatching { Json.parse(text) }.getOrNull() as? Map<*, *> ?: return
        val from = m["from"] as? String ?: return
        if (from == myId) return
        if (seen.put("$from/${m["s"]}/${m["n"]}", true) != null) return
        val known = members[from]
        val mb = members.getOrPut(from) { Member(from) }
        mb.seen = System.currentTimeMillis()
        when (m["t"]) {
            "hello" -> {
                val fresh = mb.name.isEmpty()
                mb.name = (m["name"] as? String)?.take(40).orEmpty()
                mb.host = m["host"] == true
                if (fresh) {
                    onEvent?.invoke(Event.JOINED, mb.name)
                    // a newcomer: our hello at once, and what plays (it may have missed it)
                    hello()
                    if (host) { sentItem?.let { send(it) }; sendState(force = true) }
                }
            }
            "bye" -> { members.remove(from); onEvent?.invoke(Event.LEFT, mb.name); if (mb.host && !host) end() }
            // only the member that hosts says what plays (one that said hello as host)
            "item" -> if (!host && mb.host) onItem(m, from)
            // only the state of the host whose item plays: a state left by another (an earlier host) means nothing here
            "state" -> if (!host && from == itemFrom) onState(m)
            "ctl" -> if (host) onCtl(m)
            "ping" -> if (host && m["to"] == myId) send(mapOf("t" to "pong", "to" to from, "t1" to m["t1"], "t2" to System.currentTimeMillis()))
            "pong" -> if (!host && m["to"] == myId && from == itemFrom) {
                val t1 = (m["t1"] as? Number)?.toLong(); val t2 = (m["t2"] as? Number)?.toLong()
                if (t1 != null && t2 != null) clock.pong(t1, t2, System.currentTimeMillis())
            }
        }
        if (known == null && m["t"] != "hello") hello()
        changed()
    }

    private fun end() {
        onEvent?.invoke(Event.ENDED, "")
        code?.let { leave() }
    }

    private var lastHello = 0L
    private fun hello() { lastHello = System.currentTimeMillis(); send(mapOf("t" to "hello", "name" to Link.deviceName, "host" to host)) }

    // ---- the clock: every second

    private val tick = object : Runnable {
        override fun run() {
            if (!active) return
            val now = System.currentTimeMillis()
            if (now - lastHello > 15_000) hello()
            members.values.removeAll { (now - it.seen > 60_000).also { gone -> if (gone && it.name.isNotEmpty()) onEvent?.invoke(Event.LEFT, it.name) } }
            if (host) hostTick() else { if (now - lastPing > 30_000) ping(); guestTick() }
            App.main.postDelayed(this, 1000)
        }
    }

    // ---- host

    private var seq = 0
    private var sentItem: Map<String, Any?>? = null
    private var sentPlaying: Boolean? = null
    private var sentPos = 0L
    private var sentAt = 0L

    /** The player started [p] (main thread): the party watches it, if this device hosts. */
    fun started(p: Playing) {
        if (!active || !host) return
        val item = itemOf(p) ?: return
        seq++
        sentItem = item + ("seq" to seq.toLong())
        send(sentItem!!)
        sentPlaying = null
    }

    private fun hostTick() {
        val pl = player ?: return
        val cur = pl.current
        if (cur == null) return
        val playing = pl.isPlaying || pl.buffering
        val pos = pl.position
        val now = System.currentTimeMillis()
        val predicted = sentPos + (if (sentPlaying == true) now - sentAt else 0)
        val jump = kotlin.math.abs(pos - predicted) > 2_000 && cur.kind != Playing.LIVE
        if (sentPlaying != playing || jump) { seq++; sendState(force = true) }
        else if (now - sentAt > 5_000) sendState(force = true)
    }

    private fun sendState(force: Boolean) {
        val pl = player ?: return
        if (pl.current == null || !force) return
        val playing = pl.isPlaying || pl.buffering
        sentPlaying = playing; sentPos = pl.position; sentAt = System.currentTimeMillis()
        send(mapOf("t" to "state", "seq" to seq.toLong(), "playing" to playing, "pos" to sentPos, "at" to sentAt))
    }

    private fun onCtl(m: Map<*, *>) {
        val pl = player ?: return
        when (m["op"]) {
            "pause" -> pl.pause()
            "play" -> pl.resume()
            "seek" -> (m["pos"] as? Number)?.toLong()?.let { pl.seek(it) }
        }
    }

    /** What names [p] for the others: its kind and what finds it in another playlist. */
    internal fun itemOf(p: Playing): Map<String, Any?>? {
        val m = LinkedHashMap<String, Any?>()
        m["t"] = "item"
        m["title"] = p.channel?.name ?: p.title
        val c = p.channel
        when {
            p.kind == Playing.LIVE && c != null -> {
                m["k"] = "live"; m["nm"] = c.name; m["tvg"] = c.epg
                if (Link.enabled) Repo.playlistOf(c)?.let { pl -> m["ld"] = Link.deviceId; m["a"] = Link.acct(pl); m["c"] = c.key }
            }
            p.kind == Playing.CATCHUP && c != null && p.program != null -> {
                m["k"] = "cu"; m["nm"] = c.name; m["tvg"] = c.epg; m["ps"] = p.program.start; m["pe"] = p.program.stop; m["title"] = p.program.title
            }
            p.kind == Playing.VOD && p.vod != null && p.vod.season > 0 -> {
                m["k"] = "ep"; m["ser"] = p.vod.name; m["se"] = p.vod.season.toLong(); m["e"] = p.vod.episode.toLong(); m["y"] = p.vod.year
                m["title"] = p.vod.name + " S${p.vod.season} E${p.vod.episode}"
            }
            p.kind == Playing.VOD && p.vod != null -> { m["k"] = "mv"; m["nm"] = Vod.shortName(p.vod.name, p.vod.year); m["y"] = p.vod.year; m["title"] = Vod.shortName(p.vod.name, p.vod.year) }
            else -> return null
        }
        // a film or an episode: what the relay of this device knows it by (as the player tells the group)
        // (not for Jellyfin: no relay there)
        if (p.kind == Playing.VOD && Link.enabled && !com.thoxy.teluma.data.Jellyfin.isUrl(p.url))
            Repo.playlistForStream(p.url)?.let { pl -> m["ld"] = Link.deviceId; m["a"] = Link.acct(pl); m["c"] = p.resumeKey ?: ("u:" + p.url.hashCode()) }
        return m
    }

    // ---- guest

    @Volatile private var remoteItem: Map<*, *>? = null
    private var remoteState: Map<*, *>? = null
    /** what the guest plays for the party (its own copy of the host's item) */
    private var mine: Playing? = null
    /** changes made by the party itself, not the user, until then */
    private var appliedUntil = 0L
    private var prevPlaying: Boolean? = null
    private var prevPos = 0L
    private var prevAt = 0L

    /** the host that sent the item playing */
    private var itemFrom: String? = null
    /** the count of the host's item playing: a state counted before it belongs to what played before */
    private var itemSeq = 0

    /** this device is a guest of a party hosted by the linked device [device] (whose item it plays through its relay) */
    fun followsHost(device: String): Boolean = active && !host && remoteItem?.get("ld") == device

    private fun onItem(m: Map<*, *>, from: String) {
        val s = (m["seq"] as? Number)?.toInt() ?: 0
        val old = remoteItem
        // the same item again (sent to a newcomer, or through each relay): nothing changes, what is under way goes on
        if (old != null && from == itemFrom && sameItem(old, m)) return
        // an item of this host older than the one followed (a relay hands kept events again): not news
        if (from == itemFrom && s < itemSeq) return
        if (from != itemFrom) { clock = Clock(); lastPing = 0 }
        remoteItem = m; itemFrom = from; itemSeq = s
        ping()
        // the state that goes with it comes from its host, after it
        remoteState = null
        findAndPlay(m)
        if (s > seq) seq = s
    }

    private fun sameItem(a: Map<*, *>, b: Map<*, *>) = listOf("k", "nm", "tvg", "ps", "ser", "se", "e", "y").all { a[it] == b[it] }

    private fun onState(m: Map<*, *>) {
        // the relays do not keep the order: a state of the item that played before, or older than the one followed, says nothing
        if (((m["seq"] as? Number)?.toInt() ?: 0) < itemSeq) return
        val at = (m["at"] as? Number)?.toLong() ?: 0
        if (at < ((remoteState?.get("at") as? Number)?.toLong() ?: 0)) return
        clock.state(at, System.currentTimeMillis())
        remoteState = m
    }

    /** where the host is now, by its last state */
    private fun target(st: Map<*, *>): Long =
        target((st["pos"] as? Number)?.toLong() ?: 0, (st["at"] as? Number)?.toLong() ?: 0, st["playing"] == true, System.currentTimeMillis(), clock.value)

    /** a guest measures the host's clock (every 30 s) */
    private fun ping() {
        val h = itemFrom ?: return
        lastPing = System.currentTimeMillis()
        send(mapOf("t" to "ping", "to" to h, "t1" to lastPing))
    }

    private fun guestTick() {
        val pl = player ?: return
        val cur = pl.current
        val st = remoteState
        val now = System.currentTimeMillis()
        if (cur == null || cur !== mine || st == null) { prevPlaying = null; return }
        val playing = pl.isPlaying || pl.buffering
        val pos = pl.position
        val live = cur.kind == Playing.LIVE
        val ours = now < appliedUntil
        // the user's own presses on this device: they go to the host
        val prev = prevPlaying
        if (!ours && prev != null) {
            if (prev != playing && !pl.buffering) { send(mapOf("t" to "ctl", "op" to if (playing) "play" else "pause")); remember(playing, pos, now); return }
            val expected = prevPos + (if (prev) now - prevAt else 0)
            if (!live && !pl.buffering && kotlin.math.abs(pos - expected) > 4_000) { send(mapOf("t" to "ctl", "op" to "seek", "pos" to pos)); remember(playing, pos, now); return }
        }
        // the host's: followed
        val want = st["playing"] == true
        if (!ours) {
            if (want && !pl.isPlaying && !pl.buffering) { pl.resume(); appliedUntil = now + 3_000 }
            else if (!want && pl.isPlaying) { pl.pause(); appliedUntil = now + 3_000 }
            else if (!live && !pl.buffering && kotlin.math.abs(pos - target(st)) > SYNC_MS) { pl.seek(target(st)); appliedUntil = now + 4_000 }
        }
        remember(pl.isPlaying || pl.buffering, pl.position, now)
    }

    private fun remember(playing: Boolean, pos: Long, at: Long) { prevPlaying = playing; prevPos = pos; prevAt = at }

    /** The host's item in this device's playlists (or through the host's relay), played. */
    private fun findAndPlay(m: Map<*, *>) {
        val pl = player ?: return
        val title = (m["title"] as? String).orEmpty()
        App.io.execute {
            val found = runCatching { find(m) }.getOrNull()
            App.main.post {
                if (remoteItem !== m) return@post
                val k = m["k"]
                // a device of the host's own group on its network: the host's stream itself
                val ld = m["ld"] as? String; val a = m["a"] as? String; val c = m["c"] as? String
                val peer = ld?.let { Link.peers[it] }?.takeIf { it.onLan }
                if (k == "live" && peer != null && a != null && c != null) {
                    Link.askRelay(peer, a, c) { url ->
                        if (remoteItem !== m) return@askRelay
                        // the channel as this device's own list has it (the same playlist: the same key), for its guide
                        val ch = Repo.channel(c) ?: found?.channel
                        if (url != null) play(Playing(Playing.LIVE, ch?.name ?: title, url, channel = ch, via = peer.name))
                        else if (found != null) play(found) else onEvent?.invoke(Event.NOT_FOUND, title)
                    }
                    return@post
                }
                if (found == null) { onEvent?.invoke(Event.NOT_FOUND, title); return@post }
                if (k == "cu" && found.channel != null && found.program != null) {
                    mine = null
                    pl.playCatchup(found.channel, found.program, remoteState?.let { target(it) } ?: 0)
                    // the catch-up is a new Playing made by the player: taken as ours when it starts ([startedAsGuest])
                    expectCatchup = found.channel.key to found.program.start
                    return@post
                }
                // a film or an episode starts where the host is: its state comes right after the item, a moment for it
                val go = { if (remoteItem === m) { if (found.kind == Playing.VOD) found.startMs = remoteState?.let { target(it) } ?: 0; play(found) } }
                if (found.kind == Playing.VOD && remoteState == null) App.main.postDelayed(go, 1_500) else go()
            }
        }
    }

    private var expectCatchup: Pair<String, Long>? = null

    private fun play(p: Playing) {
        mine = p; appliedUntil = System.currentTimeMillis() + 5_000; prevPlaying = null
        player?.play(p)
    }

    /** The player started [p] on a guest: the catch-up the party asked for becomes what it follows. */
    fun startedAsGuest(p: Playing) {
        val e = expectCatchup ?: return
        if (p.kind == Playing.CATCHUP && p.channel?.key == e.first && p.program?.start == e.second) {
            mine = p; expectCatchup = null; appliedUntil = System.currentTimeMillis() + 5_000; prevPlaying = null
        }
    }

    /** Looks the item up in the playlists on (network, database): a ready Playing, or null. */
    internal fun find(m: Map<*, *>): Playing? {
        val k = m["k"] as? String ?: return null
        val title = (m["title"] as? String).orEmpty()
        when (k) {
            "live", "cu" -> {
                val c = findChannel(m["tvg"] as? String, m["nm"] as? String) ?: return null
                if (k == "live") return Playing(Playing.LIVE, c.name, Repo.liveUrl(c), channel = c)
                val ps = (m["ps"] as? Number)?.toLong() ?: return null
                val pe = (m["pe"] as? Number)?.toLong() ?: return null
                return Playing(Playing.CATCHUP, title, "", channel = c, program = Program(ps, pe, title))
            }
            "mv" -> {
                val name = m["nm"] as? String ?: return null
                val year = (m["y"] as? String)?.take(4)
                val key = NameClean.matchKey(name)
                for (pl in Repo.active.values) {
                    val v = App.db.searchVod(pl.id, name, 40).firstOrNull { it.kind == Vod.MOVIE && it.url != null &&
                        NameClean.matchKey(Vod.shortName(it.name, it.year)) == key && (year == null || it.year == null || it.year.take(4) == year) } ?: continue
                    return Playing(Playing.VOD, v.name, v.url!!, resumeKey = v.key, img = v.img, subtitle = v.year, vod = VodRef(null, v.name, v.year), pl = pl.id)
                }
                return null
            }
            "ep" -> {
                val ser = m["ser"] as? String ?: return null
                val se = (m["se"] as? Number)?.toInt() ?: return null
                val ep = (m["e"] as? Number)?.toInt() ?: return null
                val key = NameClean.matchKey(Vod.shortName(ser, m["y"] as? String))
                for (pl in Repo.active.values) {
                    val hits = App.db.searchVod(pl.id, Vod.shortName(ser, m["y"] as? String), 40)
                    // an M3U series: its episodes are rows of the playlist
                    hits.firstOrNull { it.kind == Vod.EPISODE && it.series != null && NameClean.matchKey(Vod.shortName(it.series, it.year)) == key }?.let { v ->
                        App.db.m3uEpisodes(pl.id, v.series!!).firstOrNull { it.season == se && it.episode == ep && it.url != null }?.let { e ->
                            return Playing(Playing.VOD, e.name, e.url!!, resumeKey = "e:${e.url}", img = e.img, vod = VodRef(null, v.series, v.year, se, ep), pl = pl.id)
                        }
                    }
                    val s = hits.firstOrNull { it.kind == Vod.SERIES && NameClean.matchKey(Vod.shortName(it.name, it.year)) == key } ?: continue
                    val e = Repo.seriesInfo(s)?.seasons?.get(se)?.firstOrNull { it.num == ep } ?: continue
                    return Playing(Playing.VOD, e.title, e.url, resumeKey = e.key, img = e.img ?: s.img, vod = VodRef(s.sid, s.name, s.year, se, ep), pl = pl.id)
                }
                return null
            }
        }
        return null
    }

    private fun findChannel(tvg: String?, name: String?): Channel? {
        val all = Repo.channels
        if (!tvg.isNullOrBlank()) all.firstOrNull { it.epg == tvg }?.let { return it }
        val key = name?.let { NameClean.matchKey(it) }?.takeIf { it.isNotEmpty() } ?: return null
        return all.firstOrNull { NameClean.matchKey(it.name) == key } ?: all.firstOrNull { it.tvgName?.let { n -> NameClean.matchKey(n) } == key }
    }
}
