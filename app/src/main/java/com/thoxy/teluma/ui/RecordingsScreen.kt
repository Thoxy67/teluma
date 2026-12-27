package com.thoxy.teluma.ui

import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Db
import com.thoxy.teluma.data.Epg
import com.thoxy.teluma.data.Program
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.feature.MyList
import com.thoxy.teluma.feature.Recorder
import com.thoxy.teluma.player.Playing
import com.thoxy.teluma.util.Time
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.visible
import java.io.File

fun RecordingsScreen(act: MainActivity): Screen = if (act.isTv) TvRecordingsScreen(act) else MobileRecordingsScreen(act)

/**
 * Recordings, laid out like the History of the player (reference): the days that have recordings are the categories,
 * the content lists the recordings of the focused day (title, times, progress and a red dot while it runs, the
 * recording mark while it waits, the length once done), the channel, a button on the focused row (stop, cancel,
 * delete); the description of the programme at the top right under "Recordings" and the settings wheel.
 * Right walks row -> button -> description, Up from the description reaches the wheel.
 */
class TvRecordingsScreen(act: MainActivity) : BrowseScreen(act, MenuRail.RECORDINGS) {
    private val title = sectionTitle(act)
    private val gear = IconButton(act, R.drawable.ic_settings, rest = REST_DISC) { settings() }
    private val empty = EmptyView(act, R.drawable.ic_dvr_outline)
    override val fits get() = true
    private var items: List<Db.Recording> = emptyList()
    private var days: List<Long> = emptyList()
    private var day = -1L
    private val rows = ProgramRows(act)
    private val listener: () -> Unit = { load() }
    private var last: View = rows
    private val menu = OptionsMenu(act).apply { labels = listOf(act.getString(R.string.v_external), act.getString(R.string.r_save_dl)) }
    private var menuKey = false

    init {
        pane.addView(rows, FrameLayout.LayoutParams(-1, -1))
        pane.addView(rows.desc, at(48, 160, -2, -2, Gravity.TOP or Gravity.END))
        pane.addView(title, at(176, 40, -2, 76, Gravity.TOP or Gravity.END))
        pane.addView(gear, at(48, 40, 80, 80, Gravity.TOP or Gravity.END))
        pane.addView(empty, EmptyView.place())
        pane.addView(menu, FrameLayout.LayoutParams(rp(396), rp(176)))
        menu.onClose = { closeMenu() }
        // long OK (or Menu) on a done recording: its small menu under the row (reference)
        rows.onLongClick = { e -> (e.tag as? Db.Recording)?.let { rowMenu(it) } }
        title.text = act.getString(R.string.v_recordings)
        empty.text = act.getString(R.string.v_no_recordings)
        rows.desc.outline = true
        rows.desc.alpha = 0f
        rows.onLeft = { setState(CATS) }
        rows.onRight = { last = rows.desc; rows.desc.requestFocus() }
        rows.onClick = { e -> open(e.tag as Db.Recording) }
        rows.onAction = { e -> action(e.tag as Db.Recording) }
        rows.desc.onDir = { d -> when (d) { KeyEvent.KEYCODE_DPAD_LEFT -> { last = rows; rows.requestFocus() }; KeyEvent.KEYCODE_DPAD_UP -> { last = gear; gear.requestFocus() } } }
        gear.onDir = { d ->
            when (d) {
                KeyEvent.KEYCODE_DPAD_DOWN -> if (rows.focused() != null) { last = rows.desc; rows.desc.requestFocus() }
                KeyEvent.KEYCODE_DPAD_LEFT -> if (rows.focused() != null) { last = rows; rows.requestFocus() } else setState(CATS)
            }
        }
        cats.onFocusChange = { i -> days.getOrNull(i)?.let { if (it != day) { day = it; show() } } }
        Recorder.listeners += listener
        load()
    }

    override fun onDestroy() { Recorder.listeners -= listener }

    private fun item(r: Db.Recording, now: Long): ProgramRows.Item {
        val range = Time.hm(r.start) + " — " + Time.hm(r.stop)
        val p = Repo.channel(r.pl, r.ch)?.let { c -> Epg.of(c, (r.start + r.stop) / 2)?.let { l -> Epg.find(l, (r.start + r.stop) / 2) } }?.takeIf { it.title == r.title }
        return when (r.state) {
            Db.Recording.RUNNING -> ProgramRows.Item(r.title, r.start, r.stop, r.ch, r.chName, Time.startOfDay(r.start), range,
                progress = ((now - r.start).toFloat() / (r.stop - r.start).coerceAtLeast(1)), mark = ProgramRows.REC_RUNNING, action = ProgramRows.DOT,
                airing = true, tag = r, key = r.id, cardStart = p?.start ?: r.start, cardStop = p?.stop ?: r.stop, pl = r.pl)
            Db.Recording.SCHEDULED -> ProgramRows.Item(r.title, r.start, r.stop, r.ch, r.chName, Time.startOfDay(r.start), range,
                mark = ProgramRows.REC_SCHEDULED, action = R.drawable.ic_cancel, tag = r, key = r.id, cardStart = p?.start ?: r.start, cardStop = p?.stop ?: r.stop, pl = r.pl)
            else -> ProgramRows.Item(r.title, r.start, r.stop, r.ch, r.chName, Time.startOfDay(r.start),
                range + ",  " + act.getString(R.string.minutes, Time.minutes(r.stop - r.start).coerceAtLeast(1)) +
                    (if (r.state == Db.Recording.PARTIAL) ",  " + act.getString(R.string.rec_partial) else ""),
                action = R.drawable.ic_delete, tag = r, key = r.id, cardStart = p?.start ?: r.start, cardStop = p?.stop ?: r.stop, pl = r.pl)
        }
    }

