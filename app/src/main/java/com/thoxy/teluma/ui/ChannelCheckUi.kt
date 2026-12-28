package com.thoxy.teluma.ui

import com.thoxy.teluma.R
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.feature.ChannelCheck

/** The channels [list] checked one by one: how far it is, those that send nothing, and hiding them in one go. */
internal fun MainActivity.checkChannels(list: List<Channel>) {
    val l = list.filter { !Repo.lockedRaw(it) }
    if (l.isEmpty()) return
    // what plays would take the account's place, or lose it
    confirm(getString(R.string.cc_title), getString(R.string.cc_msg, resources.getQuantityString(R.plurals.n_channels, l.size, l.size)), getString(R.string.cc_start)) {
        closeAllPanels()
        stopPlayback()
        var last = 0L
        val check = ChannelCheck(l) {
            // a row a second at most: a list drawn again for each channel would lose its place
            val t = android.os.SystemClock.elapsedRealtime()
            if (t - last > 900 || last == 0L) { last = t; refreshPanels() }
        }
        val build = {
            val dead = check.dead
            listOfNotNull(
                MenuItem("${check.done} / ${l.size}", if (check.gaveUp) getString(R.string.cc_gave_up) else getString(R.string.cc_dead, dead.size), keepOpen = true) {},
                if (check.running) MenuItem(getString(R.string.cc_stop), keepOpen = true) { check.stop() } else null,
                if (dead.isEmpty()) null else MenuItem(getString(R.string.cc_hide, dead.size), keepOpen = !check.running) {
                    check.stop()
                    val pl = Repo.playlist?.id ?: -1
                    Repo.setFlagsNow("hide", dead.map { (if (it.pl != 0L) it.pl else pl) to "c:" + it.key }, true)
                    Repo.reload()
                    closeAllPanels()
                    toast(getString(R.string.done))
                },
            ) + dead.map { c -> MenuItem(c.name, row = true, keepOpen = true) { if (!check.running) { closeAllPanels(); playChannel(c, Repo.groupOf(c) ?: Repo.allGroup); if (top?.isPlayer != true) push(player()) } } }
        }
        val panel = SidePanel(this, getString(R.string.cc_title), build(), builder = build)
        panel.onClose = { check.stop() }
        check.start()
        panel.show()
        // the last channel's row, whatever the pace above
        val end = object : Runnable { override fun run() { if (!panelOpen(panel)) return; refreshPanels(); if (check.running) com.thoxy.teluma.App.main.postDelayed(this, 1_500) } }
        com.thoxy.teluma.App.main.postDelayed(end, 1_500)
    }
}
