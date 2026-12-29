package com.thoxy.teluma.ui

import com.thoxy.teluma.R
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Program
import com.thoxy.teluma.feature.link.Link
import com.thoxy.teluma.feature.link.Party
import com.thoxy.teluma.player.Playing

// The watch party's interface (feature/link/Party.kt, docs/link.md): its menu (player menu bar on TV, the player's
// options on phones and tablets, Settings > Linked devices) and the player as the party drives it.

/** The player of this activity as the party sees it. */
private class PartyPlayer(private val act: MainActivity) : Party.Player {
    override val current get() = act.playing
    override val position: Long get() {
        val p = act.playing ?: return 0
        val e = act.engine?.position ?: 0
        return if (p.kind == Playing.CATCHUP) p.base + e else e
    }
    override val isPlaying get() = act.engine?.isPlaying == true
    override val buffering get() = act.buffering
    override fun pause() { act.engine?.pause() }
    override fun resume() { act.engine?.resume() }
    override fun seek(ms: Long) {
        val p = act.playing ?: return
        // an archive cannot be sought in: it is asked again from that moment
        if (p.kind == Playing.CATCHUP && p.channel != null && p.program != null) act.playCatchup(p.channel, p.program, p.group, ms)
        else act.engine?.seekTo(ms.coerceAtLeast(0))
    }
    override fun play(p: Playing) {
        act.play(p)
        if (act.top !is PlayerScreen && act.top !is MobilePlayerScreen) act.push(act.player())
    }
    override fun playCatchup(c: Channel, prog: Program, atMs: Long) {
        act.playCatchup(c, prog, null, atMs)
        if (act.top !is PlayerScreen && act.top !is MobilePlayerScreen) act.push(act.player())
    }
    override fun notify(text: String) = act.toast(text)
}

/** Wires the party to this activity (with [linkStart]). */
fun MainActivity.partyStart() {
    Party.player = PartyPlayer(this)
    Party.onEvent = { ev, name ->
        when (ev) {
            Party.Event.JOINED -> toast(getString(R.string.party_joined, name))
            Party.Event.LEFT -> toast(getString(R.string.party_left, name))
            Party.Event.NOT_FOUND -> toast(getString(R.string.party_not_found, name))
            Party.Event.ENDED -> toast(getString(R.string.party_ended))
        }
    }
    if (Party.listeners.none { it === linkRefresher }) Party.listeners += linkRefresher
}

fun MainActivity.partyStop() {
    Party.player = null; Party.onEvent = null
}

/** The watch party's panel: start or join one, or, in one, its code, who is there, leave. */
fun MainActivity.partyMenu() {
    val build = {
        val code = Party.display()
        if (code == null) listOf(
            MenuItem(getString(R.string.party_desc), enabled = false),
            MenuItem(getString(R.string.party_start), icon = R.drawable.ic_party, keepOpen = true) {
                if (playing == null) toast(getString(R.string.party_nothing))
                else { Party.start(); refreshPanels() }
            },
            MenuItem(getString(R.string.party_join), icon = R.drawable.ic_login, keepOpen = true) {
                editText(getString(R.string.party_join), "", hint = "K7QM-2XVD-9RTA") { v ->
                    val c = Link.parse(v)
                    if (c == null) toast(getString(R.string.link_bad_code)) else { Party.join(c); refreshPanels() }
                }
            },
        ) else {
            val members = Party.members.values.filter { it.name.isNotEmpty() }.sortedBy { it.name.lowercase() }
            listOf(
                MenuItem(getString(R.string.party_code), code + "\n" + getString(R.string.party_code_hint), info = true),
                MenuItem(getString(if (Party.host) R.string.party_you_host else R.string.party_you_guest), getString(if (Party.up) R.string.link_server_on else R.string.link_server_off, if (Link.serverText.isEmpty()) getString(R.string.link_server_default) else Link.server.shown), info = true),
                MenuItem(getString(R.string.party_members), enabled = false, header = true),
            ) + (if (members.isEmpty()) listOf(MenuItem(getString(R.string.party_waiting), enabled = false))
                else members.map { MenuItem(it.name, if (it.host) getString(R.string.party_host) else null, info = true) }) +
                listOfNotNull(if (Link.enabled && Link.peers.values.any { it.online }) MenuItem(getString(R.string.link_party_invite), icon = R.drawable.ic_party, keepOpen = true) { partyInvite() } else null,
                    MenuItem(getString(R.string.party_leave), keepOpen = true) { Party.leave(); refreshPanels() })
        }
    }
    SidePanel(this, getString(R.string.party_title), build(), builder = build).show()
}
