package com.thoxy.teluma.ui

import com.thoxy.teluma.R
import com.thoxy.teluma.feature.link.Link
import com.thoxy.teluma.feature.link.LinkLan
import com.thoxy.teluma.feature.link.Party
import com.thoxy.teluma.feature.link.Right
import com.thoxy.teluma.feature.link.Choice
import com.thoxy.teluma.player.Playing
import com.thoxy.teluma.util.LocalNet

// The interface of the linked devices (feature/link, docs/link.md): Settings > Linked devices, the choice offered at
// the account's connection limit, and what a device says when another takes its stream or asks to join.

/** Settings > Linked devices. */
class LinkSettings(private val act: MainActivity) {
    private fun s(id: Int, vararg a: Any) = act.getString(id, *a)

    fun open() = SidePanel(act, s(R.string.link_title), items(), builder = ::items, page = true).decidedHere().show()

    private fun items(): List<MenuItem> {
        val lanOk = LocalNet.granted(act)
        val code = Link.code
        if (code == null) return listOfNotNull(
            MenuItem(s(R.string.link_desc), enabled = false),
            MenuItem(s(R.string.link_qr), s(R.string.link_qr_sub), icon = R.drawable.ic_qr, keepOpen = true) { showQr() },
            MenuItem(s(R.string.link_create), keepOpen = true) { withLan { Link.create(); act.refreshPanels() } },
            MenuItem(s(R.string.link_join_code), keepOpen = true) { joinWithCode() },
            MenuItem(s(R.string.link_join_lan), keepOpen = true) { withLan { joinFromNetwork() } },
            // (a group that meets elsewhere than on Teluma's server is only found from outside its home once this is said)
            MenuItem(s(R.string.link_server), if (Link.serverText.isEmpty()) s(R.string.link_server_default) else Link.server.shown, keepOpen = true) { serverPage() },
            MenuItem(s(R.string.party_title), icon = R.drawable.ic_party, keepOpen = true) { act.partyMenu() },
            if (!lanOk) MenuItem(s(R.string.link_allow_lan), s(R.string.link_lan_off), keepOpen = true) { withLan { act.refreshPanels() } } else null,
        )
        val peers = Link.peers.values.sortedWith(compareBy({ !it.online }, { it.name.lowercase() }))
        return listOfNotNull(
            MenuItem(s(R.string.link_code), Link.display(code) + "\n" + s(R.string.link_code_hint), info = true),
            MenuItem(s(R.string.link_qr), s(R.string.link_qr_sub), icon = R.drawable.ic_qr, keepOpen = true) { showQr() },
            // (a TV has nothing to send it with)
            if (act.isTv) null else MenuItem(s(R.string.link_invite), s(R.string.link_invite_sub), keepOpen = true) { invite() },
            MenuItem(s(R.string.link_this_name), Link.deviceName, keepOpen = true) {
                act.editText(s(R.string.link_this_name), Link.deviceName) { v -> if (v.isNotBlank()) Link.deviceName = v; act.refreshPanels() }
            },
            MenuItem(s(R.string.link_server), serverState(), keepOpen = true) { serverPage() },
            // a device watching through this one's relay may change its channel (it changes here, all its viewers follow)
            // phones and tablets: what happens at start when a TV of the group plays
            if (act.isTv) null else MenuItem(s(R.string.remote_launch), s(listOf(R.string.remote_launch_ask, R.string.remote_launch_open, R.string.remote_launch_none)[remoteOnLaunch.coerceIn(0, 2)]), keepOpen = true) {
                remoteOnLaunch = (remoteOnLaunch + 1) % 3; act.refreshPanels()
            },
            MenuItem(s(R.string.link_allow_zap), keepOpen = true, switch = com.thoxy.teluma.App.prefs.b("link_allow_zap", true)) {
                com.thoxy.teluma.App.prefs.setB("link_allow_zap", !com.thoxy.teluma.App.prefs.b("link_allow_zap", true)); act.refreshPanels()
            },
            MenuItem(s(R.string.party_title), Party.display(), icon = R.drawable.ic_party, keepOpen = true) { act.partyMenu() },
            MenuItem(s(R.string.link_priorities), s(R.string.link_priorities_sub), keepOpen = true) { act.priorities() },
            if (!lanOk) MenuItem(s(R.string.link_allow_lan), s(R.string.link_lan_off), keepOpen = true) { withLan { act.refreshPanels() } } else null,
            MenuItem(s(R.string.link_devices), enabled = false, header = true),
        ) + (if (peers.isEmpty()) listOf(MenuItem(s(R.string.link_no_devices), enabled = false)) else peers.map { peer ->
                if (peer.online) MenuItem(peer.name.ifBlank { "?" }, status(peer), icon = if (peer.tv) R.drawable.ic_tv else R.drawable.ic_remote, keepOpen = true) { act.deviceActions(peer) }
                else MenuItem(peer.name.ifBlank { "?" }, status(peer), keepOpen = true) { act.rightsPage(peer.id) }
            }) +
            // devices decided about that are not heard now (the page of each: its rights, Forget)
            com.thoxy.teluma.feature.link.Link.rights.all().filter { !Link.peers.containsKey(it.id) }.map { e ->
                MenuItem(e.alias.ifBlank { e.name }.ifBlank { "?" }, s(R.string.link_offline), keepOpen = true) { act.rightsPage(e.id) }
            } +
            listOf(MenuItem(s(R.string.link_leave), keepOpen = true) { act.confirm(s(R.string.link_leave_q), null, s(R.string.link_leave)) { Link.leave(); act.refreshPanels() } })
    }

