package com.thoxy.teluma.ui

import android.graphics.drawable.Drawable
import android.view.KeyEvent
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Custom
import com.thoxy.teluma.data.Group
import com.thoxy.teluma.data.Program
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.feature.Recorder
import com.thoxy.teluma.util.Rtl
import com.thoxy.teluma.util.Time
import kotlin.math.abs

/**
 * What the menu of the TV guide opens besides playback: the channel options and group options panels,
 * the manager modes of the grid (favourites, locking, visibility, reordering, copying), group creation,
 * EPG assignment and custom recordings. Texts are those of the reference app.
 */
class GuideManage(private val act: MainActivity, screen: GuideScreen?) {
    /** the guide screen of the manager modes; the touch interface uses only the single channel actions (no screen) */
    private val owner = screen
    private val screen: GuideScreen get() = owner!!
    companion object {
        const val NONE = 0
        const val FAV = 1
        const val LOCK = 2
        const val VIS = 3
        const val REORDER = 4
        const val COPY = 5
        private const val ICON = 0xFFA1A2A3.toInt()
        private const val ICON_OFF = 0xFF606264.toInt()
    }

    var mode = NONE; private set
    val active get() = mode != NONE
    /** frame around the focused row of the grid in the current mode */
    val outline get() = if (mode != REORDER) 0 else if (sel.isEmpty()) EpgGrid.OUTLINE_IDLE else EpgGrid.OUTLINE_MENU

    private val grid get() = screen.grid
    /** playlist of the channel or group being managed (several playlists can be on) */
    private var forPl = 0L
    private val pl get() = if (forPl > 0) forPl else Repo.playlist?.id ?: -1L
    private fun s(id: Int) = act.getString(id)
    private fun toast(id: Int) = act.toast(s(id))
    private fun icon(id: Int): Drawable? = icons.getOrPut(id) { act.getDrawable(id) }
    private val icons = HashMap<Int, Drawable?>()

    /** keys of the selected channels (reorder, copy) */
    private val sel = LinkedHashSet<String>()
    /** channels of the group being reordered */
    private var work = ArrayList<Channel>()
    private var moved = false
    private var groupKey = ""

    // ------------------------------------------------------------------ manager modes

    fun enter(m: Int) {
        val g = screen.group ?: return
        if (active) return
        if (g.channels.isEmpty() && m != VIS) { toast(R.string.g_no_channel_in_group); return }
        if (m == REORDER && g.channels.size < 2) { toast(R.string.g_two_or_more); return }
        if (m == LOCK) {
            // locking needs a PIN: created now if there is none, asked otherwise
            if (App.prefs.pin.isEmpty()) { SettingsMenu(act).setPin(s(R.string.g_pin_create)) { start(m, g) }; return }
            if (!App.prefs.parental) App.prefs.parental = true
            act.withPin(true) { start(m, g) }
            return
        }
        start(m, g)
    }

    private fun start(m: Int, g: Group) {
        forPl = g.pl
        mode = m; sel.clear(); moved = false; groupKey = g.key
        val keep = grid.focusedChannel()
        when (m) {
            VIS -> grid.channels = Repo.withHidden(g)
            REORDER -> { work = ArrayList(g.channels); grid.channels = work }
        }
        grid.focusChannel(keep)
        grid.marks = when (m) {
            FAV -> { c -> icon(if (c.fav) R.drawable.ic_star else R.drawable.ic_star_border) }
            LOCK -> { c -> icon(if (Repo.hasLock(c)) R.drawable.ic_lock else R.drawable.ic_lock_open) }
            VIS -> { c -> icon(if (Repo.isHidden(c)) R.drawable.ic_hide else R.drawable.ic_visibility) }
            COPY -> { c -> icon(if (c.key in sel) R.drawable.ic_check_box else R.drawable.ic_check_box_blank) }
            else -> { c -> if (c.key in sel) icon(R.drawable.ic_check_box) else null }
        }
        grid.markTint = { c ->
            when (m) {
                // the set state in the theme colour, as the reference does for favourites
                FAV -> if (c.fav) EpgGrid.ACCENT else ICON
                LOCK -> if (Repo.hasLock(c)) EpgGrid.ACCENT else ICON
                VIS -> if (Repo.isHidden(c)) ICON_OFF else ICON
                else -> if (c.key in sel) EpgGrid.ACCENT else ICON
            }
        }
        grid.outline = outline
        // the three keys of the mode, on one line
        screen.showHint(s(when (m) { REORDER -> R.string.g_reorder_hint; COPY -> R.string.g_copy_hint; else -> R.string.g_manage_hint })
            .replace(Regex("<br\\s*/?>\\s*"), ", ").replace("<b> ", "<b>").replace(" </b>", "</b> "), stay = true)
        grid.requestFocus()
    }

