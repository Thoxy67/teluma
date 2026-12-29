package com.thoxy.teluma.ui

import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.feature.link.Link
import com.thoxy.teluma.util.dp

// Phones and tablets beside a TV of the group (docs/link.md): what the TV plays, one tap from its remote.

/** TVs of the group that play something now (online, a stream that opened), by name */
internal fun tvsPlaying(): List<Pair<Link.Peer, com.thoxy.teluma.feature.link.Slots.Hold>> =
    // what a TV plays is seen with the right to take it over (docs/link.md, "Rights")
    Link.peers.values.filter { it.tv && it.online && Link.mayDo(it, com.thoxy.teluma.feature.link.Right.TAKE) == com.thoxy.teluma.feature.link.Choice.ALLOW }.mapNotNull { p -> p.holds.firstOrNull { !it.pending && it.id != Link.EXTERNAL }?.let { p to it } }
        .sortedBy { it.first.name.lowercase() }

/**
 * The "TV now" bar above the navigation (phones and tablets): "Living-room TV · TF1", the remote, and "Watch here" when
 * the TV is on this network and its stream can be relayed; two TVs playing: how many, and the remote opens a choice.
 * Shown on the sections only, never on a TV layout, the remote or the player; closed by its × until that TV plays
 * something else.
 */
@android.annotation.SuppressLint("ViewConstructor")
class TvNowBar(private val act: MainActivity) : LinearLayout(act) {
    private val title = act.text(null, 14f, M.TEXT, bold = true)
    private val sub = act.text(null, 12.5f, M.TEXT2)
    private val watch = ImageView(act)
    private val update: () -> Unit = { App.main.post { refresh() } }
    /** what the bar was closed on: the TV and its stream's stamp */
    private var dismissed: String? = null
    /** the navigation shows (a section is on top) */
    var allowed = false; set(v) { field = v; refresh() }

    init {
        orientation = HORIZONTAL
        gravity = android.view.Gravity.CENTER_VERTICAL
        background = M.round(M.RAISED, 20f)
        setPaddingRelative(dp(14),dp(6), dp(6), dp(6))
        addView(ImageView(act).apply { setImageResource(R.drawable.ic_tv); setColorFilter(M.TEXT) }, LayoutParams(dp(22), dp(22)))
        val texts = LinearLayout(act).apply { orientation = VERTICAL; setPaddingRelative(dp(12),0, dp(8), 0); addView(title); addView(sub) }
        addView(texts, LayoutParams(0, -2, 1f))
        watch.apply {
            setImageResource(R.drawable.ic_live); setColorFilter(M.TEXT); setPadding(dp(12), dp(12), dp(12), dp(12))
            contentDescription = act.getString(R.string.watch_what)
            background = M.ripple(M.round(0, 20f), 20f)
            setOnClickListener { tvsPlaying().singleOrNull()?.let { (p, h) -> act.watchThrough(p, h) } }
        }
        addView(watch, LayoutParams(dp(48), dp(48)))
        addView(act.pillButton(act.getString(R.string.remote_title), primary = true) { act.openRemote() }, LayoutParams(-2, dp(48)))
        addView(ImageView(act).apply {
            setImageResource(R.drawable.ic_cancel); setColorFilter(M.TEXT2); setPadding(dp(12), dp(12), dp(12), dp(12))
            contentDescription = act.getString(android.R.string.cancel)
            background = M.ripple(M.round(0, 20f), 20f)
            setOnClickListener { dismissed = key(); refresh() }
        }, LayoutParams(dp(48), dp(48)))
        isClickable = true
        setOnClickListener { act.openRemote() }
        refresh()
    }

    /** the colours changed */
    fun paint() { background = M.round(M.RAISED, 20f); title.setTextColor(M.TEXT); sub.setTextColor(M.TEXT2) }

    private fun key() = tvsPlaying().joinToString(",") { "${it.first.id}/${it.second.ts}" }

    fun refresh() {
        val l = if (act.isTv || !Link.enabled) emptyList() else tvsPlaying()
        val show = allowed && l.isNotEmpty() && key() != dismissed && act.top !is RemoteScreen
        visibility = if (show) View.VISIBLE else View.GONE
        if (!show) return
        if (l.size == 1) {
            val (p, h) = l[0]
            title.text = p.name.ifBlank { "TV" }
            sub.text = h.title.ifBlank { act.getString(if (p.onLan) R.string.link_home else R.string.link_away) }
            watch.visibility = if (p.watchable && Link.relayable(h)) View.VISIBLE else View.GONE
        } else {
            title.text = act.getString(R.string.tvnow_tvs_playing, l.size)
            sub.text = l.joinToString(" · ") { it.first.name }
            watch.visibility = View.GONE
        }
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); Link.listeners += update; refresh() }
    override fun onDetachedFromWindow() { super.onDetachedFromWindow(); Link.listeners -= update }
}