    private fun serverState() = s(if (Link.serverUp) R.string.link_server_on else R.string.link_server_off,
        if (Link.serverText.isEmpty()) s(R.string.link_server_default) else Link.server.shown)

    /** The server that carries the group's messages outside the home: Teluma's, or one's own. */
    private fun serverPage() = SidePanel(act, s(R.string.link_server), serverItems(), builder = ::serverItems, page = true).show()

    private fun serverItems(): List<MenuItem> {
        val own = Link.serverText
        return listOf(
            MenuItem(if (Link.enabled) serverState() else s(R.string.link_server), s(R.string.link_server_info), info = true),
            MenuItem(s(R.string.link_server_default), checked = own.isEmpty(), keepOpen = true) { Link.setServer(""); act.refreshPanels() },
            MenuItem(s(R.string.link_server_own), if (own.isEmpty()) s(R.string.link_server_own_sub) else Link.server.shown, checked = own.isNotEmpty(), keepOpen = true) {
                act.editText(s(R.string.link_server_own), own, hint = "wss://example.org/mqtt") { v ->
                    if (!Link.setServer(v)) act.toast(s(R.string.link_server_bad))
                    act.refreshPanels()
                }
            },
        ) + Link.peers.values.filter { it.server != null }.distinctBy { it.server }.map { p ->
            // moved there by a device that may not move this one: only if the user says so
            MenuItem(s(R.string.link_server_of, p.name.ifBlank { "?" }), p.server!!.second.let { u -> if (u.isEmpty()) s(R.string.link_server_default) else com.thoxy.teluma.util.MqttAddress.parse(u)?.shown }, keepOpen = true) { Link.followServer(p); act.refreshPanels() }
        }
    }

    /** A device of the group that is away: forgotten, it no longer keeps this one from playing while the group cannot be reached. */
    private fun forget(peer: Link.Peer) = act.confirm(s(R.string.link_forget_q, peer.name.ifBlank { "?" }), s(R.string.link_forget_msg), s(R.string.link_forget)) {
        Link.forgetDevice(peer.id); act.refreshPanels()
    }

    private fun status(p: Link.Peer): String {
        if (Link.rights.entry(p.id)?.state == com.thoxy.teluma.feature.link.LinkRights.State.PENDING) return s(R.string.link_state_pending)
        if (!p.online) return s(R.string.link_offline)
        val where = s(if (p.onLan) R.string.link_home else R.string.link_away)
        // what it plays: seen with the right to take it over
        val what = p.holds.firstOrNull()?.title?.ifBlank { null }?.takeIf { Link.mayDo(p, com.thoxy.teluma.feature.link.Right.TAKE) == com.thoxy.teluma.feature.link.Choice.ALLOW }
        val via = p.via?.let { Link.peers[it]?.name }
        return when {
            what != null && via != null -> where + " · " + s(R.string.link_watching_via, what, via)
            what != null -> where + " · " + s(R.string.link_watching, what)
            else -> where
        }
    }

    /** Android 17: the local network is asked for first (refused, the group goes on through the Internet). */
    private fun withLan(then: () -> Unit) = LocalNet.ensure(act, null) { LinkLan.start(); Link.start(); then() }

    /**
     * The QR code a phone or tablet scans with its camera (Teluma's own link inside a page of this device's server, on
     * the local network): the group is made first if there is none.
     */
    private fun showQr() = withLan {
        if (!Link.enabled) Link.create()
        // the server may take a moment to listen after the local network was allowed
        fun show(tries: Int) {
            val url = LinkLan.qrUrl()
            if (url == null) { if (tries > 0) com.thoxy.teluma.App.main.postDelayed({ show(tries - 1) }, 500) else act.toast(s(R.string.link_lan_off)); return }
            val box = android.widget.LinearLayout(act).apply {
                orientation = android.widget.LinearLayout.VERTICAL; gravity = android.view.Gravity.CENTER_HORIZONTAL
                val size = com.thoxy.teluma.util.dp(if (act.isTv) 240 else 260)
                addView(android.widget.ImageView(act).apply {
                    setImageBitmap(com.thoxy.teluma.util.Qr.bitmap(url, 8))
                    contentDescription = s(R.string.link_qr)
                    background = M.round(0xFFFFFFFF.toInt(), 16f)
                    val pad = com.thoxy.teluma.util.dp(14); setPadding(pad, pad, pad, pad)
                }, android.widget.LinearLayout.LayoutParams(size, size))
                addView(act.text(s(R.string.link_qr_sub), 14f, M.TEXT2, lines = 0).apply { gravity = android.view.Gravity.CENTER },
                    android.widget.LinearLayout.LayoutParams(-1, -2).apply { topMargin = com.thoxy.teluma.util.dp(16) })
                Link.code?.let { c -> addView(act.text(s(R.string.link_code) + " · " + Link.display(c), 14f, M.TEXT3).apply { gravity = android.view.Gravity.CENTER },
                    android.widget.LinearLayout.LayoutParams(-1, -2).apply { topMargin = com.thoxy.teluma.util.dp(6) }) }
            }
            val panel = SidePanel(act, s(R.string.link_qr), listOf(MenuItem(act.getString(android.R.string.ok)) {}), topView = box, page = true)
            panel.onClose = { LinkLan.qrClosed() }
            panel.show(); panel.focusList()
            act.refreshPanels()
        }
        show(6)
    }

