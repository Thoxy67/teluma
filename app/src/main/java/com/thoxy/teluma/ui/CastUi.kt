package com.thoxy.teluma.ui

import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.feature.link.Link
import com.thoxy.teluma.feature.link.Party
import com.thoxy.teluma.player.Playing
import com.thoxy.teluma.util.T
import android.view.View

// Casting and watching through another device (feature/link, docs/link.md):
// - a phone or tablet sends what it plays (a channel, a catch-up, a film, an episode) to a device of the group, which
//   plays it from its own playlists, else through the phone's relay on the same network; the phone becomes its remote;
// - any device takes what another device of the same network plays, through that device's relay (one stream).

/** where [p] is (ms): in the programme for a catch-up, in the film for a VOD, 0 for a channel */
private fun MainActivity.positionOf(p: Playing): Long = when (p.kind) {
    Playing.CATCHUP -> p.base + (engine?.position ?: 0)
    Playing.VOD -> engine?.position ?: 0
    else -> 0
}

private fun MainActivity.toPlayer() { if (top !is PlayerScreen && top !is MobilePlayerScreen) push(player()) }

/** What a device casting to this one asks for, played here (wired by [linkStart]). */
internal fun MainActivity.castReceive(peer: Link.Peer, item: Map<*, *>, pos: Long, reply: (String) -> Unit) {
    // a device watching through this one's relay changes its channel: only if this device lets it (Settings)
    val zap = item["zap"] == true
    if (zap && !App.prefs.b("link_allow_zap", true)) { reply("none"); return }
    // the sender plays nothing (a remote, or a viewer of this relay): no stream of its own to wait for
    val wait = if (zap || item["remote"] == true) 0L else 1_500L
    App.io.execute {
        val found = runCatching { Party.find(item) }.getOrNull()
        App.main.post {
            when {
                found != null && found.kind == Playing.CATCHUP && found.channel != null && found.program != null -> {
                    reply("own")
                    App.main.postDelayed({ playCatchup(found.channel, found.program, null, pos); toPlayer() }, wait)
                }
                found != null -> {
                    if (found.kind == Playing.VOD) found.startMs = pos
                    // the sender stops on this answer and its stream is free: this device then takes its place like any other
                    reply("own")
                    App.main.postDelayed({ play(found); toPlayer() }, wait)
                }
                zap || item["remote"] == true -> reply("none")
                else -> {
                    // not in this device's playlists: the sender's own stream, through its relay, on the same network
                    val a = item["a"] as? String; val c = item["c"] as? String
                    if (item["ld"] != peer.id || !peer.onLan || a == null || c == null) { reply("none"); return@post }
                    Link.askRelayAt(peer, a, c) { url, at ->
                        if (url == null) { reply("none"); return@askRelayAt }
                        val vod = item["k"] == "mv" || item["k"] == "ep"
                        val title = (item["title"] as? String).orEmpty()
                        play(Playing(if (vod) Playing.VOD else Playing.LIVE, title, url, channel = if (vod) null else Repo.channel(c), via = peer.name,
                            startMs = if (vod) maxOf(at, pos) else 0, pl = if (vod) playlistOfAccount(a) else null, relayKey = if (vod) c else null))
                        toPlayer(); reply("relay")
                    }
                }
            }
        }
    }
}

/** Phones and tablets: what plays, sent to a device of the group (a TV first). */
fun MainActivity.castMenu() {
    val p = playing ?: run { toast(getString(R.string.cast_nothing)); return }
    if (Party.itemOf(p) == null) { toast(getString(R.string.cast_nothing)); return }
    val on = Link.peers.values.filter { it.online }.sortedWith(compareBy({ !it.tv }, { it.name.lowercase() }))
    if (!Link.enabled || on.isEmpty()) { toast(getString(R.string.link_none_online)); LinkSettings(this).open(); return }
    SidePanel(this, getString(R.string.cast_title), on.map { peer ->
        MenuItem(peer.name.ifBlank { "?" }, getString(if (peer.onLan) R.string.link_home else R.string.link_away), icon = if (peer.tv) R.drawable.ic_tv else R.drawable.ic_remote) { castMenuTo(peer) }
    }).show()
}

