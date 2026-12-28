package com.thoxy.teluma.ui

import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Epg
import com.thoxy.teluma.data.Group
import com.thoxy.teluma.data.Program
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.player.Playing
import com.thoxy.teluma.util.T
import com.thoxy.teluma.util.Time
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.dpf
import com.thoxy.teluma.util.drawIcon
import com.thoxy.teluma.util.fill
import com.thoxy.teluma.util.fromStart
import com.thoxy.teluma.util.picture
import com.thoxy.teluma.util.place
import com.thoxy.teluma.util.round
import com.thoxy.teluma.util.textAt
import com.thoxy.teluma.util.tp

/**
 * Channel list of the player (Left), laid over the video like the reference (1920x1080, 1 dp = 2 px):
 * channels (300 dp, headed by the group) | programmes of the focused channel | description card at the top right.
 * Right walks on: programmes -> days -> description; Left from the channels opens the groups column (252 dp).
 * Whatever has the keys sits at the left edge: the columns slide when the focus moves on.
 *
 * In preview mode (long Left) the background is opaque, the picture sits in a box at the top right with the description
 * under it and the date over it; the focused channel plays in the box, OK keeps it and OK again opens it full screen.
 */
@SuppressLint("ViewConstructor")
class PlayerList(private val act: MainActivity, private val onPlay: (live: Boolean) -> Unit, private val onClose: () -> Unit) : ViewGroup(act) {
    companion object { const val GROUPS = 0; const val CH = 1; const val PR = 2; const val DAYS = 3; const val DESC = 4 }

    private val groups = ListPane(act)
    private val chans = ListPane(act)
    /** the focused row scrolls its texts that do not fit, as the reference does */
    private val nameMq = com.thoxy.teluma.util.Marquee(chans)
    private val progMq = com.thoxy.teluma.util.Marquee(chans)
    private val progs = ListPane(act)
    private val days = ListPane(act)
    private val desc = GuideDescCard(act)
    private val popup = GuidePopup(act)
    var state = CH; private set
    private var shownGroups: List<Group> = emptyList()
    private var group: Group? = null
    private var shown: List<Channel> = emptyList()
    private var progList: List<Program> = emptyList()
    private var progChannel: Channel? = null
    private var dayList: List<Long> = emptyList()
    private var syncing = false
    private var descFor: Program? = null
    val isOpen get() = visibility == VISIBLE
    /** preview mode, set before [open] */
    var preview = false
    /** preview mode: the channel chosen with OK (the play mark); the one under the focus only plays in the box */
    private var markKey: String? = null
    private val dwell = Runnable {
        val c = shown.getOrNull(chans.focus)
        if (preview && isOpen && state == CH && c != null && c.key != act.playing?.channel?.key) act.playChannel(c, group)
    }
    /** multiview: OK hands the channel over instead of playing it; [pickKey] is the channel of the screen it is for */
    var pick: ((Channel) -> Unit)? = null
    var pickKey: String? = null
    private val playKey get() = if (preview || pick != null) markKey else act.playing?.channel?.key
    private val bgFull = fill(EpgGrid.BG)
    private val boxPath = android.graphics.Path()
    private val tDate = tp(14f, 0xFF90CAF9.toInt()).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
    private val nowFmt = java.text.SimpleDateFormat("EEE d MMM", java.util.Locale.getDefault())

    private val colW = dp(300)
    private val groupsW = dp(252)
    private val progW = dp(461)
    private val daysW = dp(88)
    private val headH = dpf(36.5f).toInt()
    private val progTop = dp(57)

    /** over the video: one shade under the columns, in the dark of the screens, that fades into the picture (the reference 6.0) */
    private val shade = Paint()
    private var shadeEnd = 0f
    private val topShade = Paint()
    private val tClock = tp(18f, 0xFFFFFFFF.toInt())
    private val tHead = tp(16f, 0xFFFFFFFF.toInt()).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
    private val tNum = tp(15f, 0xFFFFFFFF.toInt())
    private val tChName = tp(15f, 0xFFFFFFFF.toInt(), true)
    private val tGroupName = tp(14f, EpgGrid.GREY)
    private val tEmpty = tp(16f, EpgGrid.GREY)
    private val bmp = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dst = Rect()
    private val dayFmt = java.text.SimpleDateFormat("EEE", java.util.Locale.getDefault())
    private val dateFmt = java.text.SimpleDateFormat("d MMM", java.util.Locale.getDefault())
    private val epgListener: () -> Unit = { chans.invalidate(); if (progList.isEmpty()) loadPrograms(shown.getOrNull(chans.focus)) }

