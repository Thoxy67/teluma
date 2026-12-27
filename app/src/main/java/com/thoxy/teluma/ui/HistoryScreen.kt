package com.thoxy.teluma.ui

import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Program
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.feature.History
import com.thoxy.teluma.util.DrawnView
import com.thoxy.teluma.util.T
import com.thoxy.teluma.util.Time
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.dpf
import com.thoxy.teluma.util.drawIcon
import com.thoxy.teluma.util.drawUpright
import com.thoxy.teluma.util.fill
import com.thoxy.teluma.util.picture
import com.thoxy.teluma.util.round
import com.thoxy.teluma.util.textAt
import com.thoxy.teluma.util.textRight
import com.thoxy.teluma.util.tp

/**
 * Player > History: the programmes watched, by day, laid over the video (reference, 1920x1080, 1 dp = 2 px):
 * rows 548x55.5 dp from x = 24 dp, 59.5 dp apart; title, times, progress or catch-up mark, the time it was watched,
 * the channel; the focused row has a bin. The title and the bin that clears everything are at the top right,
 * above the description of the focused programme; the group of its channel is at the bottom right.
 */
class HistoryScreen(act: MainActivity, private val recordings: Boolean = false) : Screen(act) {
    // [recordings]: the recordings opened from the player, which the reference lays over the video the same way: rows of
    // the recordings by day (red dot while one runs, its length once done), the button of the row stops, cancels or
    // deletes it, the wheel at the top right opens the recording settings instead of the bin that clears the history
    override val video = VIDEO_FULL
    private val desc = GuideDescCard(act, 340)
    private val list = Rows()
    private val root = FrameLayout(act).apply {
        setBackgroundColor(0xB3000000.toInt())
        addView(list, FrameLayout.LayoutParams(-1, -1))
        addView(desc, FrameLayout.LayoutParams(-2, -2, android.view.Gravity.TOP or android.view.Gravity.END).apply { topMargin = dp(80); marginEnd = dp(24) })
    }
    override val view: View get() = root

    /** a day title or an entry */
    private class Line(val day: String? = null, val e: History.Entry? = null, val r: com.thoxy.teluma.data.Db.Recording? = null)
    private var lines: List<Line> = emptyList()
    private var focus = -1
    /** 0 the row, 1 its bin, 2 the bin that clears the history */
    private var part = 0

    private val recListener: () -> Unit = { load(lines.getOrNull(focus)?.e) }

    private fun load(keep: History.Entry? = null) {
        if (recordings) { loadRecordings(keep); return }
        val now = Time.now()
        val prefs = App.prefs
        val l = ArrayList<Line>()
        var day = Long.MIN_VALUE
        for (e in History.all()) {
            val airing = e.start <= now && now < e.stop
            val c = e.channel
            // what was watched on a channel behind the PIN does not show until it is given
            if (c != null && Repo.isLocked(c)) continue
            if (airing && !prefs.b("hist_current", true)) continue
            if (e.stop <= now && !prefs.b("hist_past", false) && c?.hasCatchup != true) continue
            val d = Time.startOfDay(e.at)
            if (d != day) { day = d; l += Line(day = Time.day(e.at).replaceFirstChar { it.uppercase() }) }
            l += Line(e = e)
        }
        lines = l
        focus = l.indexOfFirst { it.e != null && it.e === keep }.takeIf { it >= 0 } ?: l.indexOfLast { it.e != null }
        part = 0
        showDesc()
        list.invalidate()
    }

    private fun loadRecordings(keep: History.Entry?) { val keepId = keepId(keep); com.thoxy.teluma.feature.Recorder.all { all ->
        val l = ArrayList<Line>()
        var day = Long.MIN_VALUE
        for (r in all.sortedBy { it.start }) {
            val d = Time.startOfDay(r.start)
            if (d != day) { day = d; l += Line(day = Time.day(r.start).replaceFirstChar { it.uppercase() }) }
            l += Line(e = History.Entry(r.ch, r.chName, Repo.channel(r.pl, r.ch)?.logo, r.title, r.start, r.stop, r.start, r.pl), r = r)
        }
        lines = l
        focus = l.indexOfFirst { it.r != null && it.r.id == keepId }.takeIf { it >= 0 } ?: l.indexOfLast { it.e != null }
        part = 0
        showDesc()
        list.invalidate()
    } }

    private fun keepId(keep: History.Entry?) = lines.firstOrNull { it.e === keep }?.r?.id ?: -1L

