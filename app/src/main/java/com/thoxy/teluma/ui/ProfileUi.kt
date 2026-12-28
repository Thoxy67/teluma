package com.thoxy.teluma.ui

import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.feature.Profiles

/**
 * "Who is watching?": the profiles, the one in use marked. [must]: at the start of the app, nothing else is reached
 * before a choice; [then] once it is made (the interface is already the chosen one's).
 */
fun MainActivity.chooseProfile(must: Boolean = false, then: () -> Unit = {}) {
    var chosen = false
    lateinit var panel: SidePanel
    fun pick(p: Profiles.Profile) = withPin(App.prefs.parental && p.pin && (must || p.id != Profiles.current), cancelled = {}) {
        chosen = true
        panel.close()
        if (p.id == Profiles.current) then() else useProfile(p.id, then.takeIf { must })
    }
    panel = SidePanel(this, getString(R.string.pf_who), Profiles.all.map { p ->
        MenuItem(p.name, if (p.pin) getString(R.string.pf_pin_on) else null, checked = p.id == Profiles.current, keepOpen = true) { pick(p) }
    }, initial = Profiles.all.indexOfFirst { it.id == Profiles.current })
    if (must) panel.onClose = { if (!chosen) finish() }
    panel.show()
}

/** Profile [id] takes over: what plays stops where it is, and the interface starts again with its lists. */
fun MainActivity.useProfile(id: Int, then: (() -> Unit)? = null) {
    savePosition()
    stopPlayback()
    Profiles.switch(id) {
        com.thoxy.teluma.feature.HomeRows.progressChanged()
        Repo.load(Repo.playlist?.id ?: App.prefs.playlistId) {
            if (isDestroyed) return@load
            toast(getString(R.string.pf_now, Profiles.name))
            if (then != null) then() else restartUi(update = false)
        }
    }
}