    private fun load() {
        Recorder.all { l ->
            items = l.sortedBy { it.start }
            days = items.map { Time.startOfDay(it.start) }.distinct()
            catLabels = days.map { Time.day(it).replaceFirstChar { c -> c.uppercase() } }
            if (day !in days) { day = days.firstOrNull() ?: -1L; cats.setFocus(0) }
            cats.invalidate()
            show()
        }
    }

    private fun show() {
        val now = Time.now()
        rows.items = items.filter { Time.startOfDay(it.start) == day }.map { item(it, now) }
        empty.visible(items.isEmpty())
        if (state == CONTENT && rows.focused() == null && !gear.isFocused) { last = gear; gear.requestFocus() }
    }

    private fun open(r: Db.Recording) {
        when (r.state) {
            Db.Recording.SCHEDULED, Db.Recording.RUNNING -> action(r)
            else -> {
                val url = Recorder.playUrl(act, r)
                if (url != null) {
                    // the channel and the programme give the replay's banner (logo, times, group); the file is what plays
                    act.play(Playing(Playing.VOD, r.title, url, channel = Repo.channel(r.pl, r.ch), program = Program(r.start, r.stop, r.title),
                        subtitle = r.chName, resumeKey = "r:${r.id}"))
                    act.push(act.player())
                } else action(r)
            }
        }
    }

    private fun rowMenu(r: Db.Recording) {
        if (!r.playable) return
        menu.onPick = { i -> closeMenu(); if (i == 0) act.openExternalRecording(r.id, r.title) else com.thoxy.teluma.feature.RecordingExport.save(act, r) }
        // 8 px in from the row, 1 px under it
        (menu.layoutParams as FrameLayout.LayoutParams).apply { marginStart = dp(28); topMargin = (rows.focusedBottom + 1f).toInt(); menu.layoutParams = this }
        rows.looksFocused = true
        menu.open()
    }

    private fun closeMenu() { if (!menu.isOpen) return; menu.close(); rows.looksFocused = false; rows.requestFocus() }

    /** Menu on a done recording opens its menu at once; Menu again closes it. */
    override fun onKey(e: KeyEvent): Boolean {
        if (e.keyCode != KeyEvent.KEYCODE_MENU) return false
        if (menu.isOpen) { if (e.repeatCount == 0) closeMenu(); return true }
        if (e.repeatCount == 0 && state == CONTENT && rows.isFocused) (rows.focused()?.tag as? Db.Recording)?.let { rowMenu(it) }
        return true
    }

    override fun onBack(): Boolean { if (menu.isOpen) { closeMenu(); return true }; return super.onBack() }

    /** The button of the row: stop a recording that runs, cancel one that waits, delete one that is done. */
    private fun action(r: Db.Recording) {
        fun s(id: Int) = act.getString(id)
        when (r.state) {
            Db.Recording.RUNNING -> act.confirm2(s(R.string.p_stop_rec_q), null, s(R.string.v_stop), s(R.string.v_cancel)) { Recorder.stop(r.id) }
            Db.Recording.SCHEDULED -> act.confirm2(s(R.string.v_cancel_recording_q), null, s(R.string.v_cancel_recording), s(R.string.v_cancel)) { Recorder.delete(act, r) { load() } }
            else -> act.confirm2(s(R.string.v_delete_recording_q), null, s(R.string.v_delete), s(R.string.v_cancel)) { Recorder.delete(act, r) { load() } }
        }
    }

    /** The wheel: the Recording page of the settings (folder, minutes recorded before and after a programme). */
    private fun settings() { SettingsMenu(act).recordings() }

    override fun focusContent() {
        if (rows.focused() == null) last = gear
        last.requestFocus()
    }

    /** the description has no room next to the days */
    override fun onState() { rows.desc.alpha = if (state == CONTENT) 1f else 0f; if (state != CONTENT) last = rows }

    override fun onShow() { super.onShow(); load() }
}

/** Record / remind actions for a programme in the guide. */
fun programActions(act: MainActivity, c: Channel, p: Program?): List<MenuItem> {
    val now = Time.now()
    val out = ArrayList<MenuItem>()
    if (p == null || p.isNow(now)) out += MenuItem(act.getString(R.string.record), icon = R.drawable.ic_record) { act.recordNow(c, p) }
    if (p != null && p.start > now) {
        out += MenuItem(act.getString(R.string.schedule_recording), icon = R.drawable.ic_record) { act.scheduleRecording(c, p) }
        out += MenuItem(act.getString(R.string.remind), icon = R.drawable.ic_bell) { act.toggleReminder(c, p) }
    }
    if (p != null) out += MenuItem(act.getString(R.string.mylist_toggle), icon = R.drawable.ic_bookmark) { act.toggleMyList(MyList.entryOf(c, p)) }
    return out
}