    /** The button of a recording: stop it while it runs, cancel it while it waits, delete it once done. */
    private fun recAction(r: com.thoxy.teluma.data.Db.Recording) {
        fun s(id: Int) = act.getString(id)
        val rec = com.thoxy.teluma.feature.Recorder
        when (r.state) {
            com.thoxy.teluma.data.Db.Recording.RUNNING -> act.confirm2(s(R.string.p_stop_rec_q), null, s(R.string.v_stop), s(R.string.v_cancel)) { rec.stop(r.id) }
            com.thoxy.teluma.data.Db.Recording.SCHEDULED -> act.confirm2(s(R.string.v_cancel_recording_q), null, s(R.string.v_cancel_recording), s(R.string.v_cancel)) { rec.delete(act, r) { load() } }
            else -> act.confirm2(s(R.string.v_delete_recording_q), null, s(R.string.v_delete), s(R.string.v_cancel)) { rec.delete(act, r) { load() } }
        }
    }

    private fun openRecording(r: com.thoxy.teluma.data.Db.Recording) {
        val url = com.thoxy.teluma.feature.Recorder.playUrl(act, r)
        if (r.playable && url != null) {
            act.watchGate(Repo.channel(r.pl, r.ch)) {
                act.pop()
                act.play(com.thoxy.teluma.player.Playing(com.thoxy.teluma.player.Playing.VOD, r.title, url, subtitle = r.chName, resumeKey = "r:${r.id}"))
                if (act.top?.isPlayer != true) act.push(act.player())
            }
        } else recAction(r)
    }

    override fun onDestroy() { com.thoxy.teluma.feature.Recorder.listeners -= recListener }

    private fun showDesc() {
        val line = lines.getOrNull(focus)
        val e0 = line?.e
        if (e0 == null) { desc.hide(); return }
        // a recording: the card tells of the programme it records (its own times and description), as the reference
        val e = if (line.r == null) e0 else e0.channel?.let { c -> com.thoxy.teluma.data.Epg.of(c, (e0.start + e0.stop) / 2)?.let { l -> com.thoxy.teluma.data.Epg.find(l, (e0.start + e0.stop) / 2) } }
            ?.takeIf { it.title == e0.title }?.let { History.Entry(e0.ch, e0.chName, e0.logo, it.title, it.start, it.stop, e0.at, e0.pl) } ?: e0
        val now = Time.now()
        val airing = e.start <= now && now < e.stop
        fun show(d: String?) {
            if (lines.getOrNull(focus)?.e !== e0) return
            desc.show(e.title, Time.hm(e.start) + " — " + Time.hm(e.stop), if (airing) ((now - e.start).toFloat() / (e.stop - e.start).coerceAtLeast(1)) else -1f,
                if (airing) act.getString(R.string.minutes, Time.minutes(e.stop - now)) else "", d, focus = false)
        }
        show(null)
        e.channel?.let { c -> com.thoxy.teluma.data.Epg.description(c, Program(e.start, e.stop, e.title)) { show(it) } }
    }

    override fun onShow() {
        if (recordings && recListener !in com.thoxy.teluma.feature.Recorder.listeners) com.thoxy.teluma.feature.Recorder.listeners += recListener
        load(lines.getOrNull(focus)?.e); list.requestFocus()
    }

    private fun play(e: History.Entry) {
        val c: Channel = e.channel ?: return
        val now = Time.now()
        val g = Repo.groupOf(c) ?: Repo.allGroup
        act.pop()
        if (e.stop <= now && c.hasCatchup && act.playCatchup(c, Program(e.start, e.stop, e.title), g)) return
        act.playChannel(c, g)
    }

