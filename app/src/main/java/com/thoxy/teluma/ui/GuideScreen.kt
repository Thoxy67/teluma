package com.thoxy.teluma.ui

import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.text.Html
import android.text.Layout
import android.text.StaticLayout
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Epg
import com.thoxy.teluma.data.Group
import com.thoxy.teluma.data.Program
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.data.Vod
import com.thoxy.teluma.player.Playing
import com.thoxy.teluma.util.DrawnView
import com.thoxy.teluma.util.Rtl
import com.thoxy.teluma.util.T
import com.thoxy.teluma.util.Time
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.dpf
import com.thoxy.teluma.util.drawIcon
import com.thoxy.teluma.util.drawUpright
import com.thoxy.teluma.util.fill
import com.thoxy.teluma.util.place
import com.thoxy.teluma.util.round
import com.thoxy.teluma.util.textAt
import com.thoxy.teluma.util.textRight
import com.thoxy.teluma.util.tp

/**
 * TV / tablet home, laid out like the reference guide (measured at 1920x1080, 1 dp = 2 px):
 * live preview 320x180 dp at (16, 12), programme details from x = 358 dp, grid from y = 204 dp.
 * Back / Left open the groups column, then the main menu; Back on the main menu leaves the app.
 * The groups column and the main menu are laid over the guide (this app's own choice), with the reference sizes.
 */
class GuideScreen(act: MainActivity, private val onVideo: Boolean = false) : Screen(act) {
    /** [onVideo]: the guide of the player's Guide key, laid over the playing video: no header, the focused row opens on the details */
    override val video = if (onVideo) VIDEO_FULL else VIDEO_PREVIEW
    internal val grid = EpgGrid(act)
    private val header = Header()
    private val rail = ListPane(act)
    private val groups = ListPane(act)
    private val popup = GuidePopup(act)
    /** OK on a coming programme: the small menu under its cell */
    private val cellMenu = GuidePopup(act, compact = true)
    /** copy mode, Left: the selection options (a card at 440, 352.5 dp on the reference) */
    private val selMenu = GuidePopup(act, selection = true)
    /** Assign EPG: the panel on the right, the guide stays lit (the reference) */
    internal val epgPanel = AssignEpgPanel(act)
    private val descCard = GuideDescCard(act, tight = true)
    private val manage = GuideManage(act, this)
    /** the custom recording dialog, opened from elsewhere (search results) */
    fun customRecording(c: Channel, p: Program?) = manage.customRecording(c, p)
    internal var group: Group? = null; private set
    /** the groups of the column: the two categories, the playlist's groups and the user's own */
    internal var shown: List<Group> = emptyList(); private set
    private var focusCh: Channel? = null
    private var focusProg: Program? = null
    /** the sport it surely shows (SportDetect), null for the others */
    private var focusSport: String? = null
    private var desc: String? = null

    private class Section(val label: Int, val icon: Int)
    /** null = the space above the entries, down to the logo and the first of them (see [MenuCard]) */
    private val allSections = listOf(null, Section(R.string.g_search, R.drawable.ic_search), Section(R.string.tv, R.drawable.ic_tv),
        Section(R.string.sport, R.drawable.ic_sport_outline), Section(R.string.movies, R.drawable.ic_movie_outline),
        Section(R.string.series, R.drawable.ic_series_outline), Section(R.string.recordings, R.drawable.ic_dvr_outline), Section(R.string.mylist, R.drawable.ic_bookmark),
        Section(R.string.settings, R.drawable.ic_settings))
    /** Settings > Sport may leave Sport out of the menu */
    private val sections get() = if (com.thoxy.teluma.feature.SportPrefs.hidden) allSections.filter { it?.label != R.string.sport } else allSections
    private val tvIndex = 2
    /** the logo of the main menu lights up each time the menu comes on screen and each time it opens (its name shows) */
    private val logoMotion = LogoAnim { rail.invalidate() }

