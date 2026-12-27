package com.thoxy.teluma.ui

import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Epg
import com.thoxy.teluma.data.Group
import com.thoxy.teluma.data.Program
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.player.Playing
import com.thoxy.teluma.util.Time

// The sheets of the touch interface for a channel and a programme: the same actions as the menus of the TV guide
// (programEntries, GuideManage), as rows of a SidePanel.

/** Plays [c] and opens the player (touch interface). */
fun MainActivity.watchChannel(c: Channel, g: Group?) {
    playChannel(c, g ?: Repo.groupOf(c) ?: Repo.allGroup)
    if (top?.isPlayer != true) push(player())
}

/**
 * A programme: when and where on top, its description, then what can be done with it (watch, watch from the start,
 * remind, record, My list...).
 */
fun MainActivity.programSheet(c: Channel, p: Program, g: Group?) {
    val now = Time.now()
    var desc: String? = null
    val skip = getString(R.string.g_prog_desc)
    // done most: the large buttons on top, the others as rows
    val first = listOf(R.string.g_watch_start, R.string.g_remind, R.string.g_record, R.string.v_add_mylist).map { getString(it) }
    val build = {
        val l = ArrayList<MenuItem>()
        l += MenuItem(c.name, Time.day(p.start) + "  " + Time.range(p.start, p.stop), info = true)
        if (!desc.isNullOrBlank()) l += MenuItem(desc!!, enabled = false)
        if (p.isNow(now)) l += MenuItem(getString(R.string.v_watch), icon = R.drawable.ic_play_arrow, quick = true) { watchChannel(c, g) }
        programEntries(this, c, p, g, short = false, describe = {}, played = { if (top?.isPlayer != true) push(player()) },
            customRec = { GuideManage(this, null).customRecording(c, p) })
            .filter { it.label != skip && !it.header }
            .forEach { e -> l += MenuItem(e.label, icon = entryIcon(e.label), quick = e.label in first && l.count { it.quick } < 4) { e.action?.invoke() } }
        l
    }
    val panel = SidePanel(this, p.title, build(), builder = build)
    panel.show()
    Epg.description(c, p) { d -> if (!d.isNullOrBlank() && panelOpen(panel)) { desc = d; panel.rebuild() } }
}

private fun MainActivity.entryIcon(label: String): Int = when (label) {
    getString(R.string.g_remind) -> R.drawable.ic_bell
    getString(R.string.g_watch_start) -> R.drawable.ic_start
    getString(R.string.g_external) -> R.drawable.ic_external
    getString(R.string.g_record) -> R.drawable.ic_record
    getString(R.string.g_custom_rec) -> R.drawable.ic_dvr
    getString(R.string.rec_series) -> R.drawable.ic_playlist_add
    getString(R.string.rec_series_stop) -> R.drawable.ic_cancel
    getString(R.string.v_add_mylist) -> R.drawable.ic_bookmark_add
    else -> 0
}

/**
 * A channel: watch, its schedule, favourite, block, hide, the channel options of the guide, record what is on.
 * [schedule] opens the channel's programmes where the screen shows them (null: no such row).
 */
fun MainActivity.channelSheet(c: Channel, g: Group?, schedule: (() -> Unit)? = null) {
    val manage = GuideManage(this, null)
    val build = {
        val ch = Repo.allChannels.firstOrNull { it.same(c) } ?: c
        val locked = Repo.hasLock(ch)
        val now = Epg.now(ch)
        listOfNotNull(
            now?.let { MenuItem(it.title, Time.range(it.start, it.stop), info = true) },
            MenuItem(getString(R.string.v_watch), icon = R.drawable.ic_play_arrow, quick = true) { watchChannel(ch, g) },
            schedule?.let { MenuItem(getString(R.string.m_schedule), icon = R.drawable.ic_calendar, quick = true) { it() } },
            MenuItem(getString(if (ch.fav) R.string.g_fav_remove else R.string.g_fav_add), icon = if (ch.fav) R.drawable.ic_star else R.drawable.ic_star_border, keepOpen = true, checked = ch.fav, quick = true, short = getString(R.string.g_favorites)) {
                Haptics.done(window.decorView); Repo.toggleFav(ch); toast(getString(if (ch.fav) R.string.g_fav_added else R.string.g_fav_removed)); refreshPanels()
            },
            now?.let { p -> MenuItem(getString(R.string.g_record), icon = R.drawable.ic_record, quick = true) { recordNow(ch, p) } },
            now?.let { p -> MenuItem(getString(R.string.v_add_mylist), icon = R.drawable.ic_bookmark_add) { toggleMyList(com.thoxy.teluma.feature.MyList.entryOf(ch, p)) } },
            MenuItem(getString(if (locked) R.string.g_unlock_ch else R.string.g_lock_ch), icon = if (locked) R.drawable.ic_lock_open else R.drawable.ic_lock, keepOpen = true) {
                manage.toggleLock(ch); App.main.postDelayed({ refreshPanels() }, 400)
            },
            MenuItem(getString(R.string.g_hide_ch), icon = R.drawable.ic_hide) { manage.hide(ch) },
            MenuItem(getString(R.string.g_ch_options), icon = R.drawable.ic_ch_options) {
                withPin(App.prefs.parental && App.prefs.pinChannelOpts) { manage.channelOptions(ch) }
            },
        )
    }
    SidePanel(this, c.name, build(), builder = build).show()
}

/** What the player shows of a live channel: the channel, then the programme on now. */
fun liveTitle(p: Playing?): Pair<String, String> {
    val c = p?.channel ?: return (p?.title ?: "") to (p?.subtitle ?: "")
    val prog = if (p.kind == Playing.CATCHUP) p.program else Epg.now(c)
    return c.name to (prog?.title ?: "")
}