    private fun logo(c: Canvas, host: View, url: String?, l: Float, t: Float, w: Float, h: Float) {
        val b = App.images.get(url, w.toInt(), h.toInt(), host) ?: return
        val s = minOf(w / b.width, h / b.height)
        val bw = b.width * s; val bh = b.height * s
        dst.set((l + (w - bw) / 2).toInt(), (t + (h - bh) / 2).toInt(), (l + (w + bw) / 2).toInt(), (t + (h + bh) / 2).toInt())
        c.picture(b, null, dst, bmp)
    }

    init {
        setWillNotDraw(false)
        visibility = GONE
        val white = 0xFFFFFFFF.toInt(); val black = 0xFF000000.toInt()
        val condensed = Typeface.create("sans-serif-condensed", Typeface.NORMAL)

        // groups: the same column as the TV guide's (rows 38.5 dp, the focused one never moves, the list wraps)
        val tG = tp(16f, white); val tGF = tp(16f, T.onPill(black))
        groups.rowH = dpf(38.5f).toInt(); groups.gap = 0; groups.padV = 0; groups.padH = dp(16); groups.radius = dpf(T.R_ROW)
        groups.focusPillColor = T.pill(0xFFDEE0E2.toInt()); groups.anchor = dp(251); groups.wrap = true; groups.pageKeys = false
        val rows = GroupRowPainter(act, white, T.onPill(black), 0xFFA7A8A9.toInt())
        groups.heightOf = { i -> shownGroups.getOrNull(i)?.let { rows.height(it, dpf(38.5f).toInt()) } ?: dpf(38.5f).toInt() }
        groups.binder = { c: Canvas, i: Int, r: RectF, f: Boolean ->
            val g = shownGroups[i]
            if (!rows.drawHeader(c, g, r, f)) {
                val count = if (Repo.hasLock(g)) 0f else rows.drawCount(c, g, r, f)
                val x = r.left + dpf(12f) + rows.indent(g); c.textAt(g.name, x, r.centerY(), if (f) tGF else tG, r.right - x - dpf(12f) - count)
            }
        }
        // the channels follow the group under the focus (a playlist heading changes nothing)
        groups.onFocusChange = { i -> shownGroups.getOrNull(i)?.takeIf { !it.isHeader }?.let { g -> if (state == GROUPS && !Repo.isLocked(g)) setGroup(g) } }
        // Left goes back to the top of the list
        groups.onLeft = { groups.setFocus(0); true }
        fun choose(i: Int) { shownGroups.getOrNull(i)?.takeIf { !it.isHeader }?.let { g -> act.withPin(Repo.isLocked(g)) { setGroup(g); setState(CH) } } }
        groups.onRight = { choose(groups.focus); true }
        groups.onClick = { i ->
            val g = shownGroups.getOrNull(i)
            // OK on a playlist heading folds or unfolds its groups
            if (g != null && g.isHeader) {
                Repo.toggleFold(g)
                shownGroups = Repo.shownGroups(); groups.count = shownGroups.size
                groups.setFocus(shownGroups.indexOf(g).coerceAtLeast(0)); groups.relayoutRows()
            } else choose(i)
        }

        // channels: rows 58.5 dp, 4 dp apart
        val tName = tp(14f, white, true); val tNameF = tp(14f, T.onPill(black), true)
        val tProg = tp(15f, 0xFF90CAF9.toInt()).apply { typeface = condensed }
        val tProgPlain = tp(15f, EpgGrid.GREY).apply { typeface = condensed }
        val tProgF = tp(15f, 0xFF3A3D40.toInt()).apply { typeface = condensed }
        val barBg = fill(0x40FFFFFF); val barBgF = fill(0x33000000); val barFg = fill(0xFFBFC1C3.toInt()); val barFgF = fill(0xFF55585B.toInt())
        val icPlay = act.getDrawable(R.drawable.ic_play); val icCu = act.getDrawable(R.drawable.ic_history)
        chans.rowH = dpf(58.5f).toInt(); chans.gap = dp(4); chans.padV = dp(8); chans.padH = dp(8); chans.radius = dpf(T.R_ROW)
        chans.focusPillColor = T.pill(0xFFE0E2E4.toInt()); chans.wrap = true
        chans.binder = { c: Canvas, i: Int, r: RectF, f: Boolean ->
            val ch = shown[i]
            val prefs = App.prefs
            if (prefs.showLogos) logo(c, chans, ch.logo, r.left + dpf(10f), r.centerY() - dpf(15f), dpf(45f), dpf(30f))
            val x = r.left + dpf(64f)
            var right = r.right - dpf(8f)
            if (ch.hasCatchup && prefs.b("catchup_icon", true)) { c.drawIcon(icCu, right - dpf(15f), r.top + dpf(9f), dpf(14f), if (f) 0xFF3A3D40.toInt() else 0xFFA1A2A3.toInt()); right -= dpf(18f) }
            if (ch.key == playKey) { c.drawIcon(icPlay, right - dpf(15f), r.top + dpf(9f), dpf(14f), if (f) T.onPill(black) else EpgGrid.ACCENT); right -= dpf(18f) }
            nameMq.draw(c, (if (prefs.showNumbers) "${i + 1}  " else "") + ch.name, x, r.top + dpf(16f), if (f) tNameF else tName, right - x - dpf(4f), if (f) ch.key else null)
            val now = Time.now()
            val known = Epg.now(ch, now)
            // a channel without any guide: the hour around now, "No information", with its progress (the reference's rows)
            val pr = known ?: if (Epg.of(ch)?.isEmpty() == true) (now - Math.floorMod(now, 3_600_000L)).let { h -> com.thoxy.teluma.data.Program(h, h + 3_600_000L, act.getString(R.string.g_no_info)) } else null
            if (prefs.b("cl_programs", true)) {
                progMq.draw(c, pr?.title ?: act.getString(R.string.g_no_info), x, r.top + dpf(35.75f), if (f) tProgF else if (known != null && prefs.b("cl_hl_now", true)) tProg else tProgPlain, r.right - dpf(8f) - x, if (f) ch.key else null)
                if (pr != null) {
                    val y = r.top + dpf(49f)
                    c.drawRect(x, y, r.right - dpf(8f), y + dpf(1.5f), if (f) barBgF else barBg)
                    c.drawRect(x, y, x + (r.right - dpf(8f) - x) * pr.progress(now), y + dpf(1.5f), if (f) barFgF else barFg)
                }
            }
        }
        chans.onLeft = { setState(GROUPS); true }
        chans.onRight = { if (progList.isNotEmpty()) setState(PR); true }
        chans.onFocusChange = { i ->
            loadPrograms(shown.getOrNull(i))
            removeCallbacks(dwell)
            if (pick == null) { if (preview) postDelayed(dwell, 800) else autoPlay(shown.getOrNull(i)) }
        }
        val choose = { i: Int ->
            val c = shown[i]
            val handOver = pick
            if (handOver != null) handOver(c)
            else {
                val same = c.key == act.playing?.channel?.key && act.playing?.kind == Playing.LIVE
                if (!same) act.playChannel(c, group)
                if (preview && stays()) {
                    // first OK keeps the channel in the box, OK on the kept one opens it full screen
                    val kept = c.key == markKey
                    markKey = c.key
                    if (kept) onPlay(true) else chans.invalidate()
                }
                // Appearance > Player > Channel list > stay on the list when changing channels (one switch per mode)
                else { markKey = c.key; if (same || !stays()) onPlay(true) else chans.invalidate() }
            }
        }
        chans.onClick = choose
        // long OK does what OK does (no menu on the reference)
        chans.onLongClick = choose

        // programmes: rows 37.5 dp; the selected one stays 245 dp from the top
        val tT = tp(15f, 0xFFE0E0E0.toInt()); val tTF = tp(15f, T.onPill(black)); val tTNow = tp(15f, 0xFF64B5F6.toInt())
        val tLive = tp(9f, white, true)
        val liveStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dpf(1.2f) }
        progs.rowH = dpf(37.5f).toInt(); progs.gap = 0; progs.padV = 0; progs.padH = dp(8); progs.radius = dpf(T.R_ROW)
        progs.focusPillColor = T.pill(0xFFE0E2E4.toInt()); progs.anchor = dp(188); progs.pageKeys = true
        progs.binder = { c: Canvas, i: Int, r: RectF, f: Boolean ->
            val p = progList[i]
            val now = Time.now()
            val airing = p.isNow(now)
            val narrow = state <= CH
            val t = if (f) tTF else if (airing && App.prefs.b("cl_hl_now", true)) tTNow else tT
            val past = p.stop <= now
            val a = if (past && !f && App.prefs.b("cl_dim_past", false)) 130 else 255
            t.alpha = a
            c.textAt(Time.hm(p.start), r.left + dpf(10f), r.centerY(), t, dpf(48f))
            val tx = r.left + dpf(59.5f)
            val ch = progChannel
            if (narrow) c.textAt(p.title, tx, r.centerY(), t, dpf(190f))
            else {
                var right = r.right - dpf(10f)
                if (airing) {
                    liveStroke.color = if (f) T.onPill(black) else EpgGrid.GREY; tLive.color = liveStroke.color
                    c.drawRoundRect(right - dpf(25f), r.centerY() - dpf(7f), right, r.centerY() + dpf(7f), dpf(2f), dpf(2f), liveStroke)
                    c.textAt("LIVE", right - dpf(12.5f) - tLive.measureText("LIVE") / 2, r.centerY(), tLive, dpf(30f))
                    right -= dpf(31f)
                    if (ch != null && ch.key == playKey) { c.drawIcon(icPlay, right - dpf(14f), r.centerY() - dpf(7f), dpf(14f), if (f) T.onPill(black) else EpgGrid.ACCENT); right -= dpf(18f) }
                } else if (past && ch != null && ch.hasCatchup && p.stop > now - ch.catchupDays * 86_400_000L) {
                    c.drawIcon(icCu, right - dpf(15f), r.centerY() - dpf(7f), dpf(14f), if (f) 0xFF3A3D40.toInt() else 0xFFA1A2A3.toInt()); right -= dpf(20f)
                }
                c.textAt(p.title, tx, r.centerY(), t, right - tx - dpf(8f))
            }
            t.alpha = 255
        }
        progs.onLeft = { setState(CH); true }
        progs.onRight = { if (dayList.isNotEmpty()) setState(DAYS); true }
        progs.onFocusChange = { i -> progList.getOrNull(i)?.let { p -> showDesc(p); syncDay(p) } }
        progs.onClick = { i -> progList.getOrNull(i)?.let { openProgram(it) } }
        progs.onLongClick = { i -> progList.getOrNull(i)?.let { programMenu(it) } }

