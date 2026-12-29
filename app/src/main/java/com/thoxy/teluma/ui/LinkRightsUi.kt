package com.thoxy.teluma.ui

import com.thoxy.teluma.R
import com.thoxy.teluma.feature.link.Answer
import com.thoxy.teluma.feature.link.Choice
import com.thoxy.teluma.feature.link.Link
import com.thoxy.teluma.feature.link.LinkRights
import com.thoxy.teluma.feature.link.Party
import com.thoxy.teluma.feature.link.Right

// What the other devices of the group may do on this one (feature/link/LinkRights.kt, docs/link.md "Rights"): the
// prompts for a new device and for a right asked on demand, a device's page in Settings > Linked devices, the
// priorities, and the waiting state of this device's own requests.

/** a device as the prompts name it: its name (or the one given here), its model */
private fun deviceLabel(id: String): String {
    val e = Link.rights.entry(id)
    val name = Link.peers[id]?.name?.ifBlank { null } ?: e?.alias?.ifBlank { null } ?: e?.name?.ifBlank { null } ?: "?"
    val model = Link.peers[id]?.model?.ifBlank { null } ?: e?.model?.ifBlank { null }
    return if (model != null && model != name) "$name ($model)" else name
}

private fun MainActivity.choiceName(c: Choice) = getString(when (c) { Choice.ALLOW -> R.string.link_allow; Choice.ASK -> R.string.remote_launch_ask; Choice.REFUSE -> R.string.link_refuse })

private fun MainActivity.rightSub(r: Right) = getString(when (r) {
    Right.REMOTE -> R.string.link_right_remote_sub; Right.TAKE -> R.string.link_right_take_sub; Right.RELAY -> R.string.link_right_relay_sub
    Right.PARTY -> R.string.link_right_party_sub; Right.ADMIN -> R.string.link_right_admin_sub
})

/** the prompts open now (a request is not shown twice) */
private val shown = HashSet<String>()

/** Wires the prompts of the rights to this activity (from [linkStart]). */
fun MainActivity.linkRightsStart() {
    Link.onRightAsk = { p -> if (isResumedNow) rightPrompt(p) else Link.notifyRequest(Link.askText(p, deviceLabel(p.id))) }
    Link.onApprovalAsk = { e -> if (isResumedNow) approvalPrompt(e) else Link.notifyRequest(getString(R.string.link_new_device, deviceLabel(e.id))) }
    Link.onRefused = { peer, r, never -> toast(getString(if (never) R.string.link_right_refused else R.string.link_right_not_yet, peer.name.ifBlank { "?" }, getString(Link.rightName(r)))) }
    Link.onPartyInvite = { peer, code ->
        confirm(getString(R.string.link_party_invited, peer.name.ifBlank { "?" }), null, getString(R.string.link_accept), negative = getString(R.string.link_refuse)) { Party.join(code); refreshPanels() }
    }
}

fun MainActivity.linkRightsStop() { Link.onRightAsk = null; Link.onApprovalAsk = null; Link.onRefused = null; Link.onPartyInvite = null }

/** What waited for the user while the app was not on screen: new devices, requests, the one-time notice (onResume). */
fun MainActivity.linkShowPending() {
    if (!Link.enabled) return
    if (Link.rightsNotice) { Link.rightsNotice = false; confirm(getString(R.string.link_title), getString(R.string.link_rights_note), noCancel = true) {} }
    Link.approvals().forEach { approvalPrompt(it) }
    Link.rights.pending().forEach { rightPrompt(it) }
}

/**
 * "<device> asks for <right>": Refuse (the focus, on a TV), Always refuse, Allow once, Always allow. Closed without an
 * answer, the request waits (Settings > Linked devices > the device) until it expires.
 */
fun MainActivity.rightPrompt(p: LinkRights.Pending) {
    if (!shown.add(p.key)) return
    var panel: SidePanel? = null
    fun answer(a: Answer) { if (!Link.answerRight(p.key, a)) toast(getString(R.string.link_request_gone)) ; refreshPanels() }
    // a device below this one in the priorities asking to take its stream over: yes is for this once
    val items = if (p.yieldOnly) listOf(
        MenuItem(getString(R.string.link_prio_yield_sub), info = true),
        MenuItem(getString(R.string.link_refuse)) { answer(Answer.REFUSE) },
        MenuItem(getString(R.string.link_allow)) { answer(Answer.ONCE) },
    ) else listOf(
        MenuItem(rightSub(p.right), info = true),
        MenuItem(getString(R.string.link_refuse)) { answer(Answer.REFUSE) },
        MenuItem(getString(R.string.link_right_never)) { answer(Answer.REFUSE_ALWAYS) },
        MenuItem(getString(R.string.link_right_once)) { answer(Answer.ONCE) },
        MenuItem(getString(R.string.link_right_always)) { answer(Answer.ALWAYS) },
    )
    panel = SidePanel(this, Link.askText(p, deviceLabel(p.id)), items, initial = 1).decidedHere().also {
        it.onClose = { shown -= p.key }
        it.show()
    }
    // a request answered nowhere goes when it expires
    com.thoxy.teluma.App.main.postDelayed({ if (p.key in shown && Link.rights.pending().none { it.key == p.key }) panel?.close() },
        (p.until - com.thoxy.teluma.feature.link.LinkClock.now()).coerceAtLeast(1_000))
}

