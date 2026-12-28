package com.thoxy.teluma.ui

import android.annotation.SuppressLint
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Epg
import com.thoxy.teluma.data.Program
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.feature.History
import com.thoxy.teluma.player.Engine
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
import kotlin.math.abs

/**
 * The player of the touch interface (docs/mobile.md). Held upright: the video on top, under it what plays and the
 * channels of the group (a channel) or the next episode (a film, an episode). Sideways: full screen. The device can
 * turn at any time, playback goes on.
 *
 * Tap shows the controls; double tap on the left / right seeks back / forward; a vertical swipe on the left sets the
 * brightness, on the right the volume; a sideways swipe on a channel zaps. The options are the sheets of the
 * interface (sound, subtitles, video, display, audio offset, speed, sleep timer, player, reload).
 */
class MobilePlayerScreen(act: MainActivity) : Screen(act) {
    override val isPlayer get() = true
    /**
     * full screen: a phone held sideways (and picture-in-picture); a tablet when its full-screen button says so (it is
     * not turned: held upright it shows the video on top, sideways the video beside the list)
     */
    private val full get() = act.isInPictureInPictureMode || if (act.isTablet) forcedFull else act.landscape
    /** a tablet's full-screen button (Back leaves it) */
    private var forcedFull = false
    /** a tablet held sideways, not full screen: the video and what plays on the left, the list on the right */
    private val split get() = act.isTablet && act.landscape && !full
    override val video get() = if (full) VIDEO_FULL else VIDEO_PREVIEW
    override fun previewRect(out: Rect) { hole.rectIn(root, out) }
    /** the full-screen button of a phone held upright turns it sideways (and back) */
    private var lock = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    override val orientation get() = lock
    /** the orientation forced by the button is given back to the sensor once the device is held that way: 1 sideways, 2 upright */
    private var releaseWhen = 0
    private val sensor by lazy {
        object : android.view.OrientationEventListener(act) {
            override fun onOrientationChanged(deg: Int) {
                if (deg == ORIENTATION_UNKNOWN || releaseWhen == 0) return
                val sideways = deg in 60..120 || deg in 240..300
                val upright = deg <= 20 || deg >= 340
                if (releaseWhen == 1 && sideways || releaseWhen == 2 && upright) { releaseWhen = 0; disable(); setLock(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, 0) }
            }
        }
    }

