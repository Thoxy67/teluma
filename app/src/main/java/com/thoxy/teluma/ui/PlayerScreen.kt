package com.thoxy.teluma.ui

import android.annotation.SuppressLint
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.StaticLayout
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import com.thoxy.teluma.App
import com.thoxy.teluma.util.picture
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Epg
import com.thoxy.teluma.data.Group
import com.thoxy.teluma.data.Program
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.feature.History
import com.thoxy.teluma.feature.Recorder
import com.thoxy.teluma.player.Engine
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
import com.thoxy.teluma.util.margins
import com.thoxy.teluma.util.picture
import com.thoxy.teluma.util.round
import com.thoxy.teluma.util.style
import com.thoxy.teluma.util.textAt
import com.thoxy.teluma.util.textRight
import com.thoxy.teluma.util.tp
import com.thoxy.teluma.util.upright
import com.thoxy.teluma.util.visible

/**
 * Full screen playback, laid out like the reference player (measured at 1920x1080, 1 dp = 2 px, anchored at the bottom):
 * - OK: the info panel (logo 124x80 dp, title, times, channel, media badges, next programme), the seek bar and a row of cards
 *   (TV guide, History, the recent channels, Clear); catch-up, time-shift and pause add the playback controls under the seek bar;
 * - Menu (or Down from the cards): the bar of round buttons, whose settings open cards at the top right;
 * - Info, zapping, CH+/-: the info panel alone at the bottom, with the description of the programme;
 * - Left: the channel list; Guide: the TV guide laid over the video; digits: the channels whose number starts with them.
 * Touch controls stay for phones and tablets.
 */
/** [fromPreview]: opened on what already plays in the guide's preview (the reference shows no panel then) */
class PlayerScreen(act: MainActivity, fromPreview: Boolean = false) : Screen(act) {
    /** "preview" variant of the channel list (long Left): the picture shrinks next to the list */
    private var listPreview = false
    override val video get() = if (listPreview) VIDEO_PREVIEW else VIDEO_FULL
    override val isPlayer get() = true
    override fun previewRect(out: Rect) {
        val w = root.width
        // the box of the reference: 368 x 207 dp at the top right, the description card under it
        out.set(w - dp(20) - dp(368), dp(36), w - dp(20), dp(36) + dp(207))
        Rtl.rect(out, w)
    }