    /** The group's code (and its server) for a device far away, by whatever the user sends messages with. */
    private fun invite() {
        val text = Link.invitation() ?: return
        val i = android.content.Intent(android.content.Intent.ACTION_SEND).setType("text/plain").putExtra(android.content.Intent.EXTRA_TEXT, text)
        try { act.startActivity(android.content.Intent.createChooser(i, s(R.string.link_invite))) } catch (_: android.content.ActivityNotFoundException) {}
    }

    private fun joinWithCode() = act.editText(s(R.string.link_join_code), "", hint = "K7QM-2XVD-9RTA") { v ->
        val (code, server) = Link.invited(v) ?: (null to null)
        if (code == null) { act.toast(s(R.string.link_bad_code)); return@editText }
        withLan { Link.join(code, server); act.toast(s(R.string.link_joined)); act.refreshPanels() }
    }

    private fun joinFromNetwork() {
        LinkLan.announce()
        val wait = act.progress(s(R.string.loading))
        // the members answer an announcement of a device without a group at once; a moment for them to
        com.thoxy.teluma.App.main.postDelayed({
            wait.dismiss()
            val now = System.currentTimeMillis()
            val groups = LinkLan.nearby.values.filter { it.group != null && now - it.at < 60_000 }.sortedBy { it.name.lowercase() }
            if (groups.isEmpty()) { act.toast(s(R.string.link_none_nearby)); return@postDelayed }
            SidePanel(act, s(R.string.link_join_lan), groups.map { n -> MenuItem(n.name.ifBlank { n.addr }) { ask(n) } }).show()
        }, 2_500)
    }

    private fun ask(n: LinkLan.Nearby) {
        var shown: android.app.Dialog? = null
        LinkLan.requestJoin(n.addr, digits = { d -> shown = act.progress(s(R.string.link_join_compare, n.name, d)) }) { code ->
            shown?.dismiss()
            if (code == null) { act.toast(s(R.string.link_join_failed, n.name)); return@requestJoin }
            Link.join(code); act.toast(s(R.string.link_joined)); act.refreshPanels()
        }
    }
}

/**
 * [p] would go over the account's connection limit: another device of the group holds its stream. Nothing starts on
 * its own: for each such device, what it watches; on the same network, its channel through its relay (one stream for
 * both); and taking the stream over (that device stops and says which one took it).
 */
fun MainActivity.linkChoice(p: Playing, pl: com.thoxy.teluma.data.Playlist, retry: () -> Unit) {
    val acct = Link.acct(pl)
    val holders = Link.holders(acct)
    // this device's own recordings and multiview screens hold them all
    if (holders.isEmpty()) { toast(com.thoxy.teluma.data.Connections.refusal(Link.limitOf(acct, pl))); return }
    val items = ArrayList<MenuItem>()
    // a TV of the group plays it: this phone or tablet may be wanted as its remote, not as a second screen
    if (!isTv) for (peer in holders.filter { it.tv }) items += MenuItem(getString(R.string.link_use_as_remote, peer.name), icon = R.drawable.ic_remote) {
        RemoteMode.set(peer.id); push(RemoteScreen(this, peer.id))
    }
    var first = -1
    for (peer in holders) {
        val h = peer.holds.firstOrNull { it.acct == acct } ?: continue
        val sees = Link.mayDo(peer, Right.TAKE) == Choice.ALLOW
        // a device above that one in the group's priorities: taking over is the choice offered first
        val above = com.thoxy.teluma.feature.link.Prio.above(Link.myRank(), Link.rankOf(peer.id)) == true
        items += MenuItem(if (sees) getString(R.string.link_peer_watching, peer.name, h.title) else getString(R.string.link_holds_stream, peer.name),
            getString(if (peer.onLan) R.string.link_home else R.string.link_away), info = true)
        val ch = h.ch
        // what that device can let go: not a recording, nor a stream it handed to another app (it would answer no)
        val gives = peer.holds.any { it.acct == acct && !it.id.startsWith("rec:") && it.id != Link.EXTERNAL }
        val take = MenuItem(getString(R.string.link_take_over, peer.name), when (com.thoxy.teluma.feature.link.Prio.above(Link.myRank(), Link.rankOf(peer.id))) {
            true -> getString(R.string.link_prio_yours)
            false -> getString(R.string.link_prio_theirs, peer.name)
            null -> getString(R.string.link_take_over_sub, p.channel?.name ?: p.title, peer.name)
        }, icon = R.drawable.ic_login) {
            needRight(peer, Right.TAKE) {
                Link.takeOver(peer, acct) { ok ->
                    // its stream let go: this one asks for its place again, like any other. No answer: nothing opens (the
                    // stream may still play there; a device that is gone stops counting after a moment)
                    // the provider is given a moment to close the stream let go there: a panel counts it a little longer
                    if (ok) com.thoxy.teluma.App.main.postDelayed({ retry() }, TAKEOVER_SETTLE_MS) else toast(getString(R.string.link_no_answer, peer.name))
                }
            }
        }
        if (above && gives) { if (first < 0) first = items.size; items += take }
        val shown = if (sees) h.title else p.channel?.name ?: p.title
        if (peer.watchable && ch != null && Link.relayable(h) && Link.mayDo(peer, Right.RELAY) != Choice.REFUSE) items += MenuItem(getString(R.string.link_watch_same, shown, peer.name), icon = R.drawable.ic_live) {
            needRight(peer, Right.RELAY) { Link.askRelay(peer, acct, ch) { url ->
                if (url == null) { toast(relayFailed(peer)); return@askRelay }
                // the channel of this device's own list (the same playlist: the same key), for its guide and its name
                val local = com.thoxy.teluma.data.Repo.channel(pl.id, ch)
                play(Playing(if (h.vod) Playing.VOD else Playing.LIVE, local?.name ?: h.title, url, channel = if (h.vod) null else local, group = p.group, via = peer.name,
                    pl = if (h.vod) pl.id else null, relayKey = if (h.vod) ch else null))
                if (top !is PlayerScreen && top !is MobilePlayerScreen && isTv) push(player())
            } }
        }
        // below it: only asked (its user says yes or no there); refused for good: not offered
        if (!above && gives && Link.mayDo(peer, Right.TAKE) != Choice.REFUSE) items += take
    }
    items += MenuItem(getString(android.R.string.cancel)) {}
    // one choice at a time: a second play asked meanwhile (the last channel starting with the app) replaces the first
    linkGatePanel?.close()
    linkGatePanel = SidePanel(this, getString(R.string.link_limit_title), items, initial = first).also { it.show() }
}

