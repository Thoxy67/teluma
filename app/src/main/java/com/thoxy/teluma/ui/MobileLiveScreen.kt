package com.thoxy.teluma.ui

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Epg
import com.thoxy.teluma.data.Group
import com.thoxy.teluma.data.Program
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.player.Playing
import com.thoxy.teluma.util.Scheme
import com.thoxy.teluma.util.T
import com.thoxy.teluma.util.Time
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.dpf
import com.thoxy.teluma.util.drawIcon
import com.thoxy.teluma.util.fill
import com.thoxy.teluma.util.textAt
import com.thoxy.teluma.util.tp
import com.thoxy.teluma.util.visible

/**
 * TV, the home section of the touch interface (docs/mobile.md): the video of the channel playing with what is on
 * (phones held upright once something plays, tablets always), the group bar (the groups used last as chips, a button
 * that opens every group in a sheet; a pane at the left on tablets held sideways), then the channels (now, progress,
 * next) or the guide: the EPG grid, under a row of "Now" and the days.
 */
class MobileLiveScreen(act: MainActivity) : Screen(act), MobileSection {
    override val navSection get() = Section.TV
    override val video get() = if (hasPreview) VIDEO_PREVIEW else VIDEO_NONE
    override fun previewRect(out: Rect) { hole.rectIn(root, out) }