    /** Back: the mode ends and its changes are applied to the lists. */
    fun exit() {
        if (!active) return
        if (mode == REORDER && moved) {
            Custom.put(pl, "go:$groupKey", work.map { it.key })
            Custom.put(pl, "gs:$groupKey", Custom.SORT_MANUAL)
        }
        mode = NONE; sel.clear()
        grid.marks = null; grid.markTint = null; grid.outline = 0
        screen.hideHint()
        Repo.reload()
        // the grid shows the group again at once (without the hidden channels of "manage visibility")
        screen.rebind()
    }

    /** Key down while a mode is on. Up / Down / CH+- stay with the grid, everything else is the mode's. */
    fun key(e: KeyEvent): Boolean {
        val first = e.repeatCount == 0
        // the hint names the keys of the remote, Left and Right, in every language
        when (Rtl.key(e.keyCode)) {
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE,
            KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_CHANNEL_DOWN -> return false
            KeyEvent.KEYCODE_DPAD_UP -> { if (mode == REORDER && sel.isNotEmpty()) { step(-1); return true }; return false }
            KeyEvent.KEYCODE_DPAD_DOWN -> { if (mode == REORDER && sel.isNotEmpty()) { step(1); return true }; return false }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> if (first) toggle()
            KeyEvent.KEYCODE_DPAD_LEFT -> if (first) when (mode) {
                REORDER -> toEdge(top = true)
                COPY -> selectionOptions()
                else -> act.confirm(s(R.string.g_reset_all_q), s(R.string.g_reset_msg), s(R.string.g_reset)) { setAll(false) }
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (first) when (mode) {
                REORDER -> toEdge(top = false)
                COPY -> copyOrMove()
                else -> act.confirm(s(R.string.g_set_all_q), s(R.string.g_reset_msg), s(R.string.g_set)) { setAll(true) }
            }
        }
        return true
    }

    private fun set(c: Channel, on: Boolean) {
        when (mode) {
            FAV -> Repo.setFavNow(c, on)
            LOCK -> Repo.setFlagNow("lock", "c:" + c.key, on, if (c.pl > 0) c.pl else pl)
            // "set" = visible
            VIS -> Repo.setFlagNow("hide", "c:" + c.key, !on, if (c.pl > 0) c.pl else pl)
        }
    }

    private fun isSet(c: Channel) = when (mode) {
        FAV -> c.fav
        LOCK -> Repo.hasLock(c)
        VIS -> !Repo.isHidden(c)
        else -> c.key in sel
    }

    private fun toggle() {
        val c = grid.focusedChannel() ?: return
        if (mode == REORDER || mode == COPY) { if (!sel.remove(c.key)) sel += c.key; grid.outline = outline }
        else set(c, !isSet(c))
        grid.invalidate()
    }

    private fun setAll(on: Boolean) {
        if (!active) return
        // the channels that change, in one go: one by one, each copied the whole set of flags and queued its own
        // write (a group of 20,000 channels held the main thread for seconds)
        val todo = grid.channels.filter { isSet(it) != on }
        if (todo.isNotEmpty()) when (mode) {
            FAV -> Repo.setFavsNow(todo, on)
            LOCK -> Repo.setFlagsNow("lock", todo.map { c -> (if (c.pl > 0) c.pl else pl) to "c:" + c.key }.distinct(), on)
            // "set" = visible
            VIS -> Repo.setFlagsNow("hide", todo.map { c -> (if (c.pl > 0) c.pl else pl) to "c:" + c.key }.distinct(), !on)
        }
        grid.invalidate()
    }

    /** Reorder: the selected channels move one row up or down, together. */
    private fun step(dir: Int) {
        val idx = work.indices.filter { work[it].key in sel }
        if (idx.isEmpty()) return
        if (dir < 0 && idx.first() == 0 || dir > 0 && idx.last() == work.size - 1) return
        val focus = grid.focusedChannel()
        for (i in if (dir < 0) idx else idx.reversed()) { val c = work[i]; work[i] = work[i + dir]; work[i + dir] = c }
        applyOrder(focus)
    }

    /** Reorder: the selected channels go to the top or to the bottom of the group. */
    private fun toEdge(top: Boolean) {
        if (sel.isEmpty()) return
        val picked = work.filter { it.key in sel }
        val rest = work.filter { it.key !in sel }
        val focus = grid.focusedChannel()
        work = ArrayList(if (top) picked + rest else rest + picked)
        applyOrder(focus)
    }

    /** The focus follows the channel it was on. */
    private fun applyOrder(focus: Channel?) {
        moved = true
        grid.channels = work
        grid.focusChannel(focus)
    }

    /** Copy mode, Left. */
    private fun selectionOptions() {
        val all = grid.channels.map { it.key }
        screen.openSelectionMenu(listOf(
            GuidePopup.Entry(s(R.string.g_select_all)) { sel.clear(); sel += all; grid.invalidate() },
            GuidePopup.Entry(s(R.string.g_deselect_all)) { sel.clear(); grid.invalidate() },
            GuidePopup.Entry(s(R.string.g_invert_sel)) { val inv = all.filter { it !in sel }; sel.clear(); sel += inv; grid.invalidate() },
        ))
    }

    /** Copy mode, Right: the step of the reference where the groups to copy or move the selected channels to are ticked. */
    private fun copyOrMove() {
        if (sel.isEmpty()) return
        val id = pl
        val keys = sel.toList()
        fun done(move: Boolean, to: List<String>) {
            if (to.isEmpty()) return
            if (move) {
                // a channel has one group of its own: the first one ticked; the others get it as a copy
                Custom.putAll(id, keys.associate { "cg:$it" to to.first() })
                Custom.put(id, "gx:$groupKey", Custom.groupExtra(id, groupKey) - keys.toSet())
                for (t in to.drop(1)) Custom.put(id, "gx:$t", (Custom.groupExtra(id, t) + keys).distinct())
            } else for (t in to) Custom.put(id, "gx:$t", (Custom.groupExtra(id, t) + keys).distinct())
            toast(if (move) R.string.g_moved else R.string.g_copied)
            exit()
        }
        val targets = Repo.groups.filter { it.special == 0 && !it.isHeader && it.pl == id || it.special == 0 && !it.isHeader && !Repo.multi }
            .map { it.key to it.name }.distinctBy { it.first }.filter { it.first != groupKey }
        val plName = Repo.playlists().firstOrNull { it.id == id }?.name ?: Repo.playlist?.name.orEmpty()
        act.push(WizardScreen(act, first = false, copyTargets = CopyTargets(plName, targets, { done(false, it) }, { done(true, it) }) { then ->
            createGroup { key -> then(key, Custom.groupName(id, key) ?: key) }
        }))
    }

    // ------------------------------------------------------------------ single channel actions of the menu

    fun toggleLock(c: Channel) {
        forPl = c.pl
        val key = "c:" + c.key
        val locked = Repo.hasLock(c)
        fun apply() { Repo.setFlag("lock", key, !locked, pl); toast(if (locked) R.string.g_ch_unlocked else R.string.g_ch_locked) }
        if (App.prefs.pin.isEmpty()) { SettingsMenu(act).setPin(s(R.string.g_pin_create)) { apply() }; return }
        if (!App.prefs.parental) App.prefs.parental = true
        // unlocking asks for the PIN
        act.withPin(locked) { apply() }
    }

    fun hide(c: Channel) = act.confirm(s(R.string.g_hide_ch_q), s(R.string.g_hide_ch_msg)) { Repo.setFlag("hide", "c:" + c.key, true, if (c.pl > 0) c.pl else pl) }

    /** "Create group": the assistant of the reference (parent playlist, then the name); [then] gets the key of the new group. */
    fun createGroup(then: ((String) -> Unit)? = null) {
        act.push(WizardScreen(act, first = false, onGroup = { all, name ->
            val id = pl
            if (name.isBlank() || id < 0) return@WizardScreen
            App.io.execute {
                // "All playlists": the group is created in every playlist
                val ids = if (all) Repo.playlists().map { it.id } else listOf(id)
                App.main.post {
                    for (p in ids) if (name !in Custom.createdGroups(p) && (p != id || name !in Repo.allGroupNames)) Custom.put(p, "groups", Custom.createdGroups(p) + name)
                    toast(R.string.g_group_created)
                    if (then != null) then(name) else Repo.reload()
                }
            }
        }))
    }

    /** "Assign EPG": every channel of the playlist's EPG sources; the chosen one feeds this channel (panel of the reference). */
    fun assignEpg(c: Channel) {
        forPl = c.pl
        val id = pl
        val panel = screen.epgPanel
        fun load(focusCurrent: Boolean = true) = App.io.execute {
            val list = App.db.epgChannelList(id)
            App.main.post {
                val cur = Repo.allChannels.firstOrNull { it.same(c) }?.epg ?: c.epg
                val used = Repo.allChannels.filter { it.pl == c.pl || !Repo.multi }.mapTo(HashSet()) { it.epg }
                panel.open(list, cur.ifEmpty { null }, used)
            }
        }
        fun set(epg: String?) {
            Custom.put(id, "ce:" + c.key, epg)
            screen.closeEpgPanel()
            Repo.reload()
            // a guide channel not fetched so far: its programmes come with an EPG update
            if (epg != null && epg != Repo.NO_GUIDE) App.io.execute {
                if (epg !in App.db.epgChannels(id)) Repo.playlists().firstOrNull { it.id == id }?.let { p -> App.main.post { Repo.syncEpgOnly(p) } }
            }
        }
        panel.onPick = { set(it) }
        // no guide at all: an automatic match would otherwise come back at the next update
        panel.onUnassign = { set(Repo.NO_GUIDE) }
        panel.onClose = { screen.closeEpgPanel() }
        panel.onFullScan = { Repo.playlists().firstOrNull { it.id == id }?.let { p -> Repo.syncEpgOnly(p, force = true) { load() } } }
        load()
    }

    // ------------------------------------------------------------------ custom recording

    fun customRecording(c: Channel, p: Program? = null) {
        SidePanel(act, s(R.string.g_custom_rec), listOf(
            MenuItem(s(R.string.g_new_rec), keepOpen = true) { newRecording(c, p) },
            MenuItem(s(R.string.g_all_rec)) { act.push(RecordingsScreen(act)) },
        )).show()
    }

    /**
     * New recording, as the reference shows it (title = the channel): start date, start time and duration of the focused
     * programme (wheels), repeat days, name ("title date time", the title alone when it repeats), then "Schedule recording".
     */
    private fun newRecording(c: Channel, prog: Program?) {
        val minute = 60_000L
        val now = Time.now()
        val cal = java.util.Calendar.getInstance()
        var start = prog?.start ?: (now - now % (5 * minute) + 5 * minute)
        var duration = ((prog?.let { it.stop - it.start } ?: 3_600_000L) / minute).toInt()
        val days = BooleanArray(7)   // Monday first
        var name: String? = null
        val dateFmt = java.text.DateFormat.getDateInstance(java.text.DateFormat.SHORT)
        val title = prog?.title ?: c.name
        fun repeats() = days.any { it }
        fun nameNow() = name ?: if (repeats()) title else title + " " + dateFmt.format(java.util.Date(start)) + " " + Time.hm(start)
        val weekdays = java.text.DateFormatSymbols.getInstance().weekdays
        val build = {
            listOf(
                MenuItem(s(R.string.g_start_date), dateFmt.format(java.util.Date(start)), keepOpen = true) {
                    cal.timeInMillis = start
                    val y0 = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)
                    val months = java.text.DateFormatSymbols.getInstance().shortMonths.take(12)
                    act.wheelPicker(s(R.string.g_start_date), listOf(
                        Wheel((1..31).map { "%02d".format(it) }, cal.get(java.util.Calendar.DAY_OF_MONTH) - 1),
                        Wheel(months, cal.get(java.util.Calendar.MONTH)),
                        Wheel((y0..y0 + 1).map { it.toString() }, (cal.get(java.util.Calendar.YEAR) - y0).coerceIn(0, 1)),
                    ), listOf("/", "/")) { r ->
                        cal.timeInMillis = start
                        cal.set(java.util.Calendar.DAY_OF_MONTH, 1); cal.set(java.util.Calendar.YEAR, y0 + r[2]); cal.set(java.util.Calendar.MONTH, r[1])
                        cal.set(java.util.Calendar.DAY_OF_MONTH, (r[0] + 1).coerceAtMost(cal.getActualMaximum(java.util.Calendar.DAY_OF_MONTH)))
                        start = cal.timeInMillis; act.refreshPanels()
                    }
                },
                MenuItem(s(R.string.g_start_time), Time.hm(start), keepOpen = true) {
                    cal.timeInMillis = start
                    act.wheelPicker(s(R.string.g_start_time), listOf(
                        Wheel((0..23).map { "%02d".format(it) }, cal.get(java.util.Calendar.HOUR_OF_DAY)),
                        Wheel((0..59).map { "%02d".format(it) }, cal.get(java.util.Calendar.MINUTE)),
                    ), listOf(":")) { r ->
                        cal.timeInMillis = start; cal.set(java.util.Calendar.HOUR_OF_DAY, r[0]); cal.set(java.util.Calendar.MINUTE, r[1])
                        start = cal.timeInMillis; act.refreshPanels()
                    }
                },
                MenuItem(s(R.string.g_duration), "%d:%02d".format(duration / 60, duration % 60), keepOpen = true) {
                    act.wheelPicker(s(R.string.g_duration), listOf(
                        Wheel((0..23).map { it.toString() }, (duration / 60).coerceAtMost(23)),
                        Wheel((0..59).map { "%02d".format(it) }, duration % 60),
                    ), listOf(":")) { r -> duration = (r[0] * 60 + r[1]).coerceAtLeast(1); act.refreshPanels() }
                },
                MenuItem(s(R.string.g_repeat), s(if (repeats()) R.string.g_on else R.string.g_off), keepOpen = true) {
                    val rows = { (0..6).map { d ->
                        // Calendar: Sunday = 1 .. Saturday = 7; the reference lists Monday first
                        MenuItem(weekdays[(d + 1) % 7 + 1], keepOpen = true, switch = days[d]) { days[d] = !days[d]; act.refreshPanels() }
                    } }
                    SidePanel(act, s(R.string.g_repeat), rows(), builder = rows).show()
                },
                MenuItem(s(R.string.name), nameNow(), keepOpen = true) {
                    act.editText(s(R.string.name), nameNow()) { n -> name = n.takeIf { it.isNotBlank() }; act.refreshPanels() }
                },
                MenuItem(s(R.string.g_schedule_rec)) {
                    val n = nameNow()
                    // a repeated recording is scheduled for its days of the next four weeks (the same hour over a clock change)
                    val starts = if (!repeats()) listOf(start) else (0 until 28).map { n -> cal.timeInMillis = start; cal.add(java.util.Calendar.DAY_OF_YEAR, n); cal.timeInMillis }.filter {
                        cal.timeInMillis = it; days[(cal.get(java.util.Calendar.DAY_OF_WEEK) + 5) % 7]
                    }
                    // (a locked channel: the PIN first, once for all of them)
                    act.watchGate(c) {
                        starts.forEachIndexed { i, st ->
                            val p = Program(st, st + duration * minute, n)
                            if (st <= Time.now()) { if (i == 0) act.recordNow(c, p, admitted = true) }
                            else Recorder.schedule(act, c, p) { if (i == starts.indexOfFirst { it > Time.now() }) toast(R.string.g_rec_scheduled) }
                        }
                    }
                    act.closeAllPanels()
                },
            )
        }
        SidePanel(act, c.name, build(), builder = build).show()
    }

