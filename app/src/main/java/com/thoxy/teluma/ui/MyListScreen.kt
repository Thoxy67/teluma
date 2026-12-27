package com.thoxy.teluma.ui

import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Db
import com.thoxy.teluma.data.Program
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.data.Vod
import com.thoxy.teluma.feature.MyList
import com.thoxy.teluma.feature.Reminders
import com.thoxy.teluma.util.Time
import com.thoxy.teluma.util.visible
import org.json.JSONObject

fun MyListScreen(act: MainActivity): Screen = if (act.isTv) TvMyListScreen(act) else MobileMyListScreen(act)

/**
 * My list: My TV programs, My reminders, My movies, My shows. The programmes and the reminders are laid out like the
 * History of the player (reference): by day, the channel, the description at the top right, the group of the channel
 * at the bottom right. My TV programs has a bin at the top right (everything) and one on the focused row; the
 * reminders have their settings wheel there. Movies and shows are a wall of posters.
 */
class TvMyListScreen(act: MainActivity) : BrowseScreen(act, MenuRail.MYLIST) {
    override val catInset = 32
    private val title = sectionTitle(act)
    private val gear = IconButton(act, R.drawable.ic_settings, rest = REST_DISC) { reminderSettings() }
    private val bin = IconButton(act, R.drawable.ic_delete, rest = REST_DISC) { clearPrograms() }
    private val empty = EmptyView(act, R.drawable.ic_bookmark)
    private val wall = VodWall(act, Vod.MOVIE)
    private val rows = ProgramRows(act)
    private var entries: List<Db.ListEntry> = emptyList()
    private var current = 0
    private var gen = 0
    private var last: View? = null
    override val fits get() = current < MOVIES || wall.blank

    init {
        pane.addView(rows, FrameLayout.LayoutParams(-1, -1))
        pane.addView(rows.desc, at(48, 160, -2, -2, Gravity.TOP or Gravity.END))
        pane.addView(title, at(176, 40, -2, 76, Gravity.TOP or Gravity.END))
        pane.addView(gear, at(48, 40, 80, 80, Gravity.TOP or Gravity.END))
        pane.addView(bin, at(48, 40, 80, 80, Gravity.TOP or Gravity.END))
        pane.addView(empty, EmptyView.place())
        wall.addTo(pane)
        catLabels = listOf(R.string.v_my_tv, R.string.v_my_reminders, R.string.v_my_movies, R.string.v_my_series).map { act.getString(it) }
        cats.onFocusChange = { i -> select(i) }
        rows.desc.outline = true
        rows.desc.alpha = 0f
        rows.onLeft = { setState(CATS) }
        // an empty list keeps the focus without showing it (reference): Up or Right reach the button at the top right
        rows.onRight = { if (rows.focused() == null) { last = corner(); corner().requestFocus() } else { last = rows.desc; rows.desc.requestFocus() } }
        rows.onUpEmpty = { last = corner(); corner().requestFocus() }
        rows.onClick = { e -> val t = e.tag; if (t is Db.Reminder) reminderMenu(t) else open(t as Db.ListEntry) }
        rows.onAction = { e -> (e.tag as? Db.ListEntry)?.let { removeProgram(it) } }
        rows.desc.onDir = { d -> when (d) { KeyEvent.KEYCODE_DPAD_LEFT -> { last = rows; rows.requestFocus() }; KeyEvent.KEYCODE_DPAD_UP -> { last = corner(); corner().requestFocus() } } }
        wall.grid.onLeft = { setState(CATS) }
        wall.onSort = { load(keep = true) }
        for (b in listOf(gear, bin)) b.onDir = { d ->
            when (d) {
                KeyEvent.KEYCODE_DPAD_DOWN -> if (rows.focused() != null) { last = rows.desc; rows.desc.requestFocus() }
                KeyEvent.KEYCODE_DPAD_LEFT -> if (rows.focused() != null) { last = rows; rows.requestFocus() } else setState(CATS)
            }
        }
        select(0)
    }

    /** the button at the top right: the bin of My TV programs, the wheel of the reminders */
    private fun corner(): View = if (current == REMINDERS) gear else bin

    private fun select(i: Int) {
        current = i
        title.text = catLabels[i]
        title.visible(i < MOVIES)
        gear.visible(i == REMINDERS); bin.visible(i == 0)
        rows.visible(i < MOVIES); rows.desc.visible(false)
        wall.kind = if (i == MOVIES) Vod.MOVIE else Vod.SERIES
        wall.visible(i >= MOVIES)
        empty.text = act.getString(when (i) { 0 -> R.string.v_no_programs; REMINDERS -> R.string.v_no_reminders; MOVIES -> R.string.v_no_movies; else -> R.string.v_no_series })
        empty.icon(if (i == REMINDERS) R.drawable.ic_bell else R.drawable.ic_bookmark)
        rows.items = emptyList()
        relayout()
        load()
    }