    /** 0 closed, 1 groups shown, 2 groups + expanded menu */
    private var state = 0
    private val railSmall = dp(56)
    private val railBig = dp(MenuCard.W + 2 * MenuCard.M)
    private val groupsW = dp(252)
    /** the bar that marks the section and the group on screen */
    private val markP = fill(T.ACCENT)
    private val hint = TextView(act).apply {
        setTextColor(0xFF000000.toInt())
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dpf(14f) * com.thoxy.teluma.util.textScale)
        background = GradientDrawable().apply { setColor(0xCCDEE0E2.toInt()); cornerRadius = dpf(6f) }
        setPadding(dp(16), dp(14), dp(16), dp(14))
        visibility = View.GONE
    }

    /** darkens the guide and the groups under the open main menu; what shows of the preview stays bright (the reference) */
    @SuppressLint("ViewConstructor")
    private val shade = object : View(act) {
        private val hole = Rect()
        override fun onDraw(c: Canvas) {
            previewRect(hole)
            if (act.playing != null) c.clipOutRect(hole)
            c.drawColor(0x99000000.toInt())
        }
    }.apply { visibility = View.GONE; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }

    @SuppressLint("ViewConstructor")
    private val layout = object : ViewGroup(act) {
        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val w = r - l; val h = b - t
            val hh = headerHeight(h)
            // everything placed from the start of the screen: its left, or its right (Arabic, Hebrew: util/Rtl.kt)
            val gl = shift
            header.place(w, gl, 0, gl + w, hh)
            // the open main menu is a card over the groups, which stay where they are
            val rw = if (onVideo) 0 else railSmall
            grid.place(w, gl, hh, gl + grid.measuredWidth, h)
            // where the grid is: it moves it over the focused name itself
            grid.nameTicker.place(w, gl, grid.top, gl + grid.nameTicker.measuredWidth, grid.top + grid.nameTicker.measuredHeight)
            rail.place(w, 0, 0, if (state == 0) 0 else if (state == 2) railBig else rw, h)
            shade.place(w, 0, 0, w, h)
            if (state == 0) groups.place(w, -groupsW, 0, 0, h) else groups.place(w, rw, 0, rw + groupsW, h)
            popup.view.place(w, w - dp(16) - dp(GuidePopup.W), dp(16), w - dp(16), h - dp(16))
            val cm = cellMenu.view
            if (cellMenu.isOpen) {
                val (cx, cy) = grid.focusedCell()
                val x = (gl + cx + dp(4)).toInt().coerceAtMost(w - cm.measuredWidth - dp(8))
                val y = (grid.top + cy + dpf(4.5f)).toInt().let { if (it + cm.measuredHeight > h - dp(8)) (grid.top + cy - dp(39) - dpf(4.5f)).toInt() - cm.measuredHeight else it }
                cm.place(w, x, y, x + cm.measuredWidth, y + cm.measuredHeight)
            }
            selMenu.view.place(w, dp(440), dpf(352.5f).toInt(), dp(440) + dp(GuidePopup.W_SELECTION), dpf(352.5f).toInt() + selMenu.contentHeight)
            epgPanel.place(w, w - dp(376), dp(16), w - dp(16), h - dp(16))
            descCard.place(w, w - dp(24) - descCard.measuredWidth, dp(24), w - dp(24), dp(24) + descCard.measuredHeight)
            hint.place(w, w - dp(16) - hint.measuredWidth, h - dp(16) - hint.measuredHeight, w - dp(16), h - dp(16))
            if (changed) rail.relayoutRows()
            act.placeVideo()
        }
        override fun onMeasure(ws: Int, hs: Int) {
            val w = MeasureSpec.getSize(ws); val h = MeasureSpec.getSize(hs)
            setMeasuredDimension(w, h)
            val hh = headerHeight(h)
            fun ex(v: Int) = MeasureSpec.makeMeasureSpec(v, MeasureSpec.EXACTLY)
            fun most(v: Int) = MeasureSpec.makeMeasureSpec(v, MeasureSpec.AT_MOST)
            header.measure(ex(w), ex(hh))
            grid.measure(ex(if (onVideo && state != 0) w - groupsW else w), ex(h - hh))
            grid.nameTicker.measure(ex(if (onVideo && state != 0) w - groupsW else w), most(h))
            shade.measure(ex(w), ex(h))
            rail.measure(ex(if (state == 2) railBig else railSmall), ex(h))
            groups.measure(ex(groupsW), ex(h))
            popup.view.measure(ex(dp(GuidePopup.W)), ex((h - dp(32)).coerceAtLeast(0)))
            selMenu.view.measure(ex(dp(GuidePopup.W_SELECTION)), ex(selMenu.contentHeight.coerceAtMost(h)))
            cellMenu.view.measure(ex(dp(GuidePopup.W_COMPACT)), ex(cellMenu.contentHeight.coerceAtMost(h)))
            epgPanel.measure(ex(dp(360)), ex((h - dp(32)).coerceAtLeast(0)))
            descCard.measure(most(w), most(h))
            hint.measure(most(w - dp(32)), most(h))
        }
        /** Every move between the panes of this screen is decided here, never by a focus search. */
        override fun focusSearch(focused: View?, direction: Int): View? = focused
    }
    override val view: View get() = layout

    private fun headerHeight(h: Int) = if (onVideo) 0 else dp(204).coerceAtMost(h / 2)

    override fun previewRect(out: Rect) { hole(out); out.offset(shift, 0); Rtl.rect(out, layout.width) }

    /**
     * The groups push the guide aside (the reference 6.0): on the guide screen it keeps its width and goes past the edge,
     * over the video the grid gets narrower.
     */
    private val shift get() = if (state == 0) 0 else if (onVideo) groupsW else railSmall + groupsW

    /** the preview in [header] */
    private fun hole(out: Rect) {
        if (layout.width == 0) return
        out.set(dp(16), dp(12), dp(16) + dp(320), dp(12) + dp(180))
    }

    private val repoListener: () -> Unit = { if (!manage.active) bindGroups(keepGroup = true) }
    private val marksListener: () -> Unit = { grid.invalidate(); header.invalidate() }

    init {
        layout.addView(header)
        layout.addView(grid)
        // the focused channel's scrolling name, right over the grid and under everything else
        layout.addView(grid.nameTicker)
        layout.addView(groups)
        layout.addView(shade)
        layout.addView(rail)
        layout.addView(hint)
        layout.addView(descCard)
        layout.addView(popup.view)
        layout.addView(cellMenu.view)
        layout.addView(selMenu.view)
        layout.addView(epgPanel)
        cellMenu.onClose = { closeCellMenu() }
        selMenu.onClose = { if (selMenu.isOpen) { selMenu.close(); grid.requestFocus() } }
        if (onVideo) { header.visibility = View.GONE; grid.overlay = true }
        grid.onFocus = { c, p ->
            focusCh = c; focusProg = p; desc = null; focusSport = null
            if (c != null && p != null) Epg.sport(c, p) { s -> if (focusProg === p && s != null) { focusSport = s; header.invalidate() } }
            header.invalidate()
            grid.detailDesc = null
            if (c != null && p != null) Epg.description(c, p) { d -> if (focusProg === p) { desc = d; grid.detailDesc = d; header.invalidate() } }
        }
        // OK / long OK / Left at the edge of the airing programme follow Settings > Remote control > TV guide
        grid.onClick = { _, _ -> perform(Keymap.guide[Keymap.Key.OK]) }
        grid.onLongClick = { _, _ -> perform(Keymap.guide[Keymap.Key.LONG_OK]) }
        grid.onLeftEdge = { perform(Keymap.guide[Keymap.Key.LEFT]); true }
        popup.onClose = { closeMenu() }
        setupMenus()
        groups.isFocusable = false; rail.isFocusable = false
        Repo.listeners += repoListener
        GuideMarks.listen(marksListener)
        bindGroups(keepGroup = false)
    }

    override fun onDestroy() { Repo.listeners -= repoListener; GuideMarks.unlisten(marksListener) }

    private fun bindGroups(keepGroup: Boolean) {
        shown = Repo.shownGroups()
        val key = if (keepGroup) group?.key else App.prefs.lastGroup
        // at start the playlist of the last group too: a group saved before a second playlist came is the main playlist's (the reference)
        val keyPl = if (keepGroup) group?.pl else App.prefs.lastGroupPl.takeIf { it != 0L } ?: Repo.playlist?.id?.takeIf { Repo.multi }
        group = shown.firstOrNull { !it.isHeader && (it.key == key && (keyPl == null || it.pl == keyPl) || !keepGroup && it.name == key) }?.takeIf { it.channels.isNotEmpty() || it.created || keepGroup }
            ?: shown.firstOrNull { it.special == Group.ALL } ?: shown.firstOrNull { !it.isHeader }
        // at start an empty group (Favourites without any) is not reopened: "All channels" is (the reference)
        // the lists were rebuilt: the focus stays on the same channel
        // at start without "Turn on last channel" the focus rests on the last channel watched (reference)
        val focus = (if (keepGroup) grid.focusedChannel() else null) ?: act.playing?.channel
            ?: (if (!keepGroup) Repo.lastChannel else null)
        showGroup(group, focus)
        groups.count = shown.size
        groups.checked = shown.indexOf(group)
        if (state >= 1 && groups.focus != groups.checked && groups.checked >= 0) groups.setFocus(groups.checked)
    }

    private fun showGroup(g: Group?, focus: Channel? = null) {
        group = g
        val list = g?.channels ?: emptyList()
        grid.channels = list
        grid.detailGroup = g?.name ?: ""
        if (focus != null) list.firstOrNull { it.same(focus) }?.let { grid.focusChannel(it) }
        header.invalidate()
    }

    /** Shows [g] (group options, "reorder channels") and puts the keys back on the grid. */
    internal fun selectGroup(g: Group) {
        showGroup(g, grid.focusedChannel())
        App.prefs.lastGroup = g.key; App.prefs.lastGroupPl = g.pl
        groups.checked = shown.indexOf(g)
        if (state != 0) setState(0)
    }

    /** The lists were changed by the options or a manager mode: rebuild, keeping group and focus. */
    internal fun rebind() = bindGroups(keepGroup = true)

    override fun onShow() {
        if (state != 0 && !onVideo) logoMotion.play()
        // when the guide opens or comes back from another screen; a panel closed over it does not start again what was stopped,
        // nor anything beside the stream another player app was just given
        if (!onVideo && (wasHidden || !opened) && !act.outside && act.playing == null && App.prefs.autoplay && !act.startsFilm) (if (opened) Repo.lastChannel else StartMode.channel)?.let { c ->
            act.playChannel(c, group?.takeIf { c in it.channels } ?: Repo.allGroup)
        }
        opened = true
        grid.playing = act.playing?.channel
        // back from the player: the focus is on the channel that plays
        if (wasHidden && state == 0 && !manage.active) act.playing?.channel?.let { c -> grid.channels.firstOrNull { it.same(c) }?.let { grid.focusChannel(it) } }
        wasHidden = false
        if (fromPlayer) {
            fromPlayer = false
            if (act.playing != null && !App.prefs.b("long_back_hint_shown", false)) { App.prefs.setB("long_back_hint_shown", true); act.toast(act.getString(R.string.g_long_back_hint)) }
        }
        when {
            epgPanel.isOpen -> epgPanel.requestFocus()
            popup.isOpen -> popup.focus()
            cellMenu.isOpen -> cellMenu.focus()
            descCard.isOpen -> descCard.requestFocus()
            state == 0 -> grid.requestFocus()
            state == 1 -> groups.requestFocus()
            else -> rail.requestFocus()
        }
        act.placeVideo()
        // shown once, the first time the guide opens
        if (!onVideo && !App.prefs.b("guide_hint_shown", false)) { firstHint = true; showHint(act.getString(R.string.g_first_hint)) }
    }

    private var wasHidden = false
    /** shown once already */
    private var opened = false
    override fun onHide() { wasHidden = true; hideHint(); logoMotion.stop() }

    override fun onPlayback() { grid.playing = act.playing?.channel; header.invalidate() }

    /** Grey card at the bottom right: the first-run tips leave after a few seconds, the keys of a manager mode stay with the mode. */
    internal fun showHint(html: String, stay: Boolean = false) {
        hint.text = Html.fromHtml(html, Html.FROM_HTML_MODE_LEGACY)
        hint.visibility = View.VISIBLE
        layout.requestLayout()
        App.main.removeCallbacks(hideHintLater)
        if (!stay) App.main.postDelayed(hideHintLater, 6000)
    }
    internal fun hideHint() { App.main.removeCallbacks(hideHintLater); hint.visibility = View.GONE; firstHint = false }
    /** the first-run tips count as shown once they stayed their full time (not when the player opened over them) */
    private var firstHint = false
    private val hideHintLater = Runnable { hint.visibility = View.GONE; if (firstHint) { firstHint = false; App.prefs.setB("guide_hint_shown", true) } }

    /** The full-screen player: opened over the guide screen; the guide laid over the video just closes. */
    private fun toPlayer(fromPreview: Boolean = false) { if (onVideo) act.pop() else { fromPlayer = true; act.push(PlayerScreen(act, fromPreview)) } }
    /** back from the full-screen player: the reference says once how to return to it */
    private var fromPlayer = false

    /**
     * First OK plays in the preview, OK on what is already playing goes full screen (over the video there is no preview: the guide closes).
     * A programme that aired plays from the archive, or says there is none; a coming one opens its small menu.
     */
    private fun open(c: Channel, p: Program?) {
        val now = Time.now()
        val cur = act.playing
        when {
            p != null && p.stop <= now -> {
                if (cur?.kind == Playing.CATCHUP && c.same(cur.channel) && cur.program?.start == p.start) { toPlayer(); return }
                if (!c.hasCatchup || !act.playCatchup(c, p, group)) act.toast(act.getString(R.string.g_no_catchup))
                else if (onVideo || !App.prefs.b("preview", true)) toPlayer()
            }
            p != null && p.start > now -> openCellMenu(c, p)
            // same channel (by key and playlist: the lists may have been reloaded since) -> full screen
            cur != null && c.same(cur.channel) && cur.kind == Playing.LIVE -> toPlayer(fromPreview = true)
            // Appearance > TV guide > preview off: OK goes straight to full screen
            // over the video: Appearance > TV guide > stay on the guide when changing channels
            onVideo && App.prefs.b("stay_guide", false) -> act.playChannel(c, group)
            onVideo || !App.prefs.b("preview", true) -> { act.playChannel(c, group); toPlayer() }
            else -> act.playChannel(c, group)
        }
    }

    /** What the programme section of the menus offers for [p] (see [programEntries]). */
    private fun entriesFor(c: Channel, p: Program, short: Boolean) = programEntries(act, c, p, group, short,
        describe = { toggleDesc() }, played = { toPlayer() }, customRec = { perform(Keymap.Act.CUSTOM_REC) })

    private fun openCellMenu(c: Channel, p: Program) {
        hideHint()
        cellMenu.open(entriesFor(c, p, short = true))
        layout.requestLayout()
    }

    private fun closeCellMenu() {
        if (!cellMenu.isOpen) return
        cellMenu.close()
        grid.requestFocus()
    }

    // ---- programme description (Info / Play)

    private fun toggleDesc() {
        if (descCard.isOpen) { closeDesc(); return }
        val c = grid.focusedChannel() ?: return
        val p = grid.focusedProgram()
        val now = Time.now()
        val slot = grid.focusedHour()
        val start = p?.start ?: slot.first
        val stop = p?.stop ?: (slot.last + 1)
        val airing = start <= now && now < stop
        fun show(d: String?) {
            if (grid.focusedChannel() !== c || popup.isOpen) return
            descCard.show(p?.title ?: act.getString(R.string.g_no_info), Time.hm(start) + " — " + Time.hm(stop),
                if (airing) ((now - start).toFloat() / (stop - start).coerceAtLeast(1)).coerceIn(0f, 1f) else -1f,
                if (airing) act.getString(R.string.minutes, Time.minutes(stop - now)) else "", d)
            hideHint()
            dimGuide(true)
            layout.requestLayout()
        }
        if (p != null) Epg.description(c, p) { show(it) } else show(null)
    }

    private fun closeDesc() {
        descCard.hide()
        dimGuide(false)
        grid.requestFocus()
    }

    /** A card is open over the guide: all of it is dimmed (the popup menu leaves the focused row lit, in a frame). */
    private fun dimGuide(on: Boolean, row: Boolean = false) {
        header.dimmed = on
        grid.spotlightRow = row
        grid.spotlight = on
        grid.outline = if (on && row) EpgGrid.OUTLINE_MENU else manage.outline
    }

    // ---- the menu (long OK / Menu): 18 entries in 4 sections, as in the reference

    private fun openMenu() {
        val c = grid.focusedChannel()
        val p = grid.focusedProgram()
        val g = group
        fun s(id: Int) = act.getString(id)
        fun e(id: Int, a: () -> Unit) = GuidePopup.Entry(s(id), action = a)
        val items = ArrayList<GuidePopup.Entry>()
        items += GuidePopup.Entry(s(R.string.g_search), R.drawable.ic_search) { act.push(SearchScreen(act)) }
        items += GuidePopup.Entry(s(R.string.recordings), R.drawable.ic_dvr_outline) { act.push(RecordingsScreen(act)) }
        items += GuidePopup.Entry(s(R.string.mylist), R.drawable.ic_bookmark) { act.push(MyListScreen(act)) }
        items += GuidePopup.Entry(s(R.string.settings), R.drawable.ic_settings) { SettingsMenu(act).open() }
        if (c != null) {
            items += GuidePopup.Entry(p?.title ?: s(R.string.g_no_info), header = true)
            if (p != null) items += entriesFor(c, p, short = false)
            else {
                // no guide for this channel: what can be done with the channel itself
                items += e(R.string.g_watch_start) { perform(Keymap.Act.WATCH_START) }
                items += e(R.string.g_external) { perform(Keymap.Act.EXTERNAL) }
                items += e(R.string.g_record) { act.recordNow(c, null) }
                items += e(R.string.g_custom_rec) { perform(Keymap.Act.CUSTOM_REC) }
            }
            items += GuidePopup.Entry(c.name, header = true)
            if (c.hasCatchup) items += e(R.string.gb_title) { act.goBackPanel(c, g) }
            items += e(if (c.fav) R.string.g_fav_remove else R.string.g_fav_add) { perform(Keymap.Act.FAV) }
            items += e(if (Repo.hasLock(c)) R.string.g_unlock_ch else R.string.g_lock_ch) { manage.toggleLock(c) }
            items += e(R.string.g_hide_ch) { manage.hide(c) }
            items += e(R.string.g_assign_epg) { manage.assignEpg(c) }
            items += e(R.string.g_add_multiview) { act.addToMultiview(c) }
            items += e(R.string.g_ch_options) { perform(Keymap.Act.CH_OPTIONS) }
        }
        if (g != null) {
            items += GuidePopup.Entry(g.name, header = true)
            items += e(R.string.g_fav_manage) { perform(Keymap.Act.FAV_MANAGE) }
            items += e(R.string.g_lock_manage) { perform(Keymap.Act.LOCK_MANAGE) }
            items += e(R.string.g_vis_manage) { perform(Keymap.Act.VIS_MANAGE) }
            items += e(R.string.g_reorder) { perform(Keymap.Act.REORDER) }
            items += e(R.string.g_copy) { perform(Keymap.Act.COPY) }
            items += e(R.string.g_create_group) { manage.createGroup() }
            items += e(R.string.g_group_options) { perform(Keymap.Act.GROUP_OPTIONS) }
        }
        hideHint()
        dimGuide(true, row = true)
        popup.open(items)
    }

    private fun closeMenu() {
        if (!popup.isOpen) return
        popup.close()
        dimGuide(false)
        grid.requestFocus()
    }

    // ---- keys

    private var digits = ""
    private val digitsDone = Runnable { digits = "" }

    /** A digit moves the focus to that channel number at once; the next digits within two seconds extend the number. */
    private fun digit(d: Int) {
        digits = (digits + d).takeLast(4)
        App.main.removeCallbacks(digitsDone); App.main.postDelayed(digitsDone, 2000)
        val n = digits.toIntOrNull() ?: return
        // the numbers are the places in the list on screen
        grid.channels.getOrNull(n - 1)?.let { grid.focusChannel(it, live = true) }
    }

    private val overlayOpen get() = popup.isOpen || cellMenu.isOpen || descCard.isOpen || selMenu.isOpen || epgPanel.isOpen

    override fun onKey(e: KeyEvent): Boolean {
        val k = e.keyCode
        if (descCard.isOpen) {
            // Info / Play again leave the card open (the reference); Back closes it
            val key = Keymap.guide.keyOf(k)
            if (key != null && Keymap.guide[key] == Keymap.Act.DESC) return true
            return false
        }
        if (popup.isOpen || cellMenu.isOpen || selMenu.isOpen || epgPanel.isOpen || state != 0) return false
        if (manage.active) return manage.key(e)
        Keymap.guide.extra(k)?.let { if (e.repeatCount == 0) perform(it); return true }
        if (k in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9) { if (e.repeatCount == 0) digit(k - KeyEvent.KEYCODE_0); return true }
        when (k) {
            KeyEvent.KEYCODE_BOOKMARK -> { perform(Keymap.Act.FAV); return true }
            KeyEvent.KEYCODE_TV -> { grid.resetTime(); return true }
            KeyEvent.KEYCODE_SEARCH -> { act.push(SearchScreen(act)); return true }
        }
        val key = Keymap.guide.keyOf(k) ?: return false
        return when (key) {
            // the grid moves on its own; OK and Left at the edge come back through its callbacks
            Keymap.Key.OK, Keymap.Key.LEFT -> false
            Keymap.Key.RIGHT -> if (Keymap.guide[key] == Keymap.Act.NEXT_PROGS) false else keys.down(key, e)
            else -> keys.down(key, e)
        }
    }

    override fun onKeyUp(e: KeyEvent): Boolean {
        if (state != 0 || overlayOpen || manage.active) return false
        val key = Keymap.guide.keyOf(e.keyCode) ?: return false
        return keys.up(key, e)
    }

    override fun onBackKey(e: KeyEvent): Boolean {
        // the cards, the modes, the groups column and the main menu have their own Back (see onBack)
        if (state != 0 || overlayOpen || manage.active) { if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) keys.cancel(); return false }
        return if (e.action == KeyEvent.ACTION_DOWN) keys.down(Keymap.Key.BACK, e) else keys.up(Keymap.Key.BACK, e)
    }

    private val keys = Keymap.Presser(Keymap.guide) { a, _ -> perform(a) }

    /** Actions of Settings > Remote control > TV guide, on the focused channel / programme. */
    private fun perform(a: Keymap.Act) {
        val c = grid.focusedChannel()
        val p = grid.focusedProgram()
        when (a) {
            Keymap.Act.IGNORE -> {}
            Keymap.Act.WATCH -> c?.let { open(it, p) }
            Keymap.Act.WATCH_START -> if (c != null) {
                val prog = p?.takeIf { it.start <= Time.now() }
                if (prog != null && c.hasCatchup && act.playCatchup(c, prog, group)) toPlayer() else open(c, p)
            }
            Keymap.Act.EXTERNAL -> c?.let { act.openExternalGated(Repo.liveUrl(it), it.name, Repo.playlistOf(it), channel = it) }
            Keymap.Act.MENU -> openMenu()
            Keymap.Act.CH_OPTIONS -> c?.let { act.withPin(App.prefs.parental && App.prefs.pinChannelOpts) { manage.channelOptions(it) } }
            Keymap.Act.GROUP_OPTIONS -> group?.let { g -> act.withPin(App.prefs.parental && App.prefs.pinGroupOpts) { manage.groupOptions(g) } }
            Keymap.Act.GROUPS -> setState(1)
            Keymap.Act.DESC -> toggleDesc()
            Keymap.Act.PREV_PROGS -> grid.moveTime(false, allowPast = true)
            Keymap.Act.NEXT_PROGS -> grid.moveTime(true)
            Keymap.Act.PAGE_UP -> grid.page(-1)
            Keymap.Act.PAGE_DOWN -> grid.page(1)
            Keymap.Act.SEARCH -> act.push(SearchScreen(act))
            Keymap.Act.SETTINGS -> SettingsMenu(act).open()
            Keymap.Act.MOVIES -> act.push(VodScreen(act, Vod.MOVIE))
            Keymap.Act.SERIES -> act.push(VodScreen(act, Vod.SERIES))
            Keymap.Act.RECORDINGS -> act.push(RecordingsScreen(act))
            Keymap.Act.MYLIST -> act.push(MyListScreen(act))
            Keymap.Act.FAV -> c?.let { Repo.toggleFav(it); act.toast(act.getString(if (it.fav) R.string.g_fav_added else R.string.g_fav_removed)) }
            Keymap.Act.CUSTOM_REC -> c?.let { manage.customRecording(it, p) }
            Keymap.Act.FAV_MANAGE -> manage.enter(GuideManage.FAV)
            Keymap.Act.LOCK_MANAGE -> manage.enter(GuideManage.LOCK)
            Keymap.Act.VIS_MANAGE -> manage.enter(GuideManage.VIS)
            Keymap.Act.REORDER -> manage.enter(GuideManage.REORDER)
            Keymap.Act.COPY -> manage.enter(GuideManage.COPY)
            // the reference leaves the app when nothing plays
            Keymap.Act.TO_PLAYER -> if (act.playing != null) toPlayer() else act.finish()
            Keymap.Act.TO_NOW -> grid.resetTime()
            Keymap.Act.NEXT_DAY -> grid.moveDay(1)
            Keymap.Act.PREV_DAY -> grid.moveDay(-1)
            Keymap.Act.NEXT_GROUP, Keymap.Act.PREV_GROUP -> {
                val l = shown.filter { !it.isHeader && it.channels.isNotEmpty() }
                if (l.size > 1) { val g = l[Math.floorMod(l.indexOf(group).coerceAtLeast(0) + (if (a == Keymap.Act.NEXT_GROUP) 1 else -1), l.size)]; selectGroup(g); act.toast(Repo.groupLabel(g)) }
            }
            Keymap.Act.HISTORY -> act.push(HistoryScreen(act))
            Keymap.Act.INCOGNITO -> act.incognitoPanel()
            Keymap.Act.BACK -> act.goBack()
            Keymap.Act.EXIT -> act.finish()
            else -> {}
        }
    }

    internal fun closeEpgPanel() { epgPanel.close(); grid.requestFocus() }

    /** Copy mode, Left: the card of the selection options. */
    internal fun openSelectionMenu(items: List<GuidePopup.Entry>) { selMenu.open(items); layout.requestLayout() }

    /** Settings > EPG > Channels without guide: the grid alone (menu and groups closed) with Assign EPG for [c]. */
    fun assignEpg(c: Channel) { if (state != 0) setState(0); manage.assignEpg(c) }

    /** Player > "show TV guide groups": the guide with its groups column open. */
    fun showGroups() = setState(1)

    /** Player > Channel options: the panel of the guide, for the channel that plays. */
    fun channelOptions(c: Channel) = act.withPin(App.prefs.parental && App.prefs.pinChannelOpts) { manage.channelOptions(c) }

    /** Back: card / mode closed, else back to the programme on air, else guide -> groups column -> main menu -> out of the app. */
    override fun onBack(): Boolean {
        if (descCard.isOpen) { closeDesc(); return true }
        if (popup.isOpen) { closeMenu(); return true }
        if (cellMenu.isOpen) { closeCellMenu(); return true }
        if (selMenu.isOpen) { selMenu.close(); grid.requestFocus(); return true }
        if (epgPanel.isOpen) { if (!epgPanel.back()) closeEpgPanel(); return true }
        if (manage.active) { manage.exit(); return true }
        // the first Back away from the programme on air brings the focus back to it, the grid to now (over the video too);
        // on it, Back does its usual move
        if (state == 0 && App.prefs.b("back_to_now", true) && grid.resetTime()) return true
        // over the video one Back closes the guide, groups column included
        if (onVideo) return false
        if (state == 2) return false
        if (state == 1) { setState(2); return true }
        setState(1)
        return true
    }

    // ---- groups + menu rail

    private fun setState(s: Int) {
        val was = state
        state = s
        if (!onVideo && ((was == 0 && s != 0) || (was != 2 && s == 2))) logoMotion.play()
        // closed panes are laid out off screen: they must not be reachable by a focus search
        groups.isFocusable = s >= 1; rail.isFocusable = s >= 2
        // the reference marks the current section (TV) with a faint pill on the open menu while the focus is elsewhere
        rail.checked = if (s == 2) tvIndex else -1
        if (s >= 1) {
            hideHint()
            groups.count = shown.size
            groups.checked = shown.indexOf(group)
            if (s == 1) { groups.setFocus(groups.checked.coerceAtLeast(0)); groups.requestFocus() }
        }
        // Settings > Sport may have taken Sport out of the menu, or put it back
        if (s >= 1 && rail.count != sections.size) { rail.count = sections.size; rail.relayoutRows() }
        if (s == 2) { if (was != 2) rail.setFocus(tvIndex); rail.requestFocus() }
        if (s == 0) grid.requestFocus()
        grid.focusShown = s == 0
        rail.padH = if (s == 2) dp(MenuCard.M + MenuCard.PAD) else dp(16)
        shade.visibility = if (s == 2) View.VISIBLE else View.GONE
        rail.invalidate()
        header.invalidate(); grid.invalidate()
        layout.requestLayout()
    }

    private fun setupMenus() {
        val icons = allSections.filterNotNull().associate { it.label to act.getDrawable(it.icon) }
        val tS = tp(16f, 0xFFFFFFFF.toInt()); val tSF = tp(16f, T.onPill(0xFF000000.toInt()))
        val logo = LogoTile(act)
        rail.background = MenuCard.Back(EpgGrid.BG) { if (state == 2) sections.size - 1 else 0 }
        rail.rowH = dp(MenuCard.ROW); rail.gap = dp(MenuCard.GAP)
        rail.padV = 0
        rail.padH = dp(16)
        rail.radius = dpf(T.R_ROW)
        rail.focusPillColor = T.pill(0xFFE0E2E4.toInt())
        rail.checkedPillColor = 0x16FFFFFF
        // the entries under the logo, the whole in the middle of the screen; the closed menu has its icons at the same heights
        rail.heightOf = { i -> if (i == 0) MenuCard.top(rail.height, sections.size - 1) + dp(MenuCard.HEAD - MenuCard.GAP) else dp(MenuCard.ROW) }
        rail.focusable = { i -> sections[i] != null }
        rail.count = sections.size
        rail.pageKeys = false
        rail.showFocusAlways = false
        rail.binder = { c: Canvas, i: Int, r: RectF, f: Boolean ->
            val sec = sections[i]
            if (sec != null) {
                val expanded = state == 2
                // collapsed: the icons alone, the current section (TV) in white
                val ix = if (expanded) dpf(MenuCard.ICON) else dpf(18f)
                // where we are: the section on screen (TV) has a bar of the theme colour at its left and its icon in that colour
                val here = i == tvIndex && !f
                if (here && !expanded) { markP.color = T.ACCENT; c.round(dpf(4f), r.centerY() - dpf(9f), dpf(7f), r.centerY() + dpf(9f), dpf(1.5f), markP) }
                c.drawIcon(icons[sec.label], ix, r.centerY() - dpf(10f), dpf(20f), if (f) T.onPill(0xFF000000.toInt()) else if (here) T.ACCENT_LIGHT else if (expanded) 0xFFFFFFFF.toInt() else 0xFF76787A.toInt())
                if (expanded) c.textAt(act.getString(sec.label), dpf(MenuCard.LABEL), r.centerY(), if (f) tSF else tS, r.right - dpf(MenuCard.LABEL + 8f))
            }
        }
        // Left does nothing on the main menu
        rail.onLeft = { true }
        rail.onRight = { setState(1); true }
        rail.onClick = { i ->
            // the menu stays open underneath: coming back from a section lands on its entry
            when (sections[i]?.label) {
                R.string.g_search -> act.push(SearchScreen(act))
                R.string.tv -> setState(1)
                R.string.sport -> act.push(SportScreen(act))
                R.string.movies -> act.push(VodScreen(act, Vod.MOVIE))
                R.string.series -> act.push(VodScreen(act, Vod.SERIES))
                R.string.recordings -> act.push(RecordingsScreen(act))
                R.string.mylist -> act.push(MyListScreen(act))
                R.string.settings -> SettingsMenu(act).open()
            }
        }
        // the app's icon above the entries, on the axis of their icons, and its name with their labels once open (both this app's own)
        rail.overlay.add(object : android.graphics.drawable.Drawable() {
            override fun draw(c: Canvas) {
                val y = MenuCard.top(rail.height, sections.size - 1) + dpf(34f)
                if (this@GuideScreen.state == 2) logo.draw(c, dpf(MenuCard.ICON + 10f), y, dpf(32f), dpf(MenuCard.LABEL), rail.width - dpf(MenuCard.LABEL + 32f), logoMotion)
                else logo.draw(c, dpf(28f), y, dpf(32f), motion = logoMotion)
            }
            override fun setAlpha(a: Int) {}
            override fun setColorFilter(f: android.graphics.ColorFilter?) {}
            @Deprecated("Deprecated in Java") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
        }.apply { setBounds(0, 0, 10_000, 10_000) })

        val tG = tp(16f, 0xFFFFFFFF.toInt()); val tGF = tp(16f, T.onPill(0xFF000000.toInt()))
        val icLock = act.getDrawable(R.drawable.ic_lock)
        // rows 220x38.5 dp, 16 dp from the edges; the focused row never moves (251 dp from the top), the list turns under it and wraps
        groups.rowH = dpf(38.5f).toInt(); groups.gap = 0
        groups.setBackgroundColor(if (onVideo) T.ui(0xCC0E1012.toInt()) else EpgGrid.BG)
        groups.padV = 0
        groups.padH = dp(16)
        groups.radius = dpf(10f)
        groups.focusPillColor = T.pill(0xFFDEE0E2.toInt())
        groups.checkedPillColor = 0xFF272A2D.toInt()
        groups.anchor = dp(251)
        groups.wrap = true
        groups.pageKeys = false
        val rows = GroupRowPainter(act, 0xFFFFFFFF.toInt(), T.onPill(0xFF000000.toInt()), EpgGrid.GREY)
        groups.heightOf = { i -> shown.getOrNull(i)?.let { rows.height(it, dpf(38.5f).toInt()) } ?: dpf(38.5f).toInt() }
        groups.binder = { c: Canvas, i: Int, r: RectF, f: Boolean ->
            val g = shown[i]
            // the group shown in the guide: a bar of the theme colour inside the left of its row
            if (i == groups.checked && !f && !g.isHeader) { markP.color = T.ACCENT; c.round(r.left + dpf(3f), r.centerY() - dpf(8f), r.left + dpf(5.5f), r.centerY() + dpf(8f), dpf(1.25f), markP) }
            if (!rows.drawHeader(c, g, r, f)) {
                val locked = Repo.hasLock(g)
                if (locked) c.drawIcon(icLock, r.right - dpf(28f), r.centerY() - dpf(8f), dpf(16f), if (f) T.onPill(0xFF000000.toInt()) else EpgGrid.GREY)
                // a locked group keeps its size to itself: the lock takes the count's place
                val count = if (locked) 0f else rows.drawCount(c, g, r, f)
                val x = r.left + dpf(12f) + rows.indent(g)
                c.textAt(g.name, x, r.centerY(), if (f) tGF else tG, r.right - x - dpf(if (locked) 32f else 12f) - count)
            }
        }
        // the grid previews the group under the focus (a playlist heading changes nothing)
        groups.onFocusChange = { i -> shown.getOrNull(i)?.takeIf { !it.isHeader }?.let { g ->
            // from its first channel, or from the one that plays when it is in the group
            // the group already shown keeps its focused channel (the reference)
            if (state == 1 && !Repo.isLocked(g) && !(g.key == group?.key && g.pl == group?.pl)) { showGroup(g, act.playing?.channel?.takeIf { p -> g.channels.any { it.same(p) } } ?: g.channels.firstOrNull()); groups.checked = i }
        } }
        // over the video there is no main menu: Left goes back to the top of the groups
        groups.onLeft = { if (onVideo) groups.setFocus(0) else setState(2); true }
        // Menu on a group: its options
        groups.onMenu = { shown.getOrNull(groups.focus)?.takeIf { !it.isHeader }?.let { g -> act.withPin(App.prefs.parental && App.prefs.pinGroupOpts) { manage.groupOptions(g) } } }
        groups.onLongClick = { i -> shown.getOrNull(i)?.takeIf { !it.isHeader }?.let { g -> act.withPin(App.prefs.parental && App.prefs.pinGroupOpts) { manage.groupOptions(g) } } }
        fun choose(i: Int, first: Boolean) {
            val g = shown.getOrNull(i) ?: return
            // OK on a playlist heading folds or unfolds its groups
            if (g.isHeader) {
                if (!first) return
                Repo.toggleFold(g)
                shown = Repo.shownGroups()
                groups.count = shown.size; groups.checked = shown.indexOf(group)
                groups.setFocus(shown.indexOf(g).coerceAtLeast(0)); groups.relayoutRows()
                return
            }
            act.withPin(Repo.isLocked(g)) {
                showGroup(g, if (first) g.channels.firstOrNull() else grid.focusedChannel())
                App.prefs.lastGroup = g.key; App.prefs.lastGroupPl = g.pl
                groups.checked = i
                setState(0)
            }
        }
        groups.onRight = { choose(groups.focus, false); true }
        groups.onClick = { i -> choose(i, true) }
    }

    // ---- header: preview hole on the left, programme details on the right

    @SuppressLint("ViewConstructor")
    private inner class Header : DrawnView(act) {
        private val bg = fill(EpgGrid.BG)
        private val dim = fill(0x94000000.toInt())
        private val tGroup = tp(14f, 0xFFFFFFFF.toInt())
        private val tTitle = tp(22f, 0xFFFFFFFF.toInt()).apply { typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL) }
        private val tTime = tp(14f, EpgGrid.GREY)
        private val tDesc = tp(14f, EpgGrid.GREY)
        private val barBg = fill(0xFF3A3D41.toInt())
        private val ph = fill(0xFF000000.toInt())
        private val icStar = act.getDrawable(R.drawable.ic_star)
        private val icStarOff = act.getDrawable(R.drawable.ic_star_border)
        private val icMenu = act.getDrawable(R.drawable.ic_list)
        private val icCatchup = act.getDrawable(R.drawable.ic_history)
        private val prev = Rect()
        private val hole = Path()
        private var descLayout: StaticLayout? = null
        private var descText: String? = null
        private var descW = 0
        private var descLines = 0
        var dimmed = false
            set(v) { if (field != v) { field = v; invalidate() } }

        private val clock = object : Runnable { override fun run() {
            invalidate(); grid.invalidate(); postDelayed(this, 20_000)
            if (act.isTv) com.thoxy.teluma.feature.SportScores.refreshGuide { invalidate(); grid.invalidate() }
        } }
        override fun onAttachedToWindow() { super.onAttachedToWindow(); post(clock) }
        override fun onDetachedFromWindow() { super.onDetachedFromWindow(); removeCallbacks(clock) }

        override fun onDraw(c: Canvas) {
            this@GuideScreen.hole(prev)
            // everything but the preview, whose corners are rounded (8 dp)
            hole.rewind()
            hole.fillType = Path.FillType.EVEN_ODD
            hole.addRect(0f, 0f, width.toFloat(), height.toFloat(), Path.Direction.CW)
            hole.addRoundRect(prev.left.toFloat(), prev.top.toFloat(), prev.right.toFloat(), prev.bottom.toFloat(), dpf(8f), dpf(8f), Path.Direction.CW)
            c.drawPath(hole, bg)
            if (act.playing == null) c.round(prev.left.toFloat(), prev.top.toFloat(), prev.right.toFloat(), prev.bottom.toFloat(), dpf(8f), ph)
            else if (act.error != null) c.textAt(act.errorWords, prev.left + dpf(12f), prev.bottom - dpf(16f), tGroup, prev.width() - dpf(24f))
            if (!act.isTv) c.drawIcon(icMenu, dpf(4f), dpf(4f), dpf(28f), EpgGrid.GREY)
            details(c)
            // the reference leaves the preview picture undimmed under its cards
            if (dimmed) c.drawPath(hole, dim)
            nodes.drawn()
        }

        private val words by lazy { com.thoxy.teluma.util.SpokenCanvas() }

        /** For a screen reader: the button of the groups (touch), the preview (OK opens the player), then the programme's details as one text. */
        private val nodes = DrawnNodes(this, object : DrawnItems {
            private val GROUPS = 0; private val PREVIEW = 1; private val DETAILS = 2
            private val tmp = android.graphics.RectF()
            override fun ids() = (if (act.isTv) listOf(PREVIEW, DETAILS) else listOf(GROUPS, PREVIEW, DETAILS)).filter { box(it, tmp) }
            override fun box(id: Int, out: android.graphics.RectF): Boolean {
                when (id) {
                    GROUPS -> out.set(0f, 0f, dpf(48f), dpf(48f))
                    PREVIEW -> { this@GuideScreen.hole(prev); out.set(prev); if (act.playing == null) return false }
                    else -> out.set(dpf(350f), 0f, width.toFloat(), height.toFloat())
                }
                return height > 0
            }
            override fun label(id: Int) = when (id) {
                GROUPS -> act.getString(R.string.groups)
                PREVIEW -> spoken(act.getString(R.string.player), act.playing?.let { it.channel?.name ?: it.title })
                else -> { details(words); words.take() }
            }
            override fun state(id: Int) = when (id) {
                PREVIEW -> act.errorWords
                DETAILS -> focusCh?.let { ch -> spoken(channelState(act, ch), focusProg?.let { programState(act, ch, it) }).ifEmpty { null } }
                else -> null
            }
            override fun canClick(id: Int) = id != DETAILS
            override val current get() = -1
            override fun click(id: Int, long: Boolean) {
                if (id == PREVIEW) act.push(PlayerScreen(act)) else setState(if (state == 0) 1 else 0)
            }
        })

        private val tChan = tp(13f, T.ACCENT_LIGHT).apply { typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL) }
        private val tNextL = tp(14f, 0xFFFFFFFF.toInt()).apply { typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL) }
        private val nextBg = fill(0x14FFFFFF)
        private val tGroupGrey = tp(13f, EpgGrid.GREY)
        private val liveBar = fill(0)

        /**
         * The focused programme, from the top: its channel (number and name, in the theme colour), the title, the times
         * with the progress of what is on and the minutes left, the description, and at the foot, level with the bottom
         * of the preview, what comes after it on that channel.
         */
        private fun details(c: Canvas) {
            val left = dpf(358f)
            val right = width - dpf(24f)
            val w = right - left
            val ch = focusCh ?: return
            val p = focusProg
            val now = Time.now()
            // a channel without guide: the "no information" hour under the focus
            val slot = grid.focusedHour()
            val start = p?.start ?: slot.first
            val stop = p?.stop ?: (slot.last + 1)
            tChan.color = T.ACCENT_LIGHT
            val chLine = (if (App.prefs.showNumbers) ch.num.toString() + "  ·  " else "") + ch.name
            c.textAt(chLine, left, dpf(22f), tChan, w / 2)
            // then its group, in grey ("All channels" and "Favourites" name the channel's own group, as the reference does)
            val gx = left + minOf(tChan.measureText(chLine), w / 2) + dpf(10f)
            (if (Repo.multi || group?.special != 0) Repo.groupOf(ch) ?: group else group)?.let { g -> c.textAt("·  " + Repo.groupLabel(g), gx, dpf(22f), tGroupGrey, right - dpf(40f) - gx) }
            c.textAt(p?.title ?: act.getString(R.string.g_no_info), left, dpf(48f), tTitle, w - dpf(30f))
            c.drawIcon(if (ch.fav) icStar else icStarOff, width - dpf(42f), dpf(12f), dpf(20f), 0xFFA1A2A3.toInt())
            val y = dpf(76f)
            val t = (if (Time.startOfDay(start) != Time.startOfDay(now)) Time.day(start) + "  " else "") + Time.hm(start) + " — " + Time.hm(stop)
            c.textAt(t, left, y, tTime, w / 2)
            var x = left + tTime.measureText(t) + dpf(14f)
            val mark = if (p != null) GuideMarks.of(ch,p.start, p.stop) else GuideMarks.NONE
            if (start <= now && now < stop) {
                liveBar.color = T.ACCENT
                c.round(x, y - dpf(2f), x + dpf(64f), y + dpf(2f), dpf(2f), barBg)
                c.round(x, y - dpf(2f), x + dpf(64f) * ((now - start).toFloat() / (stop - start).coerceAtLeast(1)).coerceIn(0f, 1f), y + dpf(2f), dpf(2f), liveBar)
                x += dpf(76f)
                val m = act.getString(R.string.minutes, Time.minutes(stop - now))
                c.textAt(m, x, y, tTime, dpf(100f))
                x += tTime.measureText(m) + dpf(12f)
            }
            // the reminder / recording mark after the times (and the minutes left), in a 16 dp box on the line's axis
            if (mark != GuideMarks.NONE) { GuideMarks.draw(c, mark, x + dpf(7.5f), y, false, true); x += dpf(28f) }
            // a programme that can be watched from the archive carries the catch-up mark
            else if (stop <= now && ch.hasCatchup && stop > now - ch.catchupDays * 86_400_000L) { c.drawIcon(icCatchup, x, y - dpf(8f), dpf(16f), 0xFFA1A2A3.toInt()); x += dpf(28f) }
            chips(c, ch, p, start, stop, now, x, y, right)
            // what follows, in a soft pill at the foot (the preview's bottom line)
            val next = if (p != null) Epg.next(ch, p.start) else null
            val footY = dpf(178f)
            val descBottom = if (next != null) footY - dpf(22f) else height - dpf(12f)
            if (next != null) {
                val lbl = act.getString(R.string.m_next)
                val tm = Time.hm(next.start)
                val lw = tNextL.measureText(lbl); val tw = tTime.measureText(tm)
                val maxW = w - dpf(40f)
                val titleW = minOf(tDesc.measureText(next.title), maxW - lw - tw - dpf(52f))
                val pw = dpf(14f) + lw + dpf(12f) + tw + dpf(12f) + titleW + dpf(14f)
                c.round(left - dpf(2f), footY - dpf(15f), left - dpf(2f) + pw, footY + dpf(15f), dpf(15f), nextBg)
                var nx = left + dpf(12f)
                c.textAt(lbl, nx, footY, tNextL, lw + 1f); nx += lw + dpf(12f)
                c.textAt(tm, nx, footY, tTime, tw + 1f); nx += tw + dpf(12f)
                c.textAt(next.title, nx, footY, tDesc, titleW)
                // and the one after, when there is room for a fair part of its title
                val after = Epg.next(ch, next.start)
                if (after != null) {
                    val ax = left - dpf(2f) + pw + dpf(14f)
                    val at = Time.hm(after.start); val aw = tTime.measureText(at)
                    val room = right - ax - aw - dpf(10f)
                    if (room > dpf(80f)) { c.textAt(at, ax, footY, tTime, aw + 1f); c.textAt(after.title, ax + aw + dpf(10f), footY, tGroupGrey, room) }
                }
            }
            val d = desc
            if (p != null && !d.isNullOrBlank()) {
                val top = dpf(92f)
                val lines = ((descBottom - top) / tDesc.fontSpacing).toInt().coerceAtLeast(1)
                if (d !== descText || w.toInt() != descW || lines != descLines) {
                    descText = d; descW = w.toInt(); descLines = lines
                    descLayout = StaticLayout.Builder.obtain(d, 0, d.length, tDesc, w.toInt().coerceAtLeast(1))
                        .setAlignment(Layout.Alignment.ALIGN_NORMAL).setMaxLines(lines)
                        .setEllipsize(android.text.TextUtils.TruncateAt.END).build()
                }
                c.save(); c.translate(left, top); descLayout?.drawUpright(c); c.restore()
            }
        }

        private val chipBg = fill(0x1FFFFFFF)
        private val tChip = tp(12f, 0xFFD6D8DA.toInt()).apply { typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL) }
        private val tScore = tp(12f, T.ACCENT_LIGHT).apply { typeface = tChip.typeface }

        /** After the times: the score of the game on, how long a programme not on now lasts, its sport, the channel's quality. */
        private fun chips(c: Canvas, ch: Channel, p: Program?, start: Long, stop: Long, now: Long, x0: Float, y: Float, right: Float) {
            val on = start <= now && now < stop
            val score = if (p != null && on) com.thoxy.teluma.feature.SportScores.guideScore(ch, p) else null
            val l = listOfNotNull(score,
                if (p != null && !on) act.getString(R.string.minutes, Time.minutes(stop - start)) else null,
                focusSport?.let { sportName(act, it) },
                // what it came in when it was watched, else what its name says
                com.thoxy.teluma.feature.Measured.of(ch) ?: GuideFacts.quality(ch.name))
            if (l.isEmpty()) return
            tScore.color = T.ACCENT_LIGHT
            val pad = dpf(7f); val gap = dpf(8f)
            val widths = l.map { tChip.measureText(it) + pad * 2 }
            var x = x0
            for (i in 0 until GuideFacts.fit(widths, gap, right - x0)) {
                c.round(x, y - dpf(9f), x + widths[i], y + dpf(9f), dpf(5f), chipBg)
                c.textAt(l[i], x + pad, y, if (score != null && i == 0) tScore else tChip, widths[i])
                x += widths[i] + gap
            }
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (e.action != MotionEvent.ACTION_UP) return true
            this@GuideScreen.hole(prev)
            if (prev.contains(e.x.toInt(), e.y.toInt()) && act.playing != null) act.push(PlayerScreen(act))
            else if (e.x < dp(48) && e.y < dp(48)) setState(if (state == 0) 1 else 0)
            return true
        }
    }
}
