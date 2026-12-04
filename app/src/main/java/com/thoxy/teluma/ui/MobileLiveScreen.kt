package com.thoxy.teluma.ui

import android.annotation.SuppressLint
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
 * (phones held upright once something plays, tablets always), the current group (a button that opens the list of
 * groups; a pane at the left on tablets held sideways), then the channels (now, progress,
 * next) or the guide: the EPG grid on tablets and sideways, one channel's schedule on phones held upright.
 */
class MobileLiveScreen(act: MainActivity) : Screen(act), MobileSection {
    override val navSection get() = Section.TV
    override val video get() = if (hasPreview) VIDEO_PREVIEW else VIDEO_NONE
    override fun previewRect(out: Rect) { hole.rectIn(root, out) }

    private val root = FrameLayout(act)
    override val view: View get() = root
    private val content = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
    private val modeBtn = act.iconButton(R.drawable.ic_calendar, act.getString(R.string.tv_guide)) { setMode(if (mode == LIST) GUIDE else LIST) }
    private val bar = act.topBar(act.getString(R.string.tv), null, modeBtn)
    private val hole = VideoHole(act)
    private val holeHint = act.text(null, 14f, M.TEXT3).apply { gravity = Gravity.CENTER }
    private val videoRow = LinearLayout(act)
    private val info = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL }
    private val infoCh = act.text(null, 12.5f, T.ACCENT_LIGHT)
    private val infoTitle = act.text(null, 17f, M.TEXT, bold = true, lines = 2)
    private val infoTime = act.text(null, 12.5f, M.TEXT2)
    private val infoBar = ProgressLine(act)
    /** tablets: what comes next, under what is on */
    private val infoNext = act.text(null, 13.5f, M.TEXT3, lines = 2)
    /** tablets: the description of what is on and the buttons of the channel */
    private val infoDesc = act.text(null, 13.5f, M.TEXT2, lines = 4).apply { setLineSpacing(0f, 1.1f) }
    private val infoActions = ActionRow(act)
    private var descFor: Program? = null
    /** the groups: a button and its page (MobileCategories.kt), a pane on tablets held sideways */
    private val catSource = object : CategorySource {
        override fun categories() = groups.map { g ->
            if (g.isHeader) Category(Repo.active[g.pl]?.name ?: g.name, header = true, pl = g.pl, tag = g)
            else Category(g.name, g.channels.size, tag = g)
        }
        override fun isSelected(c: Category) = c.tag === group
        override fun pick(c: Category) { (c.tag as? Group)?.let { pickGroup(it) } }
        // long press on a group: its options, as Yellow / the menu on the TV guide
        override fun options(c: Category) { (c.tag as? Group)?.let { g -> act.withPin(App.prefs.parental && App.prefs.pinGroupOpts) { GuideManage(act, null).groupOptions(g) } } }
    }
    private val catButton = CategoryButton(act) { act.push(CategoryPicker(act, catSource, Section.TV)) }
    private val catPane = CategoryList(act, catSource)
    private val split = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
    private val inner = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
    private val body = FrameLayout(act)
    private val list = ListPane(act)
    private val grid = EpgGrid(act)
    private val compact = CompactGuide()

    private var groups: List<Group> = emptyList()
    private var group: Group? = null
    private var shown: List<Channel> = emptyList()
    private var mode = App.prefs.i("m_live_mode", LIST)
    private var autoplayed = false

    /** the video has its place on screen: phones held upright once a channel plays, tablets always */
    private val hasPreview get() = act.isTablet || !act.landscape && act.playing != null

    private val repoListener: () -> Unit = { bindGroups(keep = true) }
    // the guide fires for every batch it loads (a stream of them during a fling): the info is bound again only when
    // what it shows changed (tablets recreate its buttons), the compact guide only when it is on screen
    private val epgListener: () -> Unit = { list.invalidate(); if (infoStale()) bindInfo(); compact.onEpg() }
    private val tick = object : Runnable { override fun run() { list.invalidate(); bindInfo(); root.postDelayed(this, 30_000) } }

    init {
        // the video lies under the screen: the background leaves its box uncovered while a channel plays
        root.background = HoleBackground(M.BG) { r -> if (act.playing != null && hasPreview) hole.rectIn(root, r) }
        root.addView(content, FrameLayout.LayoutParams(-1, -1))
        content.addView(bar, LinearLayout.LayoutParams(-1, -2))
        content.addView(split, LinearLayout.LayoutParams(-1, 0, 1f))
        split.addView(catPane, LinearLayout.LayoutParams(dp(280), -1))
        split.addView(inner, LinearLayout.LayoutParams(0, -1, 1f))
        inner.addView(videoRow, LinearLayout.LayoutParams(-1, -2))
        inner.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        body.addView(list, FrameLayout.LayoutParams(-1, -1))
        body.addView(grid, FrameLayout.LayoutParams(-1, -1))
        // the focused channel's scrolling name, right over the grid (the grid moves it over the name)
        body.addView(grid.nameTicker, FrameLayout.LayoutParams(-1, -2))
        body.addView(compact.view, FrameLayout.LayoutParams(-1, -1))

        hole.addView(holeHint, FrameLayout.LayoutParams(-1, -1))
        hole.isClickable = true
        hole.contentDescription = act.getString(R.string.mv_fullscreen)
        hole.setOnClickListener { if (act.playing != null) act.push(act.player()) }
        hole.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> root.post { if (act.top === this) act.placeVideo() } }
        info.setPadding(dp(16), dp(10), dp(16), dp(10))
        info.addView(infoCh)
        info.addView(infoTitle, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
        val timeRow = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        timeRow.addView(infoTime)
        timeRow.addView(infoBar, LinearLayout.LayoutParams(0, dp(4), 1f).apply { marginStart = dp(12) })
        info.addView(timeRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        info.addView(infoNext, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        info.addView(infoDesc, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        info.addView(infoActions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12); marginStart = -dp(4) })
        info.isClickable = true
        info.setOnClickListener { act.playing?.channel?.let { c -> Epg.now(c)?.let { act.programSheet(c, it, group) } ?: act.channelSheet(c, group) } }


        setupList()
        grid.step = dp(56)
        grid.tapOpens = true
        grid.onClick = { c, p -> open(c, p) }
        grid.onLongClick = { c, _ -> act.channelSheet(c, group) { showSchedule(c) } }

        Repo.listeners += repoListener
        Epg.listeners += epgListener
        bindGroups(keep = false)
        layout()
    }

    // ---- layout (both orientations, phones and tablets)

    private fun layout() {
        // a phone held sideways is short: the group button takes the place of the title, in the top bar; a tablet held
        // sideways keeps the list of groups at the left
        (catButton.parent as? android.view.ViewGroup)?.removeView(catButton)
        val short = act.isPhone && act.landscape
        val pane = act.isTablet && act.landscape
        bar.getChildAt(0).visible(!short)
        if (short) bar.addView(catButton, 1, LinearLayout.LayoutParams(0, -2, 1f))
        else if (!pane) inner.addView(catButton, 1, LinearLayout.LayoutParams(-1, -2))
        catPane.visible(pane)
        if (pane) catPane.refresh()
        videoRow.removeAllViews()
        val tablet = act.isTablet
        if (tablet) {
            videoRow.orientation = LinearLayout.HORIZONTAL
            videoRow.gravity = Gravity.CENTER_VERTICAL
            videoRow.setPadding(dp(16), dp(4), dp(8), dp(8))
            val share = if (act.landscape) 0.42f else 0.56f
            videoRow.addView(hole, LinearLayout.LayoutParams(0, -2, share))
            videoRow.addView(info, LinearLayout.LayoutParams(0, -2, 1f - share))
        } else {
            videoRow.orientation = LinearLayout.VERTICAL
            videoRow.setPadding(0, 0, 0, 0)
            videoRow.addView(hole, LinearLayout.LayoutParams(-1, -2))
            videoRow.addView(info, LinearLayout.LayoutParams(-1, -2))
        }
        root.invalidate()
        list.rowH = dp(if (tablet) 76 else 72)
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
        hole.setBackgroundColor(if (act.playing == null) 0xFF000000.toInt() else 0)
        root.invalidate()
        // nothing plays (tablets): a TV mark in the box, the list says the rest
        holeHint.setCompoundDrawablesRelativeWithIntrinsicBounds(null, if (act.playing == null) act.getDrawable(R.drawable.ic_tv)?.mutate()?.apply { setTint(M.TEXT3) } else null, null, null)
        bindInfo()
    }

    private fun setMode(m: Int) {
        mode = m
        App.prefs.setI("m_live_mode", m)
        val guide = m == GUIDE
        val gridShown = guide && (act.isTablet || act.landscape)
        list.visible(!guide)
        grid.visible(gridShown)
        compact.view.visible(guide && !gridShown)
        modeBtn.setImageDrawable(act.getDrawable(if (guide) R.drawable.ic_view_list else R.drawable.ic_calendar)?.mutate()?.apply { setTint(M.TEXT) })
        modeBtn.contentDescription = act.getString(if (guide) R.string.ctl_channels else R.string.tv_guide)
        if (guide && !gridShown) compact.show(compact.channel ?: act.playing?.channel?.takeIf { c -> shown.any { it.key == c.key } } ?: shown.firstOrNull())
    }

    // ---- groups

    private fun bindGroups(keep: Boolean) {
        groups = Repo.groups.filter { it.special != Group.RECENT }
        val key = if (keep) group?.key else App.prefs.lastGroup
        val keyPl = if (keep) group?.pl else App.prefs.lastGroupPl.takeIf { it != 0L }
        group = groups.firstOrNull { !it.isHeader && it.key == key && (keyPl == null || !Repo.multi || it.pl == keyPl) && (keep || it.channels.isNotEmpty()) }
            ?: groups.firstOrNull { it.special == Group.ALL } ?: groups.firstOrNull { !it.isHeader }
        catButton.visible(groups.count { !it.isHeader } > 1)
        showGroup(group)
        if (catPane.visibility == View.VISIBLE) catPane.refresh(center = !keep)
    }

    private fun pickGroup(g: Group) {
        if (Repo.isLocked(g)) { act.withPin(true) { setGroup(g) }; return }
        setGroup(g)
    }

    private fun setGroup(g: Group) {
        App.prefs.lastGroup = g.key; App.prefs.lastGroupPl = g.pl
        showGroup(g)
        list.setFocus(0)
    }

    private fun showGroup(g: Group?) {
        group = g
        catButton.set(Repo.groupLabel(g), g?.channels?.size ?: -1)
        catPane.mark()
        shown = g?.channels ?: emptyList()
        list.count = shown.size
        markPlaying()
        grid.channels = shown
        act.playing?.channel?.let { c -> shown.firstOrNull { it.key == c.key }?.let { grid.focusChannel(it) } }
        if (mode == GUIDE) compact.show(compact.channel?.takeIf { c -> shown.any { it.key == c.key } } ?: shown.firstOrNull())
        list.invalidate()
    }

    private fun markPlaying() {
        val k = act.playing?.channel?.key
        list.checked = if (k == null) -1 else shown.indexOfFirst { it.key == k }
        grid.playing = act.playing?.channel
    }

    // ---- the channel list

    private fun setupList() {
        val tNum = tp(13f, M.TEXT3); val tName = tp(16f, M.TEXT, true); val tNameA = tp(16f, T.ACCENT_LIGHT, true)
        val tProg = tp(13.5f, M.TEXT2); val tNext = tp(12.5f, M.TEXT3); val tNextT = tp(12.5f, M.TEXT3).apply { typeface = M.medium }
        val barBg = fill(0x26FFFFFF); val barFg = fill(T.ACCENT)
        val logoBg = fill(M.RAISED); val bmp = Paint(Paint.FILTER_BITMAP_FLAG); val dst = Rect(); val rr = RectF()
        val star = act.getDrawable(R.drawable.ic_star)?.mutate(); val lock = act.getDrawable(R.drawable.ic_lock)?.mutate()
        val nextLabel = act.getString(R.string.m_next)
        list.gap = dp(2)
        list.padH = dp(8)
        list.radius = dpf(12f)
        list.checkedPillColor = M.SURFACE
        list.binder = { c: Canvas, i: Int, r: RectF, _: Boolean ->
            val ch = shown[i]
            val playing = i == list.checked
            var x = r.left + dpf(8f)
            if (App.prefs.showNumbers) { c.textAt(ch.num.toString(), x, r.centerY(), tNum, dpf(34f)); x += dpf(36f) }
            val lh = r.height() - dpf(18f); val lw = lh * 1.45f
            c.channelLogo(ch.logo, x, r.centerY() - lh / 2, lw, lh, list, logoBg, bmp, dst, rr)
            x += lw + dpf(12f)
            val now = Time.now()
            val p = Epg.now(ch, now)
            val wide = r.width() > dpf(560f)
            val nextW = if (wide) minOf(dpf(260f), r.width() * 0.34f) else 0f
            val right = r.right - dpf(12f) - nextW
            var nx = x
            val nameW = right - x
            c.textAt(ch.name, nx, r.top + r.height() * 0.27f, if (playing) tNameA else tName, nameW - dpf(40f))
            nx += minOf(tName.measureText(ch.name), nameW - dpf(40f)) + dpf(6f)
            if (ch.fav) { c.drawIcon(star, nx, r.top + r.height() * 0.27f - dpf(8f), dpf(16f), T.ACCENT_LIGHT); nx += dpf(18f) }
            if (Repo.lockedRaw(ch)) c.drawIcon(lock, nx, r.top + r.height() * 0.27f - dpf(8f), dpf(16f), M.TEXT3)
            c.textAt(p?.title ?: "", x, r.top + r.height() * 0.55f, tProg, right - x)
            if (p != null) {
                val by = r.top + r.height() * 0.8f
                c.drawRoundRect(x, by - dpf(1.5f), right, by + dpf(1.5f), dpf(1.5f), dpf(1.5f), barBg)
                c.drawRoundRect(x, by - dpf(1.5f), x + (right - x) * p.progress(now), by + dpf(1.5f), dpf(1.5f), dpf(1.5f), barFg)
            }
            if (wide) {
                val n = Epg.next(ch, now)
                if (n != null) {
                    val nxl = r.right - dpf(12f) - nextW + dpf(16f)
                    c.textAt(nextLabel + " " + Time.hm(n.start), nxl, r.top + r.height() * 0.36f, tNextT, nextW - dpf(16f))
                    c.textAt(n.title, nxl, r.top + r.height() * 0.64f, tNext, nextW - dpf(16f))
                }
            }
        }
        list.onClick = { i -> shown.getOrNull(i)?.let { tapChannel(it) } }
        list.onLongClick = { i -> shown.getOrNull(i)?.let { c -> act.channelSheet(c, group) { showSchedule(c) } } }
    }

    /** A channel tapped: it plays where the video has its place (tapped again: full screen), else full screen at once. */
    private fun tapChannel(c: Channel) {
        val cur = act.playing
        val same = cur?.kind == Playing.LIVE && cur.channel?.key == c.key
        val previewAfter = act.isTablet || !act.landscape
        when {
            same -> act.push(act.player())
            previewAfter && App.prefs.b("preview", true) -> act.playChannel(c, group)
            else -> act.watchChannel(c, group)
        }
    }

    /** The guide: a programme that aired plays from the archive, one on now plays, one to come opens its sheet. */
    private fun open(c: Channel, p: Program?) {
        val now = Time.now()
        when {
            p == null || p.isNow(now) -> tapChannel(c)
            else -> act.programSheet(c, p, group)
        }
    }

    /** "Schedule" of a channel sheet: the guide of that channel. */
    private fun showSchedule(c: Channel) {
        if (act.isTablet || act.landscape) { setMode(GUIDE); grid.focusChannel(c); return }
        compact.channel = c
        setMode(GUIDE)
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
        if (p == null) { infoCh.text = ""; infoTitle.text = ""; infoTime.text = ""; infoBar.visible(false); return }
        val prog = if (p.kind == Playing.CATCHUP) p.program else c?.let { Epg.now(it) }
        boundProg = prog
        infoCh.text = c?.name ?: p.subtitle ?: ""
        infoTitle.text = prog?.title ?: p.title
        val now = Time.now()
        infoTime.text = prog?.let { Time.range(it.start, it.stop) } ?: ""
        infoBar.visible(prog != null && p.kind == Playing.LIVE)
        if (prog != null) infoBar.value = prog.progress(now)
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
            Repo.toggleFav(c); bindInfo(); list.invalidate()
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
            if (hasPreview && act.playing == null && App.prefs.autoplay) Repo.channel(App.prefs.lastChannel)?.let { c ->
                act.playChannel(c, group?.takeIf { c in it.channels } ?: Repo.allGroup)
            }
        }
        syncPreview(); markPlaying()
        list.invalidate()
        root.removeCallbacks(tick); root.postDelayed(tick, 30_000)
        act.placeVideo()
    }

    override fun onHide() { root.removeCallbacks(tick) }

    override fun onDestroy() { Repo.listeners -= repoListener; Epg.listeners -= epgListener; root.removeCallbacks(tick) }

    override fun reselected() {
        val i = list.checked.takeIf { it >= 0 } ?: 0
        list.setFocus(i, center = true)
        act.playing?.channel?.let { c -> shown.firstOrNull { it.key == c.key }?.let { grid.focusChannel(it) } }
    }

    // ---- the compact guide of phones held upright: one channel's programmes, day by day

    @SuppressLint("ViewConstructor")
    private inner class CompactGuide {
        // shown again (mode, screen back from the player): what the guide loaded meanwhile
        val view = object : LinearLayout(act) {
            override fun onVisibilityAggregated(isVisible: Boolean) { super.onVisibilityAggregated(isVisible); if (isVisible) catchUp() }
        }.apply { orientation = LinearLayout.VERTICAL }
        var channel: Channel? = null
        private val head = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(4), 0, dp(4), 0) }
        private val name = act.text(null, 16f, M.TEXT, bold = true).apply { gravity = Gravity.CENTER }
        private val days = Chips(act)
        private val progs = ListPane(act)
        private var all: List<Program> = emptyList()
        private var dayList: List<Long> = emptyList()
        private var day = 0L
        private var items: List<Program> = emptyList()
        /** the channel and the list from the guide (instance) that [all] was made from */
        private var listFor: Channel? = null
        private var listShown: List<Program>? = null
        /** the guide loaded something while this was hidden */
        private var stale = false

        init {
            head.addView(act.iconButton(R.drawable.ic_chevron_left, act.getString(R.string.km_a_prev_ch)) { step(-1) })
            head.addView(name, LinearLayout.LayoutParams(0, dp(M.TOUCH), 1f))
            head.addView(act.iconButton(R.drawable.ic_chevron_right, act.getString(R.string.km_a_next_ch)) { step(1) })
            name.isClickable = true
            name.setOnClickListener { channel?.let { c -> act.channelSheet(c, group) } }
            view.addView(head, LinearLayout.LayoutParams(-1, -2))
            view.addView(days, LinearLayout.LayoutParams(-1, -2))
            view.addView(progs, LinearLayout.LayoutParams(-1, 0, 1f))
            days.onPick = { i -> dayList.getOrNull(i)?.let { day = it; fill(scrollNow = false) } }
            val tTime = tp(14f, M.TEXT2).apply { typeface = M.medium }; val tTimeNow = tp(14f, T.ACCENT_LIGHT).apply { typeface = M.medium }
            val tTitle = tp(15.5f, M.TEXT); val tPast = tp(15.5f, M.TEXT3); val tNow = tp(15.5f, M.TEXT, true)
            val barBg = fill(0x26FFFFFF); val barFg = fill(T.ACCENT)
            val icArchive = act.getDrawable(R.drawable.ic_history)?.mutate()
            progs.rowH = dp(56)
            progs.gap = dp(2)
            progs.radius = dpf(10f)
            progs.checkedPillColor = M.SURFACE
            progs.binder = { c: Canvas, i: Int, r: RectF, _: Boolean ->
                val p = items[i]
                val now = Time.now()
                val on = p.isNow(now)
                val past = p.stop <= now
                val x = r.left + dpf(14f)
                c.textAt(Time.hm(p.start), x, r.centerY(), if (on) tTimeNow else tTime, dpf(72f))
                val tx = x + dpf(78f)
                val ch = channel
                val archive = past && ch != null && ch.hasCatchup && p.stop > now - ch.catchupDays * 86_400_000L
                val tw = r.right - tx - dpf(if (archive) 44f else 14f)
                c.textAt(p.title, tx, if (on) r.top + r.height() * 0.42f else r.centerY(), if (on) tNow else if (past) tPast else tTitle, tw)
                if (archive) c.drawIcon(icArchive, r.right - dpf(36f), r.centerY() - dpf(11f), dpf(22f), T.ACCENT_LIGHT)
                if (on) {
                    val by = r.top + r.height() * 0.74f
                    c.drawRoundRect(tx, by - dpf(1.5f), tx + tw, by + dpf(1.5f), dpf(1.5f), dpf(1.5f), barBg)
                    c.drawRoundRect(tx, by - dpf(1.5f), tx + tw * p.progress(now), by + dpf(1.5f), dpf(1.5f), dpf(1.5f), barFg)
                }
            }
            progs.onClick = { i -> val c = channel; val p = items.getOrNull(i); if (c != null && p != null) {
                if (p.isNow(Time.now())) tapChannel(c) else act.programSheet(c, p, group) } }
            progs.onLongClick = { i -> val c = channel; val p = items.getOrNull(i); if (c != null && p != null) act.programSheet(c, p, group) }
        }

        private fun step(d: Int) {
            if (shown.isEmpty()) return
            val i = shown.indexOfFirst { it.key == channel?.key }
            show(shown[Math.floorMod((if (i < 0) 0 else i) + d, shown.size)])
        }

        fun show(c: Channel?) {
            val changed = c?.key != channel?.key
            channel = c
            name.text = c?.let { (if (App.prefs.showNumbers) "${it.num}  " else "") + it.name } ?: ""
            if (changed) day = Time.startOfDay(Time.now())
            refresh(scrollNow = changed)
        }

        private fun guideOf(c: Channel?) = if (c == null) null else Epg.full(c) ?: Epg.of(c)

        /** the list the guide has for the channel is the one already shown: nothing to make again */
        private fun same(): Boolean { val c = channel; return c === listFor && guideOf(c) === listShown }

        /** The guide loaded a batch: hidden, it waits for the view to show again; the same list again changes nothing. */
        fun onEpg() {
            if (!view.isShown) { stale = true; return }
            if (!same()) refresh()
        }

        private fun catchUp() {
            if (!stale) return
            stale = false
            // as the refresh that ran while hidden used to: no jump to the programme on air
            if (!same()) refresh(follow = false)
        }

        /** [follow]: the list goes to the programme on air when there is one (false = as it was while hidden) */
        fun refresh(scrollNow: Boolean = false, follow: Boolean = true) {
            val c = channel
            val l = guideOf(c)
            listFor = c; listShown = l; stale = false
            all = l.orEmpty()
            val today = Time.startOfDay(Time.now())
            dayList = all.map { Time.startOfDay(it.start) }.distinct().sorted().ifEmpty { listOf(today) }
            if (day !in dayList) day = if (today in dayList) today else dayList.first()
            days.set(dayList.map { Chips.Chip(Time.day(it)) }, dayList.indexOf(day))
            fill(scrollNow, follow)
        }

        fun fill(scrollNow: Boolean, follow: Boolean = true) {
            items = all.filter { Time.startOfDay(it.start) == day }
            progs.count = items.size
            val now = Time.now()
            val cur = items.indexOfFirst { it.isNow(now) }
            progs.checked = cur
            if (scrollNow || follow && cur >= 0 && view.isShown) progs.setFocus(if (cur >= 0) cur else 0, center = true)
            progs.invalidate()
        }
    }

    companion object {
        const val LIST = 0
        const val GUIDE = 1
    }
}