        // days: two lines, 68.5 dp apart, the selected one level with the selected programme
        val tD = tp(13f, white); val tDF = tp(13f, T.onPill(black)); val tDSel = tp(13f, 0xFF90CAF9.toInt())
        days.rowH = dp(46); days.gap = dpf(22.5f).toInt(); days.padV = 0; days.padH = dp(4); days.radius = dpf(T.R_ROW)
        days.focusPillColor = T.pill(0xFFE0E2E4.toInt()); days.checkedPillColor = 0x33FFFFFF; days.anchor = dp(240); days.pageKeys = false
        days.binder = { c: Canvas, i: Int, r: RectF, f: Boolean ->
            val d = java.util.Date(dayList[i])
            val p = if (f) tDF else if (i == days.checked) tDSel else tD
            val a = dayFmt.format(d) + ","; val b = dateFmt.format(d)
            c.textAt(a, r.centerX() - p.measureText(a) / 2, r.centerY() - dpf(8.5f), p, r.width())
            c.textAt(b, r.centerX() - p.measureText(b) / 2, r.centerY() + dpf(8.5f), p, r.width())
        }
        days.onLeft = { setState(PR); true }
        days.onRight = { if (progList.isNotEmpty()) setState(DESC); true }
        days.onClick = { setState(PR) }
        days.onFocusChange = { i ->
            if (!syncing) dayList.getOrNull(i)?.let { d ->
                days.checked = i
                // today: the airing programme; another day: its first programme
                val now = Time.now()
                val at = if (Time.startOfDay(now) == d) Epg.index(progList, now) else -1
                val j = if (at >= 0) at else progList.indexOfFirst { it.start >= d }
                if (j >= 0) { syncing = true; progs.setFocus(j); syncing = false; showDesc(progList[j]) }
            }
        }