    @SuppressLint("ViewConstructor")
    private inner class Rows : DrawnView(act) {
        private val pill = fill(0xE6E0E2E4.toInt())
        private val card = fill(ProgramRows.ROW)
        private val tTitle = tp(16f, 0xFFFFFFFF.toInt()); private val tTitleNow = tp(16f, 0xFF90CAF9.toInt()); private val tTitleF = tp(16f, 0xFF000000.toInt())
        private val tTime = tp(13f, EpgGrid.GREY); private val tTimeF = tp(13f, 0xFF3A3D40.toInt())
        private val tName = tp(14f, 0xFFFFFFFF.toInt(), true); private val tNameF = tp(14f, 0xFF000000.toInt(), true)
        private val tDay = tp(14f, 0xFFD0D1D2.toInt(), true)
        private val tHead = tp(28f, 0xFFFFFFFF.toInt())
        private val tGroup = tp(16f, 0xFFFFFFFF.toInt())
        private val tEmpty = tp(16f, EpgGrid.GREY)
        private val bar = fill(0xFFBFBFC0.toInt()); private val barBg = fill(0xFF45474A.toInt()); private val barF = fill(0xFF3A3D40.toInt()); private val barBgF = fill(0x33000000)
        private val dark = fill(T.SURFACE)
        private val icBin = act.getDrawable(R.drawable.ic_delete)
        private val icCu = act.getDrawable(R.drawable.ic_history)
        private val icGear = act.getDrawable(R.drawable.ic_settings)
        private val icCancel = act.getDrawable(R.drawable.ic_cancel)
        private val recDot = fill(REC_RED)
        private val black = fill(0xFF000000.toInt()); private val white = fill(0xFFFFFFFF.toInt())
        /** the focused title scrolls when it does not fit, as on the reference */
        private val titleMq = com.thoxy.teluma.util.Marquee(this)
        private val names = HashMap<String, android.text.StaticLayout>()
        private val bmp = Paint(Paint.FILTER_BITMAP_FLAG)
        private val dst = Rect()
        private var scroll = 0f

        init { isFocusable = true; defaultFocusHighlightEnabled = false }

        private fun hOf(l: Line) = if (l.day != null) dpf(64f) else dpf(59.5f)
        private fun topOf(i: Int): Float { var y = 0f; for (j in 0 until i) y += hOf(lines[j]); return y }

        override fun onDraw(c: Canvas) { paint(c); nodes.drawn() }

        private fun paint(c: Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            val title = act.getString(if (recordings) R.string.v_recordings else R.string.history)
            c.textRight(title, dpf(872f), dpf(39f), tHead)
            if (part == 2) c.drawCircle(dpf(916f), dpf(40f), dpf(20f), pill)
            c.drawIcon(if (recordings) icGear else icBin, dpf(904f), dpf(28f), dpf(24f), if (part == 2) 0xFF000000.toInt() else 0xFFA1A2A3.toInt())
            if (lines.isEmpty()) { val s = act.getString(if (recordings) R.string.v_no_recordings else R.string.v_no_history); c.textAt(s, (w - tEmpty.measureText(s)) / 2, h / 2, tEmpty, w); return }
            // the focused row never moves: its top stays 242.5 dp from the top, the others scroll around it (reference)
            if (focus >= 0) scroll = topOf(focus) - dpf(242.5f)
            val now = Time.now()
            var y = -scroll
            for ((i, l) in lines.withIndex()) {
                val rh = hOf(l)
                if (y + rh > 0 && y < h) {
                    if (l.day != null) c.textAt(l.day, dpf(36f), y + dpf(42.5f), tDay, dpf(400f))
                    else l.e?.let { e ->
                        val f = i == focus
                        val t = y + dpf(0f)
                        c.round(dpf(24f), t, dpf(572f), t + dpf(55.5f), dpf(8f), if (f) pill else card)
                        val rec = l.r
                        val airing = if (rec != null) rec.state == com.thoxy.teluma.data.Db.Recording.RUNNING else e.start <= now && now < e.stop
                        val ch = e.channel
                        titleMq.draw(c, e.title, dpf(36f), t + dpf(18.75f), if (f) tTitleF else if (airing && rec == null) tTitleNow else tTitle, dpf(300f), if (f) e.start.toString() + e.ch else null)
                        val tt = if (f) tTimeF else tTime
                        val range = Time.hm(e.start) + " — " + Time.hm(e.stop) +
                            (if (rec != null && rec.state != com.thoxy.teluma.data.Db.Recording.RUNNING && rec.state != com.thoxy.teluma.data.Db.Recording.SCHEDULED) ",  " + act.getString(R.string.minutes, Time.minutes(e.stop - e.start).coerceAtLeast(1)) else "")
                        c.textAt(range, dpf(36f), t + dpf(38.5f), tt, dpf(200f))
                        var x = dpf(36f) + tt.measureText(range) + dpf(12f)
                        if (rec != null) {
                            if (airing) {
                                c.round(x, t + dpf(37.5f), x + dpf(40f), t + dpf(40.5f), dpf(1.5f), if (f) barBgF else barBg)
                                c.round(x, t + dpf(37.5f), x + dpf(40f) * ((now - e.start).toFloat() / (e.stop - e.start).coerceAtLeast(1)).coerceIn(0f, 1f), t + dpf(40.5f), dpf(1.5f), if (f) barF else bar)
                                c.drawCircle(x + dpf(59.5f), t + dpf(39f), dpf(6.5f), recDot)
                            }
                        } else if (airing) {
                            c.round(x, t + dpf(37.5f), x + dpf(40f), t + dpf(40.5f), dpf(1.5f), if (f) barBgF else barBg)
                            c.round(x, t + dpf(37.5f), x + dpf(40f) * ((now - e.start).toFloat() / (e.stop - e.start).coerceAtLeast(1)), t + dpf(40.5f), dpf(1.5f), if (f) barF else bar)
                            x += dpf(52f)
                            c.textAt(act.getString(R.string.minutes, Time.minutes(e.stop - now)), x, t + dpf(38.5f), tt, dpf(80f))
                        } else if (ch?.hasCatchup == true && e.stop > now - ch.catchupDays * 86_400_000L) c.drawIcon(icCu, x, t + dpf(31.5f), dpf(14f), if (f) 0xFF3A3D40.toInt() else 0xFFA1A2A3.toInt())
                        if (rec == null) c.textRight(Time.hm(e.at), dpf(340f), t + dpf(38.5f), tt)
                        App.images.get(e.logo, dp(50), dp(33), this)?.let { b ->
                            val lw = dpf(49.5f); val lh = dpf(33f)
                            val s = minOf(lw / b.width, lh / b.height)
                            val bw = b.width * s; val bh = b.height * s
                            val lx = dpf(364f); val ly = t + dpf(11.5f)
                            dst.set((lx + (lw - bw) / 2).toInt(), (ly + (lh - bh) / 2).toInt(), (lx + (lw + bw) / 2).toInt(), (ly + (lh + bh) / 2).toInt())
                            c.picture(b, null, dst, bmp)
                        }
                        // the channel name goes on a second line when it is long ("National / Geographic"), as on the reference
                        val name = ch?.name ?: e.chName
                        val np = if (f) tNameF else tName
                        val nl = names.getOrPut((if (f) "1" else "0") + name) {
                            android.text.StaticLayout.Builder.obtain(name, 0, name.length, np, dp(96)).setMaxLines(2).setEllipsize(android.text.TextUtils.TruncateAt.END).build()
                        }
                        c.save(); c.translate(dpf(425.5f), t + dpf(28f) - nl.height / 2f); nl.drawUpright(c); c.restore()
                        if (f) {
                            if (part == 1) c.drawCircle(dpf(546f), t + dpf(28f), dpf(18f), dark)
                            val on = part == 1
                            when {
                                rec?.state == com.thoxy.teluma.data.Db.Recording.RUNNING -> c.drawCircle(dpf(546f), t + dpf(28f), dpf(6f), if (on) white else black)
                                rec?.state == com.thoxy.teluma.data.Db.Recording.SCHEDULED -> c.drawIcon(icCancel, dpf(534f), t + dpf(16f), dpf(24f), if (on) 0xFFFFFFFF.toInt() else 0xFF000000.toInt())
                                else -> c.drawIcon(icBin, dpf(534f), t + dpf(16f), dpf(24f), if (on) 0xFFFFFFFF.toInt() else 0xFF000000.toInt())
                            }
                        }
                    }
                }
                y += rh
            }
            lines.getOrNull(focus)?.e?.let { e -> e.channel?.let { ch -> c.textRight(Repo.groupLabel(Repo.groupOf(ch)), w - dpf(25f), dpf(517f), tGroup) } }
        }

        private fun move(d: Int) {
            var i = focus + d
            while (i in lines.indices && lines[i].e == null) i += d
            if (i in lines.indices) { focus = i; part = 0; showDesc(); invalidate() }
        }

        private var pressed = false

        override fun onKeyDown(k: Int, e: KeyEvent): Boolean {
            when (k) {
                KeyEvent.KEYCODE_DPAD_UP -> { if (part == 2) { part = 0; invalidate() } else move(-1); return true }
                KeyEvent.KEYCODE_DPAD_DOWN -> { if (part == 2) { part = 0; invalidate() } else move(1); return true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { if (lines.isNotEmpty() && part < 2) { part++; invalidate() } else if (lines.isEmpty()) { part = 2; invalidate() }; return true }
                KeyEvent.KEYCODE_DPAD_LEFT -> { if (part > 0 && lines.isNotEmpty()) { part--; invalidate() }; return true }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> { if (e.repeatCount == 0) pressed = true; return true }
            }
            return super.onKeyDown(k, e)
        }

        override fun onKeyUp(k: Int, e: KeyEvent): Boolean {
            if (k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER || k == KeyEvent.KEYCODE_NUMPAD_ENTER) {
                if (!pressed) return true
                pressed = false
                press()
                return true
            }
            return super.onKeyUp(k, e)
        }

        /** OK on [part] of the focused row. */
        private fun press() {
            val en = lines.getOrNull(focus)?.e
            val rec = lines.getOrNull(focus)?.r
            if (recordings) when (part) {
                0 -> rec?.let { openRecording(it) }
                1 -> rec?.let { recAction(it) }
                else -> SettingsMenu(act).recordings()
            } else when (part) {
                0 -> en?.let { play(it) }
                1 -> en?.let { History.remove(it); val next = lines.getOrNull(focus + 1)?.e ?: lines.getOrNull(focus - 1)?.e; load(next) }
                else -> if (History.all().isNotEmpty()) act.confirm2(act.getString(R.string.p_clear_history_q), null, act.getString(R.string.v_yes), act.getString(R.string.v_no)) { History.clear(); load() }
            }
        }

        /** what the button of a row does, a string */
        private fun binWord(l: Line) = when (l.r?.state) {
            com.thoxy.teluma.data.Db.Recording.RUNNING -> R.string.v_stop_recording
            com.thoxy.teluma.data.Db.Recording.SCHEDULED -> R.string.v_cancel_recording
            else -> R.string.delete
        }

        /**
         * The rows for a screen reader, then the button at the top right. The button of a row shows on the focused one
         * only: it is an item for the D-pad, and an action of each row for the others.
         */
        private val nodes = DrawnNodes(this, object : DrawnItems {
            private val top = 1_000_000
            private val bin = top + 1
            private val tmp = android.graphics.RectF()
            override fun ids() = lines.indices.filter { box(it, tmp) }.flatMap { if (it == focus && lines[it].e != null) listOf(it, bin) else listOf(it) } + top
            override fun box(id: Int, out: android.graphics.RectF): Boolean {
                if (id == top) { out.set(dpf(892f), dpf(16f), dpf(940f), dpf(64f)); return true }
                if (id == bin) { out.set(dpf(522f), dpf(246.5f), dpf(570f), dpf(294.5f)); return lines.getOrNull(focus)?.e != null }
                val l = lines.getOrNull(id) ?: return false
                val y = topOf(id) - (if (focus >= 0) topOf(focus) - dpf(242.5f) else scroll)
                out.set(dpf(24f), y, dpf(572f), y + (if (l.day != null) dpf(64f) else dpf(55.5f)))
                return out.bottom > 0 && out.top < height
            }
            override fun label(id: Int): String {
                // nothing in the list: said with the only button there is
                if (id == top) return spoken(if (lines.isEmpty()) act.getString(if (recordings) R.string.v_no_recordings else R.string.v_no_history) else null,
                    act.getString(if (recordings) R.string.settings else R.string.p_clear))
                if (id == bin) return lines.getOrNull(focus)?.let { act.getString(binWord(it)) } ?: ""
                val l = lines.getOrNull(id) ?: return ""
                val e = l.e ?: return l.day ?: ""
                return spoken(e.title, Time.range(e.start, e.stop), e.channel?.name ?: e.chName)
            }
            override fun state(id: Int): String? {
                val l = lines.getOrNull(id) ?: return null
                val e = l.e ?: return null
                val now = Time.now()
                val ch = e.channel
                return when {
                    l.r != null -> when (l.r.state) {
                        com.thoxy.teluma.data.Db.Recording.RUNNING -> act.getString(R.string.recording_running)
                        com.thoxy.teluma.data.Db.Recording.SCHEDULED -> act.getString(R.string.recording_scheduled)
                        else -> null
                    }
                    e.start <= now && now < e.stop -> act.getString(R.string.ctl_live)
                    ch?.hasCatchup == true && e.stop > now - ch.catchupDays * 86_400_000L -> act.getString(R.string.catchup)
                    else -> null
                }
            }
            override val current get() = when (part) { 2 -> top; 1 -> bin; else -> focus }
            override fun heading(id: Int) = lines.getOrNull(id)?.day != null
            override fun canClick(id: Int) = id >= top || lines.getOrNull(id)?.e != null
            override fun click(id: Int, long: Boolean) = when (id) { top -> go(focus, 2); bin -> go(focus, 1); else -> go(id, 0) }
            override fun actions(id: Int): List<Pair<String, () -> Unit>> =
                lines.getOrNull(id)?.takeIf { it.e != null }?.let { listOf(act.getString(binWord(it)) to { go(id, 1) }) } ?: emptyList()
            override fun scroll(dir: Int): Boolean { val was = focus; move(dir); return focus != was }

            private fun go(id: Int, on: Int) {
                if (id != focus) { focus = id; showDesc() }
                part = on; invalidate()
                press()
            }
        })
    }
}