/** Wires the linked devices to this activity: what happens when the group speaks, and starts it. */
fun MainActivity.linkStart() {
    // said in a dialog, not a toast: on a TV the stream stopping must come with who took it
    Link.owner = this
    Link.onUnreachable = { toast(getString(R.string.link_unreachable) + "\n" + unreachableWhy()) }
    Link.onRelayEnded = { name -> relayGone(name) }
    Link.onDirectLost = { base -> linkLost(base) }
    // this device's stream moves to another device (chosen as the relay): it stops here and follows that one
    Link.onRelayHandOver = { stopPlayback() }
    Link.onBecomeRelay = { acct, key, title, vod, at -> becomeRelayHere(acct, key, title, vod, at) }
    Link.onRelayFollow = { peer, acct, key, title, vod -> relayFollow(peer, acct, key, title, vod) }
    LinkLan.onJoinAsk = { name, digits, answer ->
        confirm(getString(R.string.link_join_ask, name), getString(R.string.link_join_ask_msg, name, digits), getString(R.string.link_accept), onCancel = { answer(false) }, negative = getString(R.string.link_refuse)) { answer(true) }
    }
    if (Link.listeners.none { it === linkRefresher }) Link.listeners += linkRefresher
    Link.isTv = isTv
    LinkLan.qrTexts = { _ -> listOf(getString(R.string.link_qr_page_title, Link.deviceName), getString(R.string.link_qr_open),
        getString(R.string.link_qr_manual), getString(R.string.link_qr_get_app)) }
    Link.onRemoteKey = { k, long -> remotePress(k, long) }
    Link.onCast = { peer, item, pos, reply -> castReceive(peer, item, pos, reply) }
    // a device of the group asks for this one's playlists: nothing leaves without a yes here
    Link.onPlaylistsAsk = { peer, answer ->
        confirm(getString(R.string.link_pl_ask, peer.name), getString(R.string.link_pl_ask_msg), getString(R.string.link_accept),
            onCancel = { answer(false) }, negative = getString(R.string.link_refuse)) { answer(true) }
    }
    Link.onRemoteText = { t -> if (!decidingHere()) (currentFocus as? android.widget.EditText)?.let { f -> f.text.insert(f.selectionStart.coerceAtLeast(0), t) } }
    // what the others may do here: new devices, requests (see LinkRightsUi.kt)
    linkRightsStart()
    // the group through the Internet at once; its local network side once Android 17 allows it (LinkLan checks)
    if (Link.enabled) { Link.start(); LocalNet.ensure(this, null) { LinkLan.start(); LinkLan.announce() } }
    partyStart()
}

/** This activity let go: the group's news goes nowhere until the next one wires itself. */
fun MainActivity.linkStop() {
    Link.listeners -= linkRefresher
    Party.listeners -= linkRefresher
    linkGatePanel = null
    // a new activity may have wired itself already (the screen turned, the app opened again): what is its own stays
    if (Link.owner !== this) return
    Link.owner = null
    Link.onUnreachable = null; Link.onRelayEnded = null; Link.onDirectLost = null; Link.onRelayFollow = null; LinkLan.onJoinAsk = null
    Link.onRelayHandOver = null; Link.onBecomeRelay = null
    Link.onRemoteKey = null; Link.onRemoteText = null; LinkLan.qrTexts = null; Link.onPlaylistsAsk = null; Link.onCast = null
    linkRightsStop()
    partyStop()
}

/**
 * The device this one watches through moved on to [key] ([title]; a film when [vod]), which it serves too: this
 * device follows, through the same relay (one stream of the account still). When that cannot be had, it stops and says so.
 */