    private val root = FrameLayout(act)
    override val view: View get() = root
    private val column = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
    private val hole = object : FrameLayout(act) {
        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean { touch(e); return true }
        override fun onMeasure(ws: Int, hs: Int) {
            if (!full && MeasureSpec.getMode(ws) == MeasureSpec.EXACTLY) super.onMeasure(ws, MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(ws) * 9 / 16, MeasureSpec.EXACTLY))
            else super.onMeasure(ws, hs)
        }
        fun rectIn(anc: View, out: Rect) {
            if (width == 0) { out.setEmpty(); return }
            out.set(0, 0, width, height); (anc as FrameLayout).offsetDescendantRectToMyCoords(this, out)
        }
    }
    private val subs = SubtitleLayer(act) { act.video.pictureRect() }
    private val spinner = ProgressBar(act).apply { indeterminateTintList = ColorStateList.valueOf(T.ACCENT) }
    private val errorText = act.text(null, 15f, M.TEXT, lines = 3).apply { gravity = Gravity.CENTER; setShadowLayer(dpf(4f), 0f, 0f, 0xFF000000.toInt()) }
    private val bubble = act.text(null, 16f, M.TEXT).apply {
        gravity = Gravity.CENTER; background = M.round(0xB3000000.toInt(), 22f); setPadding(dp(18), dp(10), dp(18), dp(10)); visibility = View.GONE
        compoundDrawablePadding = dp(8)
    }
    private val skip = act.pillButton("", primary = true) { skipSegment() }.apply { visibility = View.GONE }

    // the controls over the video
    private val ctrl = FrameLayout(act)
    private val title = act.text(null, 16f, M.TEXT, bold = true)
    private val subtitle = act.text(null, 13f, M.TEXT2)
    private val playBtn = roundButton(R.drawable.ic_pause, 76, R.string.ctl_pause) { togglePause() }
    private val prevBtn = roundButton(R.drawable.ic_replay10, 56, R.string.km_a_prev_ch) { prev() }
    private val nextBtn = roundButton(R.drawable.ic_forward10, 56, R.string.km_a_next_ch) { next() }
    private val marks = ChapterMarks()
    private val seek = SeekBar(act).apply {
        // a thick bar and an upright handle (Material 3)
        progressDrawable = android.graphics.drawable.LayerDrawable(arrayOf(M.round(0x59FFFFFF, 4f),
            android.graphics.drawable.ClipDrawable(M.round(T.ACCENT, 4f), Gravity.START, android.graphics.drawable.ClipDrawable.HORIZONTAL), marks)).apply {
            setId(0, android.R.id.background); setId(1, android.R.id.progress)
            for (i in 0..2) { setLayerHeight(i, dp(8)); setLayerGravity(i, Gravity.CENTER_VERTICAL or Gravity.FILL_HORIZONTAL) }
        }
        thumb = M.round(T.ACCENT, 3f).apply { setSize(dp(5), dp(26)) }
        max = 1000; minimumHeight = dp(M.TOUCH)
        // no gap in the track where the (hidden on live) thumb is
        splitTrack = false
        contentDescription = act.getString(R.string.sr_position)
        setAccessibilityDelegate(SeekWords { sayable() })
    }
    private val posText = act.text(null, 12f, M.TEXT)
    private val durText = act.text(null, 12f, M.TEXT)
    private val seekRow = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private val tools = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private val listBtn = act.iconButton(R.drawable.ic_list, act.getString(R.string.ctl_channels)) { toggleSideList() }
    private val fullBtn = act.iconButton(R.drawable.ic_fullscreen, act.getString(R.string.mv_fullscreen)) { toggleFull() }
    private val pipBtn = act.iconButton(R.drawable.ic_pip, act.getString(R.string.km_a_pip)) { act.enterPip() }

    // under the video (held upright)
    private val below = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
    private val infoName = act.text(null, 12.5f, T.ACCENT_LIGHT)
    private val infoTitle = act.text(null, 20f, M.TEXT, lines = 2).apply { typeface = M.medium }
    private val infoTime = act.text(null, 12.5f, M.TEXT2)
    private val infoBar = ProgressLine(act)
    private val timeRow = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private val actions = ActionRow(act)
    private val chList = ListPane(act)
    /** a film or an episode held upright: the episodes of its season, else what is known of it */
    private val epList = MobileRows(act)
    private val about = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(16), dp(8), dp(16), dp(16)) }
    private val aboutPoster = ArtView(act)
    private val aboutText = act.text(null, 14f, M.TEXT2, lines = 0).apply { setLineSpacing(0f, 1.15f) }
    private val aboutScroll = android.widget.ScrollView(act).apply { addView(about) }
    private var episodes: List<Playing> = emptyList()
    /** the channel list at the right of the full-screen video */
    private val side = FrameLayout(act).apply { visibility = View.GONE; background = M.round(T.ui((M.BG and 0xFFFFFF) or 0xE6000000.toInt()), 0f) }
    private var listHome: ViewGroupRef = ViewGroupRef.BELOW

    private val playing get() = act.playing
    private val isLive get() = playing?.kind == Playing.LIVE
    private val isCatchup get() = playing?.kind == Playing.CATCHUP
    private val isFilm get() = playing?.kind == Playing.VOD
    private var channels: List<Channel> = emptyList()
    private var dragging = false
    private var seekTarget = -1L
    private val hideRun = Runnable { showControls(false) }
    private val seekApply = Runnable {
        val t = seekTarget
        if (t >= 0 && isLive) liveProg()?.let { act.shiftTo(maxOf(it.start + t, act.shiftOldest)) }
        else if (t >= 0) { val p = playing; val prog = p?.program; if (p?.kind == Playing.CATCHUP && prog != null && p.channel != null) act.playCatchup(p.channel, prog, p.group, t) else act.engine?.seekTo(t) }
        seekTarget = -1
    }
    private val ticker = object : Runnable {
        override fun run() {
            update()
            val p = playing
            if (act.engine?.isPlaying == true && p?.channel != null && p.kind != Playing.VOD) History.tick(p.channel, if (p.kind == Playing.CATCHUP) p.program else if (p.kind == Playing.LIVE) Epg.now(p.channel) else null)
            applyChannelSettings()
            updateSkip()
            stats.update()
            root.postDelayed(this, 500)
        }
    }
    /** the brightness or the volume while a finger sets it, on the side the finger is not */
    private val level = LevelBar(act)
    /** where a double tap has gone forward or back */
    private val wave = TapWave(act)
    private val stats = StatsView(act)
    private val epgListener: () -> Unit = { bindInfo(); chList.invalidate() }

    private enum class ViewGroupRef { BELOW, SIDE }

    init {
        root.background = holeBack()
        root.addView(column, FrameLayout.LayoutParams(-1, -1))
        root.addView(side, FrameLayout.LayoutParams(dp(360), -1, Gravity.END))
        hole.setBackgroundColor(0)
        hole.addView(subs, FrameLayout.LayoutParams(-1, -1))
        hole.addView(stats, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(dp(12), dp(56), dp(12), 0) })
        hole.addView(spinner, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER))
        // under the play button, which shows with it
        hole.addView(errorText, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER).apply { setMargins(dp(24), dp(116), dp(24), 0) })
        hole.addView(wave, FrameLayout.LayoutParams(-1, -1))
        hole.addView(ctrl, FrameLayout.LayoutParams(-1, -1))
        hole.addView(level, FrameLayout.LayoutParams(dp(56), -1, Gravity.CENTER))
        hole.addView(bubble, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        hole.addView(skip, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply { marginEnd = dp(16); bottomMargin = dp(16) })
        spinner.visibility = View.GONE
        errorText.visibility = View.GONE
        hole.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> root.post { if (act.top === this) act.placeVideo() } }

        // a tap reaches the video through its gestures; this is the one of a screen reader
        hole.setOnClickListener { showControls(!ctrlOn) }
        buildControls()
        buildBelow()
        setupList()
        about.addView(aboutPoster, LinearLayout.LayoutParams(dp(96), dp(144)).apply { marginEnd = dp(16) })
        about.addView(aboutText, LinearLayout.LayoutParams(0, -2, 1f))
        epList.onRow = { r -> (r.tag as? Playing)?.let { act.play(it); if (full) hideSideList() } }
        layout()
    }

    /** beside the list (a tablet held sideways) the video has round corners, as the cards around it */
    private fun holeBack() = HoleBackground(M.BG, if (split) dpf(20f) else 0f) { r -> if (!full) hole.rectIn(root, r) }

    private fun roundButton(icon: Int, size: Int, desc: Int, click: () -> Unit) = ImageView(act).apply {
        setImageDrawable(act.getDrawable(icon)?.mutate()?.apply { setTint(M.TEXT) })
        scaleType = ImageView.ScaleType.CENTER
        contentDescription = act.getString(desc)
        background = android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x66000000) }, null)
        isClickable = true
        layoutParams = LinearLayout.LayoutParams(dp(size), dp(size)).apply { setMargins(dp(12), 0, dp(12), 0) }
        setOnClickListener { Haptics.tap(this); click(); restartHide() }
    }

    private fun buildControls() {
        ctrl.visibility = View.GONE
        // the one button that matters most: larger, filled
        playBtn.background = M.ripple(M.round(M.TINT, 28f), 28f)
        ctrl.background = object : android.graphics.drawable.Drawable() {
            private val p = Paint()
            private var shadeH = -1
            override fun draw(c: Canvas) {
                val b = bounds
                // the gradient is built again only when the height changes, not at every frame
                if (b.height() != shadeH) {
                    shadeH = b.height()
                    p.shader = android.graphics.LinearGradient(0f, 0f, 0f, shadeH.toFloat(),
                        intArrayOf(0xB0000000.toInt(), 0x30000000, 0x30000000, 0xC0000000.toInt()), floatArrayOf(0f, 0.3f, 0.6f, 1f), android.graphics.Shader.TileMode.CLAMP)
                }
                c.drawRect(b, p)
            }
            override fun setAlpha(a: Int) {}
            override fun setColorFilter(f: android.graphics.ColorFilter?) {}
            @Deprecated("Deprecated in Java") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
        }
        val top = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(4), dp(4), dp(4), 0) }
        top.addView(act.iconButton(R.drawable.ic_back, act.getString(R.string.km_k_back)) { act.goBack() })
        val titles = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(title); titles.addView(subtitle)
        top.addView(titles, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(4) })
        top.addView(pipBtn)
        top.addView(act.iconButton(R.drawable.ic_more, act.getString(R.string.ctl_more)) { options() })
        ctrl.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        // the transport buttons and the time of a video go from left to right in every language (util/Rtl.kt)
        val center = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; layoutDirection = View.LAYOUT_DIRECTION_LTR }
        seekRow.layoutDirection = View.LAYOUT_DIRECTION_LTR
        center.addView(prevBtn); center.addView(playBtn); center.addView(nextBtn)
        ctrl.addView(center, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        val bottom = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(8), 0, dp(4), dp(2)) }
        seekRow.addView(posText, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        seekRow.addView(seek, LinearLayout.LayoutParams(0, -2, 1f))
        seekRow.addView(durText, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
        bottom.addView(seekRow, LinearLayout.LayoutParams(-1, -2))
        tools.addView(View(act), LinearLayout.LayoutParams(0, 1, 1f))
        tools.addView(act.iconButton(R.drawable.ic_volume, act.getString(R.string.km_a_audio_tracks)) { trackSheet(Engine.TRACK_AUDIO) })
        tools.addView(act.iconButton(R.drawable.ic_cc, act.getString(R.string.km_a_subtitles)) { trackSheet(Engine.TRACK_TEXT) })
        tools.addView(act.iconButton(R.drawable.ic_aspect, act.getString(R.string.km_a_display)) { displaySheet() })
        tools.addView(listBtn)
        tools.addView(fullBtn)
        bottom.addView(tools, LinearLayout.LayoutParams(-1, -2))
        ctrl.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, v: Int, fromUser: Boolean) {
                if (!fromUser) return
                val (_, dur) = timeline()
                if (dur > 0) { seekTarget = dur * v / 1000; posText.text = Time.clock(seekTarget); seekSteps.move(s, v / 1000f); showPicture() }
                // moved by a screen reader or a keyboard: no finger to wait for
                if (dur > 0 && !dragging) { root.removeCallbacks(seekApply); root.postDelayed(seekApply, 400); restartHide() }
            }
            override fun onStartTrackingTouch(s: SeekBar) { dragging = true; seekSteps.start(s.progress / 1000f); root.removeCallbacks(hideRun) }
            override fun onStopTrackingTouch(s: SeekBar) { dragging = false; Haptics.tap(s); seekApply.run(); restartHide() }
        })
    }

    private fun buildBelow() {
        // at the start of the page, also a name in another script
        for (t in arrayOf(title, subtitle, infoName, infoTitle)) t.textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        val info = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(12), dp(16), dp(6)) }
        info.addView(infoName)
        info.addView(infoTitle, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
        val tr = timeRow
        tr.addView(infoTime)
        tr.addView(infoBar, LinearLayout.LayoutParams(0, dp(4), 1f).apply { marginStart = dp(12) })
        info.addView(tr, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        info.isClickable = true
        info.setOnClickListener { playing?.channel?.let { c -> (if (isCatchup) playing?.program else Epg.now(c))?.let { act.programSheet(c, it, playing?.group) } } }
        below.addView(info)
        actions.setPadding(dp(8), 0, dp(8), dp(4))
        below.addView(actions, LinearLayout.LayoutParams(-1, -2))
    }

    /** Buttons under the video, held upright: what is useful for what plays. */
    private fun bindActions() {
        actions.removeAllViews()
        val p = playing ?: return
        fun add(label: Int, icon: Int, primary: Boolean = false, go: () -> Unit) = actions.add(act.getString(label), icon, primary, go = go)
        val ch = p.channel
        if (ch != null) {
            add(if (ch.fav) R.string.g_fav_remove else R.string.g_fav_add, if (ch.fav) R.drawable.ic_star else R.drawable.ic_star_border) { Repo.toggleFav(ch); bindActions(); chList.invalidate() }
            if (isCatchup) add(R.string.ctl_live, R.drawable.ic_live) { act.playChannel(ch, p.group) }
            if (isLive && act.shifted) add(R.string.ctl_live, R.drawable.ic_live, primary = true) { act.toLive() }
            add(R.string.m_schedule, R.drawable.ic_calendar) { schedule(ch) }
            add(R.string.g_record, R.drawable.ic_record) { act.recordNow(ch, Epg.now(ch)) }
            add(R.string.g_ch_options, R.drawable.ic_ch_options) { act.channelSheet(ch, p.group) }
        } else {
            if (p.next != null) add(R.string.ctl_next, R.drawable.ic_next, primary = true) { p.next.invoke()?.let { act.play(it) } }
            add(R.string.km_a_audio_tracks, R.drawable.ic_volume) { trackSheet(Engine.TRACK_AUDIO) }
            add(R.string.km_a_subtitles, R.drawable.ic_cc) { trackSheet(Engine.TRACK_TEXT) }
        }
    }

    // ---- layout: upright (video on top, info and list under it) or sideways (full screen)

    /** what goes under the video (beside it on a tablet sideways, in the side panel full screen): the channels, the episodes or the film */
    private fun pane(): View? = when {
        playing?.channel != null -> chList
        episodes.isNotEmpty() -> epList
        playing?.kind == Playing.VOD -> aboutScroll
        else -> null
    }

    private fun layout() {
        column.removeAllViews()
        for (v in arrayOf<View>(hole, below, chList, epList, aboutScroll)) (v.parent as? android.view.ViewGroup)?.removeView(v)
        val pane = pane()
        val isList = pane === chList || pane === epList
        column.orientation = if (split) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        if (full) {
            column.addView(hole, LinearLayout.LayoutParams(-1, -1))
            if (isList) side.addView(pane, FrameLayout.LayoutParams(-1, -1))
            listHome = ViewGroupRef.SIDE
            root.background = null
            fullBtn.setImageDrawable(act.getDrawable(R.drawable.ic_fullscreen_exit)?.mutate()?.apply { setTint(M.TEXT) })
            fullBtn.contentDescription = act.getString(R.string.m_exit_fullscreen)
        } else {
            side.visibility = View.GONE
            if (split) {
                // tablet sideways: video and what plays on the left, the list (or the film) on the right
                val left = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
                left.addView(hole, LinearLayout.LayoutParams(-1, -2))
                left.addView(below, LinearLayout.LayoutParams(-1, -2))
                column.addView(left, LinearLayout.LayoutParams(0, -1, 0.62f))
                if (pane != null) column.addView(pane, LinearLayout.LayoutParams(0, -1, 0.38f).apply { topMargin = dp(8) })
            } else {
                column.addView(hole, LinearLayout.LayoutParams(-1, -2))
                column.addView(below, LinearLayout.LayoutParams(-1, -2))
                if (pane != null) column.addView(pane, LinearLayout.LayoutParams(-1, 0, 1f))
            }
            listHome = ViewGroupRef.BELOW
            root.background = holeBack()
            fullBtn.setImageDrawable(act.getDrawable(R.drawable.ic_fullscreen)?.mutate()?.apply { setTint(M.TEXT) })
            fullBtn.contentDescription = act.getString(R.string.mv_fullscreen)
        }
        listBtn.visible(full && isList)
        listBtn.contentDescription = act.getString(if (pane === epList) R.string.m_episodes else R.string.ctl_channels)
        // held upright the video is low: the tools go to the options, the full-screen button to the seek row
        (fullBtn.parent as? android.view.ViewGroup)?.removeView(fullBtn)
        if (full) tools.addView(fullBtn) else seekRow.addView(fullBtn)
        tools.visible(full)
        pipBtn.visible(act.canPip)
        hole.requestLayout()
    }

    override fun onConfig() {
        layout()
        update()
    }

    /**
     * Phones: full screen is the phone turned sideways, so the button turns it (and back upright); once the device is
     * held that way the sensor rules again (with auto-rotate on), so turning it back leaves full screen as usual.
     * Tablets: full screen in the orientation they are held.
     */
    private fun toggleFull() {
        if (act.isTablet) { forcedFull = !forcedFull; relayoutFull(); return }
        if (full) setLock(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT, 2)
        else setLock(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, 1)
    }

    private fun relayoutFull() {
        if (!full) hideSideList()
        layout(); update()
        act.screenChanged()
    }

    private fun setLock(o: Int, release: Int) {
        lock = o
        act.requestedOrientation = o
        val auto = try { android.provider.Settings.System.getInt(act.contentResolver, android.provider.Settings.System.ACCELEROMETER_ROTATION, 0) == 1 } catch (_: Throwable) { false }
        releaseWhen = if (auto && release != 0 && sensor.canDetectOrientation()) release else 0
        if (releaseWhen != 0) sensor.enable() else sensor.disable()
    }

    // ---- the channel list (held upright: under the video; sideways: at the right)

    private fun setupList() {
        val tNum = tp(13f, M.TEXT3); val tName = tp(15.5f, M.TEXT).apply { typeface = M.medium }; val tNameA = tp(15.5f, M.ON_TINT).apply { typeface = M.medium }
        val on2 = com.thoxy.teluma.util.Scheme.blend(M.TINT, M.ON_TINT, 0.85f); val tProg = tp(13f, M.TEXT2); val tProgA = tp(13f, on2)
        val plays = act.getDrawable(R.drawable.ic_play_arrow)?.mutate()
        val barBg = fill(0x26FFFFFF); val barFg = fill(T.ACCENT)
        val logoBg = fill(M.RAISED); val bmp = Paint(Paint.FILTER_BITMAP_FLAG); val dst = Rect(); val rr = RectF()
        chList.rowH = touchRow(74); chList.gap = 0; chList.padH = dp(12); chList.padBottom = dp(16); chList.radius = dpf(16f)
        chList.segments = true; chList.inCard = { true }; chList.cardColor = M.SURFACE
        chList.checkedPillColor = M.TINT
        chList.stateOf = { i -> channels.getOrNull(i)?.let { channelState(act, it) } }
        chList.binder = { c: Canvas, i: Int, r: RectF, _: Boolean ->
            val ch = channels[i]
            val on = i == chList.checked
            var x = r.left + dpf(12f)
            if (App.prefs.showNumbers) { c.textAt(ch.num.toString(), x, r.centerY(), if (on) tProgA else tNum, dpf(34f)); x += dpf(36f) }
            val lh = r.height() - dpf(18f); val lw = lh * 1.45f
            c.channelLogo(ch.logo, x, r.centerY() - lh / 2, lw, lh, chList, logoBg, bmp, dst, rr)
            x += lw + dpf(12f)
            val w = r.right - x - dpf(12f)
            val now = Time.now()
            val p = Epg.now(ch, now)
            val nx = if (on) { c.drawIcon(plays, x - dpf(4f), r.top + r.height() * 0.3f - dpf(10f), dpf(20f), M.ON_TINT); dpf(18f) } else 0f
            c.textAt(ch.name, x + nx, r.top + r.height() * 0.3f, if (on) tNameA else tName, w - nx)
            c.textAt(p?.title ?: "", x, r.top + r.height() * 0.58f, if (on) tProgA else tProg, w)
            if (p != null) {
                val by = r.top + r.height() * 0.82f
                c.progressBar(x, x + w, by, p.progress(now), barBg, barFg)
            }
        }
        chList.onClick = { i -> channels.getOrNull(i)?.let { c -> act.playChannel(c, playing?.group); if (full) hideSideList() } }
        chList.onLongClick = { i -> channels.getOrNull(i)?.let { c -> act.channelSheet(c, playing?.group) } }
    }

    private fun bindList() {
        val p = playing
        channels = p?.group?.channels?.takeIf { it.isNotEmpty() } ?: if (p?.channel != null) Repo.channels else emptyList()
        chList.count = channels.size
        val k = p?.let { it.fallbackOf ?: it.channel }?.key
        val i = channels.indexOfFirst { it.key == k }
        chList.checked = i
        if (i >= 0) chList.setFocus(i, center = true)
        chList.invalidate()
    }

    private fun toggleSideList() { if (side.isShown) hideSideList() else { showControls(false); side.visible(true); if (pane() === chList) bindList() else bindEpisodes() } }
    private fun hideSideList() { side.visible(false) }

    private fun schedule(c: Channel) {
        val l = (Epg.full(c) ?: Epg.of(c)).orEmpty()
        val now = Time.now()
        val from = l.indexOfFirst { it.stop > now - 6 * 3_600_000L }.coerceAtLeast(0)
        val items = l.drop(from).take(40).map { p ->
            MenuItem(p.title, Time.day(p.start) + "  " + Time.range(p.start, p.stop), checked = if (p.isNow(now)) true else null, keepOpen = true) { act.programSheet(c, p, playing?.group) }
        }
        if (items.isEmpty()) { act.toast(act.getString(R.string.g_no_info)); return }
        SidePanel(act, c.name, items, initial = items.indexOfFirst { it.checked == true }).show()
    }

    // ---- what plays

    private fun timeline(): Pair<Long, Long> {
        val p = playing ?: return 0L to 0L
        val e = act.engine
        val ch = p.channel
        if (p.kind == Playing.LIVE && ch != null) {
            val prog = liveProg() ?: return 0L to 0L
            return (if (seekTarget >= 0) seekTarget else liveAt() - prog.start) to (prog.stop - prog.start)
        }
        val dur = if (p.kind == Playing.CATCHUP) p.program?.let { it.stop - it.start } ?: 0 else e?.duration ?: 0
        return (if (seekTarget >= 0) seekTarget else p.base + (e?.position ?: 0)) to dur
    }

    /** the moment on screen of a live channel: now, or the one it was rewound to or paused at */
    private fun liveAt() = act.shiftWall.takeIf { it > 0 } ?: Time.now()
    /** its programme; without a guide, the hour around it when it can be rewound (the seek bar has to be of something) */
    private fun liveProg(): Program? {
        val at = liveAt()
        return playing?.channel?.let { Epg.now(it, at) } ?: if (act.shiftOldest > 0) (at - Math.floorMod(at, 3_600_000L)).let { Program(it, it + 3_600_000L, "") } else null
    }

    private val seekable get() = (!isLive || act.shiftOldest > 0) && (timeline().second > 0)
    /** the seek bar in words */
    private fun sayable() = timeline().let { (pos, dur) -> spoken(if (isLive && act.shiftWall == 0L) act.getString(R.string.ctl_live) else null, spokenPosition(act, pos, dur)) }

    // ---- what a screen reader is told without asking

    private val news = PlayerNews()
    private val itemRun = Runnable { DrawnNodes.announce(root, spoken(title.text.toString(), subtitle.text.toString())) }
    private val positionRun = Runnable { DrawnNodes.announce(root, sayable()) }
    private fun later(r: Runnable) { root.removeCallbacks(r); root.postDelayed(r, 700) }

    private fun bindEpisodes() {
        val p = playing
        episodes = if (p?.kind == Playing.VOD) p.episodes?.invoke().orEmpty() else emptyList()
        val k = p?.resumeKey
        epList.rows = episodes.map { e -> MobileRows.Row(e.title, e.vod?.let { v -> act.getString(R.string.season_episode, v.season, v.episode) } ?: e.subtitle, e.img, wideImg = true, tag = e) }
        val i = episodes.indexOfFirst { it.resumeKey == k }
        epList.checked = i
        if (i >= 0) epList.post { epList.setFocus(i, center = true) }
        aboutPoster.url = p?.img
        aboutPoster.visible(p?.img != null)
        aboutText.text = p?.about.orEmpty()
    }

    private fun bindInfo() {
        val p = playing
        val ch = p?.channel
        val prog: Program? = if (isCatchup) p?.program else ch?.let { Epg.now(it) }
        if (ch != null) {
            title.text = ch.name; subtitle.text = prog?.title ?: ""
            infoName.text = (if (App.prefs.showNumbers) "${ch.num}  " else "") + ch.name
            infoTitle.text = prog?.title ?: act.getString(R.string.g_no_info)
            infoTime.text = prog?.let { Time.day(it.start) + "  " + Time.range(it.start, it.stop) } ?: ""
            infoBar.visible(prog != null && isLive)
            if (prog != null) infoBar.value = prog.progress(Time.now())
        } else {
            title.text = p?.title ?: ""; subtitle.text = p?.subtitle ?: ""
            infoName.text = p?.subtitle ?: ""
            infoTitle.text = p?.title ?: ""
            infoTime.text = ""
            infoBar.visible(false)
        }
        timeRow.visible(infoTime.text.isNotEmpty() || infoBar.visibility == View.VISIBLE)
    }

    /** live, rewound: "Live" is among the buttons */
    private var late = false

    private fun update() {
        val e = act.engine
        if (late != act.shifted) { late = act.shifted; bindActions() }
        val paused = e?.isPlaying == false
        playBtn.setImageDrawable(act.getDrawable(if (paused) R.drawable.ic_play else R.drawable.ic_pause)?.mutate()?.apply { setTint(M.ON_TINT) })
        playBtn.contentDescription = act.getString(if (paused) R.string.ctl_play else R.string.ctl_pause)
        val live = playing?.channel != null && isLive
        prevBtn.setImageDrawable(act.getDrawable(if (live) R.drawable.ic_prev else R.drawable.ic_replay10)?.mutate()?.apply { setTint(M.TEXT) })
        nextBtn.setImageDrawable(act.getDrawable(if (live) R.drawable.ic_next else R.drawable.ic_forward10)?.mutate()?.apply { setTint(M.TEXT) })
        prevBtn.contentDescription = if (live) act.getString(R.string.km_a_prev_ch) else act.getString(R.string.m_rewind, App.prefs.seekBackSec)
        nextBtn.contentDescription = if (live) act.getString(R.string.km_a_next_ch) else act.getString(R.string.m_forward, App.prefs.seekFwdSec)
        val fixed = isFilm && e?.canSeek == false
        prevBtn.alpha = if (fixed) 0.38f else 1f; nextBtn.alpha = prevBtn.alpha
        val (pos, dur) = timeline()
        for (v in arrayOf<View>(seek, posText, durText)) v.visibility = if (dur > 0) View.VISIBLE else View.INVISIBLE
        seek.thumb?.alpha = if (seekable) 255 else 0
        seek.isEnabled = seekable
        marks.show(if (isFilm) act.chapters else emptyList(), dur)
        if (!dragging && dur > 0) {
            seek.progress = (pos * 1000 / dur).toInt().coerceIn(0, 1000)
            posText.text = Time.clock(pos)
            durText.text = if (live) "-" + Time.clock(dur - pos) else Time.clock(dur)
        }
        if (!full) infoBar.value = playing?.channel?.let { Epg.now(it) }?.progress(Time.now()) ?: 0f
    }

    private fun onItem() {
        bindInfo(); bindList(); bindEpisodes(); bindActions(); layout(); update()
    }

    private var lastItem: Playing? = null

    override fun onPlayback() {
        val p = playing
        if (p !== lastItem) { lastItem = p; onItem() }
        spinner.visible(act.buffering && act.error == null && p != null)
        val err = act.errorWords?.let { e -> if (act.errorCode > 0) act.getString(R.string.p_code, act.errorCode) else e }
        errorText.visible(err != null)
        if (err != null) errorText.text = if (isLive && !act.errorFinal) act.getString(R.string.p_retrying, err, act.errorAttempt, 5) else act.getString(R.string.p_error_code, act.getString(R.string.p_error), err)
        if (news.item(p?.let { it.channel?.key ?: it.resumeKey ?: it.title })) later(itemRun)
        if (err != null) { if (news.error(!isLive || act.errorFinal)) DrawnNodes.announce(root, errorText.text.toString()) }
        else if (!act.buffering && act.engine?.isPlaying == true) news.plays()
        subs.cues = if (act.engine?.drawsSubtitles == true) emptyList() else act.cues
        update()
        chList.invalidate()
    }

    override fun onShow() {
        if (epgListener !in Epg.listeners) Epg.listeners += epgListener
        subs.refreshStyle()
        lastItem = null
        onPlayback()
        showControls(true)
        root.removeCallbacks(ticker); root.post(ticker)
    }

    override fun onHide() { Epg.listeners -= epgListener; for (r in arrayOf(ticker, hideRun, itemRun, positionRun)) root.removeCallbacks(r); sensor.disable() }

    override fun onDestroy() {
        Epg.listeners -= epgListener
        sensor.disable(); seekPictures.close()
        for (r in arrayOf(ticker, hideRun, seekApply)) root.removeCallbacks(r)
    }

    override fun onBack(): Boolean {
        if (side.isShown) { hideSideList(); return true }
        // a phone turned sideways by the button: back to upright first
        // turned sideways by the full-screen button: back upright first (held sideways, Back leaves the player)
        if (act.isPhone && full && lock == ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE) { setLock(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT, 2); return true }
        if (act.isTablet && forcedFull && !act.isInPictureInPictureMode) { forcedFull = false; relayoutFull(); return true }
        if (playing?.kind == Playing.VOD) act.stopPlayback()
        return false
    }

    // ---- controls and gestures

    private var ctrlOn = false
    private fun showControls(on: Boolean) {
        if (on != ctrlOn) {
            ctrlOn = on
            ctrl.animate().cancel()
            if (on) { ctrl.alpha = if (ctrl.isShown) ctrl.alpha else 0f; ctrl.visible(true); ctrl.animate().alpha(1f).setDuration(Motion.SHORT).withEndAction(null).start() }
            else ctrl.animate().alpha(0f).setDuration(Motion.SHORT).withEndAction { if (!ctrlOn) ctrl.visible(false) }.start()
        }
        if (on) { update(); restartHide() } else root.removeCallbacks(hideRun)
        updateSkip()
    }

    private fun restartHide() {
        root.removeCallbacks(hideRun)
        val ms = App.prefs.infoBarSec.let { if (it <= 0) 5000L else it * 1000L }.coerceAtLeast(3000L)
        // read with the finger they stay: nobody would find what went away under it
        if (act.engine?.isPlaying != false && !dragging && !touchReader(act)) root.postDelayed(hideRun, ms)
    }

    private fun togglePause() {
        val e = act.engine ?: return
        if (e.isPlaying) act.pausePlayback() else act.resumePlayback()
        update(); restartHide()
    }

    private fun prev() { if (playing?.channel != null && isLive) zap(-1) else seekBy(-App.prefs.seekBackSec * 1000L) }
    private fun next() { if (playing?.channel != null && isLive) zap(1) else seekBy(App.prefs.seekFwdSec * 1000L) }

    private fun zap(dir: Int) {
        val p = playing ?: return
        if (channels.isEmpty()) bindList()
        if (channels.isEmpty()) return
        val from = p.fallbackOf ?: p.channel
        val i = channels.indexOfFirst { it.key == from?.key }
        val n = channels[Math.floorMod((if (i < 0) 0 else i) + dir, channels.size)]
        act.playChannel(n, p.group)
        flash(if (dir > 0) R.drawable.ic_next else R.drawable.ic_prev, n.name)
    }

    private fun seekBy(delta: Long) {
        val p = playing ?: return
        val (pos, dur) = timeline()
        // a film its server gives in one go, with no length
        if (isFilm && act.engine?.canSeek == false) { act.toast(act.getString(R.string.p_no_seek)); return }
        if (dur <= 0 || p.kind == Playing.LIVE) return
        seekTarget = (pos + delta).coerceIn(0, (dur - 1000).coerceAtLeast(0))
        root.removeCallbacks(seekApply); root.postDelayed(seekApply, 400)
        flash(if (delta < 0) R.drawable.ic_replay10 else R.drawable.ic_forward10, Time.clock(seekTarget))
        update()
        later(positionRun)
    }

    private val hideBubble = Runnable { bubble.visible(false) }
    private val seekPictures = SeekPictures { if (dragging && seekTarget >= 0) showPicture() }

    /** The film at the moment under the finger, in the middle of the picture (when its server has it). */
    private fun showPicture() {
        val p = playing ?: return
        val b = seekPictures.at(p.url, seekTarget) ?: return
        val w = dp(208)
        val d = android.graphics.drawable.BitmapDrawable(act.resources, b).apply { setBounds(0, 0, w, w * b.height / b.width) }
        bubble.text = Time.clock(seekTarget)
        bubble.gravity = Gravity.CENTER
        bubble.setCompoundDrawables(null, d, null, null)
        bubble.visible(true)
        bubble.removeCallbacks(hideBubble); bubble.postDelayed(hideBubble, 900)
    }

    private fun flash(icon: Int, text: String) {
        bubble.text = text
        bubble.setCompoundDrawablesRelativeWithIntrinsicBounds(act.getDrawable(icon)?.mutate()?.apply { setTint(M.TEXT) }, null, null, null)
        bubble.visible(true)
        bubble.removeCallbacks(hideBubble); bubble.postDelayed(hideBubble, 900)
    }

    private val audio by lazy { act.getSystemService(AudioManager::class.java) }
    /** what the current drag does: 0 not decided, 1 brightness, 2 volume, 3 zap */
    private var dragKind = 0
    private var dragStart = 0f
    private var dragValue = 0f
    private var dragSteps = HapticSteps(20)
    private val seekSteps = HapticSteps(50)

    private val gestures = GestureDetector(act, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean { dragKind = 0; return true }
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (side.isShown) { hideSideList(); return true }
            showControls(!ctrlOn); return true
        }
        override fun onDoubleTap(e: MotionEvent): Boolean {
            Haptics.tap(hole)
            val third = hole.width / 3f
            when {
                e.x < third -> { wave.show(e.x, e.y, false); prev() }
                e.x > hole.width - third -> { wave.show(e.x, e.y, true); next() }
                else -> togglePause()
            }
            return true
        }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            val s = e1 ?: return false
            val ddx = e2.x - s.x; val ddy = e2.y - s.y
            if (dragKind == 0) {
                if (abs(ddy) > dp(24) && abs(ddy) > abs(ddx) * 1.5f) {
                    dragKind = if (s.x < hole.width / 2f) 1 else 2
                    dragStart = e2.y
                    dragValue = if (dragKind == 1) brightness() else audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                    // the volume is felt at each of its own steps
                    dragSteps = HapticSteps(if (dragKind == 1) 20 else audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceIn(1, 50)).apply { start(dragValue) }
                    Haptics.gesture(hole)
                } else if (abs(ddx) > dp(48) && abs(ddx) > abs(ddy) * 2f && playing?.channel != null && isLive) { dragKind = 3; Haptics.gesture(hole) }
            }
            if (dragKind == 1 || dragKind == 2) {
                val v = (dragValue + (dragStart - e2.y) / (hole.height * 0.8f)).coerceIn(0f, 1f)
                dragSteps.move(hole, v)
                if (dragKind == 1) setBrightness(v)
                else {
                    val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    audio.setStreamVolume(AudioManager.STREAM_MUSIC, (v * max + 0.5f).toInt(), 0)
                }
                // the finger is on the screen's own side, left or right in every language
                //noinspection RtlHardcoded
                (level.layoutParams as FrameLayout.LayoutParams).let { lp -> val g = Gravity.CENTER_VERTICAL or if (dragKind == 1) Gravity.RIGHT else Gravity.LEFT; if (lp.gravity != g) { lp.gravity = g; lp.setMargins(dp(20), 0, dp(20), 0); level.layoutParams = lp } }
                level.show(if (dragKind == 1) R.drawable.ic_brightness else R.drawable.ic_volume, act.getString(if (dragKind == 1) R.string.m_brightness else R.string.m_volume), v)
            }
            return true
        }
        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (dragKind == 3 && e1 != null) { zap(if (e2.x < e1.x) 1 else -1); dragKind = 0; return true }
            return false
        }
    })

    private fun touch(e: MotionEvent) {
        gestures.onTouchEvent(e)
        if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) level.leave()
        if ((e.action == MotionEvent.ACTION_UP || e.action == MotionEvent.ACTION_CANCEL) && dragKind == 3) {
            // a slow drag sideways: zap when it went far enough
            dragKind = 0
        }
        hole.parent?.requestDisallowInterceptTouchEvent(true)
    }

    private fun brightness(): Float {
        val b = act.window.attributes.screenBrightness
        return if (b >= 0f) b else try { android.provider.Settings.System.getInt(act.contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS) / 255f } catch (_: Throwable) { 0.5f }
    }

    private fun setBrightness(v: Float) {
        val a = act.window.attributes
        a.screenBrightness = v.coerceIn(0.02f, 1f)
        act.window.attributes = a
    }

    // ---- options (the sheets of the touch interface)

    private fun options() {
        val p = playing ?: return
        val e = act.engine
        val off = act.getString(R.string.off)
        val audioT = e?.tracks(Engine.TRACK_AUDIO).orEmpty()
        val textT = e?.tracks(Engine.TRACK_TEXT).orEmpty()
        val labels = TrackLabels.of(act)
        val items = ArrayList<MenuItem>()
        items += MenuItem(act.getString(R.string.km_a_audio_tracks), audioT.withIndex().firstOrNull { it.value.selected }?.let { labels.menuLabel(it.value, it.index) } ?: off, icon = R.drawable.ic_volume, quick = true) { trackSheet(Engine.TRACK_AUDIO) }
        items += MenuItem(act.getString(R.string.km_a_subtitles), textT.withIndex().firstOrNull { it.value.selected }?.let { labels.label(it.value, it.index) } ?: off, icon = R.drawable.ic_cc, quick = true) { trackSheet(Engine.TRACK_TEXT) }
        items += MenuItem(act.getString(R.string.km_a_video_tracks), act.video.let { v -> if (v.videoW > 0) "${v.videoW} × ${v.videoH}" else null }, icon = R.drawable.ic_videocam) { trackSheet(Engine.TRACK_VIDEO) }
        items += MenuItem(act.getString(R.string.km_a_display), act.resources.getStringArray(R.array.display_modes)[PlayerScreen.DISPLAY_CODES.indexOf(act.displayMode()).coerceAtLeast(0)], icon = R.drawable.ic_aspect, quick = true) { displaySheet() }
        items += MenuItem(act.getString(R.string.km_a_audio_offset), act.getString(R.string.ms, audioDelay), icon = R.drawable.ic_offset) { delaySheet() }
        // (in a watch party everyone plays at the normal speed)
        if (speedable(p)) items += MenuItem(act.getString(R.string.m_speed), act.speedLabel(com.thoxy.teluma.player.Playback.speed), icon = R.drawable.ic_speed) { speedSheet() }
        items += MenuItem(act.getString(R.string.km_a_sleep), SleepTimer.label(act), icon = if (SleepTimer.on) R.drawable.ic_timer else R.drawable.ic_timer_off, quick = true) { sleepSheet() }
        items += MenuItem(act.getString(R.string.p_stats), icon = R.drawable.ic_info, switch = StatsView.on) { StatsView.on = !StatsView.on; stats.update() }
        items += MenuItem(act.getString(R.string.t_incognito), act.incognitoLabel(), icon = R.drawable.ic_hide) { act.incognitoPanel() }
        val c = p.channel
        if (c?.hasCatchup == true) items += MenuItem(act.getString(R.string.gb_title), icon = R.drawable.ic_history) { act.goBackPanel(c, p.group) }
        if (isLive && act.shifted) items += MenuItem(act.getString(R.string.ctl_live), icon = R.drawable.ic_live) { act.toLive() }
        if (isLive && c != null) {
            items += MenuItem(act.getString(R.string.p_sources), icon = R.drawable.ic_live) { act.sourcesPanel() }
            // the multi-view takes the place of the player, its stream moves into the first screen
            items += MenuItem(act.getString(R.string.km_a_multiview), icon = R.drawable.ic_grid) { act.pop(); act.push(MultiviewScreen(act, c)) }
        }
        if (isFilm && act.chapters.isNotEmpty() && act.engine?.canSeek == true)
            items += MenuItem(act.getString(R.string.p_chapters), act.chapterNow.let { if (it >= 0) act.chapterLabel(it) else null }, icon = R.drawable.ic_view_list) { chapterSheet() }
        if (isFilm && p.vod?.series != null) items += MenuItem(act.getString(R.string.p_intro), icon = R.drawable.ic_next) { introSheet(p.vod.series) }
        items += MenuItem(act.getString(R.string.p_screen_off), icon = R.drawable.ic_hide) { act.dark.start() }
        if (act.canPip) items += MenuItem(act.getString(R.string.km_a_pip), icon = R.drawable.ic_pip) { act.enterPip() }
        // Teluma addition: the sound goes on when the app leaves the screen (Settings > General)
        items += MenuItem(act.getString(R.string.p_bg_audio), icon = R.drawable.ic_volume, switch = com.thoxy.teluma.feature.BackgroundPlayback.enabled) {
            val on = !com.thoxy.teluma.feature.BackgroundPlayback.enabled
            com.thoxy.teluma.feature.BackgroundPlayback.set(act, on)
            act.toast(act.getString(R.string.p_bg_audio) + ": " + act.getString(if (on) R.string.on else R.string.off))
        }
        items += MenuItem(act.getString(R.string.cast_title), icon = R.drawable.ic_cast) { act.castMenu() }
        if (act.inRelay) items += MenuItem(act.getString(R.string.relay_choose), icon = R.drawable.ic_cast) { act.chooseRelay() }
        if (com.thoxy.teluma.feature.link.Link.anyToWatch) items += MenuItem(act.getString(R.string.watch_device), icon = R.drawable.ic_live) { act.watchFromDevice() }
        items += MenuItem(act.getString(R.string.party_title), com.thoxy.teluma.feature.link.Party.display(), icon = R.drawable.ic_party) { act.partyMenu() }
        items += MenuItem(act.getString(R.string.player), act.engineName, icon = R.drawable.ic_tv) { act.switchEngine() }
        items += MenuItem(act.getString(R.string.reload), icon = R.drawable.ic_reload) { reload() }
        if (p.channel != null) items += MenuItem(act.getString(R.string.g_ch_options), icon = R.drawable.ic_ch_options) { act.channelSheet(p.channel, p.group) }
        SidePanel(act, act.getString(R.string.ctl_more), items).show()
        showControls(false)
    }

    private fun reload() {
        val pl = act.playing ?: return
        val cu = pl.program; val cc = pl.channel
        if (pl.kind == Playing.CATCHUP && cu != null && cc != null) act.playCatchup(cc, cu, pl.group, pl.base + (act.engine?.position ?: 0))
        else { if (pl.kind != Playing.LIVE) pl.startMs = act.engine?.position ?: 0; act.play(pl) }
    }

    private fun trackSheet(type: Int) {
        val title = act.getString(when (type) { Engine.TRACK_AUDIO -> R.string.km_a_audio_tracks; Engine.TRACK_TEXT -> R.string.km_a_subtitles; else -> R.string.km_a_video_tracks })
        val labels = TrackLabels.of(act)
        val build = {
            val tracks = act.engine?.tracks(type).orEmpty()
            val rows = ArrayList<MenuItem>()
            if (type != Engine.TRACK_VIDEO) rows += MenuItem(act.getString(R.string.off), checked = tracks.none { it.selected }) { act.chooseTrack(type, null) }
            tracks.forEachIndexed { i, t -> rows += MenuItem(labels.label(t, i), checked = t.selected) { act.chooseTrack(type, t) } }
            if (type == Engine.TRACK_AUDIO) {
                val fx = com.thoxy.teluma.player.SoundFx
                rows += MenuItem(act.getString(R.string.p_snd_louder), act.boostLabel(fx.boost), icon = R.drawable.ic_volume) { louderSheet() }
                if (act.nightModeHere) rows += MenuItem(act.getString(R.string.p_snd_night), act.getString(R.string.p_snd_night_sub), keepOpen = true, switch = fx.nightMode) { fx.nightMode = !fx.nightMode; act.refreshRates() }
                playing?.takeIf { it.channel != null }?.let { p ->
                    rows += MenuItem(act.getString(R.string.p_vol_channel), act.offsetLabel(com.thoxy.teluma.player.Playback.volumeOffset(p)), keepOpen = true) {
                        act.stepSheet(R.string.p_vol_channel, "1 dB", { act.offsetLabel(com.thoxy.teluma.player.Playback.volumeOffset(p)) }) { d -> act.stepVolumeOffset(d) }
                    }
                }
            }
            val ref = playing?.vod
            if (type == Engine.TRACK_TEXT && ref != null && com.thoxy.teluma.feature.ApiKeys.openSubtitles.isNotEmpty())
                rows += MenuItem(act.getString(R.string.p_subs_online)) {
                    act.searchSubtitles(ref) { hits -> SidePanel(act, act.getString(R.string.p_subs_online), hits.map { h -> MenuItem(subtitleLabel(h)) { act.loadSubtitle(h) } }).show() }
                }
            if (type == Engine.TRACK_TEXT) {
                rows += MenuItem(act.getString(R.string.p_cc_all), keepOpen = true, switch = App.prefs.b("cc_all", false)) { App.prefs.setB("cc_all", !App.prefs.b("cc_all", false)); act.reapplyTracks() }
                rows += MenuItem(act.getString(R.string.p_cc_no_sdh), keepOpen = true, switch = com.thoxy.teluma.player.SdhFilter.on) { com.thoxy.teluma.player.SdhFilter.on = !com.thoxy.teluma.player.SdhFilter.on; act.refreshRates() }
                playing?.let { p ->
                    rows += MenuItem(act.getString(R.string.p_sub_delay), act.getString(R.string.ms, com.thoxy.teluma.player.Playback.subtitleDelay(p)), keepOpen = true) {
                        act.stepSheet(R.string.p_sub_delay, "100 ms", { act.getString(R.string.ms, com.thoxy.teluma.player.Playback.subtitleDelay(p)) }) { d -> act.stepSubtitleDelay(d) }
                    }
                    if (act.canSyncSubs) rows += MenuItem(act.syncLabel) { act.syncSubs() }
                    if (p.kind == Playing.VOD) rows += MenuItem(act.getString(R.string.p_sub_file)) { act.pickSubtitleFile() }
                }
                rows += MenuItem(act.getString(R.string.p_cc_system)) {
                    try { act.startActivity(android.content.Intent(android.provider.Settings.ACTION_CAPTIONING_SETTINGS)) } catch (_: Throwable) { act.toast(act.getString(R.string.p_cc_system_fail)) }
                }
            }
            rows
        }
        SidePanel(act, title, build(), builder = build).show()
        showControls(false)
    }

    private fun louderSheet() {
        val fx = com.thoxy.teluma.player.SoundFx
        SidePanel(act, act.getString(R.string.p_snd_louder), fx.BOOSTS.map { db -> MenuItem(act.boostLabel(db), checked = db == fx.boost) { fx.boost = db; act.refreshRates() } }).show()
    }

    private fun chapterSheet() {
        val now = act.chapterNow
        SidePanel(act, act.getString(R.string.p_chapters), act.chapters.mapIndexed { i, c -> MenuItem(act.chapterLabel(i), Time.clock(c.atMs), checked = i == now) { act.engine?.seekTo(c.atMs) } }, initial = now.coerceAtLeast(0)).show()
        showControls(false)
    }

    /** Marks the intro of the series where the picture is, or forgets it (as the TV player's menu does). */
    private fun introSheet(series: String) {
        val marks = com.thoxy.teluma.feature.VodComfort.intros
        fun at() = act.engine?.position ?: 0L
        fun saved(m: com.thoxy.teluma.feature.IntroMark) { userIntro = m; if (m.complete) act.toast(act.getString(R.string.p_intro_saved)); act.refreshPanels() }
        val build = {
            val m = marks.of(series)
            listOfNotNull(
                MenuItem(act.getString(R.string.p_intro_start), m?.let { Time.clock(it.startMs) }, keepOpen = true) { saved(marks.markStart(series, at())) },
                MenuItem(act.getString(R.string.p_intro_end), m?.endMs?.takeIf { it > 0 }?.let { Time.clock(it) }, keepOpen = true) { saved(marks.markEnd(series, at())) },
                MenuItem(act.getString(R.string.p_intro_clear), keepOpen = true) { marks.clear(series); userIntro = null; act.refreshPanels() },
                if (m?.complete == true && com.thoxy.teluma.feature.ApiKeys.introDb.isNotEmpty()) MenuItem(act.getString(R.string.p_intro_share)) { act.shareIntroMark(m) } else null,
                MenuItem(act.getString(R.string.p_intro_note), enabled = false),
            )
        }
        SidePanel(act, act.getString(R.string.p_intro), build(), builder = build).show()
        showControls(false)
    }

    private fun chKey() = playing?.channel?.key ?: playing?.resumeKey ?: ""

    private fun displaySheet() {
        val names = act.resources.getStringArray(R.array.display_modes)
        val build = {
            val cur = act.displayMode()
            PlayerScreen.DISPLAY_CODES.mapIndexed { i, code -> MenuItem(names[i], checked = code == cur, keepOpen = true) { App.prefs.setI("dm_" + chKey(), code); act.placeVideo(); act.refreshPanels() } } +
                MenuItem(act.getString(R.string.p_apply_all)) {
                    val code = act.displayMode()
                    if (code <= 4) { App.prefs.aspect = code; App.prefs.setI("dm_all", -1) } else App.prefs.setI("dm_all", code)
                    act.placeVideo()
                }
        }
        SidePanel(act, act.getString(R.string.km_a_display), build(), builder = build).show()
        showControls(false)
    }

    private var audioDelay = 0
    private var settingsFor: String? = null

    /** the audio offset kept for this channel (or all) goes to the engine when a stream starts (the speed: Playback) */
    private fun applyChannelSettings() {
        val p = playing ?: return
        val k = p.url + "@" + System.identityHashCode(act.engine)
        if (settingsFor == k) return
        settingsFor = k
        audioDelay = App.prefs.i("ao_" + chKey(), App.prefs.i("ao_all", 0))
        act.engine?.setAudioDelay(audioDelay)
    }

    private fun setDelay(v: Int) { act.engine?.setAudioDelay(v); audioDelay = v; App.prefs.setI("ao_" + chKey(), v) }

    private fun delaySheet() {
        val build = {
            listOf(
                MenuItem("+50 ms", act.getString(R.string.ms, audioDelay), keepOpen = true) { setDelay((audioDelay + 50).coerceIn(-5000, 5000)); act.refreshPanels() },
                MenuItem("-50 ms", act.getString(R.string.ms, audioDelay), keepOpen = true) { setDelay((audioDelay - 50).coerceIn(-5000, 5000)); act.refreshPanels() },
                MenuItem(act.getString(R.string.g_reset), keepOpen = true) { setDelay(0); act.refreshPanels() },
                MenuItem(act.getString(R.string.p_apply_all)) { App.prefs.setI("ao_all", audioDelay) },
            )
        }
        SidePanel(act, act.getString(R.string.km_a_audio_offset), build(), builder = build).show()
        showControls(false)
    }

    private fun speedSheet() {
        SidePanel(act, act.getString(R.string.m_speed), SPEEDS.map { v ->
            MenuItem(act.speedLabel(v), checked = v == com.thoxy.teluma.player.Playback.speed) { act.setSpeed(v) }
        }).show()
        showControls(false)
    }

    private fun sleepSheet() {
        SidePanel(act, act.getString(R.string.km_a_sleep), SleepTimer.choices(act).map { (label, now, pick) ->
            MenuItem(label, checked = now) { pick(); act.toast(act.getString(if (SleepTimer.on) R.string.p_sleep_on else R.string.p_sleep_off)) }
        }).show()
        showControls(false)
    }

    // ---- skip intro / credits / recap (the same sources as the TV player)

    private var segFor: Playing? = null
    private var userIntro: com.thoxy.teluma.feature.IntroMark? = null
    private var serverSegs: List<com.thoxy.teluma.data.MediaSegment> = emptyList()
    private var absentSegs: Set<Int> = emptySet()
    private var skipSeg: com.thoxy.teluma.data.MediaSegment? = null
    private val autoSkipped = HashSet<Long>()

    private fun loadSegments() {
        val p = playing
        if (p === segFor) return
        segFor = p; serverSegs = emptyList(); absentSegs = emptySet(); autoSkipped.clear()
        userIntro = p?.vod?.series?.let { com.thoxy.teluma.feature.VodComfort.intros.of(it) }
        if (p != null && isFilm && p.resumeKey?.startsWith("r:") != true) App.io.execute {
            val r = com.thoxy.teluma.feature.SkipSources.find(p)
            if (!r.isEmpty) App.main.post { if (segFor === p) { serverSegs = r.segments; absentSegs = r.absent; updateSkip() } }
        }
    }

    private fun updateSkip() {
        loadSegments()
        val e = act.engine
        val seg = if (isFilm && e != null && !act.buffering && act.error == null && seekTarget < 0 && e.canSeek)
            com.thoxy.teluma.feature.Skips.at(e.position, serverSegs, userIntro, absentSegs) else null
        if (seg != null && e!!.isPlaying && (seg.type != com.thoxy.teluma.data.MediaSegment.CREDITS || seg in serverSegs) &&
            com.thoxy.teluma.feature.Skips.auto(seg, com.thoxy.teluma.feature.VodComfort.autoSkip, com.thoxy.teluma.feature.VodComfort.autoSkipCredits) && autoSkipped.add(seg.startMs)) {
            e.seekTo(com.thoxy.teluma.feature.Skips.target(seg, e.duration)); skip.visible(false); return
        }
        skipSeg = seg
        if (seg != null) skip.text = act.getString(when (seg.type) {
            com.thoxy.teluma.data.MediaSegment.CREDITS -> if (toNext(seg)) R.string.ctl_next else R.string.p_skip_credits
            com.thoxy.teluma.data.MediaSegment.RECAP -> R.string.p_skip_recap
            com.thoxy.teluma.data.MediaSegment.PREVIEW -> R.string.p_skip_preview
            com.thoxy.teluma.data.MediaSegment.COMMERCIAL -> R.string.p_skip_commercial
            else -> R.string.p_skip_intro
        })
        skip.visible(seg != null)
    }

    /** the credits that end an episode with another one after it: on to that one, but not over a scene that follows them */
    private fun toNext(seg: com.thoxy.teluma.data.MediaSegment) = seg.type == com.thoxy.teluma.data.MediaSegment.CREDITS && playing?.next != null &&
        com.thoxy.teluma.feature.Skips.last(seg, act.engine?.duration ?: 0)

    private fun skipSegment() {
        val seg = skipSeg ?: return
        skip.visible(false)
        if (toNext(seg)) playing?.next?.invoke()?.let { act.play(it); return }
        act.engine?.seekTo(seg.endMs)
    }
}