        // for a screen reader: what the icons and the colours of the rows say
        groups.headingOf = { i -> shownGroups.getOrNull(i)?.isHeader == true }
        groups.selectedOf = { i -> shownGroups.getOrNull(i).let { it != null && it.key == group?.key } }
        chans.stateOf = { i -> shown.getOrNull(i)?.let { channelState(act, it) } }
        chans.selectedOf = { i -> shown.getOrNull(i).let { it != null && it.key == playKey } }
        progs.labelOf = { i -> progList.getOrNull(i)?.let { spoken(Time.hm(it.start), it.title) } }
        progs.stateOf = { i -> progList.getOrNull(i)?.let { p -> progChannel?.let { programState(act, it, p) } } }

        popup.onClose = { popup.close(); progs.requestFocus() }
        addView(groups); addView(chans); addView(progs); addView(days); addView(desc); addView(popup.view)
    }

    // ---- layout: the columns follow the state

    override fun onMeasure(ws: Int, hs: Int) {
        val w = MeasureSpec.getSize(ws); val h = MeasureSpec.getSize(hs)
        setMeasuredDimension(w, h)
        fun ex(v: Int) = MeasureSpec.makeMeasureSpec(v.coerceAtLeast(0), MeasureSpec.EXACTLY)
        groups.measure(ex(groupsW), ex(h)); chans.measure(ex(colW), ex(h - headH))
        progs.measure(ex(progW), ex(h - progTop)); days.measure(ex(daysW), ex(h))
        desc.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(h, MeasureSpec.AT_MOST))
        popup.view.measure(ex(dp(GuidePopup.W)), ex(popup.contentHeight.coerceAtMost(h - dp(32))))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val w = r - l; val h = b - t
        fun off(v: View) = v.layout(-v.measuredWidth - 10, 0, -10, v.measuredHeight)
        when (state) {
            GROUPS -> { groups.place(w, 0, 0, groupsW, h); chans.place(w, groupsW, headH, groupsW + colW, h); off(progs); off(days) }
            CH -> { off(groups); chans.place(w, 0, headH, colW, h); progs.place(w, colW - dp(4), progTop, colW - dp(4) + dp(264), h); off(days) }
            PR, DAYS -> { off(groups); off(chans); progs.place(w, 0, progTop, progW, h); days.place(w, progW - dp(1), 0, progW - dp(1) + daysW, h) }
            else -> { off(groups); off(chans); off(progs); off(days) }
        }
        if (desc.isOpen) {
            // preview mode: under the picture box (368 x 207 dp, 20 dp from the right, 36 dp from the top)
            val right = w - dp(if (preview) 20 else 24); val top = dp(if (preview) 263 else 44)
            desc.place(w, right - desc.measuredWidth, top, right, top + desc.measuredHeight)
        }
        val pv = popup.view
        if (popup.isOpen) pv.place(w, dp(64), dp(60), dp(64) + pv.measuredWidth, dp(60) + pv.measuredHeight)
    }

    /** No focus search between the columns: every move is decided here. */
    override fun focusSearch(focused: View?, direction: Int): View? = focused

    override fun onDraw(c: Canvas) = c.fromStart(width.toFloat()) { columns(c) }

    /** what lies under the lists: the backgrounds and the headings of the columns */
    private fun columns(c: Canvas) {
        val h = height.toFloat()
        if (preview) {
            // the picture plays under this view: the box at the top right stays clear (rounded corners)
            val w = width.toFloat()
            boxPath.rewind()
            boxPath.addRoundRect(w - dpf(388f), dpf(36f), w - dpf(20f), dpf(243f), dpf(8f), dpf(8f), android.graphics.Path.Direction.CW)
            c.save(); c.clipOutPath(boxPath)
            c.drawRect(0f, 0f, w, h, bgFull)
            c.restore()
            val now = Time.now()
            val s = nowFmt.format(java.util.Date(now)) + ", " + Time.hm(now)
            c.textAt(s, width - dpf(20f) - tDate.measureText(s), dpf(18f), tDate, dpf(300f))
        }
        else {
            val end = when (state) {
                GROUPS -> (groupsW + colW).toFloat()
                CH -> if (progList.isNotEmpty() && App.prefs.b("cl_programs", true)) dpf(560f) else colW.toFloat()
                PR, DAYS -> (progW + daysW).toFloat()
                else -> 0f
            }
            // the time, on the picture beside the columns, with a little dark behind it
            topShade.shader ?: run { topShade.shader = android.graphics.LinearGradient(0f, 0f, 0f, dpf(110f), 0x99000000.toInt(), 0, android.graphics.Shader.TileMode.CLAMP) }
            c.drawRect(0f, 0f, width.toFloat(), dpf(110f), topShade)
            if (end > 0) {
                if (shadeEnd != end) {
                    shadeEnd = end
                    val rgb = T.SURFACE_DARK and 0xFFFFFF
                    val a = T.ui(0xE6000000.toInt()) and 0xFF000000.toInt(); val b = T.ui(0xD9000000.toInt()) and 0xFF000000.toInt()
                    val far = end + dpf(150f)
                    shade.shader = android.graphics.LinearGradient(0f, 0f, far, 0f, intArrayOf(a or rgb, b or rgb, rgb), floatArrayOf(0f, end * 0.94f / far, 1f), android.graphics.Shader.TileMode.CLAMP)
                }
                c.drawRect(0f, 0f, end + dpf(150f), h, shade)
            }
            if (pick == null && width > end + dpf(260f)) {
                val now = Time.now()
                val s = nowFmt.format(java.util.Date(now)) + ", " + Time.hm(now)
                c.textAt(s, width - dpf(24f) - tClock.measureText(s), dpf(22f), tClock, dpf(300f))
            }
        }
        fun head(x: Float, w: Float, text: String) {
            c.textAt(text, x + dpf(16f), dpf(18.25f), tHead, w - dpf(32f))
        }
        fun progHead(x0: Float, w: Float) {
            val ch = progChannel ?: return
            logo(c, this, ch.logo, x0 + dpf(18f), dpf(10f), dpf(48f), dpf(32f))
            var x = x0 + dpf(78f)
            if (App.prefs.showNumbers) { val n = (shown.indexOfFirst { it.key == ch.key } + 1).toString(); c.textAt(n, x, dpf(18.25f), tNum, dpf(60f)); x += tNum.measureText(n) + dpf(8f) }
            c.textAt(ch.name, x, dpf(18.25f), tChName, x0 + w - x - dpf(8f))
            c.textAt(Repo.groupOf(ch)?.let { Repo.groupLabel(it) } ?: group?.name ?: "", x0 + dpf(78f), dpf(38f), tGroupName, w - dpf(86f))
        }
        when (state) {
            GROUPS -> {
                head(groupsW.toFloat(), colW.toFloat(), Repo.groupLabel(group))
                if (shown.isEmpty()) { val s = act.getString(R.string.g_no_channels); c.textAt(s, groupsW + (colW - tEmpty.measureText(s)) / 2, h / 2 + dpf(18f), tEmpty, colW.toFloat()) }
            }
            CH -> {
                head(0f, colW.toFloat(), Repo.groupLabel(group))
                if (progList.isNotEmpty() && App.prefs.b("cl_programs", true)) progHead(dpf(296f), dpf(264f))
            }
            PR, DAYS -> {
                progHead(0f, progW.toFloat())
            }
        }
    }

    private fun setState(s: Int) {
        nameMq.reset(); progMq.reset()
        state = s
        when (s) {
            GROUPS -> {
                desc.hide()
                groups.count = shownGroups.size
                groups.setFocus(shownGroups.indexOf(group).coerceAtLeast(0))
                groups.requestFocus()
            }
            CH -> { chans.requestFocus(); loadPrograms(shown.getOrNull(chans.focus)) }
            PR -> { progs.requestFocus(); progList.getOrNull(progs.focus)?.let { showDesc(it); syncDay(it) } }
            DAYS -> days.requestFocus()
            DESC -> { progList.getOrNull(progs.focus)?.let { showDesc(it, true) } }
        }
        requestLayout(); invalidate()
        progs.invalidate()
    }

    private fun setGroup(g: Group?) {
        group = g
        shown = g?.channels ?: Repo.channels
        chans.count = shown.size
        chans.relayoutRows()
        val i = shown.indexOfFirst { it.key == (if (pick != null) pickKey else act.playing?.channel?.key) }
        chans.setFocus(i.coerceAtLeast(0), center = i > 3)
        invalidate()
    }

    /** the list was opened next to a shrunk picture ("preview" mode) rather than over it */
    private val previewMode get() = preview
    /** Appearance > Player > Channel list > stay on the list when changing channels (one switch per mode) */
    private fun stays() = if (previewMode) App.prefs.b("cl_stay_prev", true) else App.prefs.b("cl_stay", false)

    private var autoFor: Channel? = null
    private val autoRun = Runnable {
        val c = autoFor ?: return@Runnable
        if (isOpen && state == CH && shown.getOrNull(chans.focus) === c && act.playing?.channel?.key != c.key) { act.playChannel(c, group); chans.invalidate() }
    }
    /** Appearance > Player > Channel list > autoplay channels: the channel the focus rests on starts by itself. */
    private fun autoPlay(c: Channel?) {
        App.main.removeCallbacks(autoRun)
        autoFor = c
        if (c != null && App.prefs.b(if (previewMode) "cl_autoplay_prev" else "cl_autoplay", false)) App.main.postDelayed(autoRun, 1000)
    }

    fun open(withGroups: Boolean = false) {
        shownGroups = Repo.shownGroups()
        groups.count = shownGroups.size
        visibility = VISIBLE
        markKey = if (pick != null) pickKey else act.playing?.channel?.key
        desc.widthDp = if (preview) 368 else 360
        desc.overVideo = !preview
        val pg = act.playing?.group
        setGroup(pg?.let { g -> shownGroups.firstOrNull { it === g } ?: shownGroups.firstOrNull { !it.isHeader && it.key == g.key && it.pl == g.pl } }
            ?: shownGroups.firstOrNull { it.special == Group.ALL } ?: Repo.allGroup)
        if (epgListener !in Epg.listeners) Epg.listeners += epgListener
        setState(if (withGroups) GROUPS else CH)
    }

    /** Hides the list and stops listening to the guide (the listener would keep the player screen alive). */
    fun close() {
        if (popup.isOpen) popup.close()
        removeCallbacks(dwell)
        // preview mode left without choosing: back to the channel that was kept
        if (preview && isOpen) markKey?.let { k -> if (k != act.playing?.channel?.key) Repo.channel(k)?.let { act.playChannel(it, act.playing?.group ?: group) } }
        desc.hide(); visibility = GONE; Epg.listeners -= epgListener
    }

    fun refresh() { if (isOpen) { chans.invalidate(); progs.invalidate() } }

    private fun loadPrograms(c: Channel?) {
        progChannel = c
        // the whole guide of the channel: its days of archive and the days to come
        val l = c?.let { Epg.full(it) }.orEmpty()
        val now = Time.now()
        val from = if (c != null && c.hasCatchup) Time.startOfDay(now) - c.catchupDays * 86_400_000L else Time.startOfDay(now)
        progList = l.filter { it.stop > from }
        progs.count = progList.size
        dayList = progList.map { Time.startOfDay(it.start) }.distinct()
        days.count = dayList.size
        progs.relayoutRows(); days.relayoutRows()
        val i = Epg.index(progList, now).let { if (it >= 0) it else progList.indexOfFirst { p -> p.start > now }.coerceAtLeast(0) }
        syncing = true; progs.setFocus(i); syncing = false
        val p = progList.getOrNull(i)
        if (p != null) { syncDay(p); if (state == CH && App.prefs.b("cl_desc", true)) showDesc(p) } else if (state != GROUPS) { desc.hide(); descFor = null }
        requestLayout(); invalidate()
    }

    private fun syncDay(p: Program) {
        val i = dayList.indexOf(Time.startOfDay(p.start))
        if (i < 0) return
        syncing = true; days.setFocus(i); days.checked = i; syncing = false
    }

    private fun showDesc(p: Program, focus: Boolean = false) {
        val c = progChannel ?: return
        descFor = p
        val now = Time.now()
        val airing = p.isNow(now)
        fun show(d: String?) {
            // the description may come after the focus went back to the groups, where the reference shows none
            if (descFor !== p || !isOpen || state == GROUPS) return
            desc.show(p.title, Time.hm(p.start) + " — " + Time.hm(p.stop), if (airing) p.progress(now) else -1f,
                if (airing) act.getString(R.string.minutes, Time.minutes(p.stop - now)) else "", d, focus)
            requestLayout()
        }
        show(null)
        Epg.description(c, p) { show(it) }
    }

    private fun openProgram(p: Program) {
        val ch = progChannel ?: return
        val now = Time.now()
        when {
            pick != null -> pick?.invoke(ch)
            p.isNow(now) -> { act.playChannel(ch, group); onPlay(true) }
            p.stop <= now -> if (act.playCatchup(ch, p, group)) onPlay(false) else act.toast(act.getString(R.string.g_no_catchup))
            else -> programMenu(p)
        }
    }

    /** OK on a coming programme (long OK on any): what can be done with it, as in the TV guide. */
    private fun programMenu(p: Program) {
        val ch = progChannel ?: return
        val items = programEntries(act, ch, p, group, short = true, describe = { setState(DESC) }, played = { live -> onPlay(live) })
        if (items.isEmpty()) return
        popup.open(items)
        requestLayout()
    }

    /** Keys of the description step, and Back: true when handled. */
    fun key(e: KeyEvent): Boolean {
        if (state != DESC || popup.isOpen) return false
        when (e.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> { setState(PR); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { if (progs.focus < progList.size - 1) { syncing = true; progs.setFocus(progs.focus + 1); syncing = false; progList.getOrNull(progs.focus)?.let { showDesc(it, true); syncDay(it) } }; return true }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> return true
        }
        return false
    }

    /** Back: the menu of a programme first; everything else closes with the list. */
    fun back(): Boolean {
        if (popup.isOpen) { popup.close(); progs.requestFocus(); return true }
        return false
    }
}