fun MainActivity.relayFollow(peer: Link.Peer, acct: String, key: String, title: String, vod: Boolean) {
    // watching through a relay, or nothing (this device handed its stream to the new relay): something else chosen
    // here meanwhile is left alone
    val was = playing
    if (was != null && was.via == null) return
    // a guest of that device's watch party: the party brings its new item itself
    if (Party.followsHost(peer.id)) return
    Link.askRelayAt(peer, acct, key) { url, at ->
        // something else was chosen here meanwhile
        if (playing !== was) return@askRelayAt
        if (url == null) { stopPlayback(); toast(getString(R.string.link_relay_ended, peer.name)); return@askRelayAt }
        val local = if (vod) null else com.thoxy.teluma.data.Repo.channel(key)
        play(Playing(if (vod) Playing.VOD else Playing.LIVE, local?.name ?: title, url, channel = local, group = was?.group, via = peer.name, startMs = if (vod) at else 0,
            pl = if (vod) playlistOfAccount(acct) else null, relayKey = if (vod) key else null))
    }
}

/** the panels opened with [decidedHere] (those gone since are dropped as others come) */
private val decided = ArrayList<java.lang.ref.WeakReference<SidePanel>>()

/**
 * This panel decides what the other devices may do here (requests, new devices, rights, priorities, the group itself):
 * only someone at this device answers it. A device with the Remote right alone could else press its own "Always allow".
 */
internal fun SidePanel.decidedHere(): SidePanel = also { p ->
    decided.removeAll { it.get() == null }
    decided += java.lang.ref.WeakReference(p)
}

/** such a panel is open: a phone's remote may only leave it (Back) */
private fun MainActivity.decidingHere() = decided.any { r -> r.get()?.let { panelOpen(it) } == true }

/**
 * A key of a phone used as this TV's remote, pressed in this activity (nothing is injected into Android: the keys reach
 * this app's window only). The volume keys change the TV's own volume. Where rights are decided, only Back ([decidedHere]).
 */
fun MainActivity.remotePress(k: String, long: Boolean) {
    val am = getSystemService(android.media.AudioManager::class.java)
    when (k) {
        "volup" -> { am?.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_RAISE, android.media.AudioManager.FLAG_SHOW_UI); return }
        "voldown" -> { am?.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_LOWER, android.media.AudioManager.FLAG_SHOW_UI); return }
        "mute" -> { am?.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_TOGGLE_MUTE, android.media.AudioManager.FLAG_SHOW_UI); return }
    }
    val code = RemoteKeys.code(k) ?: return
    if (k != "back" && decidingHere()) return
    // nothing to confirm on a phone: its channel keys change the channel at once
    if ((k == "chup" || k == "chdown") && !panelsActive && (top as? PlayerScreen)?.remoteZap(if (k == "chup") 1 else -1) == true) return
    val t0 = android.os.SystemClock.uptimeMillis()
    dispatchKeyEvent(android.view.KeyEvent(t0, t0, android.view.KeyEvent.ACTION_DOWN, code, 0))
    if (!long) { dispatchKeyEvent(android.view.KeyEvent(t0, t0 + 50, android.view.KeyEvent.ACTION_UP, code, 0)); return }
    // held: the repeat a held key gives, then the release, as the remote's own long press
    val lp = android.view.ViewConfiguration.getLongPressTimeout().toLong()
    com.thoxy.teluma.App.main.postDelayed({
        // (a request came up meanwhile: this press was not for it)
        if (k != "back" && decidingHere()) { dispatchKeyEvent(android.view.KeyEvent(t0, t0 + lp, android.view.KeyEvent.ACTION_UP, code, 0, 0, android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, 0, android.view.KeyEvent.FLAG_CANCELED)); return@postDelayed }
        dispatchKeyEvent(android.view.KeyEvent(t0, t0 + lp, android.view.KeyEvent.ACTION_DOWN, code, 1, 0, android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, 0, android.view.KeyEvent.FLAG_LONG_PRESS))
        dispatchKeyEvent(android.view.KeyEvent(t0, t0 + lp + 100, android.view.KeyEvent.ACTION_UP, code, 0))
    }, lp)
}

/** The keys of the phone remote, by the names the link carries. */
object RemoteKeys {
    fun code(k: String): Int? = when (k) {
        "up" -> android.view.KeyEvent.KEYCODE_DPAD_UP; "down" -> android.view.KeyEvent.KEYCODE_DPAD_DOWN
        "left" -> android.view.KeyEvent.KEYCODE_DPAD_LEFT; "right" -> android.view.KeyEvent.KEYCODE_DPAD_RIGHT
        "ok" -> android.view.KeyEvent.KEYCODE_DPAD_CENTER; "back" -> android.view.KeyEvent.KEYCODE_BACK
        "menu" -> android.view.KeyEvent.KEYCODE_MENU; "guide" -> android.view.KeyEvent.KEYCODE_GUIDE
        "info" -> android.view.KeyEvent.KEYCODE_INFO; "play" -> android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        "rew" -> android.view.KeyEvent.KEYCODE_MEDIA_REWIND; "ff" -> android.view.KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
        "chup" -> android.view.KeyEvent.KEYCODE_CHANNEL_UP; "chdown" -> android.view.KeyEvent.KEYCODE_CHANNEL_DOWN
        "del" -> android.view.KeyEvent.KEYCODE_DEL
        else -> if (k.length == 1 && k[0] in '0'..'9') android.view.KeyEvent.KEYCODE_0 + (k[0] - '0') else null
    }
}