    private val root = FrameLayout(act)
    override val view: View get() = root
    private val content = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
    /** Channels | Guide, at the right of the title */
    private val modeSwitch = Segmented(act, listOf(act.getString(R.string.ctl_channels) to R.drawable.ic_view_list, act.getString(R.string.km_k_guide) to R.drawable.ic_calendar)) { i ->
        setMode(if (i == 1) GUIDE else LIST)
    }
        .apply { layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) } }
    /** what a device of this network plays, here through its relay: shown while there is one (beside Channels | Guide) */
    private val relayBtn = act.iconButton(R.drawable.ic_cast, act.getString(R.string.watch_device)) { act.watchFromDevice() }
    private val bar = act.topBar(act.getString(R.string.tv), null, relayBtn, modeSwitch)
    private val linkListener: () -> Unit = { relayBtn.visibility = if (com.thoxy.teluma.feature.link.Link.anyToWatch) View.VISIBLE else View.GONE }
    private val hole = VideoHole(act)
    private val holeHint = act.text(null, 14f, M.TEXT3).apply { gravity = Gravity.CENTER }
    private val videoRow = LinearLayout(act)
    private val info = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL }
    private val infoCh = act.text(null, 12.5f, T.ACCENT_LIGHT)
    private val infoTitle = act.text(null, 19f, M.TEXT, lines = 2).apply { typeface = M.medium }
    private val infoTime = act.text(null, 12.5f, M.TEXT2)
    private val infoBar = ProgressLine(act)
    /** the minutes left of what is on, at the end of its bar (as the channel rows and the TV guide's header) */
    private val infoLeft = act.text(null, 12.5f, M.TEXT3)
    /** tablets: what comes next, under what is on */
    private val infoNext = act.text(null, 13.5f, M.TEXT3, lines = 2)
    /** tablets: the description of what is on and the buttons of the channel */
    private val infoDesc = act.text(null, 13.5f, M.TEXT2, lines = 4).apply { setLineSpacing(0f, 1.1f) }
    private val infoActions = ActionRow(act)
    private var descFor: Program? = null
    /** the groups: the bar and its sheet (MobileCategories.kt), a pane on tablets held sideways */
    private val catSource = object : CategorySource {
        override fun categories() = groups.map { g ->
            if (g.isHeader) Category(Repo.active[g.pl]?.name ?: g.name, header = true, pl = g.pl, tag = g)
            else Category(g.name, g.channels.size, tag = g)
        }
        override fun isSelected(c: Category) = c.tag === group
        override fun pick(c: Category) { (c.tag as? Group)?.let { pickGroup(it) } }
        // long press on a group: its options, as Yellow / the menu on the TV guide
        override fun options(c: Category) { (c.tag as? Group)?.let { g -> act.withPin(App.prefs.parental && App.prefs.pinGroupOpts) { GuideManage(act, null).groupOptions(g) } } }
        // Favourites and All channels (of all the playlists when several are on) lead the bar
        override fun pinned(c: Category) = (c.tag as? Group)?.let { it.special != 0 && (!Repo.multi || it.pl == Group.ALL_PLAYLISTS) } == true
        override fun key(c: Category) = (c.tag as? Group)?.let { keyOf(it) }
        override fun icon(c: Category) = if ((c.tag as? Group)?.special == Group.FAV) R.drawable.ic_star else 0
    }
    private val groupBar = GroupBar(act, catSource, Section.TV) { sheet = act.categorySheet(catSource) }
    /** the list of every group in its sheet, while it is open */
    private var sheet: CategoryList? = null
    private val catPane = CategoryList(act, catSource)
    private val split = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
    private val inner = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
    private val body = FrameLayout(act)
    private val list = ListPane(act)
    /** the list in it: a sideways fling goes to the next or previous group of the bar */
    private val swipe = SwipeFrame(act)
    private val grid = EpgGrid(act)
    /** above the grid: back to now, then the days */
    private val timeRow = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private val nowChip = act.text(act.getString(R.string.m_now), 14f, M.TEXT).apply {
        gravity = Gravity.CENTER; setPadding(dp(14), 0, dp(14), 0)
        isClickable = true; isFocusable = true
        setOnClickListener { grid.resetTime() }
    }
    private val days = Chips(act)
    /** the days of [days] (their start) */
    private var dayList: List<Long> = emptyList()

    private var groups: List<Group> = emptyList()
    private var group: Group? = null
    private var shown: List<Channel> = emptyList()
    private var mode = App.prefs.i("m_live_mode", LIST)
    private var autoplayed = false

    /** the video has its place on screen: phones held upright once a channel plays, tablets always */
    private val hasPreview get() = act.isTablet || !act.landscape && act.playing != null

    private val repoListener: () -> Unit = { bindGroups(keep = true) }
    // the guide fires for every batch it loads (a stream of them during a fling): the info is bound again only when
    // what it shows changed (tablets recreate its buttons)
    private val epgListener: () -> Unit = { list.invalidate(); if (infoStale()) bindInfo() }
    private val tick = object : Runnable { override fun run() { list.invalidate(); bindInfo(); if (mode == GUIDE) { bindDays(); syncTime() }; root.postDelayed(this, 30_000) } }

    init {
        // the video lies under the screen: the background leaves its box uncovered while a channel plays
        root.background = HoleBackground(M.BG, HOLE_R) { r -> if (act.playing != null && hasPreview) hole.rectIn(root, r) }
        root.addView(content, FrameLayout.LayoutParams(-1, -1))
        content.addView(bar, LinearLayout.LayoutParams(-1, -2))
        content.addView(split, LinearLayout.LayoutParams(-1, 0, 1f))
        split.addView(catPane, LinearLayout.LayoutParams(dp(280), -1))
        split.addView(inner, LinearLayout.LayoutParams(0, -1, 1f))
        inner.addView(videoRow, LinearLayout.LayoutParams(-1, -2))
        inner.addView(timeRow, LinearLayout.LayoutParams(-1, -2))
        inner.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        swipe.addView(list, FrameLayout.LayoutParams(-1, -1))
        body.addView(swipe, FrameLayout.LayoutParams(-1, -1))
        body.addView(grid, FrameLayout.LayoutParams(-1, -1))
        // the focused channel's scrolling name, right over the grid (the grid moves it over the name)
        body.addView(grid.nameTicker, FrameLayout.LayoutParams(-1, -2))
        timeRow.addView(nowChip, LinearLayout.LayoutParams(-2, dp(M.TOUCH)).apply { marginStart = dp(12) })
        timeRow.addView(days, LinearLayout.LayoutParams(0, -2, 1f))
        days.onPick = { i -> dayList.getOrNull(i)?.let { grid.showDay(it) } }
        swipe.canSwipe = { d -> groupBar.isShown && groupBar.neighbour(d) != null }
        swipe.onSwipe = { d -> groupBar.neighbour(d)?.let { catSource.pick(it) } }

        hole.addView(holeHint, FrameLayout.LayoutParams(-1, -1))
        hole.isClickable = true
        hole.outlineProvider = object : android.view.ViewOutlineProvider() { override fun getOutline(v: View, o: android.graphics.Outline) = o.setRoundRect(0, 0, v.width, v.height, HOLE_R) }
        hole.clipToOutline = true
        hole.contentDescription = act.getString(R.string.mv_fullscreen)
        hole.setOnClickListener { if (act.playing != null) act.push(act.player()) }
        hole.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> root.post { if (act.top === this) act.placeVideo() } }
        info.setPadding(dp(16), dp(12), dp(16), dp(10))
        info.background = M.ripple(null, 20f)
        info.addView(infoCh)
        info.addView(infoTitle, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
        val timeRow = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        timeRow.addView(infoTime)
        timeRow.addView(infoBar, LinearLayout.LayoutParams(0, dp(4), 1f).apply { marginStart = dp(12) })
        timeRow.addView(infoLeft, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(10) })
        info.addView(timeRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        info.addView(infoNext, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        info.addView(infoDesc, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        info.addView(infoActions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12); marginStart = -dp(4) })
        info.isClickable = true
        info.setOnClickListener { act.playing?.channel?.let { c -> Epg.now(c)?.let { act.programSheet(c, it, group) } ?: act.channelSheet(c, group) } }


        setupList()
        grid.tapOpens = true
        grid.onClick = { c, p -> open(c, p) }
        grid.onChannelClick = { c -> tapChannel(c) }
        grid.onLongClick = { c, _ -> act.channelSheet(c, group) { showSchedule(c) } }
        grid.onView = { syncTime() }

        Repo.listeners += repoListener
        com.thoxy.teluma.feature.link.Link.listeners += linkListener
        linkListener()
        Epg.listeners += epgListener
        bindGroups(keep = false)
        layout()
    }

    // ---- layout (both orientations, phones and tablets)

    private fun layout() {
        // a phone held sideways is short: the group bar takes the place of the title, in the top bar; a tablet held
        // sideways keeps the list of groups at the left (its sheet is then of no use)
        (groupBar.parent as? android.view.ViewGroup)?.removeView(groupBar)
        val short = act.isPhone && act.landscape
        val pane = act.isTablet && act.landscape
        bar.getChildAt(0).visible(!short)
        if (short) bar.addView(groupBar, 1, LinearLayout.LayoutParams(0, -2, 1f))
        else if (!pane) inner.addView(groupBar, 1, LinearLayout.LayoutParams(-1, -2))
        catPane.visible(pane)
        if (pane) { catPane.refresh(); sheet?.sheet?.takeIf { sheet?.open == true }?.close() }
        // a phone held upright: a narrow channel column and about an hour and three quarters across the rest
        val narrow = act.isPhone && !act.landscape
        grid.narrow = narrow
        grid.spanMinutes = if (narrow) 105 else 0
        // a phone held sideways is short (the row of the days above the grid): rows of the smallest touch size
        grid.step = dp(if (act.isPhone && act.landscape) M.TOUCH else 56)
        videoRow.removeAllViews()
        val tablet = act.isTablet
        if (tablet) {
            videoRow.orientation = LinearLayout.HORIZONTAL
            videoRow.gravity = Gravity.CENTER_VERTICAL
            videoRow.setPaddingRelative(dp(16), dp(4), dp(8), dp(12))
            val share = if (act.landscape) 0.42f else 0.56f
            videoRow.addView(hole, LinearLayout.LayoutParams(0, -2, share))
            videoRow.addView(info, LinearLayout.LayoutParams(0, -2, 1f - share))
        } else {
            videoRow.orientation = LinearLayout.VERTICAL
            videoRow.setPadding(dp(12), 0, dp(12), 0)
            videoRow.addView(hole, LinearLayout.LayoutParams(-1, -2))
            videoRow.addView(info, LinearLayout.LayoutParams(-1, -2))
        }
        root.invalidate()
        // phones: a third line for what comes next (tablets have their column for it)
        list.rowH = touchRow(if (tablet) 80 else 92)
        syncPreview()
        setMode(mode)
    }

    override fun onConfig() {
        layout()
        // a phone turned sideways while a channel plays: full screen, as a TV would (back upright, the player shows
        // the video on top with the channels under it)
        // (not when the screen just came back from the player, which the device left sideways)
        if (act.isPhone && act.landscape && act.playing != null && act.top === this && android.os.SystemClock.uptimeMillis() - shownAt > 1500) act.push(act.player())
    }

    private fun syncPreview() {
        videoRow.visible(hasPreview)
        hole.setBackgroundColor(if (act.playing == null) M.SURFACE else 0)
        root.invalidate()
        // nothing plays (tablets): a TV mark in the box, the list says the rest
        holeHint.setCompoundDrawablesRelativeWithIntrinsicBounds(null, if (act.playing == null) act.getDrawable(R.drawable.ic_tv)?.mutate()?.apply { setTint(M.TEXT3) } else null, null, null)
        bindInfo()
    }

    private fun setMode(m: Int) {
        mode = m
        App.prefs.setI("m_live_mode", m)
        val guide = m == GUIDE
        swipe.visible(!guide)
        grid.visible(guide)
        timeRow.visible(guide)
        // (picked on the switch itself: its pill is already on its way)
        if (modeSwitch.selected != (if (guide) 1 else 0)) modeSwitch.select(if (guide) 1 else 0)
        if (guide) { bindDays(); syncTime() }
    }

    // ---- the row above the grid: Now and the days

    /**
     * The days of the guide: yesterday, today, then as far ahead as the guide is kept (earlier catch-up is a drag away).
     * Made again only when they change (midnight).
     */
    private fun bindDays() {
        val today = Time.startOfDay(Time.now())
        val ahead = App.prefs.epgDays.coerceIn(1, 7) - 1
        // day by day through the calendar (a day of 23 or 25 hours at a change of the clocks)
        val l = (-1..ahead).map { Time.startOfDay(today + it * 86_400_000L + 43_200_000L) }.distinct()
        if (l == dayList) return
        dayList = l
        days.set(l.map { Chips.Chip(Time.day(it)) }, l.indexOf(Time.startOfDay(grid.viewMiddle)))
    }

    /** "Now" lit while the grid shows the present, the day in the middle of the grid picked */
    private fun syncTime() {
        if (mode != GUIDE) return
        val on = grid.showsNow
        if (on != nowLit) lightNow(on)
        val i = dayList.indexOf(Time.startOfDay(grid.viewMiddle))
        if (i >= 0 && i != days.selected) days.select(i, false)
    }

    private var nowLit: Boolean? = null
    private fun lightNow(on: Boolean) {
        nowLit = on
        nowChip.setTextColor(if (on) M.ON_SEL else M.TEXT)
        nowChip.typeface = if (on) M.medium else android.graphics.Typeface.DEFAULT
        nowChip.background = M.filter(on)
        nowChip.check(act, on)
    }

    // ---- groups

    private fun bindGroups(keep: Boolean) {
        groups = Repo.groups.filter { it.special != Group.RECENT }
        val key = if (keep) group?.key else App.prefs.lastGroup
        val keyPl = if (keep) group?.pl else App.prefs.lastGroupPl.takeIf { it != 0L }
        group = groups.firstOrNull { !it.isHeader && it.key == key && (keyPl == null || !Repo.multi || it.pl == keyPl) && (keep || it.channels.isNotEmpty()) }
            ?: groups.firstOrNull { it.special == Group.ALL } ?: groups.firstOrNull { !it.isHeader }
        groupBar.visible(groups.count { !it.isHeader } > 1)
        groupBar.refresh()
        showGroup(group)
        if (catPane.visibility == View.VISIBLE) catPane.refresh(center = !keep)
        sheet?.takeIf { it.open }?.refresh(center = false)
    }

    /** how a group is kept among the recent ones: Favourites and All channels never are (they lead the bar) */
    private fun keyOf(g: Group) = if (g.special != 0) null else "${g.pl}|${g.key}"

    private fun pickGroup(g: Group) {
        if (Repo.isLocked(g)) { act.withPin(true) { setGroup(g) }; return }
        setGroup(g)
    }

    private fun setGroup(g: Group) {
        App.prefs.lastGroup = g.key; App.prefs.lastGroupPl = g.pl
        RecentGroups.add(Section.TV, keyOf(g))
        showGroup(g)
        list.setFocus(0)
    }

    private fun showGroup(g: Group?) {
        group = g
        groupBar.select()
        catPane.mark()
        sheet?.takeIf { it.open }?.mark()
        shown = g?.channels ?: emptyList()
        list.count = shown.size
        markPlaying()
        grid.channels = shown
        act.playing?.channel?.let { c -> shown.firstOrNull { it.same(c) }?.let { grid.focusChannel(it) } }
        if (mode == GUIDE) { bindDays(); syncTime() }
        list.invalidate()
    }

    private fun markPlaying() {
        val p = act.playing?.channel
        list.checked = if (p == null) -1 else shown.indexOfFirst { it.same(p) }
        grid.playing = act.playing?.channel
    }

    // ---- the channel list

    private fun setupList() {
        val tNum = tp(13f, M.TEXT3); val tName = tp(16f, M.TEXT).apply { typeface = M.medium }; val tNameA = tp(16f, M.ON_TINT).apply { typeface = M.medium }
        // the row of what plays has its own surface: its words in the colour made for it
        val on2 = Scheme.blend(M.TINT, M.ON_TINT, 0.85f); val tProgA = tp(13.5f, on2); val tSmallA = tp(12.5f, on2)
        val tProg = tp(13.5f, M.TEXT2); val tNext = tp(12.5f, M.TEXT3); val tNextT = tp(12.5f, M.TEXT3).apply { typeface = M.medium }
        val tLeft = tp(11.5f, M.TEXT3)
        val barBg = fill(0x26FFFFFF); val barFg = fill(T.ACCENT)
        val logoBg = fill(M.RAISED); val bmp = Paint(Paint.FILTER_BITMAP_FLAG); val dst = Rect(); val rr = RectF()
        val plays = act.getDrawable(R.drawable.ic_play_arrow)?.mutate(); val star = act.getDrawable(R.drawable.ic_star)?.mutate(); val lock = act.getDrawable(R.drawable.ic_lock)?.mutate()
        val nextLabel = act.getString(R.string.m_next)
        list.gap = 0; list.padH = dp(12); list.padV = dp(4); list.padBottom = dp(16)
        list.radius = dpf(16f)
        list.segments = true; list.inCard = { true }; list.cardColor = M.SURFACE
        list.checkedPillColor = M.TINT
        list.stateOf = { i -> shown.getOrNull(i)?.let { channelState(act, it) } }
        list.binder = { c: Canvas, i: Int, r: RectF, _: Boolean ->
            val ch = shown[i]
            val playing = i == list.checked
            var x = r.left + dpf(12f)
            if (App.prefs.showNumbers) { c.textAt(ch.num.toString(), x, r.centerY(), if (playing) tSmallA else tNum, dpf(34f)); x += dpf(36f) }
            val lh = minOf(r.height() - dpf(24f), dpf(54f)); val lw = lh * 1.45f
            c.channelLogo(ch.logo, x, r.centerY() - lh / 2, lw, lh, list, logoBg, bmp, dst, rr)
            x += lw + dpf(12f)
            val now = Time.now()
            val p = Epg.now(ch, now)
            val wide = r.width() > dpf(560f)
            val nextW = if (wide) minOf(dpf(260f), r.width() * 0.34f) else 0f
            val right = r.right - dpf(12f) - nextW
            var nx = x
            val nameW = right - x
            // rows without the column of what comes next have it as a third line
            val three = !wide
            val yName = r.top + r.height() * (if (three) 0.21f else 0.27f)
            val yProg = r.top + r.height() * (if (three) 0.45f else 0.55f)
            val yBar = r.top + r.height() * (if (three) 0.64f else 0.8f)
            if (playing) { c.drawIcon(plays, nx - dpf(4f), yName - dpf(10f), dpf(20f), M.ON_TINT); nx += dpf(18f) }
            c.textAt(ch.name, nx, yName, if (playing) tNameA else tName, nameW - dpf(40f))
            nx += minOf(tName.measureText(ch.name), nameW - dpf(40f)) + dpf(6f)
            if (ch.fav) { c.drawIcon(star, nx, yName - dpf(8f), dpf(16f), if (playing) M.ON_TINT else M.PRIMARY); nx += dpf(18f) }
            if (Repo.lockedRaw(ch)) c.drawIcon(lock, nx, yName - dpf(8f), dpf(16f), if (playing) on2 else M.TEXT3)
            c.textAt(p?.title ?: "", x, yProg, if (playing) tProgA else tProg, right - x)
            if (three) Epg.next(ch, now)?.let { n ->
                val lbl = nextLabel + "  " + Time.hm(n.start) + "  "
                val lw = tNextT.measureText(lbl)
                val yn = r.top + r.height() * 0.83f
                c.textAt(lbl, x, yn, if (playing) tSmallA else tNextT, right - x)
                c.textAt(n.title, x + lw, yn, if (playing) tSmallA else tNext, right - x - lw)
            }
            if (p != null) {
                val by = yBar
                // the minutes left at the end of the bar, as the TV guide's header says them: how long is left, read at once
                val left = act.getString(R.string.minutes, Time.minutes(p.stop - now))
                val br = right - tLeft.measureText(left) - dpf(10f)
                c.textAt(left, br + dpf(10f), by, if (playing) tSmallA else tLeft, right - br)
                c.progressBar(x, br, by, p.progress(now), barBg, barFg)
            }
            if (wide) {
                val n = Epg.next(ch, now)
                if (n != null) {
                    val nxl = r.right - dpf(12f) - nextW + dpf(16f)
                    c.textAt(nextLabel + " " + Time.hm(n.start), nxl, r.top + r.height() * 0.36f, if (playing) tSmallA else tNextT, nextW - dpf(16f))
                    c.textAt(n.title, nxl, r.top + r.height() * 0.64f, if (playing) tSmallA else tNext, nextW - dpf(16f))
                }
            }
        }
        list.onClick = { i -> shown.getOrNull(i)?.let { tapChannel(it) } }
        list.onLongClick = { i -> shown.getOrNull(i)?.let { c -> act.channelSheet(c, group) { showSchedule(c) } } }
    }

    /** A channel tapped: it plays where the video has its place (tapped again: full screen), else full screen at once. */
    private fun tapChannel(c: Channel) {
        val cur = act.playing
        val same = cur?.kind == Playing.LIVE && c.same(cur.channel)
        val previewAfter = act.isTablet || !act.landscape
        when {
            same -> act.push(act.player())
            previewAfter && App.prefs.b("preview", true) -> act.playChannel(c, group)
            else -> act.watchChannel(c, group)
        }
    }

    /** The guide: a programme opens its sheet (watch, from the start, remind, record...); a cell without one plays. */
    private fun open(c: Channel, p: Program?) {
        if (p == null) tapChannel(c) else act.programSheet(c, p, group)
    }

    /** "Schedule" of a channel sheet: the grid on that channel, or its programmes day by day on a page (phone upright). */
    private fun showSchedule(c: Channel) {
        if (act.isTablet || act.landscape) { setMode(GUIDE); grid.focusChannel(c); return }
        act.push(ChannelSchedule(act, c, group))
    }

    // ---- what plays

    /** what [bindInfo] last showed: the playing item, its programme on air and the next one (instances), the star */
    private var boundPlaying: Playing? = null
    private var boundProg: Program? = null
    private var boundNext: Program? = null
    private var boundFav = false

    /** The guide loaded something: whether the info would show anything else than what it shows. */
    private fun infoStale(): Boolean {
        val p = act.playing
        if (p !== boundPlaying) return true
        if (p == null) return false
        val c = p.channel
        if ((c?.fav ?: false) != boundFav) return true
        if ((if (p.kind == Playing.CATCHUP) p.program else c?.let { Epg.now(it) }) !== boundProg) return true
        return (if (act.isTablet && p.kind == Playing.LIVE && c != null) Epg.next(c, Time.now()) else null) !== boundNext
    }

    private fun bindInfo() {
        val p = act.playing
        val c = p?.channel
        infoNext.visible(false)
        infoDesc.visible(false)
        infoActions.visible(false)
        boundPlaying = p; boundProg = null; boundNext = null; boundFav = c?.fav ?: false
        if (p == null) { infoCh.text = ""; infoTitle.text = ""; infoTime.text = ""; infoBar.visible(false); infoLeft.visible(false); return }
        val prog = if (p.kind == Playing.CATCHUP) p.program else c?.let { Epg.now(it) }
        boundProg = prog
        infoCh.text = c?.name ?: p.subtitle ?: ""
        infoTitle.text = prog?.title ?: p.title
        val now = Time.now()
        infoTime.text = prog?.let { Time.range(it.start, it.stop) } ?: ""
        infoBar.visible(prog != null && p.kind == Playing.LIVE)
        if (prog != null) infoBar.value = prog.progress(now)
        // bound again every 30 s by [tick]: the minutes follow
        infoLeft.visible(prog != null && p.kind == Playing.LIVE)
        if (prog != null) infoLeft.text = act.getString(R.string.minutes, Time.minutes(prog.stop - now))
        val next = if (act.isTablet && p.kind == Playing.LIVE && c != null) Epg.next(c, now) else null
        boundNext = next
        infoNext.text = next?.let { act.getString(R.string.m_next) + "  " + Time.hm(it.start) + "  " + it.title } ?: ""
        infoNext.visible(next != null)
        if (act.isTablet && c != null) {
            // the description comes from the database: asked once per programme
            if (prog !== descFor) {
                descFor = prog; infoDesc.text = ""
                if (prog != null) Epg.description(c, prog) { d -> if (descFor === prog) { infoDesc.text = d ?: ""; infoDesc.visible(!d.isNullOrBlank()) } }
            }
            infoDesc.visible(infoDesc.text.isNotEmpty())
            bindActions(c, prog)
        }
    }

    /** tablets: full screen, favourite, record, the channel's sheet (icons only when the column is narrow) */
    private fun bindActions(c: Channel, prog: Program?) {
        infoActions.removeAllViews()
        infoActions.add(act.getString(R.string.mv_fullscreen), R.drawable.ic_fullscreen, primary = true) { act.push(act.player()) }
        infoActions.add(act.getString(if (c.fav) R.string.g_fav_remove else R.string.g_fav_add), if (c.fav) R.drawable.ic_star else R.drawable.ic_star_border) {
            Haptics.done(infoActions); Repo.toggleFav(c); bindInfo(); list.invalidate()
        }
        if (act.playing?.kind == Playing.LIVE) infoActions.add(act.getString(R.string.g_record), R.drawable.ic_record) { act.recordNow(c, prog) }
        infoActions.add(act.getString(R.string.g_ch_options), R.drawable.ic_more) { act.channelSheet(c, group) { showSchedule(c) } }
        infoActions.visible(true)
    }

    override fun onPlayback() {
        val before = videoRow.visibility == View.VISIBLE
        syncPreview()
        markPlaying()
        list.invalidate()
        if (before != hasPreview) act.placeVideo()
    }

    private var shownAt = 0L

    override fun onShow() {
        shownAt = android.os.SystemClock.uptimeMillis()
        if (!autoplayed) {
            autoplayed = true
            // with a TV of the group playing, it may be the remote that is wanted (asked first, see launchWithTv)
            if (hasPreview && act.playing == null && App.prefs.autoplay) act.launchWithTv {
                // never into the limit panel: a device of the group (a TV this one may not take over, one first heard
                // without its rights) already uses the account's last place
                if (act.playing == null && RemoteMode.target == null && !act.startsFilm) StartMode.channel?.takeIf { c -> Repo.playlistOf(c)?.let { com.thoxy.teluma.feature.link.Link.room(it) } != false }?.let { c ->
                    act.playChannel(c, group?.takeIf { c in it.channels } ?: Repo.allGroup)
                }
            } else act.launchWithTv {}
        }
        syncPreview(); markPlaying()
        list.invalidate()
        root.removeCallbacks(tick); root.postDelayed(tick, 30_000)
        act.placeVideo()
    }

    override fun onHide() { root.removeCallbacks(tick) }

    override fun onDestroy() { Repo.listeners -= repoListener; Epg.listeners -= epgListener; root.removeCallbacks(tick); com.thoxy.teluma.feature.link.Link.listeners -= linkListener }

    override fun reselected() {
        val i = list.checked.takeIf { it >= 0 } ?: 0
        list.setFocus(i, center = true)
        act.playing?.channel?.let { c -> shown.firstOrNull { it.same(c) }?.let { grid.focusChannel(it) } }
    }

    companion object {
        private val HOLE_R get() = dpf(20f)
        const val LIST = 0
        const val GUIDE = 1
    }
}

