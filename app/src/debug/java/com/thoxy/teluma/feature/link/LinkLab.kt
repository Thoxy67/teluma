package com.thoxy.teluma.feature.link

import android.os.Process
import android.os.SystemClock
import com.thoxy.teluma.App
import com.thoxy.teluma.data.Connections
import com.thoxy.teluma.data.Playlist

/**
 * Debug builds only: the device link driven from adb, for the measurements of docs/iroh.md ("link ..." commands of
 * the iroh bench, IrohLabActivity). Claims use a test account that exists nowhere (`lab.invalid`, limit 1 set by hand):
 * nothing is ever opened, only the group's places are asked for.
 *
 *     link join <code> | link ways nostr=on|off iroh=on|off | link name <name> | link state
 *     link claim | link release | link take | link remote | link keys [n] [interval ms]
 *
 * Lines "M ..." carry `proc_ms`, the time since the process started (the launch).
 */
internal object LinkLab {
    private val pl = Playlist(-4242, "lab", Playlist.TYPE_XTREAM, "http://lab.invalid", "lab", "lab", "", "", 0, 0, "")
    private lateinit var log: (String) -> Unit
    private fun proc() = SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime()
    private var watching = false
    private var claimAt = 0L
    private val keysAt = HashMap<String, Long>()
    private val rtts = ArrayList<Long>()

    fun run(args: List<String>, log: (String) -> Unit) {
        this.log = log
        watch()
        val a = args.drop(1)
        when (args.firstOrNull()) {
            "join" -> { LinkLan.start(); Link.join(Link.parse(a.joinToString("")) ?: return log("bad code")); log("joined") }
            "ways" -> { Link.setWays("nostr=off" !in a, "iroh=off" !in a); log("ways nostr=${Link.nostrOn} iroh=${Link.irohOn}") }
            "name" -> Link.deviceName = a.joinToString(" ")
            "state" -> state()
            "claim" -> claim()
            "release" -> { Link.release(Link.PLAYER); log("released") }
            "take" -> take()
            "remote" -> serveRemote()
            "keys" -> keys(a.getOrNull(0)?.toIntOrNull() ?: 20, a.getOrNull(1)?.toLongOrNull() ?: 300)
            else -> log("link: join, ways, name, state, claim, release, take, remote, keys")
        }
    }

    private fun state() {
        val i = Link.iroh
        log("M state proc_ms=${proc()} id=${Link.deviceId} name=${Link.deviceName} nostr=${Link.nostrOn} relays=${Link.relays}/${Link.relaysTotal} " +
            "iroh=${i?.id?.take(8)} iroh_up=${i?.up} links=${i?.links} room=${i?.inRoom} why=${Link.whyUnreachable()}")
        for (p in Link.peers.values) log("M peer ${p.name} id=${p.id} online=${p.online} lan=${p.onLan} iroh=${p.addrs["iroh"]?.take(8)} " +
            "linked=${i?.reaches(p)} direct=${i?.direct(p)} proven=${proven(p)} hearsUs=${p.hearsUsAt != 0L} holds=${p.holds.map { "${it.id}:${it.pending}" }}")
    }

    private fun proven(p: Link.Peer): Boolean? = runCatching {
        val f = Link::class.java.getDeclaredField("inbox").apply { isAccessible = true }
        val s = Link.Peer::class.java.getDeclaredField("stS").apply { isAccessible = true }
        (f.get(Link) as LinkInbox).proven(p.id, s.get(p) as String?)
    }.getOrNull()

    /** logs the iroh links and the paths as they change, against the launch */
    private fun watch() {
        if (watching) return
        watching = true
        var last = ""
        val r = object : Runnable {
            override fun run() {
                val i = Link.iroh
                val now = Link.peers.values.joinToString(" ") { p -> "${p.name}:${if (i?.reaches(p) == true) (if (i.direct(p) == true) "direct" else "relay") else "-"}:${if (p.onLan) "lan" else ""}" } +
                    " relays=${Link.relays} irohRelay=${i?.up}"
                if (now != last) { last = now; log("M links proc_ms=${proc()} $now") }
                App.main.postDelayed(this, 50)
            }
        }
        App.main.post(r)
    }

    private fun claim() {
        Connections.setHand(pl.id, 1)
        claimAt = SystemClock.elapsedRealtime()
        log("M claim proc_ms=${proc()}")
        Link.acquire(Link.PLAYER, pl, "lab-ch", "Lab channel", false, lost = { by -> log("M lost by=$by proc_ms=${proc()}") }) { g ->
            log("M grant $g proc_ms=${proc()} claim_ms=${SystemClock.elapsedRealtime() - claimAt}")
        }
    }

    private fun take() {
        val acct = Link.acct(pl)
        val peer = Link.holders(acct).firstOrNull() ?: return log("nobody holds the lab account")
        val t0 = SystemClock.elapsedRealtime()
        log("M take ${peer.name} proc_ms=${proc()}")
        Link.takeOver(peer, acct) { ok -> log("M took ok=$ok ms=${SystemClock.elapsedRealtime() - t0}") }
    }

    /** this device answers the lab's key presses with a text (the round trip of a remote's key) */
    private fun serveRemote() {
        Link.isTv = true; Link.publish()
        Link.onRemoteKey = { k, _ ->
            log("M key $k proc_ms=${proc()}")
            if (k.startsWith("lab")) Link.peers.values.firstOrNull { it.online && !it.tv }?.let { Link.remoteText(it, k) }
        }
        Link.onRemoteText = { s -> keysAt.remove(s)?.let { t -> val rtt = SystemClock.elapsedRealtime() - t; rtts += rtt; log("M keyrtt $s ms=$rtt") } }
        log("remote served")
    }

    private fun keys(n: Int, every: Long) {
        val tv = Link.peers.values.firstOrNull { it.online && it.tv } ?: return log("no TV online")
        Link.onRemoteText = { s -> keysAt.remove(s)?.let { t -> val rtt = SystemClock.elapsedRealtime() - t; rtts += rtt; log("M keyrtt $s ms=$rtt") } }
        rtts.clear()
        for (i in 0 until n) App.main.postDelayed({
            val k = "lab$i"; keysAt[k] = SystemClock.elapsedRealtime(); log("M keysent $k"); Link.remoteKey(tv, k)
        }, i * every)
        App.main.postDelayed({
            val s = rtts.sorted()
            log("M keys sent=$n answered=${s.size} rtt_med=${s.getOrNull(s.size / 2)} rtt_p90=${s.getOrNull(s.size * 9 / 10)} min=${s.firstOrNull()} via=${Link.iroh?.direct(tv)?.let { if (it) "iroh-direct" else "iroh-relay" } ?: "other"} lan=${tv.onLan}")
        }, n * every + 3_000)
    }
}