/** A teluma://link/<code>?from=<name> address (the QR code's page, opened on this phone): join that group, once asked. */
fun MainActivity.openGroupLink(i: android.content.Intent?) {
    val u = i?.data ?: return
    if (u.scheme != "teluma" || u.host != "link") return
    i.data = null
    val (code, server) = Link.invited(u.toString()) ?: return
    if (Link.code == code) { toast(getString(R.string.link_joined)); return }
    val from = u.getQueryParameter("from")?.take(40)?.ifBlank { null } ?: "Teluma"
    confirm(getString(R.string.link_qr_join_q, from), getString(R.string.link_desc) + server?.let { "\n\n" + getString(R.string.link_server) + " · " + com.thoxy.teluma.util.MqttAddress.parse(it)?.shown }.orEmpty(), getString(R.string.link_accept)) {
        LocalNet.ensure(this, null) { LinkLan.start(); Link.join(code, server); toast(getString(R.string.link_joined)); refreshPanels() }
    }
}

/**
 * "Remote control" (phones and tablets): the TV of the group that is online, or a choice among them; none online, the
 * linked devices' page (to make or join the group).
 */
fun MainActivity.openRemote() {
    val tvs = Link.peers.values.filter { it.tv && it.online }.sortedBy { it.name.lowercase() }
    when {
        tvs.size == 1 -> push(RemoteScreen(this, tvs[0].id))
        tvs.isNotEmpty() -> SidePanel(this, getString(R.string.remote_pick), tvs.map { p -> MenuItem(p.name.ifBlank { "?" }, getString(if (p.onLan) R.string.link_home else R.string.link_away), icon = R.drawable.ic_tv) { push(RemoteScreen(this, p.id)) } }).show()
        else -> { toast(getString(R.string.remote_none)); LinkSettings(this).open() }
    }
}

/** What can be done with a device of the group: its remote (a TV, from a phone or tablet), its playlists. */
fun MainActivity.deviceActions(peer: Link.Peer) {
    val items = ArrayList<MenuItem>()
    fun allowed(r: Right) = Link.mayDo(peer, r) != Choice.REFUSE
    if (peer.tv && !isTv && allowed(Right.REMOTE)) items += MenuItem(getString(R.string.remote_title), icon = R.drawable.ic_remote) { needRight(peer, Right.REMOTE) { push(RemoteScreen(this, peer.id)) } }
    peer.holds.firstOrNull { Link.relayable(it) }?.takeIf { peer.watchable && allowed(Right.RELAY) }?.let { h ->
        val title = if (Link.mayDo(peer, Right.TAKE) == Choice.ALLOW) h.title else null
        items += MenuItem(getString(R.string.watch_what), title, icon = if (h.vod) R.drawable.ic_movie else R.drawable.ic_live) { needRight(peer, Right.RELAY) { watchThrough(peer, h) } }
    }
    if (!isTv && playing != null && allowed(Right.REMOTE)) items += MenuItem(getString(R.string.cast_title), icon = R.drawable.ic_cast) {
        // straight to this device
        needRight(peer, Right.REMOTE) { castMenuTo(peer) }
    }
    if (allowed(Right.RELAY)) items += MenuItem(getString(R.string.link_pl_import_from, peer.name), icon = R.drawable.ic_playlist_add) { needRight(peer, Right.RELAY) { importPlaylists(peer) } }
    items += MenuItem(getString(R.string.link_rights), icon = R.drawable.ic_login) { rightsPage(peer.id) }
    items += MenuItem(getString(R.string.link_forget), icon = R.drawable.ic_delete) {
        confirm(getString(R.string.link_forget_q, peer.name.ifBlank { "?" }), getString(R.string.link_forget_msg), getString(R.string.link_forget)) { Link.forgetDevice(peer.id); refreshPanels() }
    }
    SidePanel(this, peer.name.ifBlank { "?" }, items).show()
}

/** Settings > Playlists > Import from a linked device: the devices of the group online, then one's playlists. */
fun MainActivity.importFromLinked() {
    val on = Link.peers.values.filter { it.online }.sortedBy { it.name.lowercase() }
    if (!Link.enabled || on.isEmpty()) { toast(getString(R.string.link_none_online)); LinkSettings(this).open(); return }
    if (on.size == 1) { importPlaylists(on[0]); return }
    SidePanel(this, getString(R.string.link_pick), on.map { p -> MenuItem(p.name.ifBlank { "?" }, icon = if (p.tv) R.drawable.ic_tv else R.drawable.ic_remote) { importPlaylists(p) } }).show()
}

/**
 * Asks [peer] for its playlists (someone accepts there), then lists them: each one not already here is added and
 * loaded on a tap, or all at once.
 */
fun MainActivity.importPlaylists(peer: Link.Peer) {
    val wait = progress(getString(R.string.link_pl_waiting, peer.name))
    Link.askPlaylists(peer) { list ->
        wait.dismiss()
        if (list == null) { toast(if (Link.noDirect(peer)) relayFailed(peer) else getString(R.string.link_pl_refused, peer.name)); return@askPlaylists }
        if (list.isEmpty()) { toast(getString(R.string.link_pl_none, peer.name)); return@askPlaylists }
        val have = com.thoxy.teluma.App.db.playlists()
        // the same account whatever its form (another server name, an M3U link of an Xtream account, case, a final /)
        fun here(x: Link.Shared) = have.any { Link.sameSource(it.type, it.url, it.user, it.pass, x.type, x.url, x.user, x.pass) }
        val fresh = list.filter { !here(it) }
        fun kind(x: Link.Shared) = com.thoxy.teluma.feature.PhoneSources.typeName(x.type).replaceFirstChar { it.uppercase() } + " · " +
            x.url.substringAfter("://").substringBefore('/').substringAfter('@')
        val items = ArrayList<MenuItem>()
        if (fresh.size > 1) items += MenuItem(getString(R.string.link_pl_all), icon = R.drawable.ic_playlist_add) { addShared(fresh) }
        for (x in list) items += if (here(x)) MenuItem(x.name, getString(R.string.link_pl_have), enabled = false, row = true)
            else MenuItem(x.name, kind(x), icon = R.drawable.ic_playlist_add) { addShared(listOf(x)) }
        SidePanel(this, getString(R.string.link_pl_import_from, peer.name), items).show()
    }
}