/**
 * One channel's programmes, day by day (yesterday to the coming days, catch-up marked): the "Schedule" of the channel
 * sheet on a phone held upright, as a page titled with the channel's name. It keeps the navigation of TV, and a channel
 * playing keeps playing in the mini player.
 */
class ChannelSchedule(act: MainActivity, private val channel: Channel, private val group: Group?) : Screen(act), MobileSection {
    override val navSection get() = Section.TV
    private val root = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(M.BG) }
    override val view: View get() = root
    private val days = Chips(act)
    private val progs = ListPane(act)
    private var all: List<Program> = emptyList()
    private var dayList: List<Long> = emptyList()
    private var day = Time.startOfDay(Time.now())
    private var items: List<Program> = emptyList()
    /** the list from the guide (instance) that [all] was made from */
    private var listShown: List<Program>? = null
    /** the page opens on what is on now, also when the whole guide of the channel comes a moment later; until a finger moves it */
    private var follow = true
    /** the guide loaded something while the page was hidden */
    private var stale = false
    // the guide fires for every batch it loads: the same list again changes nothing; hidden, the page waits
    private val epgListener: () -> Unit = { if (guideOf() !== listShown) { if (root.isShown) refresh() else stale = true } }

    init {
        val title = (if (App.prefs.showNumbers) "${channel.num}  " else "") + channel.name
        root.addView(act.topBar(title, { act.goBack() },
            act.iconButton(R.drawable.ic_more, act.getString(R.string.g_ch_options)) { act.channelSheet(channel, group) }), LinearLayout.LayoutParams(-1, -2))
        root.addView(days, LinearLayout.LayoutParams(-1, -2))
        root.addView(progs, LinearLayout.LayoutParams(-1, 0, 1f))
        progs.touchFilter = { follow = false; false }
        days.onPick = { i -> dayList.getOrNull(i)?.let { follow = false; day = it; fill(scrollNow = false) } }
        val tTime = tp(14f, M.TEXT2).apply { typeface = M.medium }; val tTimeNow = tp(14f, M.ON_TINT).apply { typeface = M.medium }
        val tTitle = tp(15.5f, M.TEXT); val tPast = tp(15.5f, M.TEXT3); val tNow = tp(16f, M.ON_TINT).apply { typeface = M.medium }
        val barBg = fill(0x26FFFFFF); val barFg = fill(T.ACCENT)
        val icArchive = act.getDrawable(R.drawable.ic_history)?.mutate()
        progs.rowH = dp(62); progs.gap = 0; progs.padH = dp(12); progs.padBottom = dp(16); progs.radius = dpf(16f)
        progs.segments = true; progs.inCard = { true }; progs.cardColor = M.SURFACE
        progs.checkedPillColor = M.TINT
        progs.stateOf = { i -> items.getOrNull(i)?.let { programState(act, channel, it) } }
        progs.binder = { c: Canvas, i: Int, r: RectF, _: Boolean ->
            val p = items[i]
            val now = Time.now()
            val on = p.isNow(now)
            val past = p.stop <= now
            val x = r.left + dpf(14f)
            c.textAt(Time.hm(p.start), x, r.centerY(), if (on) tTimeNow else tTime, dpf(72f))
            val tx = x + dpf(78f)
            val archive = past && channel.hasCatchup && p.stop > now - channel.catchupDays * 86_400_000L
            val tw = r.right - tx - dpf(if (archive) 44f else 14f)
            c.textAt(p.title, tx, if (on) r.top + r.height() * 0.42f else r.centerY(), if (on) tNow else if (past) tPast else tTitle, tw)
            if (archive) c.drawIcon(icArchive, r.right - dpf(36f), r.centerY() - dpf(11f), dpf(22f), T.ACCENT_LIGHT)
            if (on) {
                val by = r.top + r.height() * 0.74f
                c.progressBar(tx, tx + tw, by, p.progress(now), barBg, barFg)
            }
        }
        progs.onClick = { i -> items.getOrNull(i)?.let { p -> if (p.isNow(Time.now())) act.watchChannel(channel, group) else act.programSheet(channel, p, group) } }
        progs.onLongClick = { i -> items.getOrNull(i)?.let { act.programSheet(channel, it, group) } }
        Epg.listeners += epgListener
        refresh(scrollNow = true)
    }

    private fun guideOf() = Epg.full(channel) ?: Epg.of(channel)

    /** [scrollNow]: the list goes to the programme on air (or the first one of the day) */
    private fun refresh(scrollNow: Boolean = false) {
        val l = guideOf()
        listShown = l; stale = false
        all = l.orEmpty()
        val today = Time.startOfDay(Time.now())
        dayList = all.map { Time.startOfDay(it.start) }.distinct().sorted().ifEmpty { listOf(today) }
        if (day !in dayList) day = if (today in dayList) today else dayList.first()
        days.set(dayList.map { Chips.Chip(Time.day(it)) }, dayList.indexOf(day))
        fill(scrollNow || follow)
    }

    private fun fill(scrollNow: Boolean) {
        items = all.filter { Time.startOfDay(it.start) == day }
        progs.count = items.size
        val cur = items.indexOfFirst { it.isNow(Time.now()) }
        progs.checked = cur
        if (scrollNow) {
            // the page just made has no height yet: centred once it is laid out
            val go = { progs.setFocus(if (cur >= 0) cur else 0, center = true) }
            if (progs.height > 0) go() else progs.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
                override fun onLayoutChange(v: View, l: Int, t: Int, r: Int, b: Int, ol: Int, ot: Int, or: Int, ob: Int) { v.removeOnLayoutChangeListener(this); go() }
            })
        }
        progs.invalidate()
    }

    // shown again (back from the player or a sheet): what the guide loaded meanwhile, without a jump
    override fun onShow() { if (stale) refresh() }

    // TV picked in the navigation (or the mini player tapped): back to the channels
    override fun reselected() { act.goBack() }

    override fun onDestroy() { Epg.listeners -= epgListener }
}