/** The chapters of a film on its seek bar: a gap in it where each starts. */
private class ChapterMarks : android.graphics.drawable.Drawable() {
    private var of: List<com.thoxy.teluma.player.Chapter> = emptyList()
    private var dur = 0L
    private var at = FloatArray(0)
    private val paint = android.graphics.Paint().apply { color = 0xFF000000.toInt() }
    fun show(l: List<com.thoxy.teluma.player.Chapter>, dur: Long) {
        if (l === of && dur == this.dur) return
        of = l; this.dur = dur; at = com.thoxy.teluma.player.Chapters.marks(l, dur); invalidateSelf()
    }
    override fun draw(c: android.graphics.Canvas) {
        val b = bounds; val h = b.height() / 8f
        for (f in at) { val x = b.left + b.width() * f; c.drawRect(x - h, b.top.toFloat(), x + h, b.bottom.toFloat(), paint) }
    }
    override fun setAlpha(a: Int) {}
    override fun setColorFilter(f: android.graphics.ColorFilter?) {}
    @Deprecated("as in Android")
    override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}

/** A tall narrow bar with its pictogram (brightness, volume): how full it is, said in percent under it; gone soon after the finger. */
@SuppressLint("ViewConstructor")
private class LevelBar(private val act: MainActivity) : com.thoxy.teluma.util.DrawnView(act) {
    private var value = 0f
    private var icon = 0
    private var image: android.graphics.drawable.Drawable? = null
    private val back = fill(0xB3000000.toInt()); private val track = fill(0x40FFFFFF); private val bar = fill(T.ACCENT)
    private val words = tp(13f, 0xFFFFFFFF.toInt()).apply { typeface = M.medium }
    private val gone = Runnable { animate().alpha(0f).setDuration(Motion.SHORT).withEndAction { visibility = GONE }.start() }