/**
 * What the reference offers for a programme: the programme section of the guide's menu, and the small menu of OK on a coming programme.
 * [short]: without the entries that only make sense on what airs or aired (the OK menu of a coming programme has none of them anyway).
 */
fun programEntries(act: MainActivity, c: Channel, p: Program, g: Group?, short: Boolean, describe: () -> Unit, played: (live: Boolean) -> Unit,
                   customRec: (() -> Unit)? = null): List<GuidePopup.Entry> {
    val now = Time.now()
    fun e(id: Int, a: () -> Unit) = GuidePopup.Entry(act.getString(id), action = a)
    val items = ArrayList<GuidePopup.Entry>()
    val future = p.start > now
    val past = p.stop <= now
    val catchup = c.hasCatchup && p.stop > now - c.catchupDays * 86_400_000L
    if (future) items += e(R.string.g_remind) { act.toggleReminder(c, p) }
    else if (catchup) {
        items += e(R.string.g_watch_start) { if (act.playCatchup(c, p, g)) played(false) else act.toast(act.getString(R.string.g_no_catchup)) }
        items += e(R.string.g_external) { act.openExternalGated((if (past) Repo.catchupUrl(c, p) else null) ?: Repo.liveUrl(c), p.title, Repo.playlistOf(c), channel = c) }
    } else if (!past && !short) items += e(R.string.g_external) { act.openExternalGated(Repo.liveUrl(c), c.name, Repo.playlistOf(c), channel = c) }
    if (future) items += e(R.string.g_record) { act.scheduleRecording(c, p) }
    else if (!past) items += e(R.string.g_record) { act.recordNow(c, p) }
    else if (catchup) items += e(R.string.g_record) { act.recordPast(c, p) }
    // Teluma addition: its coming airings too, whenever this one airs or aired
    items += e(if (com.thoxy.teluma.feature.SeriesRules.ruleFor(c, p.title) == null) R.string.rec_series else R.string.rec_series_stop) { act.toggleSeries(c, p) }
    if (customRec != null) items += e(R.string.g_custom_rec, customRec)
    val entry = com.thoxy.teluma.feature.MyList.entryOf(c, p)
    items += e(R.string.v_add_mylist) { act.toggleMyList(entry) }
    items += e(R.string.g_prog_desc, describe)
    return items
}