/** Adds [list] one after the other (each downloaded as the assistant does), switched on, then the interface reloads. */
private fun MainActivity.addShared(list: List<Link.Shared>) {
    val app = com.thoxy.teluma.App
    fun next(i: Int, added: Int) {
        if (i >= list.size) {
            if (added > 0) {
                if (app.prefs.playlistId == 0L || com.thoxy.teluma.data.Repo.playlist == null) app.db.playlists().lastOrNull()?.let { app.prefs.playlistId = it.id }
                com.thoxy.teluma.data.Repo.load(app.prefs.playlistId) { restartUi() }
            }
            return
        }
        val x = list[i]
        toast(getString(R.string.link_pl_importing, x.name))
        app.io.execute {
            val id = app.db.addPlaylist(x.name, x.type, x.url, x.user, x.pass, x.epg, x.opts)
            // what makes it play there (its user agent, the limit set by hand...), before its first download
            for ((k, v) in x.prefs) app.prefs.plPut(id, k, v)
            val pl = app.db.playlists().first { it.id == id }
            app.main.post {
                com.thoxy.teluma.data.Repo.sync(pl, epg = false) { e ->
                    if (e != null) {
                        toast(getString(R.string.link_pl_failed, x.name))
                        app.io.execute { app.db.deletePlaylist(id); app.main.post { next(i + 1, added) } }
                    } else {
                        toast(getString(R.string.link_pl_imported, x.name))
                        if (app.prefs.playlistId != 0L && app.prefs.playlistId != id) app.prefs.enabledPlaylists = app.prefs.enabledPlaylists + id
                        else app.prefs.playlistId = id
                        next(i + 1, added + 1)
                    }
                }
            }
        }
    }
    next(0, 0)
}

/** after a take-over, the wait before this device opens its stream: the other device's connection is closing at the provider */
private const val TAKEOVER_SETTLE_MS = 2_500L

/**
 * The relay this device watched through ended (that device stopped, closed the app, went away): offers to play the
 * same here, straight from the provider (it asks for its place like any stream: the account's limit decides).
 */
fun MainActivity.relayGone(name: String) {
    val was = playing?.takeIf { it.via != null } ?: return
    val pos = if (was.kind == Playing.VOD) engine?.position ?: 0L else 0L
    val length = if (was.kind == Playing.VOD) engine?.duration ?: 0L else 0L
    stopPlayback()
    confirm(getString(R.string.link_relay_ended, name), getString(R.string.relay_resume_q, was.channel?.name ?: was.title),
        getString(R.string.relay_resume_here)) { playHere(was, pos, length) }
}

/** the relayed stream failed (Playback.Host.relayLost): the relay is gone, or moving (then quietly) */
internal fun MainActivity.relayLostHere(p: Playing): Boolean {
    if (Link.relayMoving) { stopPlayback(); return true }
    relayGone(Link.relayPeer(p.url)?.name ?: p.via ?: "")
    return true
}

/** this device's playlist of the account [acct] (feature/link/Link.acct), null when it has none */
internal fun playlistOfAccount(acct: String): Long? = com.thoxy.teluma.data.Repo.active.values.firstOrNull { Link.acct(it) == acct }?.id

/** [was], a stream watched through a relay, played here from this device's own playlists (at [pos] for a film, [length] long) */
private fun MainActivity.playHere(was: Playing, pos: Long, length: Long) {
    val c = was.channel
    if (was.kind == Playing.LIVE && c != null) {
        play(Playing(Playing.LIVE, c.name, com.thoxy.teluma.data.Repo.liveUrl(c), channel = c, group = was.group).also { it.direct = true })
        return
    }
    findHere(was.relayKey, was.pl, was.title, was.vod, length) { found -> found.startMs = pos; found.direct = true; play(found) }
}

/**
 * This device was chosen to serve the stream for the others: once the former relay let it go (and a moment for the
 * provider to close it), it opens it here, from its own playlists; the others follow when its status says it serves it.
 */
private fun MainActivity.becomeRelayHere(acct: String, key: String, title: String, vod: Boolean, at: Long) {
    // (watched through the former relay until now: its length tells the film among its namesakes)
    val was = playing?.takeIf { vod && it.via != null }
    val length = if (was != null) engine?.duration ?: 0L else 0L
    com.thoxy.teluma.App.main.postDelayed({
        val c = if (vod) null else com.thoxy.teluma.data.Repo.channel(key)
        if (c != null) {
            play(Playing(Playing.LIVE, c.name, com.thoxy.teluma.data.Repo.liveUrl(c), channel = c).also { it.direct = true })
            if (top !is PlayerScreen && top !is MobilePlayerScreen) push(player())
            return@postDelayed
        }
        findHere(key, playlistOfAccount(acct), title, was?.vod, length) { found ->
            found.startMs = at; found.direct = true; play(found)
            if (top !is PlayerScreen && top !is MobilePlayerScreen) push(player())
        }
    }, TAKEOVER_SETTLE_MS)
}

