package com.thoxy.teluma.ui

import com.thoxy.teluma.util.Lang
import android.os.Build
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Logos
import com.thoxy.teluma.data.Playlist
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.data.Stalker
import com.thoxy.teluma.feature.BackgroundPlayback
import com.thoxy.teluma.feature.Cache
import com.thoxy.teluma.feature.PrivateDns
import com.thoxy.teluma.feature.Recorder
import com.thoxy.teluma.feature.Reminders
import com.thoxy.teluma.player.Engine
import com.thoxy.teluma.player.QuickStart
import com.thoxy.teluma.player.SoundFx
import com.thoxy.teluma.util.Time

/** The rows [q] names, in any order of its words, accents and case aside: those that begin with it first, then by label, value and path. */
internal fun match(l: List<SettingsMenu.Hit>, q: String): List<SettingsMenu.Hit> {
    val words = com.thoxy.teluma.data.SportDetect.fold(q).split(' ').filter { it.isNotEmpty() }
    if (words.isEmpty()) return emptyList()
    fun rank(h: SettingsMenu.Hit): Int {
        val label = com.thoxy.teluma.data.SportDetect.fold(h.label)
        return when {
            words.all { it in label } -> if (label.trim().startsWith(words[0])) 0 else 1
            words.all { it in label || it in com.thoxy.teluma.data.SportDetect.fold((h.value ?: "") + " " + h.path) } -> 2
            else -> -1
        }
    }
    return l.map { it to rank(it) }.filter { it.second >= 0 }.sortedBy { it.second }.map { it.first }.take(60)
}

/** An address as a settings row shows it: without the password it may carry (user:password@…, …&password=…, …&token=…). */
internal fun shownUrl(u: String): String = u
    .replace(Regex("(://[^/@:]*:)[^/@]+@"), "$1••••@")
    .replace(Regex("([?&](?:password|pass|pwd|token|key|api_key|apikey)=)[^&#]+", RegexOption.IGNORE_CASE), "$1••••")

/**
 * Settings, organised like the reference IPTV app: root list -> section panels -> sub-pages / choices.
 * Everything is available (no premium tier).
 * Options needing a newer Android are shown greyed out with the required version.
 */
class SettingsMenu(private val act: MainActivity) {
    private val p = App.prefs
    private fun s(id: Int) = act.getString(id)
    private fun s(id: Int, vararg a: Any) = act.getString(id, *a)
    private fun onOff(b: Boolean) = s(if (b) R.string.on else R.string.off)

    /** focus of the next panel opened (reopening a path after the interface was rebuilt), -1 = its usual focus */
    private var nextFocus = -1
    private fun panel(title: String, build: () -> List<MenuItem>) {
        found?.let { it.enter(title, build); return }
        SidePanel(act, title, build(), builder = build, initial = nextFocus.also { nextFocus = -1 }, page = true).show()
    }

    // ---- search (Teluma addition): every page is built once without being shown, and its rows listed

    /** a row of the settings: [path] the pages that lead to it, [open] shows its page with the row [at] focused */
    class Hit(val label: String, val value: String?, val path: String, val at: Int, val open: () -> Unit)

    private inner class Finder(val hits: ArrayList<Hit> = ArrayList()) {
        /** the pages being read, from the root, and how the last one opens */
        private val path = ArrayList<String>()
        private var how: () -> Unit = {}
        val pages = java.util.IdentityHashMap<MenuItem, () -> Unit>()
        fun enter(title: String, build: () -> List<MenuItem>) {
            if (path.size > 3 || title in path) return
            path += title
            val open = how
            for ((i, m) in build().withIndex()) {
                if (m.header || m.label.isEmpty() || m.action == null) continue
                hits += Hit(m.label, m.value, path.drop(1).joinToString("  ›  "), i, open)
                val go = pages[m] ?: continue
                how = go
                go()
            }
            path.removeAt(path.size - 1)
        }
    }
    private var found: Finder? = null

    /** Every row of the settings a search can reach now: not those behind a PIN that was not given. */
    fun index(): List<Hit> {
        val f = Finder()
        found = f
        try { f.enter(s(R.string.settings)) { rootItems() } } finally { found = null }
        return f.hits
    }

    private fun search() = act.editText(s(R.string.st_search), "", hint = s(R.string.st_search_hint), go = s(R.string.g_search)) { q ->
        if (q.isBlank()) return@editText
        val l = match(index(), q)
        if (l.isEmpty()) { act.toast(s(R.string.st_search_none)); return@editText }
        SidePanel(act, q.trim(), l.map { h -> MenuItem(h.label, h.path.ifEmpty { null }, keepOpen = true) {
            if (h.path.isEmpty()) rootItems().firstOrNull { it.label == h.label }?.action?.invoke()
            else { nextFocus = h.at; h.open(); nextFocus = -1 }
        } }, page = true).show()
    }

    /**
     * A theme colour changed: the reference rebuilds its screens and comes back to Settings > Appearance > Theme
     * colours, on the row that was changed.
     */
    private fun themeChanged(row: Int) {
        act.restartUi(update = false)
        val m = SettingsMenu(act)
        // touch interface: the settings are a section of their own
        if (act.isTv) { m.nextFocus = m.rootItems().indexOfFirst { it.label == s(R.string.st_appearance) }; m.open() } else act.openSection(Section.SETTINGS)
        // the row of the theme colours, one lower on touch screens (Colours before it)
        m.nextFocus = if (act.isTv) 6 else 7; m.appearance()
        m.nextFocus = row; m.themeColors()
    }

    /** switch row: stays open, flips in place */
    private fun sw(label: Int, get: () -> Boolean, set: (Boolean) -> Unit, sub: String? = null, after: (() -> Unit)? = null) =
        MenuItem(s(label), sub, keepOpen = true, switch = get()) { set(!get()); after?.invoke() }

    /** choice row: value under the label, opens the list of choices */
    private fun <V> choice(label: Int, values: List<V>, current: V, name: (V) -> String, note: Int = 0, swatch: ((V) -> Int)? = null, set: (V) -> Unit) =
        MenuItem(s(label), if (current in values) name(current) else current.toString(), keepOpen = true) {
            SidePanel(act, s(label), values.map { v -> MenuItem(name(v), checked = v == current, swatch = swatch?.invoke(v)) { set(v) } } +
                (if (note != 0) listOf(MenuItem(s(note), enabled = false)) else emptyList())).show()
        }

    private fun page(label: Int, value: String? = null, open: () -> Unit) = MenuItem(s(label), value, keepOpen = true) { open() }
        .also { found?.pages?.put(it, open) }
    /** a row that opens something of its own (not read by the search) */
    private fun plain(label: Int, value: String? = null, open: () -> Unit) = MenuItem(s(label), value, keepOpen = true) { open() }
    private fun header(id: Int) = MenuItem(s(id), enabled = false, header = true)

    /** greyed out on systems older than [api] */
    private fun needs(api: Int, item: MenuItem): MenuItem =
        if (Build.VERSION.SDK_INT >= api) item else MenuItem(item.label, s(R.string.needs_android, androidName(api)), enabled = false, switch = item.switch)

    private fun androidName(api: Int) = when (api) { 26 -> "8"; 27 -> "8.1"; 28 -> "9"; 29 -> "10"; 30 -> "11"; 31 -> "12"; 32 -> "12L"; 33 -> "13"; 34 -> "14"; 35 -> "15"; else -> "API $api" }

    private fun guarded(flag: Boolean, then: () -> Unit) {
        // (a search neither asks for the PIN nor tells what is behind it)
        if (found != null && p.parental && flag && p.pin.isNotEmpty()) return
        act.withPin(p.parental && flag) { then() }
    }

    /** a password in a row: that there is one, not which */
    private fun hiddenText(v: String) = if (v.isEmpty()) v else "••••••••"

    /** what [later] read last */
    private val known = HashMap<String, Any>()

    /**
     * What a row shows of the database, read off the UI thread (a list of 300,000 rows takes seconds): what is known now,
     * null the first time; the panels are shown again when the reading brings something else.
     */
    @Suppress("UNCHECKED_CAST")
    private fun <V : Any> later(key: String, read: () -> V): V? {
        App.io.execute {
            val v = try { read() } catch (e: Exception) { android.util.Log.w("Teluma", "settings $key: $e"); return@execute }
            App.main.post { if (known.put(key, v) != v) act.refreshPanels() }
        }
        return known[key] as V?
    }

    /** the space between two cards of a page */
    private val GAP = MenuItem("", header = true)

    // ------------------------------------------------------------------ root

    fun open() = guarded(p.pinSettings) {
        // the first page, the search one key above it
        if (nextFocus < 0) nextFocus = 1
        panel(s(R.string.settings)) { rootItems() }
    }

    /** The sections of the settings (the root list; the touch interface shows them as a page of its own). */
    fun rootItems(): List<MenuItem> = listOfNotNull(
        MenuItem(s(R.string.st_search), icon = R.drawable.ic_search, keepOpen = true) { search() },
        // Teluma addition: one touch away once there are several
        if (com.thoxy.teluma.feature.Profiles.several) plain(R.string.pf_title, com.thoxy.teluma.feature.Profiles.name) { act.chooseProfile() } else null,
        page(R.string.st_general) { general() },
        page(R.string.playlists_menu) { guarded(p.pinPlaylists) { playlists() } },
        // Teluma addition
        plain(R.string.link_title) { LinkSettings(act).open() },
        page(R.string.st_epg) { guarded(p.pinEpg) { epg() } },
        // Teluma addition
        plain(R.string.sport) { SportSettings(act).open() },
        page(R.string.st_appearance) { appearance() },
        page(R.string.st_playback) { playback() },
        // the keys of a remote control: only the TV interface reads them
        if (act.isTv) page(R.string.st_remote) { remote() } else null,
        page(R.string.st_parental) { guarded(true) { parental() } },
        page(R.string.st_advanced) { advanced() },
        page(R.string.about) { about() },
    )

    // ------------------------------------------------------------------ General