    private fun load(keep: Boolean = false) {
        val pl = Repo.playlist ?: return
        val g = ++gen
        val i = current
        val on = Repo.active.keys
        App.io.execute {
            val rem = if (i == REMINDERS) App.db.reminders().filter { it.pl == pl.id || it.pl in on } else emptyList()
            val want = when (i) { 0 -> MyList.PROGRAM; MOVIES -> MyList.MOVIE; else -> MyList.SERIES }
            val l = if (i == REMINDERS) emptyList() else App.db.myList(on + pl.id).filter { it.kind == want }
            val prog = if (i == MOVIES) (on + pl.id).flatMap { App.db.progressMap(it).entries }.associate { it.key to it.value } else emptyMap()
            App.main.post {
                if (g != gen) return@post
                entries = l
                wall.progress = prog
                val now = Time.now()
                when (i) {
                    0 -> rows.items = l.mapNotNull { e -> programTime(e)?.let { (a, b) -> programItem(e, a, b, now) } }.sortedBy { it.start }
                    REMINDERS -> rows.items = rem.sortedBy { it.start }.map { r ->
                        ProgramRows.Item(r.title, r.start, r.stop, r.ch, r.chName, Time.startOfDay(r.start), Time.hm(r.start) + " — " + Time.hm(r.stop),
                            airing = r.start <= now && now < r.stop, tag = r, key = r.id, pl = r.pl)
                    }
                    else -> wall.show(wall.sorted(l.mapNotNull { MyList.vodOf(it) }), act.getString(R.string.v_mylist), keepFocus = keep)
                }
                if (i < MOVIES && rows.focused() == null) rows.desc.visible(false)
                val none = if (i < MOVIES) rows.focused() == null else l.isEmpty()
                empty.visible(none && i < MOVIES)
                if (i >= MOVIES) { wall.empty.text = empty.text; relayout() }
                if (state == CONTENT && none && i < MOVIES && !corner().isFocused) { last = rows; rows.requestFocus() }
            }
        }
    }

    private fun programItem(e: Db.ListEntry, a: Long, b: Long, now: Long): ProgramRows.Item {
        val (pl, ch) = MyList.channelOf(e) ?: (0L to "")
        val c = Repo.channel(pl, ch)
        val airing = a <= now && now < b
        val catchup = !airing && b <= now && c?.hasCatchup == true && b > now - c.catchupDays * 86_400_000L
        return ProgramRows.Item(e.title, a, b, ch, e.sub ?: c?.name ?: "", Time.startOfDay(a), Time.hm(a) + " — " + Time.hm(b),
            progress = if (airing) (now - a).toFloat() / (b - a).coerceAtLeast(1) else -1f,
            left = if (airing) act.getString(R.string.minutes, Time.minutes(b - now)) else "",
            mark = if (catchup) ProgramRows.CATCHUP else ProgramRows.NONE, action = R.drawable.ic_delete, airing = airing, tag = e, key = e.k, pl = pl)
    }

    private fun programTime(e: Db.ListEntry): Pair<Long, Long>? =
        if (e.kind != MyList.PROGRAM) null else try { JSONObject(e.data!!).let { it.getLong("start") to it.getLong("stop") } } catch (_: Throwable) { null }

    private fun open(e: Db.ListEntry) {
        when (e.kind) {
            MyList.PROGRAM -> {
                val o = try { JSONObject(e.data!!) } catch (_: Throwable) { return }
                val c = MyList.channelOf(e)?.let { (pl, ch) -> Repo.channel(pl, ch) } ?: return
                val p = Program(o.getLong("start"), o.getLong("stop"), e.title)
                val now = Time.now()
                when {
                    p.isNow(now) -> { act.playChannel(c, null); act.push(act.player()) }
                    p.stop <= now -> if (act.playCatchup(c, p, null)) act.push(act.player())
                    else -> act.toggleReminder(c, p)
                }
            }
            else -> MyList.vodOf(e)?.let { v -> act.push(if (v.kind == Vod.MOVIE) MovieScreen(act, v) else SeriesScreen(act, v)) }
        }
    }

    /** The bin of a row: take that programme off the list. */
    private fun removeProgram(e: Db.ListEntry) {
        act.confirm2(act.getString(R.string.v_delete_program_q), null, act.getString(R.string.v_delete), act.getString(R.string.v_cancel)) {
            MyList.toggle(e) { load() }
        }
    }

    /** The bin at the top right: every programme off the list. */
    private fun clearPrograms() {
        if (entries.isEmpty()) return
        act.confirm2(act.getString(R.string.v_delete_all_programs_q), null, act.getString(R.string.v_delete), act.getString(R.string.v_cancel)) {
            val l = entries
            App.io.execute { l.forEach { App.db.setMyList(it.pl, it, false) }; App.main.post { load() } }
        }
    }

    /** OK on a reminder: the reference asks at once whether to delete it (Cancel / Delete). */
    private fun reminderMenu(r: Db.Reminder) {
        act.confirm2(act.getString(R.string.v_delete_reminder_q), null, act.getString(R.string.v_delete), act.getString(R.string.v_cancel)) {
            Reminders.delete(act, r); App.main.postDelayed({ load() }, 150)
        }
    }

    /** The wheel: the Reminders page of the settings. */
    private fun reminderSettings() { SettingsMenu(act).reminders() }

    override fun focusContent() {
        val v = if (current >= MOVIES) wall.last else if (rows.focused() == null) rows else last?.takeIf { it.visibility == View.VISIBLE } ?: rows
        last = v; v.requestFocus()
    }

    /** the description has no room next to the categories */
    override fun onState() { rows.desc.alpha = if (state == CONTENT) 1f else 0f; if (state != CONTENT) { last = null; wall.last = wall.grid } }

    override fun onShow() { super.onShow(); load(keep = true) }

    companion object {
        const val REMINDERS = 1
        const val MOVIES = 2
    }
}