/**
 * A device heard for the first time: Home device (everything but managing this one), Guest (watch parties; the rest
 * asked each time), Custom (every right asked, then chosen one by one), Refuse. A device of a version without keys: a
 * one-time question, home device or not.
 */
fun MainActivity.approvalPrompt(e: LinkRights.Entry) {
    if (!shown.add("new/" + e.id)) return
    val peer = Link.peers[e.id]
    if (e.said == null && peer?.dk == null) {
        confirm(getString(R.string.link_new_device, deviceLabel(e.id)), getString(R.string.link_old_version, deviceLabel(e.id)), getString(R.string.link_preset_home),
            onCancel = { shown -= "new/" + e.id; Link.refuseDevice(e.id); refreshPanels() }, negative = getString(R.string.link_refuse)) {
            shown -= "new/" + e.id; Link.approve(e.id, LinkRights.HOME); refreshPanels()
        }
        return
    }
    val items = listOf(
        MenuItem(getString(R.string.link_preset_home), getString(R.string.link_preset_home_sub), icon = R.drawable.ic_tv) { Link.approve(e.id, LinkRights.HOME); refreshPanels() },
        MenuItem(getString(R.string.link_preset_guest), getString(R.string.link_preset_guest_sub), icon = R.drawable.ic_party) { Link.approve(e.id, LinkRights.GUEST); refreshPanels() },
        MenuItem(getString(R.string.link_preset_custom), getString(R.string.link_preset_custom_sub)) {
            Link.approve(e.id, Right.entries.associateWith { Choice.ASK }); rightsPage(e.id)
        },
        MenuItem(getString(R.string.link_refuse)) { Link.refuseDevice(e.id); refreshPanels() },
    )
    SidePanel(this, getString(R.string.link_new_device, deviceLabel(e.id)), items, initial = 1).decidedHere().also {
        // decided meanwhile somewhere else (an admin of the group, from another device): nothing left to ask
        val decided = { p: SidePanel -> { if (Link.rights.entry(e.id)?.state != LinkRights.State.PENDING) p.close() } }(it)
        Link.listeners += decided
        it.onClose = { shown -= "new/" + e.id; Link.listeners -= decided }
        it.show()
    }
}

/**
 * Does [then] once this device may do what needs [right] on [peer]: at once when allowed; after asking there (a
 * waiting state meanwhile) when it is to be asked; said refused otherwise. [done] gets the outcome either way.
 */
fun MainActivity.needRight(peer: Link.Peer, right: Right, done: (Boolean) -> Unit = {}, then: () -> Unit) {
    var wait: android.app.Dialog? = null
    Link.withRight(peer, right, asking = { wait = progress(getString(R.string.link_asking, peer.name.ifBlank { "?" }, getString(Link.rightName(right)))) }) { ok ->
        wait?.dismiss()
        done(ok)
        if (ok) then() else toast(getString(R.string.link_right_refused, peer.name.ifBlank { "?" }, getString(Link.rightName(right))))
    }
}

/**
 * Settings > Linked devices > a device: what it may do here (each right Allow / Ask / Refuse), its requests, what this
 * device may do there (a right to be asked: asked on a tap), the devices of it this one manages as its admin, the last
 * decisions, Rename, Revoke all rights, Forget.
 */