    // ------------------------------------------------------------------ channel options

    private fun offsetText(min: Int) = (if (min < 0) "-" else "") + "%d:%02d".format(abs(min) / 60, abs(min) % 60)
    private fun yesNo(b: Boolean) = s(if (b) R.string.g_yes else R.string.g_no)
    private fun hwSw(sw: Boolean) = s(if (sw) R.string.g_sw else R.string.g_hw)

    private fun <V> choice(label: Int, values: List<V>, current: V, name: (V) -> String, set: (V) -> Unit) =
        MenuItem(s(label), name(current), keepOpen = true) {
            SidePanel(act, s(label), values.map { v -> MenuItem(name(v), checked = v == current) { set(v); act.refreshPanels() } }).show()
        }

    /** Applies a change of the options to the lists; the open panels show the new values. */
    private fun changed() { Repo.reload { act.refreshPanels() }; act.refreshPanels() }

    /** Channel options (Green, or the menu): the nine settings of the reference panel. */
    fun channelOptions(ch: Channel) {
        forPl = ch.pl
        val id = pl
        val key = ch.key
        val build = {
            val c = Repo.allChannels.firstOrNull { it.same(ch) } ?: ch
            val own = Custom.channelName(id, key)
            val locked = Repo.hasLock(c)
            val playingThis = ch.same(act.playing?.channel)
            listOf(
                MenuItem(s(R.string.g_ch_name), c.name, keepOpen = true) {
                    act.editText(s(R.string.g_ch_name), c.name) { n -> Custom.put(id, "cn:$key", n.takeIf { it.isNotBlank() && it != c.origName }); changed() }
                },
                MenuItem(s(R.string.g_restore_ch_name), c.origName, enabled = own != null, keepOpen = true) { Custom.put(id, "cn:$key", null); changed() },
                choice(R.string.g_name_editor, listOf(true, false), App.prefs.b("name_editor", false), { s(if (it) R.string.g_on else R.string.g_off) }) { App.prefs.setB("name_editor", it); changed() },
                choice(R.string.g_audio_dec, listOf(false, true), Custom.swAudio(id, key) ?: App.prefs.swAudio, { hwSw(it) }) {
                    Custom.put(id, "ad:$key", if (it == App.prefs.swAudio) null else it); if (playingThis) act.resetEngine()
                },
                choice(R.string.g_video_dec, listOf(false, true), Custom.swVideo(id, key) ?: App.prefs.swVideo, { hwSw(it) }) {
                    Custom.put(id, "vd:$key", if (it == App.prefs.swVideo) null else it); if (playingThis) act.resetEngine()
                },
                choice(R.string.g_use_external, listOf(false, true), Custom.external(id, "c:$key") ?: false, { yesNo(it) }) { Custom.put(id, "x:c:$key", if (it) true else null) },
                MenuItem(s(R.string.g_epg_offset), offsetText(Custom.channelEpgOffset(id, key)), keepOpen = true) {
                    act.offsetPicker(s(R.string.g_epg_offset), Custom.channelEpgOffset(id, key)) { m -> Custom.put(id, "eo:$key", if (m == 0) null else m); changed() }
                },
                MenuItem(s(R.string.g_ch_logo), Custom.logos(id)[key]?.substringAfterLast('/') ?: s(R.string.g_logo_auto), keepOpen = true, oneLine = true) { logoOptions(c, id) },
                MenuItem(s(if (locked) R.string.g_unlock_ch else R.string.g_lock_ch), keepOpen = true) { toggleLock(c); App.main.postDelayed({ act.refreshPanels() }, 400) },
                MenuItem(s(R.string.g_hide_ch)) { hide(c) },
            )
        }
        SidePanel(act, ch.name, build(), builder = build).show()
    }