/** The devices of this network that play something, each a tap away from watching it here through its relay. */
fun MainActivity.watchFromDevice() {
    val playing = Link.peers.values.filter { it.onLan && it.online && it.holds.any { h -> Link.relayable(h) } }.sortedBy { it.name.lowercase() }
    if (playing.isEmpty()) { toast(getString(R.string.watch_device_none)); return }
    // one stream to watch: straight to it
    val all = playing.flatMap { peer -> peer.holds.filter { Link.relayable(it) }.map { peer to it } }
    if (all.size == 1) { watchThrough(all[0].first, all[0].second); return }
    val items = playing.flatMap { peer -> peer.holds.filter { Link.relayable(it) }.map { h ->
        MenuItem(h.title, peer.name, icon = if (h.vod) R.drawable.ic_movie else R.drawable.ic_live) { watchThrough(peer, h) }
    } }
    SidePanel(this, getString(R.string.watch_device), items).show()
}

/** [h], what [peer] plays, here through its relay (a film where it is in it), once its Relay right is given (asked there if need be). */
fun MainActivity.watchThrough(peer: Link.Peer, h: com.thoxy.teluma.feature.link.Slots.Hold) =
    needRight(peer, com.thoxy.teluma.feature.link.Right.RELAY) { watchAllowed(peer, h) }

private fun MainActivity.watchAllowed(peer: Link.Peer, h: com.thoxy.teluma.feature.link.Slots.Hold) {
    val ch = h.ch ?: return
    val wait = progress(getString(R.string.link_pl_waiting, peer.name))
    Link.askRelayAt(peer, h.acct, ch) { url, at ->
        wait.dismiss()
        if (url == null) { toast(getString(R.string.link_relay_failed, peer.name)); return@askRelayAt }
        val local = if (h.vod) null else Repo.channel(ch)
        play(Playing(if (h.vod) Playing.VOD else Playing.LIVE, local?.name ?: h.title, url, channel = local, via = peer.name, startMs = if (h.vod) at else 0,
            pl = if (h.vod) playlistOfAccount(h.acct) else null, relayKey = if (h.vod) ch else null))
        toPlayer()
    }
}

/** whether a device of this network plays something this one could watch through it */
val Link.anyToWatch get() = peers.values.any { it.onLan && it.online && it.holds.any { h -> relayable(h) } }

/** [castMenu] for one device chosen already (its actions in Settings > Linked devices). */
fun MainActivity.castMenuTo(peer: Link.Peer) {
    val p = playing ?: run { toast(getString(R.string.cast_nothing)); return }
    val item = Party.itemOf(p) ?: run { toast(getString(R.string.cast_nothing)); return }
    val wait = progress(getString(R.string.cast_sending, peer.name))
    Link.cast(peer, item, positionOf(p)) { how ->
        wait.dismiss()
        when (how) {
            "own" -> { stopPlayback(); if (peer.tv) push(RemoteScreen(this, peer.id)) }
            "relay" -> { engine?.pause(); if (peer.tv) push(RemoteScreen(this, peer.id)) }
            else -> toast(getString(R.string.cast_failed, peer.name))
        }
    }
}

// ---- remote mode: this phone or tablet picks, a TV of the group plays

/**
 * The TV this device is the remote of (remote mode, phones and tablets): whatever is played here (a channel of the list
 * or the guide, a catch-up, a film, an episode) is sent to it instead, and this device shows the TV's remote.
 */
object RemoteMode {
    @Volatile var target: String? = null
    val listeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
    fun set(id: String?) { target = id; RemoteModeStore.save(id); listeners.forEach { it() } }
}

/** where [p] starts: a film's resume point, a catch-up's moment in its programme, 0 for a channel */
private fun startOf(p: Playing): Long = when (p.kind) { Playing.VOD -> p.startMs; Playing.CATCHUP -> p.base; else -> 0 }