fun MainActivity.rightsPage(id: String) {
    val build: () -> List<MenuItem> = build@{
        val e = Link.rights.entry(id)
        val peer = Link.peers[id]
        val name = peer?.name?.ifBlank { null } ?: e?.alias?.ifBlank { null } ?: e?.name?.ifBlank { null } ?: "?"
        val items = ArrayList<MenuItem>()
        val state = when (e?.state) {
            LinkRights.State.PENDING, null -> getString(R.string.link_state_pending)
            LinkRights.State.REFUSED -> getString(R.string.link_state_refused)
            LinkRights.State.APPROVED -> null
        }
        items += MenuItem(deviceLabel(id), listOfNotNull(state, peer?.let { if (it.online) getString(if (it.onLan) R.string.link_home else R.string.link_away) else getString(R.string.link_offline) }).joinToString(" · "), info = true)
        if (peer != null && com.thoxy.teluma.feature.link.LinkClock.since(peer.forgedAt) < 24 * 3_600_000L) items += MenuItem(getString(R.string.link_key_changed), enabled = false)
        if (e == null || e.state != LinkRights.State.APPROVED) {
            items += MenuItem(getString(R.string.link_preset_home), getString(R.string.link_preset_home_sub), keepOpen = true) { Link.approve(id, LinkRights.HOME); refreshPanels() }
            items += MenuItem(getString(R.string.link_preset_guest), getString(R.string.link_preset_guest_sub), keepOpen = true) { Link.approve(id, LinkRights.GUEST); refreshPanels() }
            if (e?.state != LinkRights.State.REFUSED) items += MenuItem(getString(R.string.link_refuse), keepOpen = true) { Link.refuseDevice(id); refreshPanels() }
        }
        // what it may do here: a tap goes Allow, Ask, Refuse, Allow…
        items += MenuItem(getString(R.string.link_rights_here, name), enabled = false, header = true)
        for (r in Right.entries) {
            val c = e?.choice(r) ?: Choice.ASK
            val once = c == Choice.ASK && Link.rights.hasOnce(id, r)
            items += MenuItem(getString(Link.rightName(r)), choiceName(c) + (if (once) " · " + getString(R.string.link_right_once) else "") + "\n" + rightSub(r), keepOpen = true) {
                Link.setRight(id, r, when (c) { Choice.ALLOW -> Choice.ASK; Choice.ASK -> Choice.REFUSE; Choice.REFUSE -> Choice.ALLOW }); refreshPanels()
            }
        }
        val pend = Link.rights.pending().filter { it.id == id }
        if (pend.isNotEmpty()) {
            items += MenuItem(getString(R.string.link_requests), enabled = false, header = true)
            for (p in pend) items += MenuItem(Link.askText(p, name), keepOpen = true) { rightPrompt(p) }
        }
        // what this device may do there, as its status says (a device of an older version enforces nothing)
        if (peer != null && peer.rightsHere != null) {
            items += MenuItem(getString(R.string.link_rights_there, name), enabled = false, header = true)
            for (r in Right.entries) {
                val c = Link.mayDo(peer, r)
                items += MenuItem(getString(Link.rightName(r)), choiceName(c), keepOpen = true, enabled = c == Choice.ASK) {
                    needRight(peer, r) { toast(getString(R.string.link_right_given, name, getString(Link.rightName(r)))); refreshPanels() }
                }
            }
            if (Link.mayDo(peer, Right.ADMIN) == Choice.ALLOW) items += MenuItem(getString(R.string.link_manage_there, name), keepOpen = true) { adminPage(peer) }
        }
        val hist = e?.history.orEmpty().takeLast(6).reversed()
        if (hist.isNotEmpty()) {
            items += MenuItem(getString(R.string.history), enabled = false, header = true)
            val fmt = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
            for (h in hist) items += MenuItem(historyText(h), fmt.format(java.util.Date(h.at)), info = true)
        }
        items += MenuItem(getString(R.string.link_rename), e?.alias?.ifBlank { null } ?: e?.name, keepOpen = true) {
            editText(getString(R.string.link_rename), e?.alias?.ifBlank { null } ?: name) { v -> Link.rename(id, if (v == e?.name) "" else v); refreshPanels() }
        }
        if (e != null && e.state == LinkRights.State.APPROVED) items += MenuItem(getString(R.string.link_revoke_all), keepOpen = true) {
            confirm(getString(R.string.link_revoke_all), name, getString(R.string.link_revoke_all)) { Link.revoke(id); refreshPanels() }
        }
        items += MenuItem(getString(R.string.link_forget), icon = R.drawable.ic_delete) {
            confirm(getString(R.string.link_forget_q, name), getString(R.string.link_forget_msg), getString(R.string.link_forget)) { Link.forgetDevice(id); refreshPanels() }
        }
        items
    }
    SidePanel(this, deviceLabel(id), build(), builder = build, page = true).decidedHere().show()
}

private fun MainActivity.historyText(h: LinkRights.Event): String {
    val r = h.right?.let { getString(Link.rightName(it)) }
    val w = h.what
    val what = when {
        w == "heard" -> getString(R.string.link_h_heard)
        w == "migrated" -> getString(R.string.link_h_migrated)
        w == "key" -> getString(R.string.link_h_key)
        w == "refused" -> getString(R.string.link_state_refused)
        w == "revoked" -> getString(R.string.link_revoke_all)
        w.startsWith("approved") -> getString(R.string.link_h_approved)
        w.startsWith("set:") -> Choice.of(w.last())?.let { choiceName(it) } ?: w
        w.startsWith("ans:") -> when (Answer.of(w.removePrefix("ans:"))) {
            Answer.REFUSE -> getString(R.string.link_refuse); Answer.REFUSE_ALWAYS -> getString(R.string.link_right_never)
            Answer.ONCE -> getString(R.string.link_right_once); Answer.ALWAYS -> getString(R.string.link_right_always); null -> w
        }
        else -> w
    }
    return if (r != null) "$r: $what" else what
}