    private val root = object : FrameLayout(act) {
        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (e.action == MotionEvent.ACTION_UP) {
                if (list.isOpen) hideList() else if (popup.isOpen) popup.close() else if (mode == MENU || mode == PANEL) hidePanel() else toggleTouchControls()
            }
            return true
        }
        override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { super.onSizeChanged(w, h, ow, oh); place() }
        override fun focusSearch(focused: View?, direction: Int): View? = focused
    }
    override val view: View get() = root

    private val subs = SubtitleLayer(act) { act.video.pictureRect() }
    private val labels by lazy { TrackLabels.of(act) }
    /** while the stream buffers: the reference's small ring in the highlight colour (48 dp, ring 40 dp), no text */
    private val spinner = ProgressBar(act).apply { indeterminateTintList = ColorStateList.valueOf(T.ACCENT) }
    /** reference: while a live stream is tried again, a light card at the bottom right ("... Retrying... (2/5)...") */
    private val errorText = TextView(act).apply {
        style(14f, 0xFF000000.toInt()); gravity = Gravity.CENTER_VERTICAL; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        background = GradientDrawable().apply { setColor(0xFFDCDDDF.toInt()); cornerRadius = dpf(4f) }
        setPadding(dp(16), 0, dp(16), 0)
    }
    /** and once it gives up (or for a film): a sad cloud in the middle with the error under it */
    private val errorFinal = object : View(act) {
        private val grey = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF484848.toInt() }
        private val mouth = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF000000.toInt(); style = android.graphics.Paint.Style.STROKE; strokeWidth = dpf(3f); strokeCap = android.graphics.Paint.Cap.ROUND }
        private val t = tp(16f, 0xFFA0A0A0.toInt())
        var text = ""
        override fun onDraw(c: Canvas) {
            // the cloud 119 x 71 dp centred at 256 dp from the top, the text 24 dp under it (1920 x 1080 reference)
            val cx = width / 2f; val top = dpf(221f)
            c.drawCircle(cx - dpf(29f), top + dpf(43f), dpf(28f), grey)
            c.drawCircle(cx + dpf(6f), top + dpf(30f), dpf(30f), grey)
            c.drawCircle(cx + dpf(36f), top + dpf(46f), dpf(23f), grey)
            c.drawRoundRect(cx - dpf(59.5f), top + dpf(40f), cx + dpf(59.5f), top + dpf(71f), dpf(15f), dpf(15f), grey)
            c.drawArc(cx - dpf(23f), top + dpf(50f), cx + dpf(23f), top + dpf(74f), 200f, 140f, false, mouth)
            c.textAt(text, cx - t.measureText(text) / 2, dpf(331f), t, width.toFloat())
        }
    }
    /** "Skip intro" / credits / recap (Teluma addition): at the bottom right of the bare picture during that part of an episode; OK skips it */
    private val skipIntro = TextView(act).apply {
        style(16f, 0xFF000000.toInt()); typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL); gravity = Gravity.CENTER; maxLines = 1
        text = act.getString(R.string.p_skip_intro)
        background = GradientDrawable().apply { setColor(0xFFDEE0E2.toInt()); cornerRadius = dpf(22f) }
        setPadding(dp(24), 0, dp(24), 0)
    }
    /** Appearance > Player > Clock: always-visible clock */
    private val clock = TextView(act).apply { setShadowLayer(dpf(4f), 0f, 0f, 0xFF000000.toInt()) }
    private val bar = InfoPanel()
    private val list = PlayerList(act, onPlay = { hideList(); showBar() }, onClose = { hideList() })
    private val touch = TouchControls()
    /** first row of the panel, and the channels offered while a number is typed */
    private val cards = CardStrip(act)
    private val controls = PlayControls(act)
    private val menu = MenuBar(act)
    private val popup = PlayerPopup(act)
    private val desc = GuideDescCard(act).apply { overVideo = true }
    private val stats = StatsView(act)

    private var mode = NONE
    /** info panel of another channel (CH+ / CH-): OK switches to it */
    private var bannerCh: Channel? = null
    private var bannerDesc: String? = null
    private var bannerDescFor: Program? = null
    /** panel with playback controls: the cards row has come up (Down) */
    private var shifted = false
    /** movie / episode panel: the seek bar has the focus (Up from the buttons, Left / Right on the bare picture) */
    private var seekFocus = false
    /** what the seek keys asked for since the panel opened, shown as "[+01:00]" after the times */
    private var seekShift = 0L
    /**
     * Channels: the moment the seek bar aims at (to the minute, the archive works by the minute) while its keys are
     * pressed, [SEEK_LIVE] for the live edge, 0 when none; it is played a little after the last key.
     */
    private var seekWall = 0L
    /** a seek of the bar was played: the shift stays shown until the new picture comes */
    private var seekLoading = false
    /** the bar has moved the picture into the archive since it took the focus: the reference keeps the info dimmed */
    private var seekDim = false
    private val hideRun = Runnable { hidePanel() }

    private fun updateClock() {
        val on = App.prefs.b("clock", false) && mode == NONE && !list.isOpen
        clock.visible(on)
        if (on) clock.text = Time.hm(Time.now())
    }
    private val ticker = object : Runnable {
        override fun run() {
            if (mode != NONE) { bar.invalidate(); if (mode == PANEL) syncControls() }
            // the guide of a channel not shown yet comes after the panel: its description is asked for then
            if ((mode == BANNER || mode == PANEL && panelDesc) && bannerDescFor == null) loadBannerDesc()
            touch.update()
            updateClock()
            updateSkip()
            stats.update()
            nextProgramme()
            val p = playing
            if (act.engine?.isPlaying == true && p?.channel != null && p.kind != Playing.VOD) History.tick(p.channel, if (p.kind == Playing.CATCHUP) p.program else if (p.kind == Playing.LIVE) Epg.now(p.channel) else null)
            applyChannelSettings()
            root.postDelayed(this, 500)
        }
    }

    init {
        root.addView(subs, FrameLayout.LayoutParams(-1, -1))
        root.addView(stats, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { margins(dp(24), dp(24), 0, 0) })
        root.addView(spinner, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER))
        root.addView(errorFinal, FrameLayout.LayoutParams(-1, -1))
        root.addView(errorText, FrameLayout.LayoutParams(-2, dp(44), Gravity.BOTTOM or Gravity.END).apply { margins(dp(40), 0, dp(24), dp(24)) })
        root.addView(skipIntro, FrameLayout.LayoutParams(-2, dp(44), Gravity.BOTTOM or Gravity.END).apply { margins(0, 0, dp(40), dp(48)) })
        skipIntro.visible(false)
        root.addView(bar, FrameLayout.LayoutParams(-1, -1))
        root.addView(controls, FrameLayout.LayoutParams(-1, dp(78), Gravity.TOP))
        root.addView(cards, FrameLayout.LayoutParams(-1, dp(108), Gravity.TOP))
        root.addView(menu, FrameLayout.LayoutParams(-1, dp(120), Gravity.BOTTOM))
        for (v in arrayOf<View>(controls, cards, menu)) v.visible(false)
        val activity = { restartHide() }
        controls.onActivity = activity; cards.onActivity = activity; menu.onActivity = activity
        cards.onFocusChange = { if (mode == DIGITS) { restartDigits(); bar.invalidate() } }
        root.addView(touch.root, FrameLayout.LayoutParams(-1, -1))
        root.addView(list, FrameLayout.LayoutParams(-1, -1))
        root.addView(popup.view, FrameLayout.LayoutParams(dp(PlayerPopup.W), -2, Gravity.END or Gravity.BOTTOM).apply { margins(0, dp(16), dp(16), dp(16)) })
        root.addView(desc, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { margins(0, dp(24), dp(24), 0) })
        popup.onClose = { root.requestFocus() }
        // the corner chosen by its name, left or right, in every language
        val pos = App.prefs.i("clock_pos", 0)
        //noinspection RtlHardcoded
        root.addView(clock, FrameLayout.LayoutParams(-2, -2, if (pos >= 4) Gravity.CENTER_HORIZONTAL or (if (pos == 4) Gravity.TOP else Gravity.BOTTOM)
            else (if (pos >= 2) Gravity.BOTTOM else Gravity.TOP) or (if (pos % 2 == 0) Gravity.RIGHT else Gravity.LEFT)).apply { setMargins(dp(40), dp(28), dp(40), dp(28)) })
        clock.style(floatArrayOf(16f, 20f, 26f)[App.prefs.i("clock_size", 1).coerceIn(0, 2)], T.TEXT)
        clock.alpha = floatArrayOf(0.5f, 0.75f, 1f)[App.prefs.i("clock_alpha", 1).coerceIn(0, 2)]
        touch.root.visible(false)
        root.isFocusable = true; root.defaultFocusHighlightEnabled = false
        root.isFocusableInTouchMode = true
        controls.shown = { i -> when (i) {
            // a recording has the buttons of a movie: back, play / pause, forward and restart (reference)
            PlayControls.PREV -> !isRecording && (playing?.channel != null || playing?.prev != null)
            PlayControls.NEXT -> !isRecording && (playing?.channel != null || playing?.next != null)
            PlayControls.LIVE, PlayControls.REC -> !isRecording && playing?.channel != null
            // the reference has no "watch from the start" on a live channel without catch-up
            PlayControls.RESTART -> !isLive || rewindable
            else -> true
        } }
        controls.enabled = { i ->
            val ch = playing?.channel
            // a seek of the bar on its way: the buttons already follow the moment it aims at
            val live = if (seekWall > 0) seekWall == SEEK_LIVE else isLive
            val replay = if (seekWall > 0) seekWall != SEEK_LIVE else isCatchup
            when (i) {
                // a film its server cannot give a part of
                PlayControls.RW, PlayControls.FF -> if (playing?.kind == Playing.VOD) barSeekable else if (i == PlayControls.RW) !live || rewindable else !live || seekWall == 0L && act.shifted
                // catch-up of the programme on air: there is no next one yet
                PlayControls.NEXT -> !live && !(replay && playing?.let { barProgram(it) }?.isNow(Time.now()) == true)
                PlayControls.PREV, PlayControls.RESTART -> !live || rewindable
                // the reference keeps it usable on the live picture too (it shows the info panel then)
                PlayControls.LIVE -> ch != null
                // a catch-up programme is not recorded from the player
                PlayControls.REC -> !replay
                else -> true
            }
        }
        controls.labels = { i -> when (i) { PlayControls.RESTART -> s(R.string.g_watch_start); PlayControls.LIVE -> s(R.string.ctl_live); PlayControls.REC -> s(if (recording) R.string.v_stop_recording else R.string.g_record); else -> null } }
        controls.onAction = { i -> control(i) }
    }

    private val playing get() = act.playing
    private val isLive get() = playing?.kind == Playing.LIVE
    private val s = { id: Int -> act.getString(id) }
    private val pr get() = App.prefs
    private val isCatchup get() = playing?.kind == Playing.CATCHUP
    /** a movie or an episode (not a recording): the reference gives them their own panel and menu */
    private val isFilm get() = playing?.let { it.kind == Playing.VOD && it.resumeKey?.startsWith("r:") != true } == true
    /** a recording plays from its file (seeks stay in the file) with the banner of a replay, as on the reference */
    private val isRecording get() = playing?.let { it.kind == Playing.VOD && it.resumeKey?.startsWith("r:") == true } == true
    private val back get() = App.prefs.seekBackSec * 1000L
    private val fwd get() = App.prefs.seekFwdSec * 1000L
    /** playback controls under the seek bar: on every item; the live picture opens the panel on the cards, Up brings them */
    private val playRow get() = playing != null
    /** the panel opens on the playback controls whenever the picture is not the live edge */
    private val ctrlFirst get() = !isLive || act.engine?.isPlaying == false || act.shifted || seekWall > 0

    private var lastItem: Playing? = if (fromPreview) act.playing else null

    /** a recording of the channel playing runs: red record button, red dot after the time left */
    private var recording = false
    private val recListener: () -> Unit = { checkRecording() }

    private fun checkRecording() {
        val ch = playing?.channel
        if (ch == null || playing?.kind != Playing.LIVE) { setRecording(false); return }
        Recorder.runningFor(ch.key) { r -> if (playing?.channel?.key == ch.key) setRecording(r != null) }
    }

    private fun setRecording(on: Boolean) { if (recording != on) { recording = on; controls.recording = on; bar.invalidate() } }

    override fun onShow() {
        if (recListener !in Recorder.listeners) Recorder.listeners += recListener
        if (epgListener !in Epg.listeners) Epg.listeners += epgListener
        subs.refreshStyle()
        checkRecording()
        if (popup.isOpen) popup.focus() else if (!list.isOpen && mode == NONE) root.requestFocus()
        onPlayback()
        // back from a screen laid over the player (guide, history, search): the panel only comes for a new item
        if (playing !== lastItem) { lastItem = playing; if (!list.isOpen) showBar() }
        root.removeCallbacks(ticker); root.post(ticker)
    }

    override fun onHide() { for (r in arrayOf(ticker, hideRun, itemRun, positionRun)) root.removeCallbacks(r); Epg.listeners -= epgListener }

    /** the item that showed pictures already, and since when it has been loading again (0 = it is not) */
    private var readyItem: Playing? = null
    private var bufferingSince = 0L
    private val ringLater = Runnable { onPlayback() }

    /**
     * The loading ring: at once while an item starts; when its picture freezes later (rebuffering) only after
     * [RING_DELAY_MS], as the reference does (measured: about 2 s), so that short hiccups show no ring.
     */
    private fun ringShown(p: Playing?): Boolean {
        val loading = act.buffering && act.error == null && p != null
        if (!loading) {
            bufferingSince = 0L
            if (p != null && !act.buffering && act.error == null) readyItem = p
            root.removeCallbacks(ringLater)
            return false
        }
        if (readyItem !== p) return true
        val now = android.os.SystemClock.uptimeMillis()
        if (bufferingSince == 0L) { bufferingSince = now; root.removeCallbacks(ringLater); root.postDelayed(ringLater, RING_DELAY_MS) }
        return now - bufferingSince >= RING_DELAY_MS
    }

    override fun onPlayback() {
        val p = playing
        // the picture plays again (another channel, play from elsewhere): the paused moment is over
        if (livePausedAt > 0 && p?.kind == Playing.LIVE && act.engine?.isPlaying == true) livePausedAt = 0
        if (seekLoading && seekWall == 0L && !act.buffering && act.engine?.isPlaying == true) { seekLoading = false; seekShift = 0; controls.shift = "" }
        spinner.visible(ringShown(p))
        val err = act.errorWords?.let { e ->
            val code = act.errorCode
            if (code > 0) act.getString(R.string.p_error_code, act.getString(R.string.p_error), act.getString(R.string.p_code, code))
            else act.getString(R.string.p_error_code, act.getString(R.string.p_error), e)
        }
        val retrying = err != null && p?.kind == Playing.LIVE && !act.errorFinal
        errorText.visible(retrying)
        if (retrying) errorText.text = act.getString(R.string.p_retrying, err, act.errorAttempt, 5)
        errorFinal.visible(err != null && !retrying)
        if (err != null && !retrying) { errorFinal.text = err; errorFinal.contentDescription = err; errorFinal.invalidate() }
        // a screen reader is told of what comes on once the zapping stops there, and of an error once, not at each try
        if (news.item(p?.let { it.channel?.key ?: it.resumeKey ?: it.title })) sayItem()
        if (err != null) { if (news.error(!retrying)) DrawnNodes.announce(root, if (retrying) errorText.text.toString() else err) }
        else if (!act.buffering && act.engine?.isPlaying == true) news.plays()
        subs.cues = if (act.engine?.drawsSubtitles == true) emptyList() else act.cues
        if (popup.isOpen) popup.refresh()
        bar.invalidate()
        list.refresh()
        touch.update()
        if (mode == PANEL) syncControls()
        updateSkip()
    }

    // ---- what a screen reader is told without asking

    private val news = PlayerNews()
    private val itemRun = Runnable {
        val p = playing ?: return@Runnable
        val ch = bannerCh ?: p.channel
        DrawnNodes.announce(root, if (ch == null) spoken(p.title, p.subtitle)
            else spoken(if (App.prefs.showNumbers) Repo.number(ch, p.group).toString() else null, ch.name, (if (bannerCh == null && isCatchup) p.program else Epg.now(ch))?.title))
    }
    /** the channel or the title on screen, or the one CH+ / CH- stopped at */
    private fun sayItem() { root.removeCallbacks(itemRun); root.postDelayed(itemRun, 700) }

    private val positionRun = Runnable { bar.position()?.let { DrawnNodes.announce(root, it) } }
    /** where a seek has got to; the focused seek bar says it itself */
    private fun sayPosition() {
        if (seekFocus) { bar.seeked(); return }
        root.removeCallbacks(positionRun); root.postDelayed(positionRun, 700)
    }

    // ---- skip intro, credits, recap... (Teluma addition): the Jellyfin server's segments, else the series' intro mark

    private var segFor: Playing? = null
    private var userIntro: com.thoxy.teluma.feature.IntroMark? = null
    private var serverSegs: List<com.thoxy.teluma.data.MediaSegment> = emptyList()
    private var absentSegs: Set<Int> = emptySet()
    /** an episode comes after this one, and will be played */
    private var hasNext = false
    /** the segment the button is for */
    private var skipSeg: com.thoxy.teluma.data.MediaSegment? = null
    /** the segment the button's words are for */
    private var labelFor: com.thoxy.teluma.data.MediaSegment? = null
    /** segments already skipped by themselves in this playback (seeking back into one does not skip it again) */
    private val autoSkipped = HashSet<Long>()

    /** A new movie or episode: the intro mark of its series and, for a Jellyfin item, the segments its server knows. */
    private fun loadSegments() {
        val p = playing
        if (p === segFor) return
        hasNext = isFilm && p?.next?.invoke() != null
        segFor = p; serverSegs = emptyList(); absentSegs = emptySet(); autoSkipped.clear()
        userIntro = p?.vod?.series?.let { com.thoxy.teluma.feature.VodComfort.intros.of(it) }
        if (p != null && isFilm) App.net.execute {
            val r = com.thoxy.teluma.feature.SkipSources.find(p)
            if (!r.isEmpty) App.main.post { if (segFor === p) { serverSegs = r.segments; absentSegs = r.absent; updateSkip() } }
        }
    }

    private fun updateSkip() {
        loadSegments()
        val e = act.engine
        val seg = if (isFilm && e != null && !act.buffering && act.error == null && seekTarget < 0 && e.canSeek)
            com.thoxy.teluma.feature.Skips.at(e.position, serverSegs, userIntro, absentSegs)
                // no source knows the credits: the last seconds offer the next episode all the same
                ?: e.duration.takeIf { hasNext && it > UP_NEXT_MS * 4 && e.position >= it - UP_NEXT_MS }?.let { com.thoxy.teluma.data.MediaSegment(com.thoxy.teluma.data.MediaSegment.CREDITS, it - UP_NEXT_MS, it) } else null
        // Settings > Other > VOD > skip automatically: intros, recaps, previews and ads, once each
        if (seg != null && e!!.isPlaying && (seg.type != com.thoxy.teluma.data.MediaSegment.CREDITS || seg in serverSegs) &&
            com.thoxy.teluma.feature.Skips.auto(seg, com.thoxy.teluma.feature.VodComfort.autoSkip, com.thoxy.teluma.feature.VodComfort.autoSkipCredits) && autoSkipped.add(seg.startMs)) {
            e.seekTo(com.thoxy.teluma.feature.Skips.target(seg, e.duration)); skipIntro.visible(false); return
        }
        val on = seg != null && mode == NONE && !list.isOpen && !popup.isOpen && !desc.isOpen && !touch.root.isShown
        skipSeg = seg
        if (on && seg != labelFor) { labelFor = seg; skipIntro.text = act.getString(skipLabel(seg!!)) }
        // the next episode starts by itself at the end: in how long
        if (on && nextAfterCredits(seg!!) && e!!.duration > 0) ((e.duration - e.position) / 1000).let { left -> if (left in 0..60) skipIntro.text = act.getString(R.string.ctl_next) + "  ·  " + left }
        if (skipIntro.isShown != on) {
            skipIntro.visible(on)
            if (on) DrawnNodes.announce(root, skipIntro.text.toString())
        }
    }

    /** the credits that end an episode, with autoplay of the next one on: the button goes to it (not over a scene that follows them) */
    private fun nextAfterCredits(seg: com.thoxy.teluma.data.MediaSegment) = seg.type == com.thoxy.teluma.data.MediaSegment.CREDITS && hasNext && com.thoxy.teluma.feature.Skips.last(seg, act.engine?.duration ?: 0)

    private fun skipLabel(seg: com.thoxy.teluma.data.MediaSegment): Int = when (seg.type) {
        com.thoxy.teluma.data.MediaSegment.CREDITS -> if (nextAfterCredits(seg)) R.string.ctl_next else R.string.p_skip_credits
        com.thoxy.teluma.data.MediaSegment.RECAP -> R.string.p_skip_recap
        com.thoxy.teluma.data.MediaSegment.PREVIEW -> R.string.p_skip_preview
        com.thoxy.teluma.data.MediaSegment.COMMERCIAL -> R.string.p_skip_commercial
        else -> R.string.p_skip_intro
    }

    private fun skipSegment() {
        val seg = skipSeg ?: return
        skipIntro.visible(false)
        if (nextAfterCredits(seg)) { playing?.next?.invoke()?.let { act.play(it); return } }
        act.engine?.seekTo(seg.endMs)
    }

    /** Menu bar > Intro: marks the intro of the series where the picture is, or forgets it. */
    private fun introMenu() {
        val series = playing?.vod?.series ?: return
        val marks = com.thoxy.teluma.feature.VodComfort.intros
        fun at() = act.engine?.position ?: 0L
        fun saved(m: com.thoxy.teluma.feature.IntroMark) { userIntro = m; if (m.complete) act.toast(s(R.string.p_intro_saved)); popup.refresh() }
        openPopup(s(R.string.p_intro)) {
            val m = marks.of(series)
            listOf(
                PlayerPopup.Row(PlayerPopup.TEXT, s(R.string.p_intro_start) + (m?.let { "  (" + Time.clock(it.startMs) + ")" } ?: "")) { saved(marks.markStart(series, at())) },
                PlayerPopup.Row(PlayerPopup.TEXT, s(R.string.p_intro_end) + (m?.endMs?.takeIf { it > 0 }?.let { "  (" + Time.clock(it) + ")" } ?: "")) { saved(marks.markEnd(series, at())) },
                PlayerPopup.Row(PlayerPopup.TEXT, s(R.string.p_intro_clear)) { marks.clear(series); userIntro = null; popup.refresh() },
            ) + (if (m?.complete == true && com.thoxy.teluma.feature.ApiKeys.introDb.isNotEmpty())
                listOf(PlayerPopup.Row(PlayerPopup.TEXT, s(R.string.p_intro_share)) { popup.close(); act.shareIntroMark(m) }) else emptyList()) + listOf(
                PlayerPopup.Row(PlayerPopup.NOTE, s(R.string.p_intro_note)),
            )
        }
    }

    // ---- the panels: info alone (bottom), info + seek bar + cards (OK), menu bar, number entry

    private fun timeout() = App.prefs.infoBarSec.let { if (it <= 0) 0L else it * 1000L }

    private fun restartHide(ms: Long = timeout()) {
        root.removeCallbacks(hideRun)
        // a paused picture keeps its controls
        if (ms > 0 && !(mode == PANEL && act.engine?.isPlaying == false) && !(mode == BANNER && touch.root.isShown)) root.postDelayed(hideRun, ms)
    }

    private fun setMode(m: Int) {
        mode = m
        bar.visible(m != NONE)
        cards.visible(m == PANEL && cards.items.isNotEmpty() || m == DIGITS)
        controls.visible(m == PANEL && playRow && !shifted)
        menu.visible(m == MENU)
        updateSkip()
        place()
        bar.invalidate()
        updateClock()
    }

    /** Where the pieces of the panel sit (dp of the 540 dp reference screen, from the bottom of this one). */
    private fun place() {
        val base = root.height - dpf(540f)
        // with the playback controls the cards only peek at the bottom; Down brings them up and the controls leave
        val row = mode == PANEL && playRow && !shifted
        controls.translationY = base + dpf(if (isFilm) 448f else 440f)
        controls.restartRight = isFilm
        cards.translationY = base + dpf(398f) + (if (row) dpf(104f) else 0f)
        if (mode == PANEL) controls.visible(row)
    }

    /** Info / zapping: the info panel at the bottom, with the description when the settings want it. */
    fun showBar(ms: Long = timeout()) {
        if (popup.isOpen) popup.close()
        bannerCh = null
        checkRecording()
        setMode(BANNER)
        if (list.isOpen || mode != BANNER) return
        root.requestFocus()
        loadBannerDesc()
        restartHide(ms)
    }

    /** Appearance > Player > Info panel > "description on channel change only": off, the OK panel shows it too */
    private val panelDesc get() = App.prefs.b("ip_desc", true) && !App.prefs.b("ip_desc_zap", true)

    private fun loadBannerDesc() {
        val ch = bannerCh ?: playing?.channel
        val p = if (bannerCh == null && (isCatchup || isRecording)) playing?.program else ch?.let { Epg.now(it) }
        if (p == null || ch == null || !App.prefs.b("ip_desc", true)) { bannerDesc = null; bannerDescFor = null; return }
        if (bannerDescFor?.start == p.start && bannerDescFor?.title == p.title) return
        bannerDesc = null; bannerDescFor = p
        Epg.description(ch, p) { d -> if (bannerDescFor === p) { bannerDesc = d?.takeIf { it.isNotBlank() }; bar.invalidate() } }
    }

    /** OK: the info panel with the seek bar and the cards; with playback controls when the picture is not live. */
    fun showInfo() {
        if (popup.isOpen) popup.close()
        bannerCh = null
        // already open (pause / play from its buttons): the focus stays where it is
        val again = mode == PANEL
        if (!again) { seekShift = 0; controls.shift = ""; seekFocus = false }
        buildCards()
        if (!again) shifted = !ctrlFirst
        if (cards.items.isEmpty()) shifted = false
        checkRecording()
        setMode(PANEL)
        if (panelDesc) loadBannerDesc()
        syncControls()
        if (!again || !(seekFocus || controls.hasFocus() || cards.hasFocus())) {
            if (!shifted) { controls.focusDefault(); controls.requestFocus() } else cards.requestFocus()
        }
        restartHide()
    }

    /** Menu: the bar of buttons, opened on its first one. */
    fun showControls() {
        if (popup.isOpen) popup.close()
        seekFocus = false; seekShift = 0; controls.shift = ""
        buildMenu()
        menu.focus = 0
        setMode(MENU)
        menu.requestFocus()
        restartHide()
    }

    private fun hidePanel() {
        root.removeCallbacks(hideRun); root.removeCallbacks(digitJump)
        seekFocus = false; seekShift = 0; controls.shift = ""
        digits = ""
        zapTo = null; root.removeCallbacks(zapRun)
        bannerCh = null
        setMode(NONE)
        if (!list.isOpen && !popup.isOpen && !desc.isOpen) root.requestFocus()
    }

    private fun syncControls() {
        val p = playing ?: return
        val e = act.engine
        if (controls.isShown != (playRow && !shifted) && mode == PANEL) place()
        controls.paused = e?.isPlaying == false
        // a button that can no longer be used (next at the programme on air, ...) gives the focus to play / pause
        if (!(controls.shown(controls.focus) && controls.enabled(controls.focus))) controls.focusDefault()
        val (pos, dur) = timeline(p)
        controls.position = Time.clock(pos); controls.total = if (dur > 0) Time.clock(dur) else ""
        controls.live = isLive && lateAt == 0L && e?.isPlaying == true && (seekWall == 0L || seekWall == SEEK_LIVE)
        controls.ends = if (isFilm && dur > pos && !act.isPhone) act.getString(R.string.p_ends_at, Time.hm(Time.now() + ((dur - pos) / com.thoxy.teluma.player.Playback.speed.coerceAtLeast(0.1f)).toLong())) else ""
        controls.invalidate()
    }

    /**
     * The programme of [ch] at [at]; a channel without any guide gets the hour around it, "No information", as the
     * reference fills its rows (its info panel, seek bar and next line show those hours).
     */
    private fun nowOrHour(ch: Channel, at: Long): Program? =
        Epg.now(ch, at) ?: if (Epg.of(ch, at)?.isEmpty() == true) hourOf(at) else null

    private fun hourOf(at: Long): Program {
        val h = at - Math.floorMod(at, 3_600_000L)
        return Program(h, h + 3_600_000L, s(R.string.g_no_info))
    }

    /** Position and length of what the seek bar shows: the programme for a channel, the file for a movie. */
    private fun timeline(p: Playing): Pair<Long, Long> {
        val e = act.engine
        val ch = p.channel
        if (ch != null && seekWall > 0) {
            // a seek of the bar on its way: the programme of that moment
            val at = if (seekWall == SEEK_LIVE) Time.now() else seekWall
            val prog = nowOrHour(ch, at) ?: return 0L to 0L
            return (at - prog.start) to (prog.stop - prog.start)
        }
        if (p.kind == Playing.LIVE && ch != null) {
            val at = if (lateAt > 0) lateAt else Time.now()
            val prog = nowOrHour(ch, at) ?: return 0L to 0L
            return (at - prog.start) to (prog.stop - prog.start)
        }
        val dur = if (p.kind == Playing.CATCHUP) p.program?.let { it.stop - it.start } ?: 0 else e?.duration ?: 0
        return (if (seekTarget >= 0) seekTarget else p.base + (e?.position ?: 0)) to dur
    }

    /** Start and end of the programme on the channel's seek bar (pending seek, replay, or live / paused moment). */
    private fun barProgram(p: Playing): Program? {
        val ch = p.channel ?: return null
        return when {
            seekWall == SEEK_LIVE -> nowOrHour(ch, Time.now())
            seekWall > 0 -> nowOrHour(ch, seekWall)
            p.kind == Playing.CATCHUP -> p.program
            p.kind == Playing.LIVE -> nowOrHour(ch, if (lateAt > 0) lateAt else Time.now())
            else -> null
        }
    }

    /** the episodes under the controls, for the item they were listed for */
    private var episodesFor: Playing? = null
    private var episodeCards: List<CardStrip.Item> = emptyList()
    private var episodeAt = 0

    /** An episode: those of its season, each going on where it was left; the one playing first under the focus. */
    private fun episodeCards(p: Playing): List<CardStrip.Item> {
        if (episodesFor === p) return episodeCards
        episodesFor = p
        val l = p.episodes?.invoke().orEmpty()
        episodeAt = l.indexOfFirst { it.resumeKey == p.resumeKey }.coerceAtLeast(0)
        episodeCards = if (l.size < 2) emptyList() else l.map { e ->
            CardStrip.Item(logo = e.img, name = e.title, sub = e.vod?.let { act.getString(R.string.season_episode, it.season, it.episode) } ?: "", tag = e, picture = true) {
                if (e.resumeKey == playing?.resumeKey) hidePanel() else { hidePanel(); act.play(e) }
            }
        }
        return episodeCards
    }

    /** First row of the panel: TV guide, History, the channels watched last, Clear; the season of an episode. */
    private fun buildCards() {
        val p = playing ?: return
        val l = ArrayList<CardStrip.Item>()
        if (p.channel != null) {
            l += CardStrip.Item(R.drawable.ic_view_list, s(R.string.tv_guide)) { hidePanel(); openGuide(false) }
            l += CardStrip.Item(R.drawable.ic_history, s(R.string.history)) { hidePanel(); act.push(HistoryScreen(act)) }
            val now = Time.now()
            val recent = Repo.groups.firstOrNull { it.special == Group.RECENT }?.channels.orEmpty().filter { it.key != p.channel.key }
            for (c in recent) {
                val prog = nowOrHour(c, now)
                val names = App.prefs.b("recent_names", false)
                l += CardStrip.Item(logo = c.logo, sub = (if (names) c.name else prog?.title) ?: s(R.string.g_no_info), progress = prog?.progress(now) ?: -1f,
                    tag = c, noInfo = !names && (prog == null || Epg.now(c, now) == null)) {
                    act.playChannel(c, p.group?.takeIf { g -> g.channels.any { it.key == c.key } } ?: Repo.allGroup); showBar()
                }
            }
            if (recent.isNotEmpty()) l += CardStrip.Item(R.drawable.ic_delete, s(R.string.p_clear)) { Repo.clearRecent(); buildCards(); restartHide() }
        }
        cards.items = if (isFilm) episodeCards(p) else l
        cards.focus = if (isFilm) episodeAt else 0
    }

    private fun trackLabel(type: Int, t: com.thoxy.teluma.player.Track, index: Int): String = labels.label(t, index)

    /** The menu bar: the buttons switched on in Appearance > Player > Menu, in its order (MenuButtons), then this app's own (player, reload). Those the screen has no room for go under "More", each with its name (the reference 6.0). */
    private fun buildMenu() {
        val p = playing ?: return
        val e = act.engine
        val off = s(R.string.off)
        val video = e?.tracks(Engine.TRACK_VIDEO).orEmpty()
        val audio = e?.tracks(Engine.TRACK_AUDIO).orEmpty()
        val text = e?.tracks(Engine.TRACK_TEXT).orEmpty()
        val ch = p.channel
        val b = ArrayList<MenuBar.Btn>()
        val name = { k: String -> s(MenuButtons.label(k)) }
        fun go(sc: () -> Screen) = { hidePanel(); act.push(sc()) }
        // a movie: "TV" first (back to the TV guide); no channel buttons, search or recordings (reference)
        val film = isFilm
        if (film) b += MenuBar.Btn(R.drawable.ic_tv, s(R.string.tv)) { hidePanel(); act.stopPlayback(); act.popToRoot() }
        for (k in MenuButtons.order()) {
            if (!MenuButtons.visible(k)) continue
            if (film && k in FILM_HIDDEN) continue
            when (k) {
                "search" -> b += MenuBar.Btn(R.drawable.ic_search, s(R.string.g_search), action = go { SearchScreen(act) })
                // the reference opens its list in preview mode from this button
                "channels" -> if (ch != null) b += MenuBar.Btn(R.drawable.ic_list, s(R.string.t_channel_list)) { hidePanel(); openList(false, preview = true) }
                // the reference lays the recordings over the video, like the history
                "recordings" -> b += MenuBar.Btn(R.drawable.ic_dvr, s(R.string.recordings), action = go { HistoryScreen(act, recordings = true) })
                "multiview" -> if (p.kind == Playing.LIVE && ch != null) b += MenuBar.Btn(R.drawable.ic_grid, s(R.string.km_a_multiview)) { hidePanel(); act.pop(); act.push(MultiviewScreen(act, ch)) }
                "pip" -> if (act.canPip) b += MenuBar.Btn(R.drawable.ic_pip, s(R.string.km_a_pip)) { hidePanel(); act.enterPip() }
                "video" -> b += MenuBar.Btn(R.drawable.ic_videocam, video.withIndex().firstOrNull { it.value.selected }?.let { labels.menuLabel(it.value, it.index) }
                    ?: act.video.let { v -> if (v.videoW > 0) "${v.videoW} × ${v.videoH}" else "—" }, name(k)) { trackMenu(Engine.TRACK_VIDEO) }
                "audio" -> b += MenuBar.Btn(R.drawable.ic_volume, audio.withIndex().firstOrNull { it.value.selected }?.let { labels.menuLabel(it.value, it.index) } ?: off, name(k)) { trackMenu(Engine.TRACK_AUDIO) }
                "delay" -> b += MenuBar.Btn(R.drawable.ic_offset, act.getString(R.string.ms, audioDelay), name(k)) { delayMenu() }
                "subs" -> b += MenuBar.Btn(R.drawable.ic_cc, text.withIndex().firstOrNull { it.value.selected }?.let { trackLabel(Engine.TRACK_TEXT, it.value, it.index) } ?: off, name(k)) { trackMenu(Engine.TRACK_TEXT) }
                "aspect" -> b += MenuBar.Btn(R.drawable.ic_aspect, act.resources.getStringArray(R.array.display_modes)[DISPLAY_CODES.indexOf(act.displayMode()).coerceAtLeast(0)], name(k)) { displayMenu() }
                // the stopwatch is crossed out while the timer is off
                "sleep" -> b += MenuBar.Btn(if (SleepTimer.on) R.drawable.ic_timer else R.drawable.ic_timer_off, SleepTimer.label(act), name(k)) { sleepMenu() }
                "fav" -> if (ch != null) b += MenuBar.Btn(if (ch.fav) R.drawable.ic_star else R.drawable.ic_star_border, s(if (ch.fav) R.string.g_fav_remove else R.string.g_fav_add)) { perform(Keymap.Act.FAV); val f = menu.focus; buildMenu(); menu.focus = f }
                "ch_opts" -> if (ch != null) b += MenuBar.Btn(R.drawable.ic_ch_options, s(R.string.g_ch_options)) { hidePanel(); (act.rootScreen as? GuideScreen)?.channelOptions(ch) }
                "settings" -> b += MenuBar.Btn(R.drawable.ic_settings, s(R.string.settings)) { hidePanel(); SettingsMenu(act).open() }
                "history" -> if (ch != null) b += MenuBar.Btn(R.drawable.ic_history, s(R.string.history), action = go { HistoryScreen(act) })
                "movies" -> b += MenuBar.Btn(R.drawable.ic_movie, s(R.string.movies), action = go { VodScreen(act, com.thoxy.teluma.data.Vod.MOVIE) })
                "series" -> b += MenuBar.Btn(R.drawable.ic_series, s(R.string.series), action = go { VodScreen(act, com.thoxy.teluma.data.Vod.SERIES) })
                "mylist" -> b += MenuBar.Btn(R.drawable.ic_bookmark, s(R.string.mylist), action = go { MyListScreen(act) })
                "exit" -> b += MenuBar.Btn(R.drawable.ic_back, s(R.string.t_exit)) { act.finish() }
            }
        }
        // this app's own: the player engine and "reload the stream" (the two engines are not in the reference)
        // this app's own: which device of the group serves this stream to the others
        if (act.inRelay) b += MenuBar.Btn(R.drawable.ic_cast, s(R.string.relay_choose)) { hidePanel(); act.chooseRelay() }
        // this app's own: what a device of this network plays, through its relay
        if (com.thoxy.teluma.feature.link.Link.anyToWatch) b += MenuBar.Btn(R.drawable.ic_cast, s(R.string.watch_device)) { hidePanel(); act.watchFromDevice() }
        // this app's own: the watch party (its code once in one)
        b += MenuBar.Btn(R.drawable.ic_party, com.thoxy.teluma.feature.link.Party.display() ?: s(R.string.party_title)) { hidePanel(); act.partyMenu() }
        b += MenuBar.Btn(R.drawable.ic_tv, act.engineName, s(R.string.player)) { act.switchEngine(); App.main.postDelayed({ if (mode == MENU) { val f = menu.focus; buildMenu(); menu.focus = f } }, 300) }
        // this app's own: a film or a replay faster or slower, the channel's other sources, the sound alone
        if (speedable(p)) b += MenuBar.Btn(R.drawable.ic_speed, act.speedLabel(com.thoxy.teluma.player.Playback.speed), s(R.string.m_speed)) { speedMenu() }
        if (p.kind == Playing.LIVE && ch != null) b += MenuBar.Btn(R.drawable.ic_live, s(R.string.p_sources)) { hidePanel(); act.sourcesPanel() }
        if (ch?.hasCatchup == true) b += MenuBar.Btn(R.drawable.ic_history, s(R.string.gb_title)) { hidePanel(); act.goBackPanel(ch, p.group) }
        b += MenuBar.Btn(R.drawable.ic_hide, s(R.string.p_screen_off)) { hidePanel(); act.dark.start() }
        b += MenuBar.Btn(R.drawable.ic_info, s(if (StatsView.on) R.string.on else R.string.off), s(R.string.p_stats)) { hidePanel(); perform(Keymap.Act.STATS) }
        b += MenuBar.Btn(R.drawable.ic_hide, act.incognitoLabel(), s(R.string.t_incognito)) { hidePanel(); act.incognitoPanel() }
        // an episode: where its series' intro is (Teluma addition, for Skip intro)
        if (film && act.chapters.isNotEmpty() && e?.canSeek == true) b += MenuBar.Btn(R.drawable.ic_view_list, act.chapterNow.let { if (it >= 0) act.chapterLabel(it) else "—" }, s(R.string.p_chapters)) { chapterMenu() }
        if (film && p.vod?.series != null) b += MenuBar.Btn(R.drawable.ic_next, s(R.string.p_intro)) { introMenu() }
        b += MenuBar.Btn(R.drawable.ic_reload, s(R.string.reload)) { act.playing?.let { pl ->
            val cu = pl.program; val cc = pl.channel
            if (pl.kind == Playing.CATCHUP && cu != null && cc != null) act.playCatchup(cc, cu, pl.group, pl.base + (e?.position ?: 0))
            else { if (pl.kind != Playing.LIVE) pl.startMs = e?.position ?: 0; act.play(pl) }
        } }
        lateinit var rest: List<MenuBar.Btn>
        val more = MenuBar.Btn(R.drawable.ic_more, s(R.string.m_more)) {
            openPopup(s(R.string.m_more)) {
                rest.map { x -> PlayerPopup.Row(PlayerPopup.TEXT, x.name.ifEmpty { x.label }, value = if (x.name.isEmpty()) null else ({ x.label }), icon = x.icon) { popup.close(); x.action() } }
            }
        }
        val n = menu.fitting(b, more, root.width.toFloat())
        rest = b.drop(n).filter { it.enabled }
        menu.buttons = if (rest.isEmpty()) b.take(n) else b.take(n) + more
    }

    // ---- cards at the top right (tracks, audio offset, subtitles, display mode, sleep timer)

    private fun openPopup(title: String, build: () -> List<PlayerPopup.Row>) {
        hidePanel()
        popup.open(title, build)
    }

    private fun trackMenu(type: Int) {
        val title = s(when (type) { Engine.TRACK_AUDIO -> R.string.km_a_audio_tracks; Engine.TRACK_TEXT -> R.string.km_a_subtitles; else -> R.string.km_a_video_tracks })
        openPopup(title) {
            val e = act.engine
            val tracks = e?.tracks(type).orEmpty()
            val rows = ArrayList<PlayerPopup.Row>()
            // a sound picked closes the card; the subtitles card stays for its other rows (as the reference does)
            fun pick(t: com.thoxy.teluma.player.Track?) { act.chooseTrack(type, t); if (type == Engine.TRACK_AUDIO) popup.close() }
            if (type != Engine.TRACK_VIDEO) rows += PlayerPopup.Row(PlayerPopup.RADIO, s(R.string.off), checked = tracks.none { it.selected }) { pick(null) }
            tracks.forEachIndexed { i, t -> rows += PlayerPopup.Row(PlayerPopup.RADIO, trackLabel(type, t, i), checked = t.selected) { pick(t) } }
            // Teluma additions: more volume than the stream's own, and loud and quiet passages brought closer
            if (type == Engine.TRACK_AUDIO) {
                val fx = com.thoxy.teluma.player.SoundFx
                val steps = fx.BOOSTS
                rows += PlayerPopup.Row(PlayerPopup.NOTE, s(R.string.p_snd_louder))
                rows += PlayerPopup.Row(PlayerPopup.STEPPER, h = 48, value = { act.boostLabel(fx.boost) },
                    step = { d -> fx.boost = steps[(steps.indexOf(fx.boost).coerceAtLeast(0) + d).coerceIn(0, steps.size - 1)]; act.refreshRates() })
                if (act.nightModeHere) rows += PlayerPopup.Row(PlayerPopup.SWITCH, s(R.string.p_snd_night), on = { fx.nightMode }) { fx.nightMode = !fx.nightMode; act.refreshRates() }
                playing?.takeIf { it.channel != null }?.let { p ->
                    rows += PlayerPopup.Row(PlayerPopup.NOTE, s(R.string.p_vol_channel))
                    rows += PlayerPopup.Row(PlayerPopup.STEPPER, h = 48, value = { act.offsetLabel(com.thoxy.teluma.player.Playback.volumeOffset(p)) }, step = { d -> act.stepVolumeOffset(d) })
                }
            }
            if (type == Engine.TRACK_TEXT) {
                rows += PlayerPopup.Row(PlayerPopup.NOTE, s(R.string.p_cc_note))
                rows += PlayerPopup.Row(PlayerPopup.SWITCH, s(R.string.p_cc_all), on = { App.prefs.b("cc_all", false) }) { App.prefs.setB("cc_all", !App.prefs.b("cc_all", false)); act.reapplyTracks() }
                rows += PlayerPopup.Row(PlayerPopup.SWITCH, s(R.string.p_cc_no_sdh), on = { com.thoxy.teluma.player.SdhFilter.on }) { com.thoxy.teluma.player.SdhFilter.on = !com.thoxy.teluma.player.SdhFilter.on; act.refreshRates() }
                playing?.let { p ->
                    rows += PlayerPopup.Row(PlayerPopup.NOTE, s(R.string.p_sub_delay))
                    rows += PlayerPopup.Row(PlayerPopup.STEPPER, h = 48, value = { act.getString(R.string.ms, com.thoxy.teluma.player.Playback.subtitleDelay(p)) }, step = { d -> act.stepSubtitleDelay(d) })
                    if (act.canSyncSubs) rows += PlayerPopup.Row(PlayerPopup.TEXT, act.syncLabel) { popup.close(); act.syncSubs() }
                    if (p.kind == Playing.VOD) rows += PlayerPopup.Row(PlayerPopup.TEXT, s(R.string.p_sub_file)) { popup.close(); act.pickSubtitleFile() }
                }
                rows += PlayerPopup.Row(PlayerPopup.TEXT, s(R.string.p_cc_system)) {
                    try { act.startActivity(android.content.Intent(android.provider.Settings.ACTION_CAPTIONING_SETTINGS)) } catch (_: Throwable) { act.toast(s(R.string.p_cc_system_fail)) }
                }
                // Teluma addition: with the viewer's OpenSubtitles key, subtitles of this movie / episode from there
                val ref = playing?.vod
                if (ref != null && com.thoxy.teluma.feature.ApiKeys.openSubtitles.isNotEmpty())
                    rows += PlayerPopup.Row(PlayerPopup.TEXT, s(R.string.p_subs_online)) { onlineSubs(ref) }
            }
            rows
        }
    }

    /** Online subtitles: the list opens in the card, the one picked is loaded and shown. */
    private fun onlineSubs(ref: com.thoxy.teluma.player.VodRef) {
        popup.close()
        act.searchSubtitles(ref) { hits ->
            openPopup(s(R.string.p_subs_online)) { hits.map { h -> PlayerPopup.Row(PlayerPopup.TEXT, subtitleLabel(h)) { popup.close(); act.loadSubtitle(h) } } }
        }
    }

    private fun chapterMenu() {
        openPopup(s(R.string.p_chapters)) {
            val now = act.chapterNow
            act.chapters.mapIndexed { i, c -> PlayerPopup.Row(PlayerPopup.RADIO, Time.clock(c.atMs) + "   " + act.chapterLabel(i), checked = i == now) { popup.close(); act.engine?.seekTo(c.atMs) } }
        }
    }

    private fun speedMenu() {
        openPopup(s(R.string.m_speed)) {
            SPEEDS.map { v -> PlayerPopup.Row(PlayerPopup.RADIO, act.speedLabel(v), checked = v == com.thoxy.teluma.player.Playback.speed) { act.setSpeed(v); popup.close() } }
        }
    }

    private fun chKey() = playing?.channel?.key ?: playing?.resumeKey ?: ""

    private fun displayMenu() {
        val names = act.resources.getStringArray(R.array.display_modes)
        openPopup(s(R.string.km_a_display)) {
            val cur = act.displayMode()
            val rows = ArrayList<PlayerPopup.Row>()
            DISPLAY_CODES.forEachIndexed { i, code -> rows += PlayerPopup.Row(PlayerPopup.RADIO, names[i], checked = code == cur) { App.prefs.setI("dm_" + chKey(), code); act.placeVideo() } }
            rows += PlayerPopup.Row(PlayerPopup.TEXT, s(R.string.p_apply_all)) {
                val code = act.displayMode()
                // the five modes Settings knows stay its "aspect ratio"; the others are kept beside it
                if (code <= 4) { App.prefs.aspect = code; App.prefs.setI("dm_all", -1) } else App.prefs.setI("dm_all", code)
                act.placeVideo()
            }
            rows
        }
    }

    private var audioDelay = 0
    private var settingsFor: String? = null

    /** The audio offset kept for this channel (or for all of them) goes to the engine when the channel starts. */
    private fun applyChannelSettings() {
        val p = playing ?: return
        // a new stream, or the same one on the other engine (fallback to mpv): the offset goes to the engine playing
        val k = p.url + "@" + System.identityHashCode(act.engine)
        if (settingsFor == k) return
        settingsFor = k
        audioDelay = App.prefs.i("ao_" + chKey(), App.prefs.i("ao_all", 0))
        act.engine?.setAudioDelay(audioDelay)
    }

    private fun setDelay(v: Int) {
        act.engine?.setAudioDelay(v)
        audioDelay = v
        App.prefs.setI("ao_" + chKey(), v)
    }

    private fun delayMenu() {
        openPopup(s(R.string.km_a_audio_offset)) {
            listOf(
                PlayerPopup.Row(PlayerPopup.SPACE, h = 1),
                PlayerPopup.Row(PlayerPopup.STEPPER, h = 48, value = { act.getString(R.string.ms, audioDelay) }, step = { d -> setDelay((audioDelay + d * 50).coerceIn(-5000, 5000)) }),
                PlayerPopup.Row(PlayerPopup.SPACE, h = 8),
                PlayerPopup.Row(PlayerPopup.TEXT, s(R.string.g_reset)) { setDelay(0) },
                PlayerPopup.Row(PlayerPopup.TEXT, s(R.string.p_apply_all)) { App.prefs.setI("ao_all", audioDelay) },
            )
        }
    }

    private fun sleepMenu() {
        openPopup(s(R.string.km_a_sleep)) {
            SleepTimer.choices(act).map { (label, now, pick) ->
                PlayerPopup.Row(PlayerPopup.RADIO, label, checked = now) {
                    pick()
                    // a choice closes the card and says so, as the reference does
                    popup.close()
                    act.toast(s(if (SleepTimer.on) R.string.p_sleep_on else R.string.p_sleep_off))
                }
            }
        }
    }

    /** the programme the info panel was shown for by itself, by its channel */
    private var programmeSeen: Pair<String, Long>? = null
    /** Appearance > Player > Info panel > when a new programme starts: the panel comes up for the next one on the channel. */
    private fun nextProgramme() {
        if (!App.prefs.b("ip_new_prog", false)) return
        val ch = playing?.channel?.takeIf { isLive && lateAt == 0L } ?: run { programmeSeen = null; return }
        val now = Epg.now(ch)?.start ?: return
        val was = programmeSeen
        programmeSeen = ch.key to now
        if (was != null && was.first == ch.key && now > was.second && mode == NONE && !list.isOpen && !popup.isOpen && !desc.isOpen) showBar()
    }

    // ---- overlays: channel list, TV guide, description

    private fun openList(groups: Boolean, preview: Boolean = false) {
        hidePanel()
        listPreview = preview
        list.preview = preview
        list.open(groups)
        if (preview) act.placeVideoAnimated()
    }

    private fun hideList() {
        list.close()
        if (listPreview) { listPreview = false; act.placeVideoAnimated() }
        root.requestFocus()
    }

    /** The TV guide over the video ("overlay"), with its groups column open for the "groups" actions. */
    private fun openGuide(groups: Boolean) {
        hidePanel()
        act.push(GuideScreen(act, onVideo = true).also { if (groups) it.showGroups() })
    }

    /** "Preview" mode: back to the TV guide screen under the player, where the channel plays in the preview. */
    private fun toGuide(groups: Boolean) {
        act.pop()
        if (groups) (act.top as? GuideScreen)?.showGroups()
    }

    private var descList: List<Program> = emptyList()
    private var descAt = 0

    /** Description of the programme on screen (top right); Left / Right walk through the programmes of the channel. */
    private fun showDesc(step: Int = 0) {
        val ch = playing?.channel ?: return
        if (step == 0) {
            descList = (Epg.full(ch) ?: Epg.of(ch)).orEmpty()
            val cur = if (isCatchup) playing?.program else Epg.now(ch)
            descAt = descList.indexOfFirst { it.start == cur?.start }
            if (descAt < 0) { act.toast(s(R.string.g_no_info)); return }
            hidePanel()
        } else descAt = (descAt + step).coerceIn(0, descList.size - 1)
        val p = descList.getOrNull(descAt) ?: return
        val now = Time.now()
        val airing = p.isNow(now)
        fun show(d: String?) {
            if (descList.getOrNull(descAt) !== p) return
            desc.show(p.title, Time.hm(p.start) + " — " + Time.hm(p.stop), if (airing) p.progress(now) else -1f, if (airing) act.getString(R.string.minutes, Time.minutes(p.stop - now)) else "", d)
        }
        show(null)
        Epg.description(ch, p) { show(it) }
    }

    private fun hideDesc() { desc.hide(); root.requestFocus() }

    // ---- zapping

    private fun groupChannels(): List<Channel> = playing?.group?.channels?.takeIf { it.isNotEmpty() } ?: Repo.channels

    private fun neighbour(from: Channel?, dir: Int): Channel? {
        val chs = groupChannels()
        if (chs.isEmpty()) return null
        val i = chs.indexOfFirst { it.key == from?.key }
        return chs[Math.floorMod((if (i < 0) 0 else i) + dir, chs.size)]
    }

    private fun zap(dir: Int) {
        // a recording: the channel keys bring the panel on its playback controls, no other channel (reference)
        if (isRecording) { showBar(); return }
        // a channel played from another playlist (Playback.otherSource): zapping goes on from the one chosen
        val n = neighbour(zapTo ?: playing?.let { it.fallbackOf ?: it.channel }, dir) ?: return
        val now = android.os.SystemClock.uptimeMillis()
        val quick = zapTo != null || now - zapAt < ZAP_BURST_MS
        zapAt = now
        if (!quick) { act.playChannel(n, playing?.group); showBar(); return }
        // several presses in a row, or the key held: the panel follows each one, the channel where they stop is opened.
        // Each channel passed would cost the account a connection, and the last one the time to close them
        zapTo = n
        preview(n)
        root.removeCallbacks(zapRun); root.postDelayed(zapRun, ZAP_SETTLE_MS)
    }

    /** the channel presses in a row have come to, opened once they stop ([zap]) */
    private var zapTo: Channel? = null
    private var zapAt = 0L
    private val zapRun = Runnable {
        val n = zapTo ?: return@Runnable
        zapTo = null
        if (n.key != playing?.channel?.key) act.playChannel(n, playing?.group)
        showBar()
    }

    /**
     * CH+ / CH- of a phone used as this TV's remote: the channel changes at once, as the phone has no panel to confirm
     * on. False when that key was given another action, or when something is open over the picture.
     */
    fun remoteZap(dir: Int): Boolean {
        val (key, act) = if (dir > 0) Keymap.Key.CH_UP to Keymap.Act.INFO_NEXT else Keymap.Key.CH_DOWN to Keymap.Act.INFO_PREV
        if (Keymap.player[key] != act || !isLive || popup.isOpen || desc.isOpen || list.isOpen || mode != NONE && mode != BANNER) return false
        zap(dir); return true
    }

    /** CH+ / CH-: the info panel of the next / previous channel; OK switches to it, the picture stays meanwhile. */
    private fun peek(dir: Int) {
        if (isRecording) { showBar(); return }
        preview(neighbour(bannerCh ?: playing?.let { it.fallbackOf ?: it.channel }, dir) ?: return)
    }

    /** the info panel of [n], the picture stays */
    private fun preview(n: Channel) {
        if (popup.isOpen) popup.close()
        setMode(BANNER)
        bannerCh = n.takeIf { it.key != playing?.channel?.key }
        root.requestFocus()
        loadBannerDesc()
        bar.invalidate()
        restartHide()
        sayItem()
    }

    private var digits = ""
    private val digitJump = Runnable { cards.items.getOrNull(cards.focus)?.action?.invoke() ?: hidePanel() }
    private fun restartDigits() { root.removeCallbacks(digitJump); root.postDelayed(digitJump, DIGITS_MS) }
    /** until when digits are left out: the end of a number whose channel was opened before it was all typed */
    private var digitsOff = 0L

    /** A digit: the channels whose number starts with what was typed; the first one is taken after a moment, or OK. */
    private fun digit(d: Int) {
        if (android.os.SystemClock.uptimeMillis() < digitsOff) return
        val more = mode == DIGITS
        if (!more) { if (popup.isOpen) popup.close(); digits = "" }
        digits = (digits + d).takeLast(5).trimStart('0').ifEmpty { if (d == 0) "0" else "" }
        root.removeCallbacks(hideRun)
        cards.items = digitCards()
        cards.focus = 0
        setMode(DIGITS)
        cards.requestFocus()
        restartDigits()
        // no other channel's number starts like this: nothing to wait for
        if (cards.items.size == 1) {
            digitsOff = android.os.SystemClock.uptimeMillis() + DIGITS_OFF_MS
            root.removeCallbacks(digitJump); root.postDelayed(digitJump, 250)
        }
        // the first digit moves the focus to the cards, which says the first one; the next ones only change it
        if (more) DrawnNodes.announce(root, cards.items.firstOrNull()?.name ?: digits)
    }

    /** The cards of the channels whose number starts with what was typed. */
    private fun digitCards(): List<CardStrip.Item> {
        val chs = groupChannels()
        val now = Time.now()
        val l = ArrayList<CardStrip.Item>()
        for ((i, c) in chs.withIndex()) {
            if (!(i + 1).toString().startsWith(digits)) continue
            val prog = nowOrHour(c, now)
            l += CardStrip.Item(logo = c.logo, name = "${i + 1}  ${c.name}", sub = prog?.title ?: s(R.string.g_no_info), progress = prog?.progress(now) ?: -1f, tag = c,
                noInfo = Epg.now(c, now) == null) {
                hidePanel(); act.playChannel(c, playing?.group); showBar()
            }
            if (l.size >= 30) break
        }
        return l
    }

    /** the guide of channels not shown yet arrives after their cards: their programmes are filled in then */
    private val epgListener: () -> Unit = {
        val f = cards.focus
        when (mode) {
            DIGITS -> { cards.items = digitCards(); cards.focus = f }
            PANEL -> { buildCards(); cards.focus = f }
        }
        if (mode != NONE) bar.invalidate()
    }

    // ---- keys

    private val seekPictures = SeekPictures { bar.invalidate() }
    private var seekTarget = -1L
    private val seekApply = Runnable {
        val t = seekTarget
        // catch-up: the archive is asked again from the new moment (its streams cannot be sought in)
        if (t >= 0) { val p = playing; val prog = p?.program; if (p?.kind == Playing.CATCHUP && prog != null && p.channel != null) act.playCatchup(p.channel, prog, p.group, t) else act.engine?.seekTo(t) }
        seekTarget = -1
    }

    /** Catch-up channels: watch [wall] (a past moment) from the provider archive, or live if it is now. */
    private fun jumpTo(wall: Long): Boolean {
        val p = playing ?: return false
        val ch = p.channel ?: return false
        // what is kept on disk first (no connection of the account), the provider's archive beyond it
        if (p.kind == Playing.LIVE && kept(ch, wall)) { livePausedAt = 0; return act.shiftTo(maxOf(wall, act.shiftOldest)) }
        if (!ch.hasCatchup) return false
        val now = Time.now()
        livePausedAt = 0
        if (wall >= now - 5_000) { if (p.kind != Playing.LIVE) act.playChannel(ch, p.group); return true }
        val t = wall.coerceAtLeast(now - ch.catchupDays * 86_400_000L + 60_000)
        val l = Epg.full(ch) ?: Epg.of(ch, t) ?: return false
        val prog = Epg.find(l, t) ?: return false
        act.playCatchup(ch, prog, p.group, t - prog.start)
        return true
    }

    /** Wall-clock time shown on screen in catch-up mode. */
    private fun catchupWall(): Long? {
        val p = playing ?: return null
        val prog = p.program ?: return null
        if (p.kind != Playing.CATCHUP) return null
        return prog.start + (if (seekTarget >= 0) seekTarget else p.base + (act.engine?.position ?: 0))
    }

    private var livePausedAt = 0L
    /** live, but late: the moment on screen, paused or rewound out of what is kept on disk (Playback.shiftTo); 0 at the live edge */
    private val lateAt get() = if (isLive) act.shiftWall.takeIf { it > 0 } ?: livePausedAt else livePausedAt
    /** the channel can go back: an archive of the provider, or live TV kept on disk */
    private val rewindable get() = playing?.channel?.hasCatchup == true || act.shiftOldest > 0
    /** [wall] is played from the disk; without an archive the first moment kept stands for the earlier ones */
    private fun kept(ch: Channel, wall: Long) = act.shiftOldest.let { it > 0 && (wall >= it || !ch.hasCatchup) }

    /** The seek bar of the panel can take the focus: a movie, a replay, a recording, a live channel with catch-up. */
    private val barSeekable get() = playing?.let { if (it.kind == Playing.VOD) act.engine?.canSeek != false else it.channel == null || it.kind != Playing.LIVE || rewindable } == true

    private val wallApply = Runnable {
        val t = seekWall
        seekWall = 0
        if (t == 0L) return@Runnable
        seekLoading = true
        val p = playing
        if (t == SEEK_LIVE) { val late = lateAt > 0; livePausedAt = 0; if (p?.channel != null && p.kind != Playing.LIVE) act.playChannel(p.channel, p.group) else if (late) act.toLive() }
        else jumpTo(t)
        showSeek()
    }

    /**
     * Left / Right on the focused seek bar. A channel moves through its archive like the reference: the shift adds up
     * while the keys are pressed (the bar and the info show the programme of that moment, dimmed), it crosses into the
     * programmes before and after, stops at the start of the catch-up window and at live, then plays.
     */
    private fun barSeek(delta: Long) {
        val p = playing ?: return
        val ch = p.channel
        if (ch == null || p.kind == Playing.VOD) { seek(delta); return }
        if (!rewindable) return
        val now = Time.now()
        val from = when {
            seekWall == SEEK_LIVE -> now
            seekWall > 0 -> seekWall
            p.kind == Playing.CATCHUP -> catchupWall() ?: return
            lateAt > 0 -> lateAt
            else -> now
        }
        val atLive = seekWall == SEEK_LIVE || seekWall == 0L && isLive && lateAt == 0L
        if (delta > 0 && atLive) return
        val first = now - ch.catchupDays * 86_400_000L + 60_000
        var t = from + delta
        // the disk plays any moment, the archive works by the minute
        val disk = p.kind == Playing.LIVE && kept(ch, t)
        if (!disk) t -= Math.floorMod(t, 60_000L)
        val target = if (t >= now - 5_000) SEEK_LIVE else if (disk) t.coerceAtLeast(act.shiftOldest) else t.coerceAtLeast(first - Math.floorMod(first, 60_000L) + 60_000)
        if (target == seekWall) return
        seekWall = target; seekDim = true
        root.removeCallbacks(seekApply); seekTarget = -1
        seekShift += delta
        controls.shift = "[" + (if (seekShift < 0) "-" else "+") + Time.clock(kotlin.math.abs(seekShift)) + "]"
        root.removeCallbacks(wallApply); root.postDelayed(wallApply, 600)
        showSeek()
    }

    /** Movie panel: the focus on the seek bar (the buttons lose theirs) or back on the buttons. */
    private fun focusSeek(on: Boolean) {
        seekFocus = on; seekDim = false
        if (on) root.requestFocus() else controls.requestFocus()
        controls.invalidate(); bar.invalidate(); restartHide()
    }

    /** The panel that shows a seek: the controls when they are open, else the info panel. */
    private fun showSeek() { if (mode == PANEL) { restartHide(); syncControls(); bar.invalidate() } else showInfo(); sayPosition() }

    private var toldAt = 0L
    /** Said once, not at each repeat of a held key. */
    private fun cannotSeek() {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - toldAt > 4_000) act.toast(s(R.string.p_no_seek))
        toldAt = now
    }

    private fun seek(deltaMs: Long) {
        val p = playing
        val prog = p?.program
        if (p?.kind == Playing.CATCHUP && prog != null && p.channel?.hasCatchup == true) {
            // time-shift: moving out of the programme switches to the neighbour programme, or back to live
            val wall = (catchupWall() ?: return) + deltaMs
            if (wall < prog.start || wall >= prog.stop || wall >= Time.now() - 5_000) {
                root.removeCallbacks(seekApply); seekTarget = -1
                jumpTo(wall); showSeek(); return
            }
        }
        val e = act.engine ?: return
        if (p?.kind == Playing.VOD && !e.canSeek) { showInfo(); cannotSeek(); return }
        val dur = if (p?.kind == Playing.CATCHUP && prog != null) prog.stop - prog.start else e.duration
        val base = if (seekTarget >= 0) seekTarget else (p?.base ?: 0) + e.position
        seekTarget = (base + deltaMs).coerceIn(0, if (dur > 1000) dur - 1000 else Long.MAX_VALUE)
        root.removeCallbacks(seekApply); root.postDelayed(seekApply, 450)
        if (isFilm) {
            // what the seek really gains: it stops at both ends of the film
            seekShift += seekTarget - base
            controls.shift = "[" + (if (seekShift < 0) "-" else "+") + Time.clock(kotlin.math.abs(seekShift)) + "]"
        }
        showSeek()
    }

    /** Rewinds a live channel into its archive (the "live" variants of the seek keys, and the controls). */
    private fun rewindLive(ms: Long) {
        // kept on disk: the presses add up, as on the seek bar
        if (act.shiftOldest > 0) { barSeek(-ms); return }
        val at = (if (livePausedAt > 0) livePausedAt else Time.now()) - ms
        if (jumpTo(at)) showSeek() else showBar()
    }

    /** Buttons of the playback controls. */
    private fun control(i: Int) {
        val p = playing ?: return
        val ch = p.channel
        when (i) {
            PlayControls.PLAY -> togglePause()
            PlayControls.RW -> if (isLive) rewindLive(back) else seek(-back)
            PlayControls.FF -> if (isLive) rewindLive(-fwd) else seek(fwd)
            // an episode: the one before it, or this one from the start for the first
            PlayControls.PREV -> if (ch == null) { p.prev?.let { pv -> pv()?.let { act.play(it) } ?: act.engine?.seekTo(0) } } else {
                // the start of this programme first, the one before when already there
                val prog = if (isCatchup) p.program else nowOrHour(ch, if (lateAt > 0) lateAt else Time.now())
                val pos = if (isCatchup) p.base + (act.engine?.position ?: 0) else if (lateAt > 0 && prog != null) lateAt - prog.start else 60_000L
                if (prog != null) { if (pos > 10_000) toStart(ch, prog, p.group) else jumpTo(((Epg.full(ch) ?: Epg.of(ch, prog.start))?.let { Epg.find(it, prog.start - 1) } ?: prog).let { if (it === prog) prog.start - 60_000 else it.start }); showSeek() }
            }
            PlayControls.NEXT -> if (ch != null && isCatchup) { p.program?.let { jumpTo(it.stop + 1000) }; showSeek() } else p.next?.invoke()?.let { act.play(it) }
            PlayControls.RESTART -> perform(Keymap.Act.RESTART)
            PlayControls.LIVE -> if (ch != null) { livePausedAt = 0; if (!isLive) act.playChannel(ch, p.group) else if (act.shiftWall > 0) act.toLive() else act.engine?.resume(); showBar() }
            PlayControls.REC -> perform(Keymap.Act.REC)
        }
    }

    /** [prog] from its start: from the disk when it is there whole (or there is nothing else), else from the archive. */
    private fun toStart(ch: Channel, prog: Program, g: Group?) {
        if (isLive && kept(ch, prog.start)) jumpTo(prog.start) else { livePausedAt = 0; act.playCatchup(ch, prog, g) }
    }

    private fun okKey(k: Int) = k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER || k == KeyEvent.KEYCODE_NUMPAD_ENTER

    override fun onKey(e: KeyEvent): Boolean {
        val k = e.keyCode
        if (popup.isOpen) { if (k == KeyEvent.KEYCODE_MENU) { popup.close(); return true }; return false }
        if (desc.isOpen) {
            when (k) {
                KeyEvent.KEYCODE_DPAD_LEFT -> showDesc(-1)
                KeyEvent.KEYCODE_DPAD_RIGHT -> showDesc(1)
                else -> { val key = Keymap.player.keyOf(k); if (key != null && Keymap.player[key] == Keymap.Act.DESC && e.repeatCount == 0) hideDesc() }
            }
            return true
        }
        if (list.isOpen) return list.key(e)
        if (mode == NONE && skipIntro.isShown && okKey(k)) { if (e.repeatCount == 0) skipSegment(); keys.cancel(); return true }
        // the keys added by hand, then the ones of some remotes that have one meaning only
        if (mode != DIGITS) (Keymap.player.extra(k) ?: when (k) {
            KeyEvent.KEYCODE_CAPTIONS -> Keymap.Act.SUBTITLES
            KeyEvent.KEYCODE_LAST_CHANNEL -> Keymap.Act.RECENT_CH
            KeyEvent.KEYCODE_BOOKMARK -> Keymap.Act.FAV
            KeyEvent.KEYCODE_MEDIA_AUDIO_TRACK -> Keymap.Act.AUDIO_TRACKS
            else -> null
        })?.let { a -> if (e.repeatCount == 0) { if (mode != NONE) hidePanel(); keys.cancel(); perform(a) }; return true }
        val digitKey = k in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9
        if (mode == DIGITS) {
            if (digitKey) { if (e.repeatCount == 0) digit(k - KeyEvent.KEYCODE_0); return true }
            if (k == KeyEvent.KEYCODE_DPAD_UP || k == KeyEvent.KEYCODE_DPAD_DOWN || k == KeyEvent.KEYCODE_MENU) { hidePanel(); return true }
            restartDigits()
            return false
        }
        if (mode == PANEL || mode == MENU) {
            keys.cancel()
            if (mode == PANEL && isFilm) {
                // the reference: seek bar above the buttons, the menu bar under them
                when (k) {
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        if (shifted) { shifted = false; place(); controls.focusDefault(); controls.requestFocus(); bar.invalidate(); restartHide() }
                        else if (!seekFocus && barSeekable) focusSeek(true) else restartHide()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (seekFocus) focusSeek(false)
                        // an episode: those of its season first
                        else if (!shifted && cards.items.isNotEmpty()) { shifted = true; cards.requestFocus(); place(); bar.invalidate(); restartHide() }
                        else showControls()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> if (seekFocus) {
                        seek(if (Rtl.key(k) == KeyEvent.KEYCODE_DPAD_LEFT) -back * accel(e) else fwd * accel(e)); return true
                    }
                    KeyEvent.KEYCODE_MENU -> { showControls(); return true }
                }
                if (seekFocus && okKey(k)) return true
            } else if (mode == PANEL) {
                // the reference: the cards, the playback controls above them (Up), the menu bar under them (Down)
                val onCards = cards.hasFocus()
                when (k) {
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        if (onCards || shifted) {
                            shifted = false; place()
                            if (isLive || !controls.enabled(controls.focus)) controls.focusDefault()
                            controls.requestFocus(); bar.invalidate(); restartHide()
                        } else if (!seekFocus && barSeekable) focusSeek(true) else restartHide()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (seekFocus) focusSeek(false)
                        else if (!onCards && cards.items.isNotEmpty()) { shifted = true; cards.requestFocus(); place(); bar.invalidate(); restartHide() } else showControls()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> if (seekFocus) {
                        barSeek(if (Rtl.key(k) == KeyEvent.KEYCODE_DPAD_LEFT) -back * accel(e) else fwd * accel(e)); return true
                    }
                    KeyEvent.KEYCODE_MENU -> { showControls(); return true }
                }
                if (seekFocus && okKey(k)) return true
            } else if (k == KeyEvent.KEYCODE_DPAD_UP && isFilm) { showInfo(); return true }
            else if (k == KeyEvent.KEYCODE_DPAD_UP || k == KeyEvent.KEYCODE_MENU) { hidePanel(); return true }
            else if (k == KeyEvent.KEYCODE_DPAD_DOWN) return true
            if (digitKey || okKey(k) || k == KeyEvent.KEYCODE_DPAD_LEFT || k == KeyEvent.KEYCODE_DPAD_RIGHT) return false
            // any other key does what it does on the bare player
            hidePanel()
        }
        // the info panel of another channel is on screen: OK goes there
        if (bannerCh != null && mode == BANNER && okKey(k)) {
            if (e.repeatCount == 0) { val c = bannerCh; hidePanel(); if (c != null) { act.playChannel(c, playing?.group); showBar() } }
            return true
        }
        if (isLive && digitKey) { if (e.repeatCount == 0) digit(k - KeyEvent.KEYCODE_0); return true }
        if (seekKey(e)) return true
        when (k) {
            KeyEvent.KEYCODE_MEDIA_PAUSE -> { if (act.engine?.isPlaying == true) togglePause(); return true }
            KeyEvent.KEYCODE_MEDIA_PLAY -> { if (act.engine?.isPlaying == false) togglePause(); return true }
            KeyEvent.KEYCODE_MEDIA_NEXT -> { if (isLive) zap(1) else playing?.next?.invoke()?.let { act.play(it) }; return true }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { if (isLive) zap(-1); return true }
        }
        val key = Keymap.player.keyOf(k) ?: return false
        return keys.down(key, e)
    }

    /**
     * Settings > Remote control > Seeking options: while watching catch-up (or a movie), RW/FF/Pause,
     * Left/Right and Down/Up seek instead of their mapped action; on live catch-up channels RW / Left / Down
     * rewind into the archive.
     */
    private fun seekKey(e: KeyEvent): Boolean {
        // the seek bar is never mirrored: the Left and Right of the remote, not those of a right-to-left interface
        val k = Rtl.key(e.keyCode)
        val vod = playing?.kind == Playing.VOD
        when (k) {
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> if (vod || isCatchup && pr.rwFfCatchup) { filmSeekPanel(); seek(pr.i("jump_ff", 10) * 1000L * accel(e)); return true }
                else if (isLive && pr.rwLive && lateAt > 0 && act.shiftOldest > 0) { rewindLive(-pr.i("jump_ff", 10) * 1000L * accel(e)); return true }
            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                val rw = pr.i("jump_rw", 10) * 1000L
                if (vod || isCatchup && pr.rwFfCatchup) { filmSeekPanel(); seek(-rw * accel(e)); return true }
                if (isLive && pr.rwLive && rewindable) { rewindLive(rw * accel(e)); return true }
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> if (vod || isCatchup && pr.rwFfCatchup) { togglePause(); return true }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                // a movie: the first Left / Right opens the panel on its seek bar, without seeking
                if (isFilm) { filmSeekPanel(); return true }
                if (vod || isCatchup && pr.leftRightCatchup) { seek(-back * accel(e)); return true }
                if (isLive && pr.leftRightCatchup && pr.leftLive && rewindable) { rewindLive(back * accel(e)); return true }
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (isFilm) { filmSeekPanel(); return true }
                if (vod || isCatchup && pr.leftRightCatchup) { seek(fwd * accel(e)); return true }
                if (isLive && pr.leftRightCatchup && pr.leftLive && lateAt > 0 && act.shiftOldest > 0) { rewindLive(-fwd * accel(e)); return true }
            }
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (isCatchup && pr.upDownCatchup) { seek(fwd * accel(e)); return true }
                if (vod) { showInfo(); return true }
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (isCatchup && pr.upDownCatchup) { seek(-back * accel(e)); return true }
                if (isLive && pr.upDownCatchup && pr.downLive && rewindable) { rewindLive(back * accel(e)); return true }
                if (vod) { showInfo(); return true }
            }
        }
        return false
    }

    /** A movie: the panel with the focus on its seek bar (seek keys on the bare picture). */
    private fun filmSeekPanel() { if (!isFilm) return; if (mode != PANEL) showInfo(); if (!barSeekable) { cannotSeek(); return }; if (shifted) { shifted = false; place() }; focusSeek(true) }

    /** Remote keys mapped in Settings > Remote control > Player. */
    private val keys = Keymap.Presser(Keymap.player) { a, _ -> perform(a) }

    private fun perform(a: Keymap.Act) {
        val p = playing
        val ch = p?.channel
        when (a) {
            Keymap.Act.IGNORE -> {}
            Keymap.Act.GUIDE_OV -> openGuide(false)
            Keymap.Act.GUIDE_GROUPS_OV -> openGuide(true)
            Keymap.Act.GUIDE_PV -> toGuide(false)
            Keymap.Act.GUIDE_GROUPS_PV -> toGuide(true)
            Keymap.Act.LIST_OV -> openList(false)
            Keymap.Act.LIST_GROUPS_OV -> openList(true)
            Keymap.Act.LIST_PV -> openList(false, preview = true)
            Keymap.Act.LIST_GROUPS_PV -> openList(true, preview = true)
            Keymap.Act.DESC -> showDesc()
            // the reference opens the same panel for both ("configuration panel" = the cards row under the info)
            Keymap.Act.INFO_CTRL, Keymap.Act.CTRL -> showInfo()
            // a second Info keeps the panel (and its time)
            Keymap.Act.INFO -> showBar()
            Keymap.Act.MENU -> showControls()
            Keymap.Act.NEXT_CH -> zap(1)
            Keymap.Act.PREV_CH -> zap(-1)
            Keymap.Act.RECENT_CH -> recentChannel()
            Keymap.Act.INFO_NEXT -> peek(1)
            Keymap.Act.INFO_PREV -> peek(-1)
            Keymap.Act.VOL_UP -> volume(android.media.AudioManager.ADJUST_RAISE)
            Keymap.Act.VOL_DOWN -> volume(android.media.AudioManager.ADJUST_LOWER)
            Keymap.Act.MUTE -> volume(android.media.AudioManager.ADJUST_TOGGLE_MUTE)
            Keymap.Act.PLAY_PAUSE -> togglePause()
            Keymap.Act.STOP -> { act.pop(); act.stopPlayback() }
            Keymap.Act.RESTART -> if (ch != null && (ch.hasCatchup || rewindable)) {
                val prog = if (isCatchup) p.program else nowOrHour(ch, if (lateAt > 0) lateAt else Time.now())
                if (prog != null) { toStart(ch, prog, p.group); showSeek() }
            } else if (p?.kind == Playing.VOD) act.engine?.seekTo(0)
            // already live: the reference shows the info panel
            Keymap.Act.LIVE -> if (ch != null && (!isLive || act.engine?.isPlaying == false || lateAt > 0)) control(PlayControls.LIVE) else showBar()
            Keymap.Act.SEARCH -> act.push(SearchScreen(act))
            Keymap.Act.HISTORY -> act.push(HistoryScreen(act))
            Keymap.Act.MOVIES -> act.push(VodScreen(act, com.thoxy.teluma.data.Vod.MOVIE))
            Keymap.Act.SERIES -> act.push(VodScreen(act, com.thoxy.teluma.data.Vod.SERIES))
            Keymap.Act.RECORDINGS -> act.push(HistoryScreen(act, recordings = true))
            Keymap.Act.MYLIST -> act.push(MyListScreen(act))
            // the same key stops the recording of this channel when one runs
            Keymap.Act.REC -> if (ch != null) Recorder.runningFor(ch.key) { r ->
                if (r == null) act.recordNow(ch, Epg.now(ch))
                else act.confirm2(s(R.string.p_stop_rec_q), null, s(R.string.v_stop), s(R.string.v_cancel)) { Recorder.stop(r.id) }
            }
            // the multi-view takes the place of the player, its stream moves into the first screen
            Keymap.Act.MULTIVIEW -> if (p?.kind == Playing.LIVE && ch != null) { hidePanel(); act.pop(); act.push(MultiviewScreen(act, ch)) }
            Keymap.Act.PIP -> if (act.canPip) act.enterPip()
            Keymap.Act.VIDEO_TRACKS -> trackMenu(Engine.TRACK_VIDEO)
            Keymap.Act.AUDIO_TRACKS -> trackMenu(Engine.TRACK_AUDIO)
            Keymap.Act.SUBTITLES -> trackMenu(Engine.TRACK_TEXT)
            Keymap.Act.AUDIO_OFFSET -> delayMenu()
            Keymap.Act.DISPLAY -> displayMenu()
            Keymap.Act.SLEEP -> sleepMenu()
            Keymap.Act.STATS -> { StatsView.on = !StatsView.on; stats.update() }
            Keymap.Act.INCOGNITO -> act.incognitoPanel()
            Keymap.Act.SOURCES -> if (isLive && ch != null) act.sourcesPanel()
            Keymap.Act.SCREEN_OFF -> act.dark.start()
            Keymap.Act.NEXT_GROUP -> zapGroup(1)
            Keymap.Act.PREV_GROUP -> zapGroup(-1)
            Keymap.Act.SHIFT_BACK -> shiftBy(-SHIFT_STEP_MS)
            Keymap.Act.SHIFT_FWD -> shiftBy(SHIFT_STEP_MS)
            Keymap.Act.CH_OPTIONS -> ch?.let { (act.rootScreen as? GuideScreen)?.channelOptions(it) }
            Keymap.Act.FAV -> ch?.let { Repo.toggleFav(it); act.toast(act.getString(if (it.fav) R.string.g_fav_added else R.string.g_fav_removed)) }
            Keymap.Act.SETTINGS -> SettingsMenu(act).open()
            Keymap.Act.BACK -> act.goBack()
            Keymap.Act.EXIT -> act.finish()
            else -> {}
        }
    }

    private fun recentChannel() {
        val rec = Repo.groups.firstOrNull { it.special == Group.RECENT }?.channels.orEmpty()
        val c = rec.firstOrNull { it.key != playing?.channel?.key } ?: return
        act.playChannel(c, playing?.group?.takeIf { g -> g.channels.any { it.key == c.key } } ?: Repo.groups.firstOrNull { it.special == Group.ALL })
        showBar()
    }

    /** The first channel of the next or previous group that has any (the groups as the lists show them). */
    private fun zapGroup(dir: Int) {
        if (!isLive) { showBar(); return }
        val all = Repo.shownGroups().filter { !it.isHeader && it.channels.isNotEmpty() }
        if (all.size < 2) return
        val i = all.indexOfFirst { it.key == playing?.group?.key && it.pl == playing?.group?.pl }
        val g = all[Math.floorMod((if (i < 0) 0 else i) + dir, all.size)]
        act.playChannel(g.channels.first(), g); showBar()
        act.toast(Repo.groupLabel(g))
    }

    /** Live TV kept on disk, or a film: [ms] back or forward. */
    private fun shiftBy(ms: Long) {
        val e = act.engine ?: return
        if (isLive) {
            if (act.shiftOldest == 0L) { showBar(); return }
            val at = (act.shiftWall.takeIf { it > 0 } ?: Time.now()) + ms
            act.shiftTo(maxOf(at, act.shiftOldest)); showBar()
        } else if (isFilm) { e.seekTo((e.position + ms).coerceAtLeast(0)); showBar() }
        else playing?.let { p -> val c = p.channel; val prog = p.program; if (c != null && prog != null) { act.playCatchup(c, prog, p.group, (p.base + e.position + ms).coerceAtLeast(0)); showBar() } }
    }

    private fun volume(dir: Int) {
        act.getSystemService(android.media.AudioManager::class.java)
            ?.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, dir, android.media.AudioManager.FLAG_SHOW_UI)
    }

    // the info panel alone counts too: Back closes it first, as on the reference
    internal val overlayOpen get() = list.isOpen || popup.isOpen || desc.isOpen || mode != NONE || touch.root.isShown

    override fun onBackKey(e: KeyEvent): Boolean {
        if (overlayOpen) { if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) keys.cancel(); return false }
        return if (e.action == KeyEvent.ACTION_DOWN) keys.down(Keymap.Key.BACK, e) else keys.up(Keymap.Key.BACK, e)
    }

    override fun onKeyUp(e: KeyEvent): Boolean {
        // the info panel alone does not hold the keys: a short press waiting for its key up still acts
        if (overlayOpen && !(mode == BANNER && !list.isOpen && !popup.isOpen && !desc.isOpen && !touch.root.isShown)) return false
        val key = Keymap.player.keyOf(e.keyCode) ?: return false
        return keys.up(key, e)
    }

    private fun accel(e: KeyEvent) = when { e.repeatCount > 30 -> 6; e.repeatCount > 12 -> 3; else -> 1 }

    private fun togglePause() {
        val en = act.engine ?: return
        val ch = playing?.channel
        // kept on disk: it goes on from there, however long the pause
        if (isLive && act.shiftOldest > 0) {
            livePausedAt = 0
            if (en.isPlaying) act.pausePlayback() else act.resumePlayback()
            showInfo(); touch.update(); return
        }
        if (isLive && ch != null && ch.hasCatchup) {
            // pause live: on resume, continue from the archive where we stopped
            if (en.isPlaying) { en.pause(); livePausedAt = Time.now(); showInfo() }
            else {
                val at = livePausedAt; livePausedAt = 0
                if (at > 0 && Time.now() - at > 3_000 && jumpTo(at)) { showInfo(); return }
                en.resume(); showInfo()
            }
            touch.update(); return
        }
        // live without catch-up: the times stop with the picture, play goes on from where it stopped
        if (isLive) livePausedAt = if (en.isPlaying) Time.now() else 0
        if (en.isPlaying) en.pause() else en.resume()
        showInfo()
        touch.update()
    }

    override fun onBack(): Boolean {
        if (popup.isOpen) { popup.close(); return true }
        if (desc.isOpen) { hideDesc(); return true }
        if (list.isOpen) { if (!list.back()) hideList(); return true }
        if (touch.root.isShown) { touch.root.visible(false); hidePanel(); return true }
        if (mode != NONE) { hidePanel(); return true }
        if (playing?.kind == Playing.VOD) act.stopPlayback()
        return false
    }

    fun options() = showControls()

    override fun onDestroy() {
        Recorder.listeners -= recListener
        Epg.listeners -= epgListener
        list.close(); seekPictures.close()
        for (r in arrayOf(digitJump, zapRun, seekApply, wallApply, hideRun, ticker)) root.removeCallbacks(r)
    }

    private fun toggleTouchControls() {
        if (touch.root.isShown) { touch.root.visible(false); hidePanel() }
        else { touch.root.visible(true); touch.update(); showBar(0) }
    }

    // ---- info panel: top line, the block of the programme, the seek bar, the typed number

    @SuppressLint("ViewConstructor")
    private inner class InfoPanel : DrawnView(act) {
        private val shadeTop = Paint()
        private val shadeBottom = Paint()
        private val shadeText = Paint()
        private val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        private val tGroup = tp(16f, 0xFFFFFFFF.toInt())
        private val tDate = tp(18f, 0xFFFFFFFF.toInt())
        private val tTitle = tp(22f, 0xFFFFFFFF.toInt()).apply { typeface = medium }
        private val tLine = tp(14f, 0xFFC4C5C6.toInt())
        private val tName = tp(14f, 0xFFFFFFFF.toInt(), true)
        /**
         * The number of the channel: [Repo.number] scans its group (up to 20,000 channels) and the panel draws twice a
         * second. Kept for the channel, the group and the lists of Repo it was counted in (all replaced, never
         * changed in place, when the lists are rebuilt), counted again when one of them is another instance.
         */
        private var numCh: Channel? = null
        private var numGroup: Group? = null
        private var numGroups: List<Group>? = null
        private var numChannels: List<Channel>? = null
        private var numVal = 0
        private fun number(ch: Channel, g: Group?): Int {
            val gs = Repo.groups; val cs = Repo.channels
            if (ch !== numCh || g !== numGroup || gs !== numGroups || cs !== numChannels) {
                numVal = Repo.number(ch, g); numCh = ch; numGroup = g; numGroups = gs; numChannels = cs
            }
            return numVal
        }
        private val tBadge = tp(10.5f, 0xFF1B1E21.toInt(), true)
        private val tNext = tp(16f, 0xFFC4C5C6.toInt())
        private val tDesc = tp(14f, 0xFFC4C5C6.toInt())
        private val tDigits = tp(32f, 0xFFFFFFFF.toInt())
        private val barBg = fill(0xFF666666.toInt())
        private val barAvail = fill(0xFFAAAAAA.toInt())
        private val filmBg = fill(0x80FFFFFF.toInt())
        private val barFg = fill(0)
        private val knob = fill(0)
        private val mini = fill(0)
        /** the logo sits on a soft rounded plate, and "Next" in a pill: the same look as the guide's header */
        private val plate = fill(0x1FFFFFFF)
        private val nextBg = fill(0x1AFFFFFF)
        private val tNextL = tp(15f, 0xFFFFFFFF.toInt()).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
        private val tBubble = tp(15f, 0xFF000000.toInt()).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
        private val bubbleBg = fill(0xFFE0E2E4.toInt())
        private val miniBg = fill(0x59FFFFFF)
        private val recDot = fill(REC_RED)
        private val badgeBg = fill(0xD9B8BBBE.toInt())
        private val bmpP = Paint(Paint.FILTER_BITMAP_FLAG)
        private val dst = Rect()
        private val icCu = act.getDrawable(R.drawable.ic_history)
        private val icMore = act.getDrawable(R.drawable.ic_expand_more)
        private val recRing = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = 0xFFC4C5C6.toInt() }
        private val recFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFC4C5C6.toInt() }
        private val dateFormat = java.text.SimpleDateFormat("EEE d MMM", java.util.Locale.getDefault())
        private var descLayout: StaticLayout? = null
        private var descText: String? = null

        override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
            shadeTop.shader = android.graphics.LinearGradient(0f, 0f, 0f, dpf(110f), T.ui(0xB3000000.toInt()), 0, android.graphics.Shader.TileMode.CLAMP)
            shadeBottom.shader = android.graphics.LinearGradient(0f, h * 0.4f, 0f, h.toFloat(), 0, T.ui(0xF2000000.toInt()), android.graphics.Shader.TileMode.CLAMP)
            // under the text of the panels: dark enough from its first line for a bright picture
            shadeText.shader = android.graphics.LinearGradient(0f, h * 0.3f, 0f, h.toFloat(), intArrayOf(0, T.ui(0xB3000000.toInt()), T.ui(0xF2000000.toInt())), floatArrayOf(0f, 0.42f, 1f), android.graphics.Shader.TileMode.CLAMP)
            descLayout = null; descText = null
        }

        override fun onDraw(c: Canvas) { paint(c); nodes.drawn() }

        /** the seek bar's middle as last drawn */
        private var seekY = 0f
        private val words by lazy { com.thoxy.teluma.util.SpokenCanvas() }

        /** For a screen reader: what the panel says, as one text, then the seek bar. */
        private val nodes = DrawnNodes(this, object : DrawnItems {
            override fun ids() = when { mode == NONE || playing == null -> emptyList(); hasBar -> listOf(TEXT, SEEK); else -> listOf(TEXT) }
            override fun box(id: Int, out: RectF): Boolean {
                if (id !in ids()) return false
                if (id == TEXT) out.set(0f, 0f, width.toFloat(), if (hasBar) seekY - dpf(16f) else height.toFloat())
                else out.set(dpf(16f), seekY - dpf(16f), width - dpf(16f), seekY + dpf(16f))
                return true
            }
            override fun label(id: Int): String {
                if (id == SEEK) return act.getString(R.string.sr_position)
                paint(words)
                return words.take()
            }
            // the keys of the seek bar go through the screen
            override val hasKeys get() = seekFocus && hasBar
            override val current get() = if (seekFocus) SEEK else -1
            override fun canClick(id: Int) = id == SEEK
            override fun enabled(id: Int) = id == TEXT || barSeekable
            override fun click(id: Int, long: Boolean) { if (!seekFocus) focusSeek(true) }
            override fun state(id: Int) = if (id == SEEK) position() else null
            override fun range(id: Int) = if (id == SEEK) playing?.let { p -> timeline(p).let { (pos, dur) -> barShare(pos, dur) } } ?: 0f else null
            override fun adjust(id: Int, dir: Int): Boolean {
                barSeek(if (dir < 0) -back else fwd)
                root.removeCallbacks(positionRun) // the bar being read says it itself
                return true
            }
        })
        private val hasBar get() = mode == PANEL

        /** the seek bar in words: at live, or how far in the programme or the film */
        fun position(): String? {
            val p = playing ?: return null
            val atLive = seekWall == SEEK_LIVE || seekWall == 0L && isLive && lateAt == 0L
            val (pos, dur) = timeline(p)
            return spoken(if (atLive) act.getString(R.string.ctl_live) else null, spokenPosition(act, pos, dur))
        }

        fun seeked() = nodes.changed(SEEK)

        private fun paint(c: Canvas) {
            val p = playing ?: return
            if (mode == NONE) return
            val w = width.toFloat(); val h = height.toFloat()
            val base = h - dpf(540f)
            c.drawRect(0f, 0f, w, dpf(110f), shadeTop)
            if (mode == PANEL && (shifted || !isFilm) || mode == BANNER && !isFilm) c.drawRect(0f, h * 0.3f, w, h, shadeText) else c.drawRect(0f, h * 0.4f, w, h, shadeBottom)
            val pad = dpf(if (act.isPhone) 16f else 40f)
            val now = Time.now()
            val prefs = App.prefs
            // Appearance > Player > Info panel: group name, time, date
            // the group of the channel itself (the reference shows it whatever list the channel was picked in)
            if (prefs.b("ip_group", true) && !isFilm) c.textAt(p.channel?.let { ch -> Repo.groupOf(ch)?.let { Repo.groupLabel(it) } } ?: p.group?.let { Repo.groupLabel(it) } ?: p.subtitle ?: "", pad, dpf(21.25f), tGroup, w / 2)
            // an episode: its series, beside the time as the group of a channel
            else if (isFilm) p.subtitle?.let { c.textAt(it, pad, dpf(21.25f), tGroup, w * 0.6f) }
            if (prefs.b("ip_time", true)) c.textRight((if (prefs.b("ip_date", true)) dateFormat.format(java.util.Date(now)) + ", " else "") + Time.hm(now), w - pad, dpf(20.25f), tDate)
            if (isFilm && (mode == BANNER || mode == PANEL)) { film(c, base, pad); return }
            when (mode) {
                BANNER -> {
                    val other = bannerCh
                    val d = bannerDesc?.takeIf { prefs.b("ip_desc", true) }
                    // a recording has no "next" line: its block sits that much lower (reference)
                    info(c, base + dpf(if (d != null) 402f else 444f) + (if (other == null && isRecording) dpf(27f) else 0f), pad, other ?: p.channel, other == null, d)
                }
                PANEL -> {
                    val row = playRow && !shifted
                    val d = if (panelDesc) bannerDesc else null
                    val top = base + dpf(if (row) 332f else 296f) - (if (d != null) dpf(43f) else 0f) + (if (isRecording) dpf(13f) else 0f)
                    // the reference dims the info while a seek of the bar is on its way
                    val dim = seekWall > 0 || seekFocus && seekDim && !(isLive && lateAt == 0L)
                    if (dim) c.saveLayerAlpha(0f, top - dpf(40f), w, top + dpf(140f), 128)
                    info(c, top, pad, p.channel, true, d)
                    if (dim) c.restore()
                    val (pos0, dur) = timeline(p)
                    // to the minute while the seek is on its way, as the archive plays it
                    val pos = if (seekWall > 0 && seekWall != SEEK_LIVE) pos0 - Math.floorMod(pos0, 60_000L) else pos0
                    val y = base + dpf(if (row) 430f else 388f)
                    seekY = y
                    val x1 = w - pad
                    val fx = { v: Long -> pad + (x1 - pad) * (if (dur > 0) (v.toFloat() / dur).coerceIn(0f, 1f) else 0f) }
                    // reference: 3 dp, 6 dp with the focus; grey #666, the archive up to now #AAA, the part watched blue;
                    // the knob white on a replay, light blue at live
                    val th = dpf(if (seekFocus) 3f else 1.5f)
                    c.round(pad, y - th, x1, y + th, th, barBg)
                    val pg = barProgram(p)
                    val liveEdge = seekWall == SEEK_LIVE || seekWall == 0L && isLive && lateAt == 0L
                    // the time of a video goes from left to right in every language
                    c.upright(0f, w) {
                        if (pg != null && p.channel != null && rewindable && !liveEdge) c.round(pad, y - th, fx(minOf(now, pg.stop) - pg.start), y + th, th, barAvail)
                        barFg.color = EpgGrid.ACCENT
                        c.round(pad, y - th, fx(pos), y + th, th, barFg)
                        knob.color = if (liveEdge) EpgGrid.ACCENT_LIGHT else 0xFFFFFFFF.toInt()
                        // the knob comes with the focus (the reference 6.0)
                        if (seekFocus) c.drawCircle(fx(pos), y, dpf(8f), knob)
                    }
                    if (seekFocus && pg != null && p.channel != null) bubble(c, fx(pos), y, if (liveEdge) act.getString(R.string.ctl_live) else Time.hm(pg.start + pos))
                    if (cards.isShown && !row) c.drawIcon(icMore, w / 2 - dpf(14f), base + dpf(504f), dpf(28f), 0xFF9E9FA0.toInt())
                }
                DIGITS -> {
                    c.textAt(digits, pad, base + dpf(374.5f), tDigits, w / 2)
                    (cards.items.getOrNull(cards.focus)?.tag as? Channel)?.let { ch -> Epg.now(ch, now)?.let { pg ->
                        c.textAt(Time.hm(pg.start) + " — " + Time.hm(pg.stop) + "   " + pg.title, pad, base + dpf(518.75f), tGroup, w - pad * 2)
                    } }
                }
            }
        }

        /**
         * A movie or an episode (reference): its title alone at the left and the media badges at the right, on the
         * bottom line; with the panel, that line goes above the seek bar (which can take the focus), the buttons
         * under it and a chevron for the menu bar.
         */
        private fun film(c: Canvas, base: Float, pad: Float) {
            val p = playing ?: return
            val w = width.toFloat()
            val panel = mode == PANEL
            // the episodes have come up: the title and the bar make room for them
            val up = if (panel && shifted) dpf(49.75f) else 0f
            val cy = base + dpf(if (panel) 405.5f else 509f) - up
            val bw = badgesWidth()
            c.textAt(p.title, pad, cy, tTitle, w - pad * 2 - bw - dpf(16f))
            // the moment over the knob takes their place while the bar has the focus
            if (!(panel && seekFocus)) badges(c, w - pad - bw, cy + dpf(1f), w - pad)
            if (!panel) return
            val (pos, dur) = timeline(p)
            val y = base + dpf(437.75f) - up
            seekY = y
            val f = if (dur > 0) (pos.toFloat() / dur).coerceIn(0f, 1f) else 0f
            val th = dpf(if (seekFocus) 3f else 1.5f)
            barFg.color = EpgGrid.ACCENT; knob.color = EpgGrid.ACCENT_LIGHT
            c.round(pad, y - th, w - pad, y + th, th, filmBg)
            c.upright(0f, w) {
                c.round(pad, y - th, pad + (w - pad * 2) * f, y + th, th, barFg)
                chapterMarks(dur).let { m -> for (at in m) { val x = pad + (w - pad * 2) * at; c.drawRect(x - dpf(1f), y - th - dpf(1.5f), x + dpf(1f), y + th + dpf(1.5f), if (at <= f) markPast else mark) } }
                if (seekFocus) c.drawCircle(pad + (w - pad * 2) * f, y, dpf(8f), knob)
            }
            if (seekFocus && dur > 0) bubble(c, pad + (w - pad * 2) * f, y, Time.clock(pos))
            if (seekTarget >= 0 || seekFocus && seekShift != 0L) seekPictures.at(p.url, pos)?.let { picture(c, it, pad + (w - pad * 2) * f, y - dpf(if (seekFocus) 52f else 56f)) }
            if (!cards.isShown || shifted) c.drawIcon(icMore, w / 2 - dpf(14f), base + dpf(504f), dpf(28f), 0xFF9E9FA0.toInt())
        }

        /** The film at the moment aimed at, over the knob at [x] (from the left in every language), its foot at [bottom]. */
        private fun picture(c: Canvas, b: android.graphics.Bitmap, x: Float, bottom: Float) {
            val pw = dpf(224f); val ph = pw * b.height / b.width
            val l = (x - pw / 2).coerceIn(dpf(16f), (width - dpf(16f) - pw).coerceAtLeast(dpf(16f)))
            c.upright(0f, width.toFloat()) {
                c.round(l - dpf(2f), bottom - ph - dpf(2f), l + pw + dpf(2f), bottom + dpf(2f), dpf(8f), pictureEdge)
                val save = c.save()
                pictureClip.rewind(); pictureClip.addRoundRect(l, bottom - ph, l + pw, bottom, dpf(6f), dpf(6f), android.graphics.Path.Direction.CW)
                c.clipPath(pictureClip)
                pictureBox.set(l, bottom - ph, l + pw, bottom)
                c.picture(b, null, pictureBox, pictureSmooth)
                c.restoreToCount(save)
            }
        }
        /** the chapters on the bar, worked out once for a film */
        private var marksOf: List<com.thoxy.teluma.player.Chapter> = emptyList()
        private var marksDur = 0L
        private var marks = FloatArray(0)
        private fun chapterMarks(dur: Long): FloatArray {
            val l = act.chapters
            if (l !== marksOf || dur != marksDur) { marksOf = l; marksDur = dur; marks = com.thoxy.teluma.player.Chapters.marks(l, dur) }
            return marks
        }
        private val mark = fill(0xFFFFFFFF.toInt())
        private val markPast = fill(0xCC000000.toInt())
        private val pictureClip = android.graphics.Path()
        private val pictureBox = RectF()
        private val pictureEdge = fill(0xE6FFFFFF.toInt())
        private val pictureSmooth = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)

        /** The moment the seek bar is at, over its knob at [x] (from the left in every language). */
        private fun bubble(c: Canvas, x: Float, y: Float, text: String) {
            val bw = tBubble.measureText(text) + dpf(20f)
            val l = (x - bw / 2).coerceIn(dpf(16f), (width - dpf(16f) - bw).coerceAtLeast(dpf(16f))).let { if (Rtl.flipped) width - it - bw else it }
            c.round(l, y - dpf(44f), l + bw, y - dpf(16f), dpf(14f), bubbleBg)
            c.textAt(text, l + dpf(10f), y - dpf(30f), tBubble, bw)
        }

        /** The block of a channel: logo, title of the programme, its times and the channel, the description, what comes next. */
        private fun info(c: Canvas, top: Float, pad: Float, ch: Channel?, own: Boolean, d: String?) {
            val p = playing ?: return
            val w = width.toFloat()
            val right = w - pad
            val blockH = dpf(if (d != null) 122f else 80f)
            var x = pad
            // a recording: the logo sits 13 dp higher than in the middle of the block (reference)
            val logoUp = if (own && isRecording) dpf(13f) else 0f
            if (!act.isPhone) {
                val lt = top + (blockH - dpf(80f)) / 2 - logoUp
                c.round(x, lt, x + dpf(124f), lt + dpf(80f), dpf(14f), plate)
                logo(c, ch?.logo ?: p.img, x + dpf(10f), lt + dpf(8f), dpf(104f), dpf(64f)); x += dpf(144f)
            }
            val now = Time.now()
            // a seek of the bar on its way: the programme of that moment, as a replay unless it is the live edge
            val pend = own && ch != null && seekWall > 0
            val catchup = own && (if (pend) seekWall != SEEK_LIVE else p.kind == Playing.CATCHUP)
            val live = ch != null && !catchup && (!own || p.kind == Playing.LIVE || pend)
            // a recording: its programme, times, the record mark and the length of the file, no programme after it
            val rec = own && !pend && isRecording && p.program != null
            val at = if (own && lateAt > 0 && !pend) lateAt else now
            val prog = if (catchup) (if (pend) nowOrHour(ch!!, seekWall) else p.program) else if (live) nowOrHour(ch!!, at) else if (rec) p.program else null
            val next = if (rec) null else if (ch != null && prog != null) (Epg.full(ch) ?: Epg.of(ch, prog.stop))?.let { l -> if (l.isEmpty() && live) hourOf(prog.stop) else l.firstOrNull { it.start >= prog.stop } }
                else if (live) Epg.next(ch!!, now) else null
            c.textAt(if (live || catchup || rec) prog?.title ?: act.getString(R.string.g_no_info) else p.title, x, top + dpf(15.25f), tTitle, right - x)
            var lx = x
            val ly = top + dpf(45.5f)
            if (prog != null) {
                val t = Time.hm(prog.start) + " — " + Time.hm(prog.stop)
                c.textAt(t, lx, ly, tLine, dpf(200f)); lx += tLine.measureText(t) + dpf(12f)
                if (rec) {
                    recRing.strokeWidth = dpf(1.25f)
                    c.drawCircle(lx + dpf(7f), ly, dpf(6.25f) - dpf(0.625f), recRing); c.drawCircle(lx + dpf(7f), ly, dpf(1.75f), recFill); lx += dpf(26f)
                    val m = act.getString(R.string.minutes, Time.minutes(act.engine?.duration ?: 0L))
                    c.textAt(m, lx, ly, tLine, dpf(100f)); lx += tLine.measureText(m) + dpf(20f)
                } else if (catchup) {
                    c.drawIcon(icCu, lx, ly - dpf(7f), dpf(14f), 0xFFC4C5C6.toInt()); lx += dpf(26f)
                    val m = act.getString(R.string.minutes, Time.minutes(prog.stop - prog.start))
                    c.textAt(m, lx, ly, tLine, dpf(100f)); lx += tLine.measureText(m) + dpf(20f)
                } else {
                    mini.color = EpgGrid.ACCENT
                    c.round(lx, ly - dpf(2f), lx + dpf(64f), ly + dpf(2f), dpf(2f), miniBg)
                    c.round(lx, ly - dpf(2f), lx + dpf(64f) * prog.progress(at), ly + dpf(2f), dpf(2f), mini)
                    lx += dpf(76f)
                    val m = act.getString(R.string.minutes, Time.minutes(prog.stop - at))
                    c.textAt(m, lx, ly, tLine, dpf(100f)); lx += tLine.measureText(m)
                    if (own && recording) { c.drawCircle(lx + dpf(19.5f), ly, dpf(6.5f), recDot); lx += dpf(26f) }
                    lx += dpf(20f)
                }
            }
            if (ch != null) {
                if (App.prefs.showNumbers && !rec) { val n = number(ch, p.group).toString(); c.textAt(n, lx, ly, tName, dpf(60f)); lx += tName.measureText(n) + dpf(8f) }
                c.textAt(ch.name, lx, ly, tName, right - lx); lx += tName.measureText(ch.name) + dpf(20f)
            } else if (p.subtitle != null) { c.textAt(p.subtitle, lx, ly, tName, dpf(400f)); lx += tName.measureText(p.subtitle) + dpf(20f) }
            if (own) badges(c, lx, ly, right)
            var ny = top + dpf(72.5f)
            if (d != null) {
                val tw = (right - x).toInt().coerceAtLeast(1)
                if (d != descText || descLayout?.width != tw) {
                    descText = d
                    descLayout = StaticLayout.Builder.obtain(d, 0, d.length, tDesc, tw).setMaxLines(2).setEllipsize(android.text.TextUtils.TruncateAt.END).build()
                }
                c.save(); c.translate(x, top + dpf(60f)); descLayout?.drawUpright(c); c.restore()
                ny = top + dpf(111f)
            }
            if (next != null) {
                // "Next", its times and its title in a soft pill, as the guide's header shows it
                val lbl = act.getString(R.string.m_next)
                val t = Time.hm(next.start) + " — " + Time.hm(next.stop)
                val lw = tNextL.measureText(lbl); val tw = tLine.measureText(t)
                val titleW = minOf(tNext.measureText(next.title), right - x - lw - tw - dpf(64f))
                val nx0 = x - dpf(2f)
                c.round(nx0, ny - dpf(11.5f), nx0 + dpf(14f) + lw + dpf(12f) + tw + dpf(12f) + titleW + dpf(14f), ny + dpf(11.5f), dpf(11.5f), nextBg)
                var nx = x + dpf(12f)
                c.textAt(lbl, nx, ny, tNextL, lw + 1f); nx += lw + dpf(12f)
                c.textAt(t, nx, ny + dpf(0.5f), tLine, tw + 1f); nx += tw + dpf(12f)
                c.textAt(next.title, nx, ny, tNext, titleW)
            }
        }

        /** The badges: quality (a movie: its resolution, as the reference shows it), frame rate, sound. */
        private fun badgeList(): List<String> {
            if (!App.prefs.b("ip_media", true)) return emptyList()
            val rate = if (App.prefs.b("ip_bitrate", false)) act.engine?.bitsPerSecond?.takeIf { it > 0 }?.let { "%.1f Mbps".format(it / 1e6) } else null
            return formatBadges() + listOfNotNull(rate)
        }

        private fun formatBadges(): List<String> {
            return act.engine?.badges().orEmpty().let { l ->
                val v = act.video
                when {
                    l.isEmpty() -> l
                    isFilm -> listOfNotNull(if (v.videoW > 0) "${v.videoW}x${v.videoH}" else null) + l.drop(1)
                    App.prefs.b("ip_resolution", false) -> listOfNotNull(if (v.videoW > 0) "${v.videoW}×${v.videoH}" else null) + l.drop(1)
                    else -> l
                }
            }
        }

        private fun badgesWidth(): Float = badgeList().let { l -> if (l.isEmpty()) 0f else l.sumOf { (tBadge.measureText(it) + dpf(9f)).toDouble() }.toFloat() + dpf(8f) * (l.size - 1) }

        private fun badges(c: Canvas, x0: Float, cy: Float, right: Float) {
            var x = x0
            val l = badgeList()
            for (b in l) {
                val bw = tBadge.measureText(b) + dpf(9f)
                if (x + bw > right) break
                c.round(x, cy - dpf(7.5f), x + bw, cy + dpf(7.5f), dpf(3f), badgeBg)
                c.textAt(b, x + dpf(4.5f), cy, tBadge, bw)
                x += bw + dpf(8f)
            }
        }

        private fun logo(c: Canvas, url: String?, l: Float, t: Float, w: Float, h: Float) {
            val b = App.images.get(url, w.toInt(), h.toInt(), this) ?: return
            val sc = minOf(w / b.width, h / b.height)
            val bw = b.width * sc; val bh = b.height * sc
            dst.set((l + (w - bw) / 2).toInt(), (t + (h - bh) / 2).toInt(), (l + (w + bw) / 2).toInt(), (t + (h + bh) / 2).toInt())
            c.picture(b, null, dst, bmpP)
        }
    }

    // ---- touch controls (phones, tablets)

    private inner class TouchControls {
        val root = FrameLayout(act)
        private val title = TextView(act).apply { style(17f, T.TEXT, true); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        private val playBtn = icon(R.drawable.ic_pause, 64)
        private val seekBar = SeekBar(act).apply {
            progressTintList = ColorStateList.valueOf(T.ACCENT); thumbTintList = ColorStateList.valueOf(T.TEXT)
            max = 1000
            contentDescription = act.getString(R.string.sr_position)
            setAccessibilityDelegate(SeekWords { bar.position() ?: "" })
            layoutDirection = View.LAYOUT_DIRECTION_LTR // the time of a video, and the buttons around it, in every language
        }
        private val prevBtn = icon(R.drawable.ic_prev, 52)
        private val nextBtn = icon(R.drawable.ic_next, 52)
        private var dragging = false

        private fun icon(res: Int, size: Int) = ImageView(act).apply {
            setImageResource(res); imageTintList = ColorStateList.valueOf(T.TEXT)
            setPadding(dp(10), dp(10), dp(10), dp(10)); isClickable = true; isFocusable = false
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x55000000) }
            layoutParams = LinearLayout.LayoutParams(dp(size), dp(size)).apply { setMargins(dp(18), 0, dp(18), 0) }
        }

        init {
            root.setBackgroundColor(0x55000000)
            root.setOnClickListener { toggleTouchControls() }
            val topBar = LinearLayout(act).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(8), dp(8), dp(8))
            }
            val back = icon(R.drawable.ic_back, 48).apply { background = null; contentDescription = act.getString(R.string.km_k_back);setOnClickListener { if (playing?.kind == Playing.VOD) act.stopPlayback(); act.pop() } }
            val list = icon(R.drawable.ic_list, 48).apply { background = null; contentDescription = act.getString(R.string.ctl_channels);setOnClickListener { openList(false) } }
            val more = icon(R.drawable.ic_more, 48).apply { background = null; contentDescription = act.getString(R.string.ctl_more);setOnClickListener { options() } }
            topBar.addView(back)
            topBar.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
            topBar.addView(list); topBar.addView(more)
            root.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
            val center = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; layoutDirection = View.LAYOUT_DIRECTION_LTR }
            center.addView(prevBtn); center.addView(playBtn); center.addView(nextBtn)
            root.addView(center, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
            root.addView(seekBar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { setMargins(dp(8), 0, dp(8), dp(if (act.isPhone) 110 else 130)) })
            playBtn.setOnClickListener { togglePause() }
            prevBtn.setOnClickListener { if (isLive) zap(-1) else seek(-10_000) }
            nextBtn.setOnClickListener { if (isLive) zap(1) else seek(30_000) }
            seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, v: Int, fromUser: Boolean) {
                    if (fromUser) { val d = act.engine?.duration ?: 0; if (d > 0) {
                        seekTarget = d * v / 1000; bar.invalidate()
                        // moved by a screen reader or a keyboard: no finger to wait for
                        if (!dragging) { root.removeCallbacks(seekApply); root.postDelayed(seekApply, 450) }
                    } }
                }
                override fun onStartTrackingTouch(s: SeekBar) { dragging = true }
                override fun onStopTrackingTouch(s: SeekBar) { dragging = false; root.removeCallbacks(seekApply); seekApply.run() }
            })
        }

        fun update() {
            if (!root.isShown) return
            val p = playing
            title.text = p?.channel?.name ?: p?.title ?: ""
            val e = act.engine
            playBtn.setImageResource(if (e?.isPlaying == false) R.drawable.ic_play else R.drawable.ic_pause)
            prevBtn.setImageResource(if (isLive) R.drawable.ic_prev else R.drawable.ic_rewind)
            nextBtn.setImageResource(if (isLive) R.drawable.ic_next else R.drawable.ic_forward)
            playBtn.contentDescription = s(if (e?.isPlaying == false) R.string.ctl_play else R.string.ctl_pause)
            prevBtn.contentDescription = if (isLive) s(R.string.wz_back) else act.getString(R.string.m_rewind, 10)
            nextBtn.contentDescription = if (isLive) s(R.string.m_next) else act.getString(R.string.m_forward, 30)
            val d = e?.duration ?: 0
            seekBar.visible(!isLive && d > 0)
            if (!dragging && d > 0) seekBar.progress = ((e?.position ?: 0) * 1000 / d).toInt()
        }
    }

    companion object {
        /** a picture that froze shows the loading ring this long after (reference, measured) */
        private const val RING_DELAY_MS = 2_000L
        /** the end of an episode that offers the next one, when nothing says where its credits start */
        private const val UP_NEXT_MS = 20_000L
        /** two presses closer than this are presses in a row; the channel opens once none came for [ZAP_SETTLE_MS] */
        private const val ZAP_BURST_MS = 300L
        private const val ZAP_SETTLE_MS = 200L
        /** digits typed: the first channel offered opens after this long without another one */
        private const val DIGITS_MS = 1_800L
        private const val DIGITS_OFF_MS = 1_200L
        /** menu bar buttons the reference leaves out for a movie */
        private val FILM_HIDDEN = setOf("search", "channels", "recordings", "multiview", "fav", "ch_opts", "history")
        private const val NONE = 0
        /** [seekWall] at the live edge */
        private const val SEEK_LIVE = Long.MAX_VALUE
        private const val BANNER = 1
        private const val PANEL = 2
        private const val MENU = 3
        private const val DIGITS = 4
        /** the two parts of the info panel for a screen reader */
        private const val TEXT = 0
        private const val SEEK = 1
        /** display modes in the order of the reference list (Normal, Full, Zoom, Zoom - 2.35:1, Reduced, 4:3, 16:9, 2.35:1) as VideoFrame modes */
        val DISPLAY_CODES = intArrayOf(0, 2, 1, 5, 6, 4, 3, 7)
        /** a press of the timeshift actions */
        private const val SHIFT_STEP_MS = 30_000L
    }
}