    init { visibility = GONE; importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    fun show(icon: Int, name: String, v: Float) {
        if (icon != this.icon) { this.icon = icon; image = act.getDrawable(icon)?.mutate() }
        contentDescription = name
        value = v
        removeCallbacks(gone); animate().cancel(); alpha = 1f; visibility = VISIBLE
        invalidate()
    }
    fun leave() { if (visibility == VISIBLE) { removeCallbacks(gone); postDelayed(gone, 500) } }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = minOf(height * 0.8f, dpf(230f)); val t = (height - h) / 2f
        c.drawRoundRect(0f, t, w, t + h, w / 2, w / 2, back)
        c.drawIcon(image, w / 2 - dpf(11f), t + dpf(14f), dpf(22f), 0xFFFFFFFF.toInt())
        val say = (value * 100 + 0.5f).toInt().toString()
        c.textAt(say, w / 2 - words.measureText(say) / 2, t + h - dpf(22f), words, w)
        val top = t + dpf(46f); val bottom = t + h - dpf(40f); val k = dpf(6f)
        if (bottom <= top) return
        c.drawRoundRect(w / 2 - k, top, w / 2 + k, bottom, k, k, track)
        val y = bottom - (bottom - top) * value
        if (value > 0f) c.drawRoundRect(w / 2 - k, minOf(y, bottom - 2 * k), w / 2 + k, bottom, k, k, bar)
    }
}