/** Settings > Linked devices > at start, when a TV of the group plays: 0 ask, 1 open its remote, 2 nothing */
internal var remoteOnLaunch: Int
    get() = App.prefs.i("remote_on_launch", 0)
    set(v) = App.prefs.setI("remote_on_launch", v)

/** the TVs (and their streams' stamps) the launch question was already asked about, in this process */
private val asked = HashSet<String>()

/**
 * At launch on a phone or tablet: once what the group plays is known (3 s at most), a TV that plays is offered as a
 * remote ([remoteOnLaunch]), remote mode is restored if it was on lately (and that TV is there), and only then does
 * the last channel start here, unless a TV of the group plays (nothing then starts beside it, or over its limit).
 */
fun MainActivity.launchWithTv(autoplay: () -> Unit) {
    if (isTv || !Link.enabled) { autoplay(); return }
    Link.whenSynced(3_000) {
        if (isDestroyed) return@whenSynced
        val was = RemoteMode.target
        RemoteModeStore.restore()
        val l = tvsPlaying()
        val choice = remoteOnLaunch
        // the remote mode of the last session, restored (that TV is heard): its remote, as it was left
        RemoteMode.target?.takeIf { was == null && playing == null }?.let { t -> push(RemoteScreen(this, t)); return@whenSynced }
        if (RemoteMode.target != null || l.isNotEmpty() && choice != 2) {
            // a TV plays (or this device is its remote): nothing starts here on its own
            if (playing != null || l.isEmpty()) return@whenSynced
            val k = l.joinToString(",") { "${it.first.id}/${it.second.ts}" }
            if (!asked.add(k)) return@whenSynced
            if (choice == 1 && l.size == 1) { push(RemoteScreen(this, l[0].first.id)); return@whenSynced }
            launchSheet(l)
            return@whenSynced
        }
        autoplay()
    }
}

private fun MainActivity.launchSheet(l: List<Pair<Link.Peer, com.thoxy.teluma.feature.link.Slots.Hold>>) {
    val items = ArrayList<MenuItem>()
    for ((p, h) in l) {
        items += MenuItem(getString(R.string.tvnow_control, p.name.ifBlank { "TV" }), h.title, icon = R.drawable.ic_remote) {
            RemoteMode.set(p.id); push(RemoteScreen(this, p.id))
        }
        if (p.watchable && Link.relayable(h)) items += MenuItem(getString(R.string.watch_what), "${p.name} · ${h.title}", icon = R.drawable.ic_live) { watchThrough(p, h) }
    }
    items += MenuItem(getString(R.string.tvnow_else), icon = R.drawable.ic_play_arrow) {}
    // the same next time, without asking (Settings > Linked devices changes it back)
    items += MenuItem(getString(R.string.tvnow_remember), getString(R.string.remote_launch), icon = R.drawable.ic_remote) {
        remoteOnLaunch = 1; RemoteMode.set(l[0].first.id); push(RemoteScreen(this, l[0].first.id))
    }
    val (p, h) = l[0]
    SidePanel(this, if (l.size == 1) getString(R.string.tvnow_playing, p.name.ifBlank { "TV" }, h.title) else getString(R.string.tvnow_tvs_playing, l.size), items).show()
}

/**
 * Remote mode kept across a restart (REMOTE-UX-03): the TV and when it was set; restored at launch only if it is under
 * 12 h old and that TV is heard ([launchWithTv]). The last channel never starts here while the mode is on.
 */
object RemoteModeStore {
    fun save(id: String?) = App.prefs.setText("remote_target", if (id == null) "" else "$id:${System.currentTimeMillis()}")
    fun restore() {
        if (RemoteMode.target != null) return
        val v = App.prefs.text("remote_target")
        val id = v.substringBefore(':').ifEmpty { return }
        val at = v.substringAfter(':', "").toLongOrNull() ?: return
        if (System.currentTimeMillis() - at in 0..12 * 3_600_000L && Link.peers[id]?.online == true) RemoteMode.set(id)
    }
}