/** Plays [p] on [tv], as picked on its remote. False: something a TV cannot be told to play. */
internal fun MainActivity.sendToTv(tv: Link.Peer, p: Playing): Boolean {
    val item = Party.itemOf(p)?.plus("remote" to true) ?: return false
    Link.cast(tv, item, startOf(p)) { how -> if (how == null) toast(getString(R.string.cast_failed, tv.name)) else toast(getString(R.string.remote_sent, tv.name)) }
    return true
}

/**
 * Asked by the player before anything plays (Playback.Host.redirect): in remote mode, [p] goes to the TV; watching
 * through a device's relay, a change of channel is asked of that device (it changes, its viewers follow: one stream
 * for all). True: nothing plays here.
 */
internal fun MainActivity.remoteRedirect(p: Playing): Boolean {
    // a stream through a device's relay is watched here, remote mode or not ("Watch here" on the remote)
    if (p.direct || p.via != null) return false
    val tv = RemoteMode.target?.let { Link.peers[it] }
    if (tv != null && !isTv) {
        return sendToTv(tv, p)
    }
    // a channel or a film picked while this device watches through another's relay
    val cur = playing ?: return false
    if (cur.via == null || (p.kind != Playing.LIVE && p.kind != Playing.VOD)) return false
    val host = Link.relayPeer(cur.url) ?: return false
    val item = Party.itemOf(p)?.plus("zap" to true) ?: return false
    Link.cast(host, item, startOf(p)) { how ->
        // refused there (its setting), or not found in its playlists: played here, as any stream (the limit decides)
        if (how == null) { toast(getString(R.string.remote_zap_refused, host.name)); p.direct = true; play(p) }
    }
    return true
}

/** In remote mode the player screen this device would open is the TV's remote instead (null: nothing to open). */
internal fun MainActivity.remoteInstead(s: Screen): Screen? {
    val id = RemoteMode.target ?: return s
    if (isTv || (s !is MobilePlayerScreen && s !is PlayerScreen)) return s
    if (playing != null) return s
    return if (top is RemoteScreen) null else RemoteScreen(this, id)
}

/**
 * Remote mode in the top bar of every page (phones and tablets): the remote's icon and the TV's name in a small
 * coloured chip, shown while the mode is on (it follows [RemoteMode] on its own); a tap opens the remote, where the mode
 * ends ("Stop the remote control").
 */
@android.annotation.SuppressLint("ViewConstructor")
class RemoteChip(private val act: MainActivity) : android.widget.LinearLayout(act) {
    private val name = act.text(null, 12.5f, 0xFFFFFFFF.toInt(), bold = true).apply { setPaddingRelative(com.thoxy.teluma.util.dp(6), 0, 0, 0); maxWidth = com.thoxy.teluma.util.dp(120) }
    private val update: () -> Unit = { com.thoxy.teluma.App.main.post { bind() } }

    init {
        gravity = android.view.Gravity.CENTER_VERTICAL
        background = M.ripple(M.round(T.ACCENT, 16f), 16f)
        setPaddingRelative(com.thoxy.teluma.util.dp(10), 0, com.thoxy.teluma.util.dp(12), 0)
        addView(android.widget.ImageView(act).apply { setImageResource(R.drawable.ic_remote); setColorFilter(0xFFFFFFFF.toInt()) },
            LayoutParams(com.thoxy.teluma.util.dp(16), com.thoxy.teluma.util.dp(16)))
        addView(name)
        isClickable = true
        setOnClickListener { RemoteMode.target?.let { act.push(RemoteScreen(act, it)) } }
        bind()
    }

    private fun bind() {
        val id = RemoteMode.target
        visibility = if (id == null || act.isTv) View.GONE else View.VISIBLE
        val n = id?.let { Link.peers[it]?.name }?.ifBlank { null } ?: "TV"
        name.text = n
        contentDescription = act.getString(R.string.remote_mode, n)
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); RemoteMode.listeners += update; bind() }
    override fun onDetachedFromWindow() { super.onDetachedFromWindow(); RemoteMode.listeners -= update }
}