/** A double tap on a side of the video: a light half-moon spreads from the finger over that side. */
@SuppressLint("ViewConstructor")
private class TapWave(ctx: android.content.Context) : View(ctx) {
    private val p = fill(0); private val path = android.graphics.Path()
    private var x0 = 0f; private var y0 = 0f; private var right = false; private var at = 1f
    private var anim: android.animation.ValueAnimator? = null

    fun show(x: Float, y: Float, right: Boolean) {
        x0 = x; y0 = y; this.right = right
        anim?.cancel()
        if (!Motion.on) return
        anim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply { duration = 450; addUpdateListener { at = it.animatedValue as Float; invalidate() }; start() }
    }

    override fun onDraw(c: Canvas) {
        if (at >= 1f) return
        val w = width.toFloat(); val h = height.toFloat(); val r = h * 1.1f
        // the side of the video, bounded by a wide arc
        path.rewind(); path.addCircle(if (right) w * 0.66f + r else w * 0.34f - r, h / 2, r, android.graphics.Path.Direction.CW)
        c.save(); c.clipPath(path)
        p.color = ((0x40 * (1 - at)).toInt() shl 24) or 0xFFFFFF
        c.drawCircle(x0, y0, w * 0.45f * (0.3f + 0.7f * at), p)
        c.drawRect(0f, 0f, w, h, p.apply { color = ((0x20 * (1 - at)).toInt() shl 24) or 0xFFFFFF })
        c.restore()
    }
}