/** As the admin of [peer]: the devices it has rights for, and theirs there (sent to it, decided there). */
private fun MainActivity.adminPage(peer: Link.Peer) {
    val build: () -> List<MenuItem> = {
        peer.rg.filterKeys { it != peer.id }.map { (id, letters) ->
            val name = if (id == Link.deviceId) Link.deviceName else Link.peers[id]?.name?.ifBlank { null } ?: Link.rights.entry(id)?.name?.ifBlank { null } ?: id
            MenuItem(name, Right.entries.joinToString(" · ") { r -> getString(Link.rightName(r)) + " " + choiceName(LinkRights.mine(letters, r).let { c -> if (letters.getOrNull(r.ordinal) == 'o') Choice.ASK else c }) }, keepOpen = true) {
                adminDevice(peer, id, name)
            }
        }.ifEmpty { listOf(MenuItem(getString(R.string.link_no_devices), enabled = false)) }
    }
    SidePanel(this, getString(R.string.link_manage_there, peer.name), build(), builder = build, page = true).decidedHere().show()
}

private fun MainActivity.adminDevice(peer: Link.Peer, id: String, name: String) {
    val build: () -> List<MenuItem> = {
        val letters = peer.rg[id] ?: "kkkkk"
        Right.entries.map { r ->
            val c = Choice.of(letters.getOrNull(r.ordinal)?.let { if (it == 'o') 'k' else it } ?: 'k') ?: Choice.ASK
            MenuItem(getString(Link.rightName(r)), choiceName(c), keepOpen = true) {
                val next = when (c) { Choice.ALLOW -> Choice.ASK; Choice.ASK -> Choice.REFUSE; Choice.REFUSE -> Choice.ALLOW }
                val set = LinkRights.decode(letters.map { if (it == 'o') 'k' else it }.joinToString(""))?.toMutableMap() ?: Right.entries.associateWith { Choice.ASK }.toMutableMap()
                set[r] = next
                Link.adminSet(peer, id, "set", LinkRights.encode(set)) { ok -> toast(getString(if (ok) R.string.link_admin_done else R.string.link_no_answer, peer.name)); refreshPanels() }
            }
        } + MenuItem(getString(R.string.link_revoke_all), keepOpen = true) {
            Link.adminSet(peer, id, "revoke") { ok -> toast(getString(if (ok) R.string.link_admin_done else R.string.link_no_answer, peer.name)); refreshPanels() }
        }
    }
    SidePanel(this, "$name · ${peer.name}", build(), builder = build).decidedHere().show()
}

/**
 * Settings > Linked devices > Priorities: the order of the group's devices, the first above the others (it takes the
 * stream of a device below over without asking). A TV moves rows as in the other reorder lists; a touch screen drags
 * them (long press). Moving a device needs the Admin right on it.
 */
fun MainActivity.priorities() {
    val cur = Link.prio?.order.orEmpty()
    val all = (listOf(Link.deviceId) + Link.rights.all().filter { it.state == LinkRights.State.APPROVED }.map { it.id }).distinct()
    val order = (cur.filter { it in all } + all.filter { it !in cur })
    fun label(id: String) = if (id == Link.deviceId) Link.deviceName + " (" + getString(R.string.relay_this) + ")" else deviceLabel(id)
    fun save(o: List<String>) {
        if (o == cur) return
        val lacking = Link.setPriority(o)
        if (lacking.isNotEmpty()) toast(getString(R.string.link_prio_need_admin, lacking.joinToString(", ") { label(it) }))
        refreshPanels()
    }
    // the reorder list of the other settings: OK and the arrows on a TV, a long press and a drag on a touch screen
    reorderPanel(getString(R.string.link_priorities), order.map { ReorderRow(it, label(it)) }) { save(it) }
}

/** The watch party of this device: invites a device of the group (its user accepts there). */
fun MainActivity.partyInvite() {
    val code = Party.code ?: return
    val on = Link.peers.values.filter { it.online }.sortedBy { it.name.lowercase() }
    if (on.isEmpty()) { toast(getString(R.string.link_none_online)); return }
    SidePanel(this, getString(R.string.link_party_invite), on.map { p ->
        MenuItem(p.name.ifBlank { "?" }, icon = if (p.tv) R.drawable.ic_tv else R.drawable.ic_remote) {
            needRight(p, Right.PARTY) { Link.inviteToParty(p, code); toast(getString(R.string.remote_sent, p.name)) }
        }
    }).show()
}