    /** The image of one channel: an address, a file, or what the sources of the settings give. */
    private fun logoOptions(c: Channel, id: Long) {
        fun put(v: String?) { Custom.put(id, "lg:" + c.key, v); changed() }
        SidePanel(act, s(R.string.g_ch_logo), listOf(
            MenuItem(s(R.string.g_logo_auto), checked = Custom.logos(id)[c.key] == null) { put(null) },
            MenuItem(s(R.string.g_logo_url)) {
                act.editText(s(R.string.g_logo_url), Custom.logos(id)[c.key]?.takeIf { it.startsWith("http") }.orEmpty(), hint = "https://") { v -> put(v.trim().takeIf { it.startsWith("http://") || it.startsWith("https://") }) }
            },
            MenuItem(s(R.string.g_logo_file)) { act.withAllFiles {
                act.push(FilePickerScreen(act, FilePickerScreen.IMAGE, onPick = { place -> act.pop(); keepLogo(c, id) {
                    if (com.thoxy.teluma.feature.NetStorage.isNet(place)) com.thoxy.teluma.feature.NetStorage.read(place) else java.io.File(place).inputStream() } },
                    onSystem = { act.pickFile(Picked.IMAGE) { uri -> act.pop(); keepLogo(c, id) { act.contentResolver.openInputStream(android.net.Uri.parse(uri)) } } }))
            } },
        )).show()
    }