/** why [peer]'s stream cannot be watched here: no direct path to a device away from home, or its own no */
internal fun MainActivity.relayFailed(peer: Link.Peer): String =
    getString(if (Link.noDirect(peer)) R.string.link_no_direct else R.string.link_relay_failed, peer.name.ifBlank { "?" })

/** this device serves a relay, or watches through one: the relay can be moved to another of its devices */
val MainActivity.inRelay get() = Link.watched || playing?.via != null

/**
 * "Choose the relay device": the devices sharing this stream (the one serving it, those watching through it, this
 * one); the one picked takes the stream, the others follow it.
 */
fun MainActivity.chooseRelay() {
    val cur = playing
    val hostPeer = cur?.takeIf { it.via != null }?.let { Link.relayPeer(it.url) }
    val hostId = hostPeer?.id ?: Link.deviceId.takeIf { Link.watched } ?: return
    val viewers = Link.peers.values.filter { it.online && it.via == hostId }
    data class Choice(val id: String, val name: String, val peer: Link.Peer?)
    val all = LinkedHashMap<String, Choice>()
    all[hostId] = Choice(hostId, hostPeer?.name ?: Link.deviceName, hostPeer)
    all[Link.deviceId] = Choice(Link.deviceId, Link.deviceName, null)
    for (v in viewers) all[v.id] = Choice(v.id, v.name, v)
    SidePanel(this, getString(R.string.relay_choose), all.values.map { ch ->
        MenuItem(ch.name.ifBlank { "?" } + if (ch.id == Link.deviceId) " (" + getString(R.string.relay_this) + ")" else "",
            if (ch.id == hostId) getString(R.string.relay_current) else null, icon = if (ch.id == hostId) R.drawable.ic_cast else R.drawable.ic_tv, checked = ch.id == hostId) {
            if (ch.id == hostId) return@MenuItem
            Link.moveRelay(hostPeer, ch.peer)
            toast(getString(R.string.relay_moving, ch.name))
        }
    }).show()
}

/**
 * "Open in an external player" from a menu: the stream takes its place among its account's streams first, like the
 * player's ([Link.acquire]; the player of this device lets its own go), and keeps it while the other app plays
 * ([Link.handOverExternal]). [pl] the playlist it comes from (null: none known, a file, Jellyfin: no place taken). A
 * portal's address is asked for only once the place is given. [channel]: the live channel it is, locked or not.
 */
fun MainActivity.openExternalGated(url: String, title: String, pl: com.thoxy.teluma.data.Playlist?, vod: Boolean = false, channel: com.thoxy.teluma.data.Channel? = null) {
    if (channel != null) { watchGate(channel) { openExternalGated(url, title, pl, vod) }; return }
    // downloaded: its file, no stream of the account
    if (vod) com.thoxy.teluma.feature.Downloads.whole(pl?.id, url)?.let { openExternalFile(com.thoxy.teluma.feature.RecordingProvider.download(this, it.id), title); return }
    val repo = com.thoxy.teluma.data.Repo
    val open = {
        repo.resolve(url, 0, pl) { r, _ ->
            if (r == null) { Link.release(Link.PLAYER); return@resolve }
            if (openExternal(r, title)) Link.handOverExternal() else Link.release(Link.PLAYER)
        }
    }
    if (pl == null || pl.isJellyfin) { repo.resolve(url, 0, pl, com.thoxy.teluma.data.JellyfinSync.EXTERNAL) { r, _ -> if (r != null) openExternal(r, title) }; return }
    stopPlayback()
    fun go() {
        Link.acquire(Link.PLAYER, pl, null, title, vod, lost = {}) { g ->
            when (g) {
                Link.Grant.OK -> open()
                Link.Grant.FULL -> linkChoice(Playing(if (vod) Playing.VOD else Playing.LIVE, title, url, pl = pl.id), pl) { go() }
                Link.Grant.UNREACHABLE -> toast(getString(R.string.link_unreachable))
            }
        }
    }
    go()
}

/** Why the linked devices cannot be reached, as far as this device can tell: the server, the relays that answer, or no way at all. */
fun MainActivity.unreachableWhy(): String {
    if (!Link.serverUp) return getString(R.string.link_why_server)
    val others = Link.uncovered()
    return if (others.isEmpty()) getString(R.string.link_why_server) else others.joinToString("\n") { getString(R.string.link_why_other, it) }
}

/**
 * [p] cannot have its place: the group cannot be reached. Says why, and offers "Play anyway" (one stream, on this
 * device's own count) only when no device of the group is known to watch this account; otherwise the stream stays
 * refused (the provider's limit is not gone over on a guess).
 */
fun MainActivity.linkUnreachableChoice(p: Playing, pl: com.thoxy.teluma.data.Playlist, anyway: () -> Unit) {
    val items = ArrayList<MenuItem>()
    items += MenuItem(unreachableWhy(), info = true)
    if (Link.holders(Link.acct(pl)).isEmpty()) items += MenuItem(getString(R.string.link_play_anyway), getString(R.string.link_play_anyway_sub), icon = R.drawable.ic_play_arrow) { anyway() }
    items += MenuItem(getString(android.R.string.cancel)) {}
    linkGatePanel?.close()
    linkGatePanel = SidePanel(this, getString(R.string.link_unreachable_title), items).also { it.show() }
}