    private fun general() = panel(s(R.string.st_general)) {
        // same rows, order and defaults as the reference General page; starting with the device is a TV's business
        (if (!act.isTv) emptyList() else listOf(
            sw(R.string.t_boot_start, { p.bootStart }, { p.bootStart = it }, after = { if (p.bootStart) allowBackgroundStart() }),
            sw(R.string.t_wake_start, { p.wakeStart }, { p.wakeStart = it }, sub = s(R.string.t_may_not_work), after = { if (p.wakeStart) allowBackgroundStart() }),
        )) + listOf(
            page(R.string.sm_title, s(StartMode.label(StartMode.mode))) { startPage() },
            dep(act.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE),
                if (act.isTv) sw(R.string.t_pip_home, { p.pipHome }, { p.pipHome = it })
                else sw(R.string.t_pip_leave, { BackgroundPlayback.pipOnLeave }, { BackgroundPlayback.pipOnLeave = it; act.updatePip() })),
        ) + (
            // Teluma addition, phones and tablets: the sound goes on with the app hidden or the screen off
            if (act.isTv) emptyList()
            else listOf(sw(R.string.t_bg_audio, { BackgroundPlayback.enabled }, { BackgroundPlayback.set(act, it) }, sub = s(R.string.t_bg_audio_sub)))
        ) + listOf(
            sw(R.string.t_exit_confirm, { p.exitConfirm }, { p.exitConfirm = it }),
            page(R.string.pf_title, com.thoxy.teluma.feature.Profiles.name) { profiles() },
            MenuItem(s(R.string.t_incognito), act.incognitoLabel(), keepOpen = true) { act.incognitoPanel() },
            GAP,
            MenuItem(s(R.string.user_agent), p.userAgent.ifBlank { s(R.string.t_not_set) }, keepOpen = true) {
                act.editText(s(R.string.user_agent), p.userAgent) { v -> p.userAgent = v; act.refreshPanels() }
            },
            MenuItem(s(R.string.t_udp_proxy), p.udpProxy.ifBlank { s(R.string.t_not_set) }, keepOpen = true) {
                act.editText(s(R.string.t_udp_proxy), p.udpProxy, hint = "192.168.1.10:4022") { v -> p.udpProxy = v; act.refreshPanels() }
            },
            GAP,
            MenuItem(s(R.string.t_backup), keepOpen = true) { act.exportBackup() },
            page(R.string.bk_auto, com.thoxy.teluma.feature.AutoBackup.days.let { if (it == 0) s(R.string.off) else act.resources.getQuantityString(R.plurals.n_days, it, it) }) { guarded(true) { autoBackup() } },
            MenuItem(s(R.string.restore), keepOpen = true) { act.restoreBackup() },
        ) + (
            // Teluma addition, after the reference's rows: only where the system has home screen rows (Android TV 8+)
            if (com.thoxy.teluma.feature.HomeRows.supported(act)) listOf(GAP, sw(R.string.t_home_rows, { com.thoxy.teluma.feature.HomeRows.enabled },
                { com.thoxy.teluma.feature.HomeRows.enabled = it }, sub = s(R.string.t_home_rows_sub)))
            else emptyList())
    }

    /** Profiles: who there is, what each may be, and whether the app asks at its start. */
    private fun profiles() = panel(s(R.string.pf_title)) {
        val pf = com.thoxy.teluma.feature.Profiles
        pf.all.map { x -> MenuItem(x.name, if (x.id == pf.current) s(R.string.pf_in_use) else if (x.pin) s(R.string.pf_pin_on) else null, keepOpen = true) { act.withPin(p.parental && x.pin) { profile(x.id) } } } +
            MenuItem(s(R.string.pf_add), keepOpen = true) { act.editText(s(R.string.pf_add), "", hint = s(R.string.wz_name)) { v -> if (v.isNotBlank()) { pf.add(v.trim()); act.refreshPanels() } } } + GAP +
            dep(pf.several, sw(R.string.pf_ask, { pf.ask }, { pf.ask = it })) + MenuItem(s(R.string.pf_note), enabled = false)
    }

    private fun profile(id: Int) {
        val pf = com.thoxy.teluma.feature.Profiles
        fun now() = pf.all.firstOrNull { it.id == id }
        panel(now()?.name ?: return) {
            val x = now() ?: return@panel emptyList()
            listOfNotNull(
                if (id == pf.current) null else MenuItem(s(R.string.pf_use)) { act.useProfile(id) },
                MenuItem(s(R.string.wz_name), x.name, keepOpen = true) { act.editText(s(R.string.wz_name), x.name) { v -> if (v.isNotBlank()) { pf.change(x, name = v.trim()); act.refreshPanels() } } },
                dep(p.parental && p.pin.isNotEmpty(), sw(R.string.pf_pin, { now()?.pin == true }, { on -> now()?.let { pf.change(it, pin = on) } }, sub = s(R.string.pf_pin_sub))),
                if (id == 0 || id == pf.current) null else MenuItem(s(R.string.delete), keepOpen = true) {
                    act.confirm(s(R.string.pf_delete_q, x.name), s(R.string.pf_delete_msg), s(R.string.delete)) { pf.delete(x) { act.refreshPanels() }; act.closeTopPanel() }
                },
            )
        }
    }

    private fun startPage() = panel(s(R.string.sm_title)) {
        val now = StartMode.mode
        StartMode.ALL.map { m ->
            val name = if (m == StartMode.CHANNEL) StartMode.fixedName else null
            MenuItem(s(StartMode.label(m)), name, checked = m == now, keepOpen = true) {
                if (m == StartMode.CHANNEL) pickStartChannel() else StartMode.mode = m
            }
        } + GAP + sw(R.string.sm_film, { StartMode.film }, { StartMode.film = it }) + MenuItem(s(R.string.sm_note), enabled = false)
    }

    private fun pickStartChannel() {
        fun take(c: com.thoxy.teluma.data.Channel) { StartMode.setFixed(c); StartMode.mode = StartMode.CHANNEL; act.refreshPanels() }
        act.pickChannel(s(R.string.sm_channel)) { take(it) }
    }

    private fun autoBackup() = panel(s(R.string.bk_auto)) {
        val b = com.thoxy.teluma.feature.AutoBackup
        val net = com.thoxy.teluma.feature.NetStorage
        fun folder(then: () -> Unit) = act.withAllFiles {
            act.push(FilePickerScreen(act, FilePickerScreen.BACKUP, onPick = { d -> act.pop(); b.dir = d; then(); act.refreshPanels() }, onSystem = { act.toast(s(R.string.fp_no_system)) }))
        }
        val state = b.error?.let { s(R.string.bk_auto_failed, it) } ?: if (b.last == 0L) s(R.string.bk_never) else android.text.format.DateUtils.formatDateTime(act, b.last,
            android.text.format.DateUtils.FORMAT_SHOW_DATE or android.text.format.DateUtils.FORMAT_SHOW_TIME or android.text.format.DateUtils.FORMAT_ABBREV_ALL)
        listOf(
            choice(R.string.bk_every, b.DAYS, b.days, { if (it == 0) s(R.string.off) else act.resources.getQuantityString(R.plurals.n_days, it, it) }) { d ->
                if (d > 0 && b.dir == null) folder { b.days = d } else b.days = d
            },
            MenuItem(s(R.string.bk_folder), b.dir?.let { net.label(it) } ?: s(R.string.t_not_set), keepOpen = true) { folder {} },
            choice(R.string.bk_keep, b.KEEP, b.keep, { "$it" }) { b.keep = it },
            MenuItem(s(R.string.bk_note), enabled = false),
            GAP,
            dep(b.dir != null, MenuItem(s(R.string.bk_now), state, keepOpen = true) {
                val wait = act.progress(s(R.string.bk_creating))
                App.io.execute { val ok = b.run(act.applicationContext); App.main.post { wait.dismiss(); act.toast(s(if (ok) R.string.bk_created else R.string.bk_failed)); act.refreshPanels() } }
            }),
        )
    }

    /** Android 10+: starting by itself (boot, wake-up) needs the "display over other apps" access; opens its system page once needed. */
    private fun allowBackgroundStart() {
        if (Build.VERSION.SDK_INT < 29 || android.provider.Settings.canDrawOverlays(act)) return
        try { act.startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:" + act.packageName))) } catch (_: Throwable) {}
    }

    // ------------------------------------------------------------------ Playlists

    fun playlists() = panel(s(R.string.playlists_menu)) {
        val on = Repo.activePlaylists().map { it.id }.toSet()
        val all = Repo.sortPlaylists(Repo.playlists())
        all.map { pl ->
            MenuItem(pl.name, counts(pl), icon = if (pl.id in on) R.drawable.ic_check_circle else 0, keepOpen = true) { playlist(pl) }
        } + listOfNotNull(
            if (all.isEmpty()) null else GAP,
            MenuItem(s(R.string.add_playlist), keepOpen = true) {
                // the reference comes back to this list with the new playlist focused
                act.push(WizardScreen(act, first = false, onAdded = { pl -> act.refreshPanels(); act.focusPanelRow(Repo.sortPlaylists(Repo.playlists()).indexOfFirst { it.id == pl.id }) }))
            },
            // Teluma addition: the playlists from a phone, through a QR code (see PhoneSetup); a TV only, a phone or a
            // tablet is set up on its own screen
            if (act.isTv) MenuItem(s(R.string.ps_phone_setup), s(R.string.ps_phone_setup_sub), keepOpen = true) { act.push(PhoneSetupScreen(act)) } else null,
            // Teluma addition: the playlists of a linked device, given once accepted there (end-to-end encrypted)
            MenuItem(s(R.string.link_pl_import), icon = R.drawable.ic_playlist_add, keepOpen = true) { act.importFromLinked() },
            MenuItem(s(R.string.t_update_all), keepOpen = true) { updateAll(Repo.playlists()) },
        ) + (if (all.size < 2) emptyList() else listOf(
            // the reference shows the order rows once there are two playlists
            page(R.string.t_pl_sort, s(if (p.playlistSort == 1) R.string.g_sort_manual else R.string.g_sort_name)) { playlistSort() },
            MenuItem(s(R.string.t_pl_reorder), keepOpen = true) { reorderPlaylists() },
        ))
    }

    /** "Channels: 60, movies: 28": the counts that are not zero, as on the reference, the first one capitalised (none: no value). */
    private fun counts(pl: Playlist): String? {
        val (ch, mv, se) = later("counts/${pl.id}") { App.db.counts(pl.id) } ?: return null
        val parts = listOfNotNull(s(R.string.wz_channels, ch).takeIf { ch > 0 }, s(R.string.wz_movies, mv).takeIf { mv > 0 }, s(R.string.wz_series, se).takeIf { se > 0 })
        return parts.mapIndexed { i, t -> if (i == 0) t else t.replaceFirstChar { it.lowercase() } }.joinToString(", ").ifEmpty { null }
    }

    /**
     * Playlists sorting, as on the reference: the two choices and, under them, the reorder row (greyed while sorted by
     * name). "By name" closes the panel, "Manual" keeps it open for the reorder row.
     */
    private fun playlistSort() {
        lateinit var panel: SidePanel
        fun items(): List<MenuItem> = listOf(
            MenuItem(s(R.string.g_sort_name), checked = p.playlistSort != 1) { setPlaylistSort(0) },
            MenuItem(s(R.string.g_sort_manual), checked = p.playlistSort == 1, keepOpen = true) { setPlaylistSort(1) },
            MenuItem(s(R.string.t_pl_reorder), enabled = p.playlistSort == 1, row = true, keepOpen = true) { reorderPlaylists() },
        )
        panel = SidePanel(act, s(R.string.t_pl_sort), items(), builder = { items() })
        panel.show()
    }

    private fun setPlaylistSort(v: Int) {
        if (v == p.playlistSort) return
        if (v == 1 && p.playlistOrder.isEmpty()) p.playlistOrder = Repo.sortPlaylists(Repo.playlists()).map { it.id }
        p.playlistSort = v; reloadPlaylists()
    }

    private fun reloadPlaylists() { Repo.playlist?.let { Repo.load(it.id) { act.refreshPanels() } } ?: act.refreshPanels() }

    /**
     * Reorder playlists, as on the reference: the list opens with its first playlist picked up, Up / Down carry it,
     * OK drops it (and picks the focused one up again); the order is applied as it changes and the sorting becomes "Manual".
     */
    private fun reorderPlaylists() {
        val rows = Repo.sortPlaylists(Repo.playlists()).map { ReorderRow(it.id.toString(), it.name) }
        act.reorderPanel(s(R.string.t_pl_reorder), rows, pickFirst = true, rowDp = 43f, frame = 0xFF9B9DA0.toInt(), live = true) { order ->
            p.playlistOrder = order.map { it.toLong() }; p.playlistSort = 1; reloadPlaylists()
        }
    }

    /** "Enable playlist": several playlists can be on at once; one at least stays on. */
    private fun setEnabled(pl: Playlist, on: Boolean) {
        val cur = Repo.activePlaylists().map { it.id }
        val next = if (on) cur + pl.id else cur - pl.id
        if (next.isEmpty()) return
        val primary = if (pl.id == p.playlistId && !on) next.first() else if (cur.isEmpty()) pl.id else p.playlistId
        p.enabledPlaylists = next.toSet() - primary
        p.playlistId = primary
        Repo.load(primary) { act.restartUi() }
    }

    /**
     * New M3U address of a playlist. An address that is really an Xtream Codes account makes the playlist one,
     * kept only when the account loads channels; anything else leaves it the M3U it was given as.
     */
    private fun setM3uAddress(pl: Playlist, url: String) = App.io.execute {
        val id = pl.id
        App.db.updatePlaylistLogin(id, url, pl.user, pl.pass, pl.opts)
        val xt = if (url.startsWith("http", true)) com.thoxy.teluma.data.XtreamDetect.detect(url) else null
        if (xt == null) { App.main.post { act.refreshPanels() }; return@execute }
        App.db.updatePlaylistType(id, Playlist.TYPE_XTREAM)
        App.db.updatePlaylistLogin(id, xt.server, xt.user, xt.pass, pl.opts)
        val oldFormat = p.plStr(id, "xt_format")
        xt.output?.let { p.setXtFormat(id, it) }
        val fresh = App.db.playlists().first { it.id == id }
        App.main.post {
            Repo.sync(fresh, epg = false) { e ->
                App.io.execute {
                    val works = e == null && App.db.counts(id).first > 0
                    if (!works) {
                        p.plPut(id, "xt_format", oldFormat)
                        App.db.updatePlaylistType(id, Playlist.TYPE_M3U); App.db.updatePlaylistLogin(id, url, pl.user, pl.pass, pl.opts) }
                    App.main.post { if (id == Repo.playlist?.id) Repo.load(id); act.refreshPanels() }
                }
            }
        }
    }

    /** One after the other; what went wrong ([failed]) is told at the end, with the playlist's name. */
    private fun updateAll(list: List<Playlist>, failed: List<String> = emptyList()) {
        val pl = list.firstOrNull() ?: run { act.toast(if (failed.isEmpty()) s(R.string.done) else failed.joinToString("\n")); act.refreshPanels(); return }
        Repo.sync(pl, epg = p.epgOnPlaylist) { e -> updateAll(list.drop(1), if (e == null) failed else failed + "${pl.name}: ${e.message ?: e.javaClass.simpleName}") }
    }

    /** One playlist, rows in the reference order. */
    private fun playlist(pl0: Playlist) = panel(pl0.name) {
        val pl = Repo.playlists().firstOrNull { it.id == pl0.id } ?: pl0
        val id = pl.id
        val active = pl.id in Repo.activePlaylists().map { it.id }
        val logos = act.resources.getStringArray(R.array.logo_priority)
        val hours = listOf(0, 2, 4, 8, 16, 24, 48, 72, 96, 120, 144)
        listOfNotNull(
            MenuItem(s(R.string.t_enable_playlist), keepOpen = true, switch = active) { setEnabled(pl, !active) },
            MenuItem(s(R.string.wz_name), pl.name, keepOpen = true) {
                act.editText(s(R.string.wz_name), pl.name) { v -> pl.name = v.ifBlank { pl.name }; userWrite(pl) { act.refreshPanels(); if (active) Repo.reload() } }
            },
            // Teluma addition, linked devices: the account's limit when the provider does not say it (M3U, Stalker; never
            // Jellyfin, which serves as many streams as wanted)
            if (pl.type == Playlist.TYPE_JELLYFIN) null else com.thoxy.teluma.data.Connections.let { c ->
                val hand = c.hand(pl)
                val shown = when {
                    hand == 0 -> s(R.string.conn_unlimited)
                    hand != null -> hand.toString()
                    else -> c.said(pl)?.toString() ?: s(R.string.conn_assumed, com.thoxy.teluma.feature.link.Slots.UNKNOWN)
                }
                MenuItem(s(R.string.link_max_conn), shown + "\n" + s(R.string.link_max_conn_sub), keepOpen = true) {
                    act.editText(s(R.string.link_max_conn), hand?.toString() ?: "", hint = s(R.string.conn_hint)) { v ->
                        c.setHand(pl.id, v.trim().toIntOrNull()?.takeIf { it >= 0 }); com.thoxy.teluma.feature.link.Link.publish(); act.refreshPanels()
                    }
                }
            },
        ) + (if (pl.type != Playlist.TYPE_M3U) emptyList() else listOf(
            // an M3U list has its address right under the name; Xtream / Stalker keep theirs in their own page
            MenuItem(s(R.string.wz_m3u_address), shownUrl(pl.url), keepOpen = true) {
                act.editText(s(R.string.wz_m3u_address), pl.url) { v -> setM3uAddress(pl, v.trim()) }
            },
        )) + (if (!pl.hasTv) emptyList() else listOf(
            MenuItem(s(R.string.epg_sources), act.resources.getQuantityString(R.plurals.n_sources, pl.epgSources().size, pl.epgSources().size), keepOpen = true) { epgSources(pl) },
            // "Default" follows Appearance > Logos: the row shows what it stands for, the choice names it under "Default"
            Logos.playlistPriority(id).let { cur ->
                MenuItem(s(R.string.t_logo_priority), logos[if (cur == Logos.DEFAULT) Logos.priority else cur], keepOpen = true) {
                    SidePanel(act, s(R.string.t_logo_priority), logos.indices.map { v ->
                        MenuItem(logos[v], if (v == Logos.DEFAULT) logos[Logos.priority] else null, checked = v == cur) { Logos.setPlaylistPriority(id, v); if (active) Repo.reload() }
                    }).show()
                }
            },
        )) + (if (pl.isJellyfin) emptyList() else listOf(
            page(R.string.catchup, catchupLabel(id)) { catchup(pl) },
        ) + (if (!com.thoxy.teluma.data.Servers.may(pl)) emptyList() else listOf(
            com.thoxy.teluma.data.Servers.let { srv ->
                MenuItem(s(R.string.srv_backup), srv.inUse(pl)?.let { s(R.string.srv_in_use, it.substringAfter("://")) } ?: srv.of(pl).joinToString(", ") { it.substringAfter("://") }.ifEmpty { s(R.string.t_none) }, keepOpen = true) {
                    act.editText(s(R.string.srv_backup), srv.of(pl).joinToString(" "), hint = s(R.string.srv_hint)) { v -> App.io.execute { srv.set(pl, v); App.main.post { act.refreshPanels() } } }
                }
            },
        )) + listOf(
            MenuItem(s(R.string.user_agent), p.plStr(id, "ua").ifBlank { s(R.string.t_not_set) }, keepOpen = true) {
                act.editText(s(R.string.user_agent), p.plStr(id, "ua")) { v -> p.plPut(id, "ua", v); act.refreshPanels() }
            },
        )) + listOfNotNull(
            if (pl.type == Playlist.TYPE_XTREAM) page(R.string.t_xtream_settings) { xtream(pl) }
            else if (pl.type == Playlist.TYPE_STALKER) page(R.string.t_stalker_settings) { stalker(pl) }
            else if (pl.isJellyfin) page(R.string.jf_settings) { jellyfin(pl) } else null,
        ) + listOf(
            page(R.string.t_manage_groups) { manageGroups(pl) },
            header(R.string.t_update_options),
            // update options of this playlist (the reference keeps them per playlist)
            choice(R.string.t_update_interval, hours, p.plHours(id).let { if (it > 10_000) 0 else it },
                { if (it == 0) s(R.string.t_none) else "$it" }) { p.plPut(id, "hours", if (it == 0) 100_000 else it) },
            sw(R.string.t_update_on_start, { p.plOnStart(id) }, { p.plPut(id, "on_start", it) }),
            MenuItem(s(R.string.t_update_playlist), keepOpen = true) { Repo.sync(pl, epg = p.epgOnPlaylist) { e -> act.toast(e?.message ?: Repo.accountWarning(pl) ?: s(R.string.done)); act.refreshPanels() } },
            MenuItem(s(R.string.t_delete_playlist), keepOpen = true) {
                act.push(WizardScreen(act, first = false, confirm = GuidedConfirm(s(R.string.delete_playlist_q), s(R.string.delete_playlist_sub), s(R.string.delete)) {
                    App.io.execute {
                        // a Jellyfin account leaves the server's devices (in the background: the server may be off)
                        if (pl.isJellyfin) com.thoxy.teluma.data.JellyfinSync.client(pl).let { c -> App.io.execute { c.signOut() } }
                        App.db.deletePlaylist(pl.id)
                        App.main.post {
                            // the reference comes back to the list of playlists, the focus on the same row; the last one
                            // gone, the welcome screen
                            val left = Repo.playlists()
                            if (left.isEmpty()) Repo.load(-1) { act.restartUi() }
                            else {
                                act.closeTopPanel()
                                p.enabledPlaylists = p.enabledPlaylists - pl.id
                                if (Repo.playlist?.id == pl.id) Repo.load(Repo.activePlaylists().firstOrNull { it.id != pl.id }?.id ?: left.first().id) { act.refreshPanels() }
                                else Repo.reload()
                                act.refreshPanels()
                            }
                        }
                    }
                }))
            },
        )
    }

    private fun cuDefault(id: Long) = if (Repo.playlists().firstOrNull { it.id == id }?.type == Playlist.TYPE_XTREAM) 2 else 1
    private fun catchupLabel(id: Long) = act.resources.getStringArray(R.array.catchup_types)[p.plInt(id, "cu_type", cuDefault(id))]

    /** Replay page: type, duration (days), start offset. */
    private fun catchup(pl: Playlist) = panel(s(R.string.catchup)) {
        val id = pl.id
        val types = act.resources.getStringArray(R.array.catchup_types)
        val off = p.plInt(id, "cu_offset", 0)
        listOf(
            choice(R.string.t_cu_type, types.indices.toList(), p.plInt(id, "cu_type", cuDefault(id)), { types[it] }) { p.plPut(id, "cu_type", it) },
            // 1..30 days as on the reference; until one is chosen, the duration the playlist gives its channels
            choice(R.string.t_cu_days, (1..30).toList(), p.plInt(id, "cu_days", 0).takeIf { it > 0 } ?: playlistDays(id), { "$it" }) { p.plPut(id, "cu_days", it) },
            MenuItem(s(R.string.t_cu_offset), (if (off < 0) "-" else "") + "%d:%02d:%02d".format(kotlin.math.abs(off) / 3600, kotlin.math.abs(off) / 60 % 60, kotlin.math.abs(off) % 60), keepOpen = true) {
                act.hmsPicker(s(R.string.t_cu_offset), off) { v -> p.plPut(id, "cu_offset", v); act.refreshPanels() }
            },
        )
    }

    /** longest replay the playlist itself gives its channels (1 when it gives none) */
    private fun playlistDays(id: Long): Int {
        val on = if (id in Repo.active) Repo.allChannels else null
        return later("days/$id") { (on?.filter { it.pl == id } ?: App.db.channels(id)).maxOfOrNull { it.catchupDays }?.takeIf { it > 0 } ?: 1 } ?: 1
    }

    /** Xtream Codes page: field edits are kept until "Apply changes". */
    private val pendingLogin = HashMap<Long, Triple<String, String, String>>()
    private val pendingOpts = HashMap<Long, Int>()
    private val pendingFormat = HashMap<Long, String>()

    private fun xtream(pl: Playlist) = panel(s(R.string.t_xtream_settings)) {
        val id = pl.id
        val (url, user, pass) = pendingLogin[id] ?: Triple(pl.url, pl.user, pl.pass)
        val opts = pendingOpts[id] ?: pl.opts
        val fmt = pendingFormat[id] ?: p.xtFormat(id)
        val changed = pendingLogin.containsKey(id) || pendingOpts.containsKey(id) || pendingFormat.containsKey(id)
        fun setLogin(t: Triple<String, String, String>) { pendingLogin[id] = t; act.refreshPanels() }
        listOf(
            MenuItem(s(R.string.wz_server), url, keepOpen = true) { act.editText(s(R.string.wz_server), url) { setLogin(Triple(it, user, pass)) } },
            MenuItem(s(R.string.username), user, keepOpen = true) { act.editText(s(R.string.username), user) { setLogin(Triple(url, it, pass)) } },
            MenuItem(s(R.string.password), hiddenText(pass), keepOpen = true) { act.editText(s(R.string.password), pass, password = true) { setLogin(Triple(url, user, it)) } },
            choice(R.string.t_output_format, listOf("ts", "m3u8"), fmt, { if (it == "m3u8") "HLS" else "MPEG-TS" }) { pendingFormat[id] = it },
            MenuItem(s(R.string.wz_include_live), keepOpen = true, switch = (opts and Playlist.OPT_LIVE) != 0) { pendingOpts[id] = opts xor Playlist.OPT_LIVE },
            MenuItem(s(R.string.wz_include_vod), keepOpen = true, switch = (opts and Playlist.OPT_VOD) != 0) { pendingOpts[id] = opts xor Playlist.OPT_VOD },
            MenuItem(s(R.string.t_apply_changes), enabled = changed, keepOpen = true, action = if (!changed) null else ({
                pendingFormat.remove(id)?.let { p.setXtFormat(id, it) }
                val l = pendingLogin.remove(id) ?: Triple(url, user, pass)
                val o = pendingOpts.remove(id) ?: opts
                App.io.execute {
                    App.db.updatePlaylistLogin(id, l.first, l.second, l.third, o)
                    val fresh = App.db.playlists().first { it.id == id }
                    App.main.post { Repo.sync(fresh) { e -> act.toast(e?.message ?: Repo.accountWarning(fresh) ?: s(R.string.done)); act.refreshPanels() } }
                }
            })),
            MenuItem(s(R.string.t_expiry), Repo.accountWarning(pl) ?: expiryOf(pl.info)),
        )
    }

    /** Stalker Portal page, same working as the Xtream Codes one: nothing is sent before "Apply changes". */
    private fun stalker(pl: Playlist) = panel(s(R.string.t_stalker_settings)) {
        val id = pl.id
        val (url, mac, packed) = pendingLogin[id] ?: Triple(pl.url, pl.user, pl.pass)
        val o = Stalker.Options.unpack(packed)
        val opts = pendingOpts[id] ?: pl.opts
        val changed = pendingLogin.containsKey(id) || pendingOpts.containsKey(id)
        fun set(u: String = url, m: String = mac, x: Stalker.Options = o) { pendingLogin[id] = Triple(u, m, x.pack()); act.refreshPanels() }
        fun optional(label: String) = "$label (${s(R.string.optional)})"
        fun field(label: String, value: String, password: Boolean = false, save: (String) -> Unit) =
            MenuItem(label, if (password) hiddenText(value) else value, keepOpen = true) { act.editText(label, value, password = password) { save(it.trim()) } }
        listOf(
            field(s(R.string.wz_server), url) { set(u = it) },
            field(s(R.string.mac_address), mac) { set(m = Stalker.normalizeMac(it)) },
            field(optional(s(R.string.username)), o.login) { set(x = Stalker.Options(it, o.password, o.deviceId, o.deviceId2, o.serial)) },
            field(optional(s(R.string.password)), o.password, password = true) { set(x = Stalker.Options(o.login, it, o.deviceId, o.deviceId2, o.serial)) },
            field(optional(s(R.string.device_id)), o.deviceId) { set(x = Stalker.Options(o.login, o.password, it, o.deviceId2, o.serial)) },
            field(optional(s(R.string.device_id) + " 2"), o.deviceId2) { set(x = Stalker.Options(o.login, o.password, o.deviceId, it, o.serial)) },
            field(optional(s(R.string.serial_number)), o.serial) { set(x = Stalker.Options(o.login, o.password, o.deviceId, o.deviceId2, it)) },
            MenuItem(s(R.string.wz_include_live), keepOpen = true, switch = (opts and Playlist.OPT_LIVE) != 0) { pendingOpts[id] = opts xor Playlist.OPT_LIVE },
            MenuItem(s(R.string.wz_include_vod), keepOpen = true, switch = (opts and Playlist.OPT_VOD) != 0) { pendingOpts[id] = opts xor Playlist.OPT_VOD },
            MenuItem(s(R.string.t_apply_changes), enabled = changed, keepOpen = true, action = if (!changed) null else ({
                val l = pendingLogin.remove(id) ?: Triple(url, mac, packed)
                val op = pendingOpts.remove(id) ?: opts
                App.io.execute {
                    App.db.updatePlaylistLogin(id, l.first, l.second, l.third, op)
                    val fresh = App.db.playlists().first { it.id == id }
                    App.main.post { Repo.sync(fresh) { e -> act.toast(e?.message ?: Repo.accountWarning(fresh) ?: s(R.string.done)); act.refreshPanels() } }
                }
            })),
            MenuItem(s(R.string.t_expiry), Repo.accountWarning(pl) ?: expiryOf(pl.info)),
        )
    }

    /** Jellyfin account page (Teluma addition): server, account, sign in again, libraries, transcoding, My list and favourites. */
    private fun jellyfin(pl0: Playlist) = panel(s(R.string.jf_settings)) {
        val pl = Repo.playlists().firstOrNull { it.id == pl0.id } ?: pl0
        val a = com.thoxy.teluma.data.Jellyfin.Account.unpack(pl.pass)
        listOf(
            MenuItem(s(R.string.wz_server), listOf(a.serverName, pl.url).filter { it.isNotEmpty() }.joinToString(" · ")),
            MenuItem(s(R.string.jf_account), a.userName),
            MenuItem(s(R.string.jf_sign_in_again), keepOpen = true) { act.push(WizardScreen(act, first = false, jfRelogin = pl)) },
            MenuItem(s(R.string.jf_libraries), keepOpen = true) { jellyfinLibraries(pl) },
            MenuItem(s(R.string.jf_transcode), s(R.string.jf_transcode_sub), keepOpen = true, switch = a.transcode) {
                App.io.execute { App.db.updatePlaylistLogin(pl.id, pl.url, pl.user, a.copy(transcode = !a.transcode).pack(), pl.opts); App.main.post { act.refreshPanels() } }
            },
            sw(R.string.jf_favs, { p.plBool(pl.id, "jf_favs", true) }, { p.plPut(pl.id, "jf_favs", it) }, sub = s(R.string.jf_favs_sub)),
            // the categories come with the catalogue: it is read again at once
            MenuItem(s(R.string.jf_genres), s(R.string.jf_genres_sub), keepOpen = true, switch = p.plBool(pl.id, "jf_genres", true)) {
                p.plPut(pl.id, "jf_genres", !p.plBool(pl.id, "jf_genres", true)); act.refreshPanels()
                Repo.sync(pl, epg = false) { e -> act.toast(e?.message ?: s(R.string.done)) }
            },
            MenuItem(s(R.string.jf_sets), s(R.string.jf_sets_sub), keepOpen = true, switch = p.plBool(pl.id, "jf_sets", true)) {
                p.plPut(pl.id, "jf_sets", !p.plBool(pl.id, "jf_sets", true)); act.refreshPanels()
                Repo.sync(pl, epg = false) { e -> act.toast(e?.message ?: s(R.string.done)) }
            },
            MenuItem(s(R.string.jf_live), s(R.string.jf_live_sub), keepOpen = true, switch = p.plBool(pl.id, "jf_live", true)) {
                p.plPut(pl.id, "jf_live", !p.plBool(pl.id, "jf_live", true)); act.refreshPanels()
                Repo.sync(pl, epg = false) { e -> act.toast(e?.message ?: s(R.string.done)); act.refreshPanels() }
            },
            // a server reached over the internet or a weak Wi-Fi: above this the server converts the film to a lighter stream
            choice(R.string.jf_max_bitrate, JF_BITRATES, a.maxMbps.takeIf { it in JF_BITRATES } ?: 0,
                { if (it == 0) s(R.string.jf_no_limit) else s(R.string.jf_mbps, it) }, note = R.string.jf_max_bitrate_sub) { v ->
                App.io.execute { App.db.updatePlaylistLogin(pl.id, pl.url, pl.user, a.copy(maxMbps = v).pack(), pl.opts); App.main.post { act.refreshPanels() } }
            },
        )
    }

    /** Jellyfin's maximum bitrate choices, Mbit/s (0: no limit) */
    private val JF_BITRATES = listOf(0, 4, 8, 15, 20, 40, 80)

    private val pendingSkip = HashMap<Long, Set<String>>()

    /** The movie and series libraries of the account (asked from the server), switched on or off until "Apply changes". */
    private fun jellyfinLibraries(pl: Playlist) = App.io.execute {
        val r = runCatching { com.thoxy.teluma.data.JellyfinSync.client(pl).libraries() }
        App.main.post {
            val libs = r.getOrElse { e -> act.toast(com.thoxy.teluma.data.JellyfinSync.message(e)); return@post }
            pendingSkip.remove(pl.id)
            panel(s(R.string.jf_libraries)) {
                val fresh = Repo.playlists().firstOrNull { it.id == pl.id } ?: pl
                val a = com.thoxy.teluma.data.Jellyfin.Account.unpack(fresh.pass)
                val skip = pendingSkip[pl.id] ?: a.skip
                val changed = pendingSkip.containsKey(pl.id) && skip != a.skip
                libs.map { l ->
                    MenuItem(l.name, com.thoxy.teluma.data.JellyfinSync.kindsOf(l), keepOpen = true, switch = l.id !in skip) {
                        pendingSkip[pl.id] = if (l.id in skip) skip - l.id else skip + l.id; act.refreshPanels()
                    }
                } + MenuItem(s(R.string.t_apply_changes), enabled = changed, keepOpen = true, action = if (!changed) null else ({
                    pendingSkip.remove(pl.id)
                    App.io.execute {
                        App.db.updatePlaylistLogin(pl.id, fresh.url, fresh.user, a.copy(skip = skip).pack(), fresh.opts)
                        val now = App.db.playlists().first { it.id == pl.id }
                        App.main.post { Repo.sync(now, epg = false) { e -> act.toast(e?.message ?: s(R.string.done)); act.refreshPanels() } }
                    }
                }))
            }
        }
    }

    private fun expiryOf(info: String): String =
        Regex("(\\d{4})-(\\d{2})-(\\d{2})").find(info)?.destructured?.let { (y, m, d) -> "$d/$m/$y" } ?: "—"

    /** "Manage groups" of the group options of the guide: the page of the current playlist. */
    fun manageGroups() { Repo.playlist?.let { manageGroups(it) } }

    /** Manage groups: TV / Movies / Series. */
    private fun manageGroups(pl: Playlist) = panel(s(R.string.t_manage_groups)) {
        listOf(
            page(R.string.tv) { groupsOf(pl, 0) },
            page(R.string.movies) { groupsOf(pl, 1) },
            page(R.string.series) { groupsOf(pl, 2) },
        )
    }

    /** kind 0 = live (flag "g:"), 1 = movies ("vg0:"), 2 = series ("vg1:") */
    private fun groupsOf(pl: Playlist, kind: Int) = panel(s(R.string.t_manage_groups) + "  •  " + s(when (kind) { 0 -> R.string.tv; 1 -> R.string.movies; else -> R.string.series })) {
        val id = pl.id
        val prefix = when (kind) { 0 -> "g:"; 1 -> "vg0:"; else -> "vg1:" }
        // the lists on screen hold this playlist's channels, whichever of the playlists switched on is the main one
        val shown = kind == 0 && id in Repo.active
        val channels = if (shown) Repo.allChannels else null
        val names = later("groups/$id/$kind") {
            if (kind == 0) Repo.groupNames(channels?.filter { it.pl == id } ?: App.db.channels(id), com.thoxy.teluma.data.Custom.createdGroups(id))
            else App.db.vodGroups(id, if (kind == 1) com.thoxy.teluma.data.Vod.MOVIE else com.thoxy.teluma.data.Vod.SERIES).map { it.first }
        } ?: emptyList()
        val hidden = App.db.flags(id, "hide")
        val sorts = act.resources.getStringArray(R.array.group_sort)
        val sort = p.plInt(id, "gsort$kind", 1)
        fun setAll(hide: Boolean) { App.io.execute { App.db.setFlags(names.map { id to prefix + it }, "hide", hide); App.main.post { if (shown) Repo.reload(); act.refreshPanels() } } }
        listOf(
            choice(R.string.t_group_sort, sorts.indices.toList(), sort, { sorts[it] }) { p.plPut(id, "gsort$kind", it); if (shown) Repo.reload() },
            // manual group order, open while the sort is "Manually"; groups the saved order does not know come after it
            dep(sort == 3, MenuItem(s(R.string.t_reorder_groups), keepOpen = true) {
                val pos = com.thoxy.teluma.data.Custom.groupsOrder(id, kind).withIndex().associate { it.value to it.index }
                val rows = names.sortedBy { pos[it] ?: Int.MAX_VALUE }.map { g ->
                    ReorderRow(g, if (kind == 0) com.thoxy.teluma.data.Custom.groupName(id, g) ?: g else g)
                }
                act.reorderPanel(s(R.string.t_reorder_groups), rows) { order ->
                    com.thoxy.teluma.data.Custom.setGroupsOrder(id, kind, order)
                    if (shown) Repo.reload()
                }
            }),
            MenuItem(s(R.string.t_show_all_groups), keepOpen = true) { setAll(false) },
            MenuItem(s(R.string.t_hide_all_groups), keepOpen = true) { setAll(true) },
            MenuItem(s(R.string.t_show_new_groups), keepOpen = true, switch = p.plBool(id, "new_groups$kind", true)) { p.plPut(id, "new_groups$kind", !p.plBool(id, "new_groups$kind", true)) },
            header(R.string.groups),
        ) + names.map { g ->
            val visible = prefix + g !in hidden
            MenuItem(g, keepOpen = true, switch = visible) {
                App.io.execute { App.db.setFlag(id, "hide", prefix + g, visible); App.main.post { if (shown) Repo.reload(); act.refreshPanels() } }
            }
        }
    }

    // ------------------------------------------------------------------ EPG

    private fun srcName(u: String) = p.srcName(u).ifBlank { hostOf(u) }
    private fun isDefault(u: String) = u in p.defaultSources

    /** every source known: those of the playlists (in playlist order) and the ones added by hand */
    private fun allSources(): List<String> =
        (Repo.sortPlaylists(Repo.playlists()).flatMap { it.autoSources() + it.userSources() } + p.epgPool).distinct()

    /** playlist that advertises [u] as its own guide, if any */
    private fun ownerOf(u: String) = Repo.playlists().firstOrNull { u in it.autoSources() }

    /**
     * Settings > EPG > EPG sources ("Manage sources" of a playlist): every source, ticked when a playlist uses it,
     * "(default)" after the default one; "Add source" adds one that the playlists' settings then assign.
     */
    private fun manageSources() = panel(s(R.string.epg_sources)) {
        val used = Repo.playlists().flatMap { it.epgSources() }.toSet()
        allSources().map { u ->
            MenuItem(srcName(u) + if (isDefault(u)) " " + s(R.string.t_default_src) else "", shownUrl(u),
                icon = if (u in used) R.drawable.ic_check_circle else 0, keepOpen = true, oneLine = true) { source(u) }
        } + listOf(
            MenuItem(s(R.string.t_add_source), keepOpen = true) {
                act.editText(s(R.string.t_add_source), "", hint = "http://…/epg.xml.gz") { v ->
                    if (v.isNotBlank()) { p.epgPool = p.epgPool + v.trim(); act.refreshPanels() }
                }
            },
            MenuItem(s(R.string.t_epg_sources_note), enabled = false),
        )
    }

    /**
     * EPG sources of one playlist, as on the reference: "Manage sources", "Change sources priority" (two assigned at
     * least), then the assigned sources and the others, each with its switch.
     */
    private fun epgSources(pl: Playlist) = panel(s(R.string.epg_sources) + " (" + pl.name + ")") {
        val fresh = Repo.playlists().firstOrNull { it.id == pl.id } ?: pl
        val on = fresh.epgSources()
        val off = allSources().filter { it !in on }
        fun label(u: String) = if (isDefault(u)) s(R.string.t_default_named, srcName(u)) else srcName(u)
        fun row(u: String, assigned: Boolean) = MenuItem(label(u), shownUrl(u), keepOpen = true, oneLine = true, switch = assigned) { assign(fresh, u, !assigned) }
        listOf(
            page(R.string.t_manage_sources) { manageSources() },
            MenuItem(s(R.string.t_sources_priority), enabled = on.size > 1, row = true, keepOpen = true) {
                // as the reorder of playlists: the first source picked up, rows with their address
                act.reorderPanel(s(R.string.t_epg_priority) + " (" + fresh.name + ")", on.map { ReorderRow(it, label(it), value = shownUrl(it)) },
                    pickFirst = true, rowDp = 59.5f, frame = 0xFF9B9DA0.toInt()) { order ->
                    p.plPut(fresh.id, "epg_order", order.joinToString("\n")); Repo.syncEpgOnly(fresh)
                }
            },
            header(R.string.t_assigned_sources),
        ) + on.map { row(it, true) } + (if (off.isEmpty()) emptyList() else listOf(header(R.string.t_unassigned_sources)) + off.map { row(it, false) })
    }

    /** Assigns [u] to [pl] or takes it away; the playlist's own guide is switched off rather than removed. */
    private fun assign(pl: Playlist, u: String, on: Boolean) {
        val offList = p.plStr(pl.id, "epg_off").split('\n').filter { it.isNotBlank() }
        if (u in pl.autoSources()) p.plPut(pl.id, "epg_off", (if (on) offList - u else offList + u).joinToString("\n"))
        else {
            pl.epg = (if (on) pl.userSources() + u else pl.userSources() - u).joinToString(" ")
            p.epgPool = p.epgPool + u
            userWrite(pl) { assigned(pl, u, on) }
            return
        }
        assigned(pl, u, on)
    }

    private fun assigned(pl: Playlist, u: String, on: Boolean) {
        act.refreshPanels()
        // the focus follows the source into its section (rows: manage, priority, header, assigned, header, others)
        val fresh = Repo.playlists().firstOrNull { it.id == pl.id } ?: pl
        val nowOn = fresh.epgSources(); val others = allSources().filter { it !in nowOn }
        act.focusPanelRow(if (on) 3 + nowOn.indexOf(u) else 3 + nowOn.size + 1 + others.indexOf(u))
        // the guide is built again from the sources now assigned
        Repo.syncEpgOnly(fresh)
    }

    /**
     * Writes the user's columns of [lists] (name, guide sources) off the UI thread, then runs [then] on it: an update
     * swapping in a list of 300,000 rows holds the database's one write connection for seconds, the click must not wait.
     */
    private fun userWrite(vararg lists: Playlist, then: () -> Unit) {
        App.io.execute {
            try { for (pl in lists) App.db.setPlaylistUser(pl) } catch (e: Exception) { android.util.Log.w("Teluma", "playlist ${lists.map { it.id }}: $e") }
            App.main.post { then() }
        }
    }

    private fun hostOf(u: String) = u.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore(':')

    /** One source: name, address (not for a playlist's own guide), time offset, default, delete. */
    private fun source(url: String) = panel(srcName(url) + if (isDefault(url)) " " + s(R.string.t_default_src) else "") {
        val off = p.srcOffset(url)
        val own = ownerOf(url)
        listOf(
            MenuItem(s(R.string.t_source_name), srcName(url), keepOpen = true) { act.editText(s(R.string.t_source_name), srcName(url)) { p.setSrcName(url, it); act.refreshPanels() } },
            MenuItem(s(R.string.wz_epg_url), shownUrl(url), keepOpen = true) {
                if (own != null) act.toast(s(R.string.t_cannot_delete_default))
                else act.editText(s(R.string.wz_epg_url), url) { v ->
                    val nv = v.trim(); if (nv.isEmpty() || nv == url) return@editText
                    val changed = Repo.playlists().filter { url in it.userSources() }.onEach { pl -> pl.epg = pl.userSources().map { if (it == url) nv else it }.joinToString(" ") }
                    p.epgPool = p.epgPool.map { if (it == url) nv else it }
                    if (isDefault(url)) { p.setSrcDefault(url, false); p.setSrcDefault(nv, true) }
                    act.closeTopPanel()
                    userWrite(*changed.toTypedArray()) { act.refreshPanels() }
                }
            },
            MenuItem(s(R.string.t_time_offset), (if (off < 0) "-" else "") + "%d:%02d".format(kotlin.math.abs(off) / 60, kotlin.math.abs(off) % 60), keepOpen = true) {
                act.offsetPicker(s(R.string.t_time_offset), off) { v -> p.setSrcOffset(url, v); act.refreshPanels() }
            },
            MenuItem(s(R.string.t_default_source), keepOpen = true, switch = isDefault(url)) { p.setSrcDefault(url, !isDefault(url)) },
            MenuItem(s(R.string.t_delete_source)) {
                if (own != null) act.toast(s(R.string.t_cannot_delete_default))
                else {
                    // gone from every playlist; their guides are rebuilt without it (its programmes and logos go)
                    p.epgPool = p.epgPool - url
                    if (isDefault(url)) p.setSrcDefault(url, false)
                    val changed = Repo.playlists().filter { url in it.userSources() }.onEach { pl -> pl.epg = (pl.userSources() - url).joinToString(" ") }
                    userWrite(*changed.toTypedArray()) { changed.forEach { Repo.syncEpgOnly(it) }; act.refreshPanels() }
                }
            },
        )
    }

    private fun epg() = panel(s(R.string.st_epg)) {
        // the guide of every playlist in use: updated, cleared and counted together, as on the reference
        val pls = Repo.activePlaylists()
        val hours = listOf(0, 2, 4, 8, 16, 24, 48, 72, 96, 120, 144)
        val last = pls.maxOfOrNull { it.epgUpdated } ?: 0L
        val described = later("guide") { pls.sumOf { App.db.epgChannelCount(it.id) } }
        val status = if (last <= 0 || described == null) "—" else s(R.string.t_epg_status, described,
            android.text.format.DateFormat.format("dd/MM/yyyy HH:mm", last).toString())
        fun syncAll(l: List<Playlist>) {
            val pl = l.firstOrNull() ?: run { act.refreshPanels(); return }
            Repo.syncEpgOnly(pl, force = true) { e -> if (e != null) act.toast(e.message ?: ""); syncAll(l.drop(1)) }
        }
        listOf(
            page(R.string.epg_sources) { manageSources() },
            choice(R.string.t_epg_past_days, (1..30).toList(), p.epgPastDays, { "$it" }) { p.epgPastDays = it },
            sw(R.string.t_store_desc, { p.epgDescriptions }, { p.epgDescriptions = it }),
            header(R.string.t_update_options),
            choice(R.string.t_update_interval, hours, if (p.epgHours > 10_000) 0 else p.epgHours,
                { if (it == 0) s(R.string.t_none) else "$it" }) { p.epgHours = if (it == 0) 100_000 else it },
            sw(R.string.t_update_on_start, { p.epgOnStart }, { p.epgOnStart = it }),
            sw(R.string.t_epg_on_playlist, { p.epgOnPlaylist }, { p.epgOnPlaylist = it }),
            MenuItem(s(R.string.update_epg), keepOpen = true) { syncAll(pls) },
            GAP,
            MenuItem(s(R.string.t_clear_epg), keepOpen = true) {
                App.io.execute { pls.forEach { App.db.clearEpg(it.id) }; App.main.post { Repo.playlist?.let { Repo.load(it.id) }; act.refreshPanels() } }
            },
            MenuItem(s(R.string.t_last_update), status, info = true),
            // Teluma addition: the channels the guide has nothing for, each one to its Assign EPG panel
            MenuItem(s(R.string.t_no_guide), noGuide?.size?.toString() ?: "…", keepOpen = true) { noGuidePage() },
        ).also { if (noGuide == null) countNoGuide() }
    }

    /** channels of the playlists in use without any programme in the guide; null until counted */
    private var noGuide: List<com.thoxy.teluma.data.Channel>? = null

    private fun countNoGuide() {
        val chans = Repo.channels
        App.io.execute {
            val known = HashMap<Long, Set<String>>()
            val l = chans.filter { c -> c.epg.isEmpty() || c.epg !in known.getOrPut(c.pl) { App.db.epgChannels(c.pl).toHashSet() } }
            App.main.post { noGuide = l; act.refreshPanels() }
        }
    }

    private fun noGuidePage() {
        val l = noGuide ?: return
        if (l.isEmpty()) { act.toast(s(R.string.t_no_guide_none)); return }
        SidePanel(act, s(R.string.t_no_guide) + " (" + l.size + ")", l.map { c ->
            MenuItem(c.name, Repo.groupOf(c)?.let { Repo.groupLabel(it) }, oneLine = true) {
                // the guide's own Assign EPG panel, on that channel
                act.closeAllPanels()
                act.popToRoot()
                (act.top as? GuideScreen)?.assignEpg(c)
                noGuide = null
            }
        }).show()
    }

    // ------------------------------------------------------------------ Appearance

    /** switch bound to a generic flag */
    private fun fl(label: Int, key: String, def: Boolean, sub: String? = null) =
        MenuItem(s(label), sub, keepOpen = true, switch = p.b(key, def)) { p.setB(key, !p.b(key, def)) }
    private fun num(label: Int, key: String, def: Int, values: List<Int>, name: (Int) -> String = { "$it" }) =
        choice(label, values, p.i(key, def), name) { p.setI(key, it) }
    private fun arr(id: Int) = act.resources.getStringArray(id)

    private fun appearance() = panel(s(R.string.st_appearance)) {
        val sizes = arr(R.array.text_sizes)
        listOfNotNull(
            page(R.string.tv_guide) { appearanceGuide() },
            page(R.string.player) { appearancePlayer() },
            page(R.string.groups) { appearanceGroups() },
            page(R.string.t_logos) { appearanceLogos() },
            choice(R.string.t_language, listOf("") + Lang.ALL.map { it.first }, Lang.current(act), { lang(it) }) { applyLanguage(it) },
            choice(R.string.t_text_size, sizes.indices.toList(), p.textSize, { sizes[it] }) { p.textSize = it; act.restartUi(update = false) },
            if (act.isTv) null else touchColors(),
            page(R.string.t_theme_colors, arr(R.array.theme_colors).let { it[p.bgColor.coerceIn(0, it.size - 1)] + "  •  " + it[p.accent.coerceIn(0, it.size - 1)] }) { themeColors() },
            // see-through backgrounds over the video: player lists, info panel, menus, cards, the guide over the video (T.ui)
            num(R.string.t_ui_alpha, "ui_alpha", 50, (0..10).map { it * 10 }),
            // for a TV that cuts the edges of the picture off
            if (act.isTv) choice(R.string.t_screen_margins, (0..10).toList(), p.uiMargin, { "$it" }) { p.uiMargin = it; act.applyMargins() } else null,
            choice(R.string.layout, listOf(0, 1, 2), p.layout, { arr(R.array.layouts)[it] }) { p.layout = it; act.restartUi(update = false) },
        )
    }

    /** Phones and tablets: Material You (the device's own colours, before Android 12 shades of the highlight colour) or the theme colours. */
    private fun touchColors(): MenuItem = MenuItem(s(R.string.m_colors), if (p.touchColors == 0) "Material You" else s(R.string.t_theme_colors), keepOpen = true) {
        fun pick(v: Int) { if (p.touchColors != v) { p.touchColors = v; act.restartUi(update = false); act.openSection(Section.SETTINGS); SettingsMenu(act).run { nextFocus = 6; appearance() } } }
        SidePanel(act, s(R.string.m_colors), listOf(
            MenuItem("Material You", s(if (Build.VERSION.SDK_INT >= 31) R.string.m_colors_device else R.string.m_colors_accent), checked = p.touchColors == 0) { pick(0) },
            MenuItem(s(R.string.t_theme_colors), s(R.string.m_colors_theme), checked = p.touchColors == 1) { pick(1) },
        )).show()
    }

    /** a theme colour picked on a phone or a tablet is wanted on screen: no longer the device's own colours */
    private fun ownColors(seed: Boolean = false) { if (!act.isTv && !(seed && Build.VERSION.SDK_INT < 31)) p.touchColors = 1 }

    /** each language in its own name, as the reference lists them */
    private fun lang(code: String) = if (code.isEmpty()) s(R.string.t_system) else Lang.name(code) ?: code

    /** Android 13+ recreates the activity itself; before, the activity is recreated on the new locale (util.Lang) */
    private fun applyLanguage(code: String) {
        if (code == Lang.current(act)) return
        if (Lang.set(act, code)) act.recreate()
    }

    /** Background, highlight and selection colours, lists in the reference order (util.T holds the colours). */
    private fun themeColors() = panel(s(R.string.t_theme_colors)) {
        val names = arr(R.array.theme_colors)
        listOf(
            choice(R.string.t_bg_color, names.indices.toList(), p.bgColor, { names[it] }, swatch = { com.thoxy.teluma.util.T.swatch(it) }) { p.bgColor = it; ownColors(); themeChanged(0) },
            choice(R.string.t_highlight_color, com.thoxy.teluma.util.T.HIGHLIGHTS, p.accent, { names[it] }, swatch = { com.thoxy.teluma.util.T.swatch(it) }) { p.accent = it; ownColors(seed = true); themeChanged(1) },
            // the focus pill everywhere and what is written on it (T.pill / T.onPill; deduced from the reference's resources)
            // the value names the colour itself ("Blue") when the highlight colour is chosen, as on the reference
            MenuItem(s(R.string.t_selected_text_color), if (p.i("sel_color", 0) == 0) s(R.string.t_white) else names[p.accent.coerceIn(0, names.size - 1)], keepOpen = true) {
                val cur = p.i("sel_color", 0)
                SidePanel(act, s(R.string.t_selected_text_color), listOf(
                    MenuItem(s(R.string.t_white), checked = cur == 0) { p.setI("sel_color", 0); ownColors(); if (cur != 0) themeChanged(2) },
                    MenuItem(s(R.string.t_highlight_color), names[p.accent.coerceIn(0, names.size - 1)], checked = cur == 1) { p.setI("sel_color", 1); ownColors(); if (cur != 1) themeChanged(2) },
                )).show()
            },
        )
    }

    private fun appearanceGuide() = panel(s(R.string.tv_guide)) {
        val sorts = arr(R.array.channel_sort)
        listOfNotNull(
            num(R.string.t_channel_sort, "ch_sort", 0, sorts.indices.toList(), { sorts[it] }),
            choice(R.string.t_preview, listOf(true, false), p.b("preview", true), { onOff(it) }) { p.setB("preview", it) },
            choice(R.string.t_name_editor, listOf(true, false), p.b("name_editor", false), { onOff(it) }) { p.setB("name_editor", it) },
            sw(R.string.t_show_numbers, { p.showNumbers }, { p.showNumbers = it }),
            fl(R.string.t_show_names, "show_names", true),
            fl(R.string.t_two_line_names, "two_line_names", false),
            fl(R.string.t_show_catchup_icon, "catchup_icon", true),
            fl(R.string.t_highlight_current_channel, "hl_current_ch", true),
            fl(R.string.t_two_line_titles, "two_line_titles", false),
            fl(R.string.t_highlight_now, "hl_now", true),
            fl(R.string.t_highlight_progress_only, "hl_progress", true),
            fl(R.string.t_now_indicator, "now_line", true),
            fl(R.string.t_animated_scroll, "anim_scroll", true),
            num(R.string.t_guide_span, "guide_span", 0, listOf(0, 1, 2, 3, 4, 6), { if (it == 0) s(R.string.t_auto) else s(R.string.t_n_hours, it) }),
            // what OK and Back do in the TV's guide
            if (act.isTv) fl(R.string.t_stay_on_guide, "stay_guide", false) else null,
            if (act.isTv) fl(R.string.t_back_to_now, "back_to_now", true) else null,
            // Teluma: off, a move to another channel lands on its programme on air (EpgGrid.moveRow)
            fl(R.string.t_keep_time, "guide_keep_time", false),
            // Teluma addition: display names without the provider's prefixes and quality tags (data/NameClean)
            sw(R.string.t_clean_names, { p.b("clean_names", false) }, { p.setB("clean_names", it) }, sub = s(R.string.t_clean_names_sub),
                after = { Repo.reload { act.refreshPanels() } }),
        )
    }

    /** The channel list, info panel, menu bar and clock are the TV player's: the touch player has its own controls. */
    private fun appearancePlayer() = panel(s(R.string.player)) {
        if (act.isTv) listOf(
            page(R.string.t_channel_list) { apChannelList() },
            page(R.string.t_info_panel) { apInfoPanel() },
            page(R.string.t_history_recent) { apHistory() },
            page(R.string.t_menu) { apMenu() },
            page(R.string.t_clock, onOff(p.b("clock", false))) { apClock() },
            num(R.string.t_panels_timeout, "panel_sec", 5, (1..10).toList()),
            fl(R.string.t_black_on_zap, "black_zap", false),
        ) else listOf(
            page(R.string.t_history_recent) { apHistory() },
            fl(R.string.t_black_on_zap, "black_zap", false),
        )
    }

    private fun apChannelList() = panel(s(R.string.t_channel_list)) {
        listOf(
            fl(R.string.t_highlight_now_color, "cl_hl_now", true),
            fl(R.string.t_dim_past, "cl_dim_past", false),
            header(R.string.t_overlay_mode),
            fl(R.string.t_show_programs, "cl_programs", true),
            fl(R.string.t_show_description, "cl_desc", true),
            fl(R.string.t_autoplay_channels, "cl_autoplay", false),
            fl(R.string.t_stay_on_list, "cl_stay", false),
            header(R.string.t_preview_mode),
            fl(R.string.t_animated_transition, "cl_anim", true),
            fl(R.string.t_autoplay_channels, "cl_autoplay_prev", false),
            fl(R.string.t_stay_on_list, "cl_stay_prev", true),
        )
    }

    private fun apInfoPanel() = panel(s(R.string.t_info_panel)) {
        listOf(
            MenuItem(s(R.string.t_info_on_zap), enabled = false, switch = false),
            fl(R.string.t_show_time, "ip_time", true),
            fl(R.string.t_show_date, "ip_date", true),
            fl(R.string.t_show_playlist_group, "ip_group", true),
            fl(R.string.t_show_description, "ip_desc", true),
            fl(R.string.t_desc_on_zap_only, "ip_desc_zap", true),
            fl(R.string.t_media_props, "ip_media", true),
            fl(R.string.t_ip_bitrate, "ip_bitrate", false),
            fl(R.string.t_ip_new_prog, "ip_new_prog", false),
            fl(R.string.t_resolution_labels, "ip_resolution", false),
        )
    }

    private fun apHistory() = panel(s(R.string.t_history_recent)) {
        // what only the TV's history page and player show has no row on a phone
        listOfNotNull(
            header(R.string.history),
            num(R.string.t_history_days, "hist_days", 7, listOf(1, 2, 3, 5, 7, 14, 30)),
            num(R.string.t_history_delay, "hist_delay", 10, listOf(0, 5, 10, 30, 60)),
            if (act.isTv) fl(R.string.t_show_current_programs, "hist_current", true) else null,
            if (act.isTv) fl(R.string.t_past_without_catchup, "hist_past", false) else null,
            header(R.string.recent),
            num(R.string.t_recent_count, "recent_count", 10, listOf(5, 10, 15, 20, 30, 50)),
            num(R.string.t_recent_delay, "recent_delay", 0, listOf(0, 5, 10, 30, 60)),
            if (act.isTv) fl(R.string.t_show_names, "recent_names", false) else null,
        )
    }

    private fun apMenu() = panel(s(R.string.t_menu)) {
        fun btn(label: Int, key: String, def: Boolean) = fl(label, "mb_$key", def)
        listOf(
            // the buttons switched on, in the bar's order (the hidden ones keep their place in it)
            MenuItem(s(R.string.t_reorder_buttons), keepOpen = true) {
                val all = MenuButtons.order()
                val shown = all.filter { MenuButtons.visible(it) }
                act.reorderPanel(s(R.string.t_reorder_buttons), shown.map { ReorderRow(it, s(MenuButtons.label(it)), MenuButtons.icon(it)) }) { order ->
                    // the hidden buttons stay where they were, the shown ones take the new order in the slots they had
                    val it = order.iterator()
                    MenuButtons.setOrder(all.map { k -> if (MenuButtons.visible(k)) it.next() else k })
                }
            },
            header(R.string.t_visible_buttons),
            btn(R.string.g_search, "search", true), btn(R.string.ctl_channels, "channels", true), btn(R.string.recordings, "recordings", true),
            btn(R.string.multiview, "multiview", true), btn(R.string.video_track, "video", true), btn(R.string.audio_track, "audio", true),
            btn(R.string.audio_delay, "delay", true), btn(R.string.subtitles, "subs", true), btn(R.string.aspect, "aspect", true),
            btn(R.string.sleep_timer, "sleep", true), btn(R.string.t_fav_status, "fav", true), btn(R.string.t_channel_options, "ch_opts", true),
            btn(R.string.settings, "settings", true),
            header(R.string.t_hidden_buttons),
            btn(R.string.history, "history", false), btn(R.string.movies, "movies", false), btn(R.string.series, "series", false),
            btn(R.string.mylist, "mylist", false), btn(R.string.t_exit, "exit", false),
        )
    }

    private fun apClock() = panel(s(R.string.t_clock)) {
        val pos = arr(R.array.clock_positions); val sizes = arr(R.array.text_sizes); val alpha = arr(R.array.clock_alpha)
        listOf(
            fl(R.string.t_clock, "clock", false),
            num(R.string.t_position, "clock_pos", 0, pos.indices.toList(), { pos[it] }),
            num(R.string.t_text_size, "clock_size", 1, (0..2).toList(), { sizes[it] }),
            num(R.string.t_ui_alpha_short, "clock_alpha", 1, alpha.indices.toList(), { alpha[it] }),
        )
    }

    private fun appearanceGroups() = panel(s(R.string.groups)) {
        val sorts = arr(R.array.group_sort)
        val id = Repo.playlist?.id ?: 0
        listOf(
            sw(R.string.t_clean_groups, { p.b("clean_groups", false) }, { p.setB("clean_groups", it); Repo.reload() }, sub = s(R.string.t_clean_groups_sub)),
            sw(R.string.t_hide_titles, { p.b("hide_titles", false) }, { p.setB("hide_titles", it); Repo.reload() }, sub = s(R.string.t_hide_titles_sub)),
            // kept per playlist (Manage groups has each one's own); chosen here, it is for all those switched on
            choice(R.string.t_group_sort, sorts.indices.toList(), p.plInt(id, "gsort0", 1), { sorts[it] }) { v -> (Repo.active.keys + id).forEach { p.plPut(it, "gsort0", v) }; Repo.reload() },
            MenuItem(s(R.string.t_cat_all_playlists), keepOpen = true, switch = p.b("cat_all_pl", true)) { p.setB("cat_all_pl", !p.b("cat_all_pl", true)); Repo.playlist?.let { Repo.load(it.id) } },
            MenuItem(s(R.string.t_pl_group_all), keepOpen = true, switch = p.b("pl_group_all", true), enabled = p.b("cat_all_pl", true)) { p.setB("pl_group_all", !p.b("pl_group_all", true)); Repo.playlist?.let { Repo.load(it.id) } },
            MenuItem(s(R.string.t_cat_favorites), keepOpen = true, switch = p.b("cat_fav", true)) { p.setB("cat_fav", !p.b("cat_fav", true)); Repo.playlist?.let { Repo.load(it.id) } },
            MenuItem(s(R.string.t_cat_all_channels), keepOpen = true, switch = p.b("cat_all", true)) { p.setB("cat_all", !p.b("cat_all", true)); Repo.playlist?.let { Repo.load(it.id) } },
        )
    }

    /** Logos: where channel logos come from (see data/Logos.kt); every change chooses the logos of the playlist again. */
    private fun appearanceLogos() = panel(s(R.string.t_logos)) {
        val logos = arr(R.array.logo_priority)
        val folder = Logos.folderLabel()
        listOf(
            choice(R.string.t_logo_priority, (Logos.PLAYLIST..Logos.FOLDER).toList(), Logos.priority, { logos[it] }, note = R.string.t_logos_priority_note) { Logos.priority = it; Repo.reload() },
            MenuItem(s(R.string.t_logos_folder), folder.ifEmpty { "—" }, keepOpen = true) { act.push(FolderScreen(act, logos = true)) },
            MenuItem(s(R.string.t_fuzzy_logo_match), keepOpen = true, switch = Logos.fuzzy) { Logos.fuzzy = !Logos.fuzzy; if (Logos.folder.isNotEmpty()) Repo.reload() },
            MenuItem(s(R.string.t_clear_logo_cache), keepOpen = true) {
                App.images.clearMemory(); Logos.refresh()
                App.io.execute { App.images.disk.clear(); App.main.post { Repo.reload() } }
                act.toast(s(R.string.t_logos_cache_cleared))
            },
        )
    }

    // ------------------------------------------------------------------ Playback

    private fun playback() = panel(s(R.string.st_playback)) {
        val presets = arr(R.array.buffer_presets)
        val engines = listOf("ExoPlayer (Media3)", "mpv (libmpv)")
        val aspects = arr(R.array.aspects)
        val hwsw = listOf(s(R.string.t_hardware), s(R.string.t_software))
        val ext = arr(R.array.external_player)
        listOf(
            choice(R.string.t_buffer, presets.indices.toList(), p.bufferPreset, { presets[it] }, note = R.string.t_buffer_note) { applyPreset(it) },
            choice(R.string.t_audio_decoder, listOf(false, true), p.swAudio, { hwsw[if (it) 1 else 0] }, note = R.string.t_audio_dec_note) { p.swAudio = it; act.resetEngine() },
            choice(R.string.t_video_decoder, listOf(false, true), p.swVideo, { hwsw[if (it) 1 else 0] }, note = R.string.t_video_dec_note) { p.swVideo = it; p.mpvHw = !it; act.resetEngine() },
            page(R.string.afr, onOff(p.b("afr_live", false) || p.b("afr_vod", false))) { afrPage() },
            sw(R.string.t_surround, { p.surround }, { p.surround = it }, after = { act.resetEngine() }),
            sw(R.string.t_passthrough, { p.passthrough }, { p.passthrough = it }, after = { act.resetEngine() }),
        ) + (if (tunnelingSupported) listOf(sw(R.string.t_tunneling, { p.tunneling }, { p.tunneling = it }, sub = "ExoPlayer", after = { act.resetEngine() })) else emptyList()) + listOf(
            choice(R.string.t_external_player, listOf(1, 0, 2), p.i("external", 0), { ext[it] }) { p.setI("external", it) },
            page(R.string.t_time_jumps) { timeJumps() },
            choice(R.string.t_audio_lang, LANGS, com.thoxy.teluma.player.TrackRules.wantedAudio.orEmpty(), { if (it.isEmpty()) s(R.string.t_auto) else langName(it) }) { com.thoxy.teluma.player.TrackRules.wantedAudio = it.ifEmpty { null } },
            choice(R.string.t_text_lang, LANGS, com.thoxy.teluma.player.TrackRules.wantedText.orEmpty(), { if (it.isEmpty()) s(R.string.t_auto) else langName(it) }) { com.thoxy.teluma.player.TrackRules.wantedText = it.ifEmpty { null } },
            sw(R.string.t_foreign_subs, { com.thoxy.teluma.player.TrackRules.foreignSubs }, { com.thoxy.teluma.player.TrackRules.foreignSubs = it }),
            sw(R.string.p_cc_no_sdh, { com.thoxy.teluma.player.SdhFilter.on }, { com.thoxy.teluma.player.SdhFilter.on = it }, after = { act.refreshRates() }),
            choice(R.string.t_idle_stop, IdleStop.CHOICES, IdleStop.minutes, { if (it == 0) s(R.string.off) else if (it < 60) s(R.string.minutes, it) else s(R.string.t_n_hours, it / 60) }) { IdleStop.minutes = it },
            // ---- additions of this app: the two players and the detailed preload values
            header(R.string.player_engine),
            choice(R.string.player_engine, listOf(Engine.EXO, Engine.MPV), p.engine, { engines[it] }) { p.engine = it },
            sw(R.string.exo_fallback, { p.exoFallback }, { p.exoFallback = it }),
            sw(R.string.t_any_cert, { com.thoxy.teluma.player.CaBundle.acceptAny }, { com.thoxy.teluma.player.CaBundle.acceptAny = it }, sub = s(R.string.t_any_cert_sub)),
            sw(R.string.t_live_failover, { p.b("live_failover", true) }, { p.setB("live_failover", it) }, sub = s(R.string.t_live_failover_sub)),
            // Teluma additions: live TV kept on disk to go back in it, and what is done to the sound
            choice(R.string.t_tshift, com.thoxy.teluma.feature.link.TimeShift.SIZES, com.thoxy.teluma.feature.link.TimeShift.sizeGb,
                { if (it == 0) s(R.string.off) else size(it * 1_000_000_000L) }, note = R.string.t_tshift_sub) { com.thoxy.teluma.feature.link.TimeShift.sizeGb = it },
            choice(R.string.t_tshift_dir, com.thoxy.teluma.feature.link.TimeShift.places(), com.thoxy.teluma.feature.link.TimeShift.place,
                { d -> if (d.isEmpty()) s(R.string.fp_storage) else d.substringBefore("/Android/") + "  ·  " + size(java.io.File(d).usableSpace) }) { com.thoxy.teluma.feature.link.TimeShift.place = it },
            num(R.string.t_hdr_dim, "hdr_dim", 0, listOf(0, 20, 35, 50, 65), { if (it == 0) s(R.string.off) else "−$it %" }),
            choice(R.string.p_snd_louder, SoundFx.BOOSTS, SoundFx.boost, { act.boostLabel(it) }) { SoundFx.boost = it; act.refreshRates() },
        ) + (if (SoundFx.canNight) listOf(sw(R.string.p_snd_night, { SoundFx.nightMode }, { SoundFx.nightMode = it }, sub = s(R.string.p_snd_night_sub) + "  ·  ExoPlayer", after = { act.refreshRates() })) else emptyList()) + listOf(
            page(R.string.st_buffer, "%.1f s · %.1f s · %d s".format(p.prebufferMs / 1000f, p.rebufferMs / 1000f, p.buffer)) { bufferDetails() },
            choice(R.string.aspect, aspects.indices.toList(), p.aspect, { aspects[it] }) { p.aspect = it },
        )
    }

    /** the languages offered for the sound and the subtitles, by their name in the interface's language */
    private val LANGS by lazy {
        listOf("") + listOf("ar", "bg", "bn", "bs", "ca", "cs", "da", "de", "el", "en", "es", "et", "fa", "fi", "fr", "he", "hi", "hr", "hu", "hy", "id", "is", "it", "ja", "ka", "ko", "ku", "lt", "lv",
            "mk", "ms", "nl", "no", "pl", "pt", "ro", "ru", "sk", "sl", "sq", "sr", "sv", "ta", "te", "th", "tr", "uk", "ur", "vi", "zh").sortedBy { langName(it).lowercase() }
    }
    private fun langName(code: String): String { val here = act.resources.configuration.locales[0]; return java.util.Locale.forLanguageTag(code).getDisplayLanguage(here).replaceFirstChar { it.titlecase(here) } }

    /** like the reference, "Tunneled playback" is offered only when a video decoder of the device can do it */
    private val tunnelingSupported by lazy {
        try {
            android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
                !info.isEncoder && info.supportedTypes.any { t ->
                    t.startsWith("video/") && info.getCapabilitiesForType(t).isFeatureSupported(android.media.MediaCodecInfo.CodecCapabilities.FEATURE_TunneledPlayback)
                }
            }
        } catch (_: Throwable) { false }
    }

    private fun dep(on: Boolean, item: MenuItem) = if (on) item else MenuItem(item.label, item.value, enabled = false, switch = item.switch, row = true)

    private fun afrPage() = panel(s(R.string.afr)) {
        val on = p.b("afr_live", false) || p.b("afr_vod", false)
        listOf(
            fl(R.string.t_afr_live, "afr_live", false),
            fl(R.string.t_afr_vod, "afr_vod", false),
            dep(on, fl(R.string.t_afr_refresh, "afr_refresh", true)),
            dep(on, fl(R.string.t_afr_5060, "afr_5060", false)),
            dep(on, fl(R.string.t_afr_resolution, "afr_res", false)),
            dep(on, num(R.string.t_afr_delay, "afr_delay", 0, listOf(0, 1, 2, 3, 5, 10))),
            MenuItem(s(R.string.t_afr_note), enabled = false),
        )
    }

    private fun applyPreset(i: Int) {
        p.bufferPreset = i
        val (pre, re, max) = when (i) { 0 -> Triple(250, 1000, 10); 1 -> Triple(1000, 2500, 20); 2 -> Triple(2500, 5000, 40); 3 -> Triple(5000, 10000, 90); else -> Triple(10000, 20000, 180) }
        p.prebufferMs = pre; p.rebufferMs = re; p.buffer = max
        act.resetEngine()
    }

    private fun bufferDetails() = panel(s(R.string.st_buffer)) {
        listOf(
            sw(R.string.zap_quick, { QuickStart.on }, { QuickStart.on = it; QuickStart.forget() }, sub = s(R.string.zap_quick_sub)),
            choice(R.string.prebuffer, listOf(250, 500, 1000, 1500, 2500, 5000, 10000, 20000), p.prebufferMs, { "%.1f s".format(it / 1000f) }) { p.prebufferMs = it; act.resetEngine() },
            choice(R.string.rebuffer, listOf(1000, 2000, 2500, 3000, 5000, 10000, 20000), p.rebufferMs, { "%.1f s".format(it / 1000f) }) { p.rebufferMs = it; act.resetEngine() },
            choice(R.string.buffer, listOf(10, 20, 30, 40, 60, 90, 120, 180, 300), p.buffer, { s(R.string.seconds, it) }) { p.buffer = it; act.resetEngine() },
        )
    }

    private fun jumpName(sec: Int) = if (sec >= 60) s(R.string.t_n_min, sec / 60) else s(R.string.t_n_sec, sec)

    private fun timeJumps() = panel(s(R.string.t_time_jumps)) {
        val steps = listOf(5, 10, 15, 30, 60, 120, 300, 600)
        listOfNotNull(
            choice(R.string.t_jump_bar_back, steps, p.seekBackSec, { jumpName(it) }) { p.seekBackSec = it },
            choice(R.string.t_jump_bar_fwd, steps, p.seekFwdSec, { jumpName(it) }) { p.seekFwdSec = it },
            // the remote's own keys
            if (act.isTv) num(R.string.t_jump_rw, "jump_rw", 10, steps, { jumpName(it) }) else null,
            if (act.isTv) num(R.string.t_jump_ff, "jump_ff", 10, steps, { jumpName(it) }) else null,
        )
    }

    // ------------------------------------------------------------------ Remote control

    private fun remote() = panel(s(R.string.st_remote)) {
        listOf(
            page(R.string.tv_guide) { keymapPage(R.string.tv_guide, Keymap.guide) },
            page(R.string.player) { keymapPage(R.string.player, Keymap.player) },
            header(R.string.t_move_options),
            sw(R.string.t_rc_rwff, { p.rwFfCatchup }, { p.rwFfCatchup = it }),
            sw(R.string.t_rc_rw_live, { p.rwLive }, { p.rwLive = it }),
            sw(R.string.t_rc_lr, { p.leftRightCatchup }, { p.leftRightCatchup = it }),
            // "Left rewinds live" only exists while Left/Right seek, same for Down with Down/Up
            dep(p.leftRightCatchup, sw(R.string.t_rc_left_live, { p.leftLive }, { p.leftLive = it })),
            sw(R.string.t_rc_ud, { p.upDownCatchup }, { p.upDownCatchup = it }),
            dep(p.upDownCatchup, sw(R.string.t_rc_down_live, { p.downLive }, { p.downLive = it })),
        )
    }

    /** Remote control > TV guide / Player: every key with its action, OK opens the list of actions. */
    private fun keymapPage(title: Int, scope: Keymap.Scope) = panel(s(title)) {
        scope.keys.map { (k, _) ->
            val cur = scope[k]
            MenuItem(s(k.shown), s(cur.label), keepOpen = true) {
                SidePanel(act, s(k.shown),scope.choices(k).map { a ->
                    MenuItem(s(a.label), if (a.sub != 0) s(a.sub) else null, checked = a == cur) { scope.set(k, a) }
                }, initial = scope.choices(k).indexOf(cur)).show()
            }
        } + GAP + scope.added().map { (code, a) ->
            MenuItem(Keymap.keyName(code), s(a.label), keepOpen = true) { addedKey(scope, code) }
        } + MenuItem(s(R.string.km_add), s(R.string.km_add_sub), keepOpen = true) {
            act.captureKey { code ->
                if (scope.keyOf(code) != null) act.toast(s(R.string.km_add_known)) else addedKey(scope, code)
            }
        } + GAP + MenuItem(s(R.string.km_restore), keepOpen = true) {
            act.confirm(s(R.string.km_restore_q), s(R.string.km_restore_msg), s(R.string.rs_restore)) { scope.reset(); act.refreshPanels() }
        }
    }

    /** What the added key [code] does; the first choice takes it away. */
    private fun addedKey(scope: Keymap.Scope, code: Int) {
        val cur = scope.added()[code]
        SidePanel(act, Keymap.keyName(code), listOf(MenuItem(s(R.string.km_remove), enabled = cur != null, row = true) { scope.add(code, null); act.refreshPanels() }) +
            scope.allActs.map { a -> MenuItem(s(a.label), if (a.sub != 0) s(a.sub) else null, checked = a == cur) { scope.add(code, a); act.refreshPanels() } }).show()
    }

    // ------------------------------------------------------------------ Parental controls

    /** Creates the PIN (typed twice) and turns the parental control on; [title] is the first prompt. */
    fun setPin(title: String? = null, then: (() -> Unit)? = null) {
        act.createPin(title ?: s(R.string.g_pin_create)) {
            p.parental = true
            Repo.unlocked = false; Repo.unlockedSwitch = false
            act.refreshPanels()
            then?.invoke()
        }
    }

    /** Same rows as the reference; everything under the switch is greyed out while the control is off. */
    private fun parental() = panel(s(R.string.st_parental)) {
        val on = p.parental
        val keep = arr(R.array.pin_keep)
        val methods = listOf(s(R.string.t_pin_picker), s(R.string.t_keyboard))
        fun relock() { Repo.unlocked = false; Repo.unlockedSwitch = false }
        listOfNotNull(
            MenuItem(onOff(on), switch = on, keepOpen = true) {
                if (on) { p.parental = false; relock() } else if (p.pin.isEmpty()) setPin() else { p.parental = true; relock() }
            },
            dep(on, MenuItem(s(R.string.t_change_pin), keepOpen = true) {
                act.enterPin(s(R.string.pin_current)) { act.createPin(s(R.string.pin_new)) { relock(); act.refreshPanels() } }
            }),
            // the wheels turn with a remote only
            if (act.isTv) dep(on, choice(R.string.t_pin_method, listOf(0, 1), p.pinMethod, { methods[it] }) { p.pinMethod = it }) else null,
            dep(on, choice(R.string.t_pin_keep, listOf(0, 1, 2), p.pinKeep, { keep[it] }) { p.pinKeep = it; relock() }),
            dep(on, sw(R.string.t_pin_only_channels, { p.pinOnlyChannels }, { p.pinOnlyChannels = it })),
            sw(R.string.t_hide_adult, { com.thoxy.teluma.data.Adult.hidden }, { com.thoxy.teluma.data.Adult.hidden = it }, sub = s(R.string.t_hide_adult_sub), after = { Repo.reload() }),
            header(R.string.t_pin_required_for),
            dep(on, sw(R.string.t_pin_start, { p.b("pin_start", false) }, { p.setB("pin_start", it) })),
            dep(on, sw(R.string.settings, { p.pinSettings }, { p.pinSettings = it })),
            dep(on, sw(R.string.t_pin_playlists, { p.pinPlaylists }, { p.pinPlaylists = it })),
            dep(on, sw(R.string.t_pin_epg, { p.pinEpg }, { p.pinEpg = it })),
            dep(on, sw(R.string.p_channel_options, { p.pinChannelOpts }, { p.pinChannelOpts = it })),
            dep(on, sw(R.string.p_group_options, { p.pinGroupOpts }, { p.pinGroupOpts = it })),
        )
    }

    // ------------------------------------------------------------------ Other (advanced settings)

    private fun advanced() = panel(s(R.string.st_advanced)) {
        listOf(
            page(R.string.g_search) { advSearch() },
            page(R.string.reminders) { reminders() },
            page(R.string.t_recording) { recordings() },
            page(R.string.t_vod) { advVod() },
        )
    }

    private fun advSearch() = panel(s(R.string.g_search)) {
        // the touch search opens on the keyboard, and always stays under the player
        listOfNotNull(
            if (act.isTv) sw(R.string.t_voice_search, { p.searchVoice }, { p.searchVoice = it }) else null,
            sw(R.string.t_search_history, { p.searchHistory }, { p.searchHistory = it }),
            sw(R.string.t_search_fav_first, { p.searchFavFirst }, { p.searchFavFirst = it }),
            sw(R.string.t_search_past, { p.searchPastNoCatchup }, { p.searchPastNoCatchup = it }),
            if (act.isTv) sw(R.string.t_search_stay, { p.searchStay }, { p.searchStay = it }) else null,
        )
    }

    /** minutes offered before / after a programme (reminders and recordings) */
    private val minutes = listOf(0, 1, 2, 3, 4, 5, 10, 15, 20, 30)

    /** Also the page behind the wheel of My list > Reminders. */
    fun reminders() = panel(s(R.string.reminders)) {
        val actions = arr(R.array.reminder_actions)
        listOf(
            choice(R.string.v_remind_before, minutes, p.remindBefore, { "$it" }) { p.remindBefore = it; Reminders.scheduleAll(act) },
            choice(R.string.t_popup_timeout, listOf(0, 5, 10, 15, 20, 30, 40, 50, 60), p.reminderTimeout, { if (it == 0) s(R.string.t_none) else "$it" }) { p.reminderTimeout = it },
            choice(R.string.t_default_action, listOf(0, 1, 2), p.reminderAction, { actions[it] }) { p.reminderAction = it },
            sw(R.string.t_wake_sleep, { p.reminderWake }, { p.reminderWake = it }, sub = s(R.string.t_may_not_work)),
        )
    }

    /** Also the page behind the wheel of the recordings screen. */
    fun recordings() = panel(s(R.string.t_recording)) {
        listOf(
            MenuItem(s(R.string.v_rec_folder), Recorder.label(act), keepOpen = true) { act.push(FolderScreen(act)) },
            choice(R.string.v_rec_before, minutes, p.recordBefore, { "$it" }) { p.recordBefore = it },
            choice(R.string.v_rec_after, minutes, p.recordAfter, { "$it" }) { p.recordAfter = it },
            MenuItem("Google Drive", s(if (com.thoxy.teluma.feature.GoogleDrive.connected) R.string.tr_on else R.string.off), keepOpen = true) { googleDrive() },
            sw(R.string.dl_idle, { com.thoxy.teluma.feature.Downloads.idleOnly }, { com.thoxy.teluma.feature.Downloads.idleOnly = it }),
            page(R.string.rec_series_list, "${com.thoxy.teluma.feature.SeriesRules.all.size}") { recordedSeries() },
            GAP,
            num(R.string.rec_sort, "rec_sort", 0, listOf(0, 1, 2), { s(when (it) { 1 -> R.string.rec_by_title; 2 -> R.string.rec_by_channel; else -> R.string.rec_by_day }) }),
            choice(R.string.rec_keep, listOf(0, 3, 7, 14, 30, 60, 90), Recorder.keepDays, { if (it == 0) s(R.string.t_never) else act.resources.getQuantityString(R.plurals.n_days, it, it) }) { Recorder.keepDays = it; Recorder.scheduleAll(act) },
            MenuItem(s(R.string.rec_delete_seen), keepOpen = true) { deleteSome(R.string.rec_delete_seen) { r, seen -> r.playable && "r:${r.id}" in seen } },
            MenuItem(s(R.string.rec_delete_failed), keepOpen = true) { deleteSome(R.string.rec_delete_failed) { r, _ -> r.state == com.thoxy.teluma.data.Db.Recording.FAILED } },
        )
    }

    /** The recordings that [which] says, asked first; it is given the keys of what was watched to its end. */
    private fun deleteSome(title: Int, which: (com.thoxy.teluma.data.Db.Recording, Set<String>) -> Boolean) = App.io.execute {
        val seen = Repo.playlists().flatMap { App.db.progressMap(it.id).values }.filter { it.watched }.mapTo(HashSet()) { it.key }
        val l = App.db.recordings().filter { which(it, seen) }
        App.main.post { act.deleteRecordings(s(title), l) { act.toast(s(R.string.done)) } }
    }

    /** Teluma addition: the series whose coming airings are recorded; OK on one forgets it. */
    private fun recordedSeries() = panel(s(R.string.rec_series_list)) {
        com.thoxy.teluma.feature.SeriesRules.all.map { r -> MenuItem(r.title, r.chName, icon = R.drawable.ic_cancel, keepOpen = true) { act.removeSeries(r) } }
            .ifEmpty { listOf(MenuItem(s(R.string.nothing_here), enabled = false)) }
    }

    private fun advVod() = panel(s(R.string.t_vod)) {
        listOf(
            sw(R.string.t_vod_next, { p.vodNextEpisode }, { p.vodNextEpisode = it }),
            sw(R.string.t_vod_group, { com.thoxy.teluma.data.Versions.on }, { com.thoxy.teluma.data.Versions.on = it }),
            sw(R.string.t_vod_hide_img, { p.b("vod_hide_img", false) }, { p.setB("vod_hide_img", it) }),
            // Teluma additions
            sw(R.string.t_new_notify, { com.thoxy.teluma.feature.EpisodeCheck.tell }, { on ->
                com.thoxy.teluma.feature.EpisodeCheck.tell = on
                if (on && Build.VERSION.SDK_INT >= 33) act.withPermission(android.Manifest.permission.POST_NOTIFICATIONS) {}
            }, sub = s(R.string.t_new_notify_sub)),
            sw(R.string.t_still_watching, { com.thoxy.teluma.feature.VodComfort.askStillWatching }, { com.thoxy.teluma.feature.VodComfort.askStillWatching = it }),
            sw(R.string.t_auto_skip, { com.thoxy.teluma.feature.VodComfort.autoSkip }, { com.thoxy.teluma.feature.VodComfort.autoSkip = it }),
            sw(R.string.t_auto_skip_credits, { com.thoxy.teluma.feature.VodComfort.autoSkipCredits }, { com.thoxy.teluma.feature.VodComfort.autoSkipCredits = it }),
            sw(R.string.t_online_segments, { com.thoxy.teluma.feature.SkipSources.online }, { com.thoxy.teluma.feature.SkipSources.online = it }),
            com.thoxy.teluma.feature.Trailer.let { tr -> choice(R.string.t_trailer_app, listOf("") + tr.installed(), tr.app, { if (it.isEmpty()) s(R.string.t_auto) else tr.name(it) }) { tr.app = it } },
            page(R.string.t_api_keys) { apiKeys() },
            MenuItem("Trakt", s(if (com.thoxy.teluma.feature.Trakt.connected) R.string.tr_on else R.string.off), keepOpen = true) { trakt() },
        )
    }

    /** What is watched, told to the viewer's Trakt account ([com.thoxy.teluma.feature.Trakt]). */
    private fun trakt() = panel("Trakt") {
        val t = com.thoxy.teluma.feature.Trakt
        val k = com.thoxy.teluma.feature.ApiKeys
        fun row(name: String, get: () -> String, set: (String) -> Unit) = MenuItem(name, k.masked(get()) ?: s(R.string.t_not_set), keepOpen = true) {
            act.editText(name, get(), password = true) { v -> set(v); act.refreshPanels() }
        }
        val code = t.code
        listOfNotNull(
            row("Client ID", { k.traktId }, { k.traktId = it }),
            row("Client secret", { k.traktSecret }, { k.traktSecret = it }),
            if (code != null) MenuItem(s(R.string.tr_code, code.url), code.code, info = true)
            else if (t.connected) MenuItem(s(R.string.tr_off), icon = R.drawable.ic_cancel, keepOpen = true) { t.disconnect(); act.refreshPanels() }
            else MenuItem(s(R.string.tr_connect), t.error, enabled = k.traktId.isNotEmpty() && k.traktSecret.isNotEmpty(), keepOpen = true) { t.connect { act.refreshPanels() } },
            if (code != null) MenuItem(s(R.string.v_cancel), icon = R.drawable.ic_cancel, keepOpen = true) { t.cancel(); act.refreshPanels() } else null,
            if (!t.connected) null else com.thoxy.teluma.feature.TraktImport.let { i ->
                MenuItem(s(R.string.tr_import), if (i.running) s(R.string.tr_importing) else i.last?.let { (a, b, c) -> s(R.string.tr_imported, a, b, c) }, enabled = !i.running, keepOpen = true) {
                    i.run { e -> act.toast(e?.message ?: s(R.string.done)); act.refreshPanels() }
                    act.refreshPanels()
                }
            },
            if (!t.connected) null else sw(R.string.tr_daily, { com.thoxy.teluma.feature.TraktImport.daily }, { com.thoxy.teluma.feature.TraktImport.daily = it }),
            MenuItem(s(R.string.tr_note), enabled = false),
        )
    }

    /** Recordings and backups on the viewer's Google Drive ([com.thoxy.teluma.feature.GoogleDrive]); [done]: the account was just connected. */
    fun googleDrive(done: () -> Unit = {}) = panel("Google Drive") {
        val g = com.thoxy.teluma.feature.GoogleDrive
        val k = com.thoxy.teluma.feature.ApiKeys
        fun row(name: String, get: () -> String, set: (String) -> Unit) = MenuItem(name, k.masked(get()) ?: s(R.string.t_not_set), keepOpen = true) {
            act.editText(name, get(), password = true) { v -> set(v); act.refreshPanels() }
        }
        val code = g.code
        val waits = g.pending
        listOfNotNull(
            row("Client ID", { k.driveId }, { k.driveId = it }),
            row("Client secret", { k.driveSecret }, { k.driveSecret = it }),
            if (code != null) MenuItem(s(R.string.tr_code, code.url), code.code, info = true)
            else if (g.connected) MenuItem(s(R.string.tr_off), icon = R.drawable.ic_cancel, keepOpen = true) { g.disconnect(); act.refreshPanels() }
            else MenuItem(s(R.string.tr_connect), g.error, enabled = k.driveId.isNotEmpty() && k.driveSecret.isNotEmpty(), keepOpen = true) { g.connect { act.refreshPanels(); if (g.connected) done() } },
            if (code != null) MenuItem(s(R.string.v_cancel), icon = R.drawable.ic_cancel, keepOpen = true) { g.cancel(); act.refreshPanels() } else null,
            if (waits > 0) MenuItem(s(R.string.gd_pending), size(waits), info = true) else null,
            MenuItem(s(R.string.gd_note), enabled = false),
        )
    }

    /**
     * Teluma addition: the viewer's own TMDB / OMDb / OpenSubtitles keys, empty (off) by default. With a key, the
     * titles opened are looked up there (details where the provider's are poor, subtitles on request).
     */
    private fun apiKeys() = panel(s(R.string.t_api_keys)) {
        val k = com.thoxy.teluma.feature.ApiKeys
        fun row(name: String, get: () -> String, set: (String) -> Unit) = MenuItem(name, k.masked(get()) ?: s(R.string.t_not_set), keepOpen = true) {
            act.editText(name, get(), password = true) { v -> set(v); act.refreshPanels() }
        }
        listOf(
            row("TMDB", { k.tmdb }, { k.tmdb = it }),
            row("OMDb", { k.omdb }, { k.omdb = it }),
            row("OpenSubtitles", { k.openSubtitles }, { k.openSubtitles = it }),
            row("IntroDB", { k.introDb }, { k.introDb = it }),
            MenuItem(s(R.string.t_api_keys_note), enabled = false),
        )
    }

    // ------------------------------------------------------------------ About

    /**
     * Rows of the reference page. The self-updater's row takes the place of the reference's "Check for updates", right
     * under Automatic update. By choice this app has no beta testing and no statistics (rows left out), and no account
     * (the row about the paid tier is left out). Terms of use and Privacy policy open this app's own
     * documents, read only.
     */
    private fun about() = panel(s(R.string.about)) {
        listOf(fl(R.string.a_auto_update, "auto_update", true)) +
            com.thoxy.teluma.feature.Updater.aboutRows(act) + // self-update (Teluma only), see feature/Updater.kt
            listOf(
                MenuItem(s(R.string.a_terms), keepOpen = true) { act.push(TermsScreen(act, firstStart = false)) },
                // the reference opens its web page; this app's own policy shows like its terms, read only
                MenuItem(s(R.string.a_privacy), keepOpen = true) { act.push(TermsScreen(act, firstStart = false, privacy = true)) },
                MenuItem(s(R.string.a_device_name), deviceName(), info = true),
                MenuItem(s(R.string.t_version), act.packageManager.getPackageInfo(act.packageName, 0).versionName ?: "", info = true),
                // this app's own: its licence and author
                MenuItem(s(R.string.a_license), "MIT", info = true),
                MenuItem(s(R.string.a_author), "Thoxy", info = true),
            ) +
            // additions of this app, after the reference's rows: the device's Private DNS (Android 9+)
            listOf(needs(28, MenuItem(s(R.string.private_dns), if (Build.VERSION.SDK_INT >= 28) PrivateDns.label() else null, keepOpen = true) { privateDns() }),
                MenuItem(s(R.string.c_cache), cacheSizes?.let { size(it.sum()) } ?: "—", keepOpen = true) { cache() },
                MenuItem(s(R.string.a_report), keepOpen = true) { report() })
            .also { if (cacheSizes == null) measureCache() }
    }

    /** Settings > About > Report a problem (feature/Journal.kt): nothing is sent, the user says where the file goes. */
    private fun report() = panel(s(R.string.a_report)) {
        listOf(MenuItem(s(R.string.a_report_note), enabled = false),
            MenuItem(s(R.string.net_share), keepOpen = true) { com.thoxy.teluma.feature.Journal.share(act) },
            MenuItem(s(R.string.r_save_dl), keepOpen = true) { com.thoxy.teluma.feature.Journal.save(act) })
    }

    /** sizes of the cache categories (Cache.IMAGES..TEMP), measured off the UI thread; null until then */
    private var cacheSizes: LongArray? = null
    private fun measureCache() = App.io.execute { val v = Cache.sizes(); App.main.post { cacheSizes = v; act.refreshPanels() } }
    private fun size(b: Long) = android.text.format.Formatter.formatShortFileSize(act, b)

    /** Settings > About > Cache: what each category takes, emptied one by one or all; what is not cache stays. */
    private fun cache() = panel(s(R.string.c_cache)) {
        val v = cacheSizes
        fun value(i: Int) = v?.let { size(it[i]) } ?: "—"
        fun clear(label: String, what: List<Int>) {
            val epg = Cache.EPG in what
            act.confirm(s(R.string.c_clear_q, label), s(R.string.c_kept) + if (epg) "\n" + s(R.string.c_epg_again) else "", s(R.string.c_clear)) {
                App.io.execute {
                    what.forEach { Cache.clear(it) }
                    val now = Cache.sizes()
                    App.main.post {
                        cacheSizes = now; act.toast(s(R.string.c_cleared)); act.refreshPanels()
                        // the guide comes back at once; images come back as they are drawn
                        if (epg) Repo.playlist?.let { pl -> Repo.load(pl.id); Repo.syncEpgOnly(pl, force = true) { act.refreshPanels(); measureCache() } }
                    }
                }
            }
        }
        val names = listOf(R.string.c_images, R.string.c_epg, R.string.c_updates, R.string.c_temp)
        names.mapIndexed { i, n -> MenuItem(s(n), value(i), keepOpen = true) { clear(s(n), listOf(i)) } } + listOf(
            MenuItem(s(R.string.c_total), v?.let { size(it.sum()) } ?: "—", info = true),
            MenuItem(s(R.string.c_clear_all), keepOpen = true) { clear(s(R.string.c_cache), (Cache.IMAGES..Cache.TEMP).toList()) },
            choice(R.string.c_image_limit, Cache.IMAGE_LIMITS, Cache.imageLimitMb,
                { if (it == 0) s(R.string.c_auto, size(Cache.autoImageLimit())) else size(it.toLong() shl 20) }) { Cache.imageLimitMb = it; measureCache() },
            MenuItem(s(R.string.c_kept), enabled = false),
        )
    }

    /** Off, Automatic, the known providers, another one typed by hand; applied at once, then its state is told. */
    private fun privateDns() = panel(s(R.string.private_dns)) {
        val d = PrivateDns.read()
        fun apply(mode: String, host: String? = null) = PrivateDns.set(act, mode, host) { now ->
            act.toast(s(R.string.dns_set, PrivateDns.label(now))); act.refreshPanels()
        }
        val custom = d.mode == PrivateDns.HOST && PrivateDns.PRESETS.none { it.first == d.host }
        listOf(
            header(R.string.dns_without),
            MenuItem(s(R.string.dns_off), s(R.string.dns_off_sub), checked = d.mode == PrivateDns.OFF, keepOpen = true) { apply(PrivateDns.OFF) },
            MenuItem(s(R.string.dns_auto), s(R.string.dns_auto_sub), checked = d.mode == PrivateDns.AUTO, keepOpen = true) { apply(PrivateDns.AUTO) },
            header(R.string.dns_providers),
        ) + PrivateDns.PRESETS.map { (host, name, about) ->
            MenuItem(name, s(about) + " · " + host, checked = d.mode == PrivateDns.HOST && d.host == host, keepOpen = true) { apply(PrivateDns.HOST, host) }
        } + listOf(
            MenuItem(s(R.string.dns_other), if (custom) d.host else s(R.string.dns_other_sub), checked = custom, keepOpen = true) {
                act.editText(s(R.string.dns_host), if (custom) d.host else PrivateDns.lastCustom, hint = "dns.example.com") { v ->
                    val h = PrivateDns.cleanHost(v)
                    if (h == null) act.toast(s(R.string.dns_invalid)) else { PrivateDns.lastCustom = h; apply(PrivateDns.HOST, h) }
                }
            },
            MenuItem(s(R.string.dns_note), enabled = false),
        ) + (if (act.isTv) emptyList() else listOf(MenuItem(com.thoxy.teluma.feature.AdbWireless.grantNote(), enabled = false)))
    }

    /** Name given to the device in the system settings, else its model. */
    private fun deviceName(): String =
        (try { android.provider.Settings.Global.getString(act.contentResolver, android.provider.Settings.Global.DEVICE_NAME) } catch (_: Throwable) { null })
            ?.takeIf { it.isNotBlank() } ?: (Build.MANUFACTURER.replaceFirstChar { it.uppercase() } + " " + Build.MODEL)
}