    /** The image is copied into the app: the file it comes from may leave with its stick or its server. */
    private fun keepLogo(c: Channel, id: Long, open: () -> java.io.InputStream?) = App.io.execute {
        val f = java.io.File(java.io.File(act.filesDir, "logos").apply { mkdirs() }, "${id}_${Integer.toHexString(c.key.hashCode())}_${System.currentTimeMillis()}")
        val ok = try {
            f.outputStream().use { o -> open()!!.use { i -> i.copyTo(o) } }
            android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }.also { android.graphics.BitmapFactory.decodeFile(f.path, it) }.outWidth > 0
        } catch (_: Exception) { false }
        val was = Custom.logos(id)[c.key]
        if (!ok) f.delete() else if (was != null && was.startsWith(act.filesDir.path)) java.io.File(was).delete()
        App.main.post { if (ok) { Custom.put(id, "lg:" + c.key, f.path); changed() } else act.toast(s(R.string.g_logo_bad)) }
    }

    // ------------------------------------------------------------------ group options

    /** Group options (Yellow, Menu on a group, or the menu): five settings for the categories, ten for a group. */
    fun groupOptions(g: Group) {
        forPl = g.pl
        val id = pl
        val key = g.key
        val sorts = listOf(Custom.SORT_PLAYLIST, Custom.SORT_NAME, Custom.SORT_MANUAL)
        fun sortName(v: Int) = s(when (v) { Custom.SORT_NAME -> R.string.g_sort_name; Custom.SORT_MANUAL -> R.string.g_sort_manual; else -> R.string.g_sort_playlist })
        // without a choice of its own the group follows Appearance > TV guide > channel sorting
        fun sortNow() = Custom.groupSort(id, key).let { if (it != Custom.SORT_DEFAULT) it else if (App.prefs.i("ch_sort", 0) == 1) Custom.SORT_NAME else Custom.SORT_PLAYLIST }
        val build = {
            val locked = Repo.hasLock(g)
            val sort = choice(R.string.g_ch_sort, sorts, sortNow(), { sortName(it) }) { Custom.put(id, "gs:$key", it); changed() }
            // the reorder mode belongs to the TV guide: the touch interface (no guide screen) goes without it
            val reorder = if (owner == null) null else MenuItem(s(R.string.g_reorder)) {
                act.closeAllPanels()
                (screen.shown.firstOrNull { it.key == key && it.pl == g.pl } ?: g).let { screen.selectGroup(it) }
                enter(REORDER)
            }
            val external = choice(R.string.g_use_external, listOf(false, true), Custom.external(id, "g:$key") ?: false, { yesNo(it) }) { Custom.put(id, "x:g:$key", if (it) true else null) }
            val manageGroups = MenuItem(s(R.string.g_manage_groups), keepOpen = true) { SettingsMenu(act).manageGroups() }
            val check = MenuItem(s(R.string.cc_title), keepOpen = true) { act.checkChannels((Repo.groups.firstOrNull { it.key == key && it.pl == g.pl } ?: g).channels) }
            when (g.special) {
                Group.ALL -> listOfNotNull(sort, reorder,
                    MenuItem(s(R.string.g_show_hidden_groups), keepOpen = true, switch = Custom.bool(id, "all_hidden", false)) { Custom.put(id, "all_hidden", !Custom.bool(id, "all_hidden", false)); changed() },
                    external, manageGroups)
                // the favourites category was not opened on the reference: the settings that apply to it
                Group.FAV -> listOfNotNull(sort, reorder, external, check, manageGroups)
                else -> {
                    val own = Custom.groupName(id, key)
                    listOfNotNull(
                        MenuItem(s(R.string.g_group_name), own ?: key, keepOpen = true) {
                            act.editText(s(R.string.g_group_name), own ?: key) { n -> Custom.put(id, "gn:$key", n.takeIf { it.isNotBlank() && it != key }); changed() }
                        },
                        MenuItem(s(R.string.g_restore_group_name), key, enabled = own != null, keepOpen = true) { Custom.put(id, "gn:$key", null); changed() },
                        sort, reorder,
                        MenuItem(s(R.string.g_only_favs), keepOpen = true, switch = Custom.groupFavOnly(id, key)) { Custom.put(id, "gf:$key", if (Custom.groupFavOnly(id, key)) null else true); changed() },
                        external, check,
                        MenuItem(s(R.string.g_epg_offset), offsetText(Custom.groupEpgOffset(id, key)), keepOpen = true) {
                            act.offsetPicker(s(R.string.g_epg_offset), Custom.groupEpgOffset(id, key)) { m -> Custom.put(id, "ge:$key", if (m == 0) null else m); changed() }
                        },
                        MenuItem(s(if (locked) R.string.g_unlock_group else R.string.g_lock_group), keepOpen = true) { toggleGroupLock(key, locked) },
                        MenuItem(s(R.string.g_hide_group)) {
                            act.confirm(s(R.string.g_hide_group_q), s(R.string.g_hide_group_msg)) { Repo.setFlag("hide", "g:$key", true, pl) }
                        },
                        manageGroups,
                        // a group made with "Create group" can be deleted
                        if (g.created) MenuItem(s(R.string.g_delete_group)) {
                            act.confirm(s(R.string.g_delete_group_q), act.getString(R.string.g_delete_group_msg, own ?: key)) { deleteGroup(key) }
                        } else null,
                    )
                }
            }
        }
        // with several playlists the title names the playlist too ("<playlist>  •  <group>")
        SidePanel(act, Repo.groupLabel(g), build(), builder = build).show()
    }

    private fun toggleGroupLock(key: String, locked: Boolean) {
        fun apply() {
            Repo.setFlag("lock", "g:$key", !locked, pl)
            toast(if (locked) R.string.g_group_unlocked else R.string.g_group_locked)
            App.main.postDelayed({ act.refreshPanels() }, 400)
        }
        if (App.prefs.pin.isEmpty()) { SettingsMenu(act).setPin(s(R.string.g_pin_create)) { apply() }; return }
        if (!App.prefs.parental) App.prefs.parental = true
        act.withPin(locked) { apply() }
    }

    private fun deleteGroup(key: String) {
        val id = pl
        val gone = HashMap<String, Any?>()
        gone["groups"] = Custom.createdGroups(id) - key
        // its channels go back to their playlist group
        for ((ch, g) in Custom.overrides(id).groups) if (g == key) gone["cg:$ch"] = null
        for (k in listOf("gx", "gn", "gs", "go", "gf", "ge")) gone["$k:$key"] = null
        gone["x:g:$key"] = null
        Custom.putAll(id, gone)
        Repo.reload()
    }
}
