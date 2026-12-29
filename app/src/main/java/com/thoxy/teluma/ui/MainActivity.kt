package com.thoxy.teluma.ui

import android.app.Activity
import android.app.PictureInPictureParams
import android.app.UiModeManager
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Group
import com.thoxy.teluma.data.Program
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.feature.BackgroundPlayback
import com.thoxy.teluma.feature.MediaControls
import com.thoxy.teluma.feature.Recorder
import com.thoxy.teluma.feature.Reminders
import com.thoxy.teluma.player.Afr
import com.thoxy.teluma.player.Engine
import com.thoxy.teluma.player.Playback
import com.thoxy.teluma.player.Playing
import com.thoxy.teluma.player.VideoFrame
import com.thoxy.teluma.util.DrawnView
import com.thoxy.teluma.util.Rtl
import com.thoxy.teluma.util.T
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.margins
import com.thoxy.teluma.util.style
import com.thoxy.teluma.util.visible

class MainActivity : Activity(), Playback.Host {
    lateinit var root: FrameLayout; private set
    lateinit var video: VideoFrame; private set
    private lateinit var screens: ScreensFrame
    /** touch interface: the channel playing on, in a corner of the other sections */
    private var mini: MiniPlayer? = null
    private val miniRect = Rect()
    private lateinit var overlay: FrameLayout
    private lateinit var status: TextView
    private val stack = ArrayList<Screen>()
    private val panels = ArrayList<SidePanel>()
    /** The panel that has the keys: the last one opened over the screen on top (panels of screens below are hidden). */
    private fun activePanel(): SidePanel? = panels.lastOrNull()?.takeIf { it.owner === top }
    internal val panelsActive get() = activePanel() != null

    var isTv = false; private set
    var isPhone = false; private set

    /** live channel stopped when a screen without video opened, restarted when the guide is back */
    private var suspendedLive: Playing? = null
    private var suspendedOnStop: Playing? = null

    val top: Screen? get() = stack.lastOrNull()
    /** the home screen under everything (the TV guide on TV and tablets) */
    val rootScreen: Screen? get() = stack.firstOrNull()
    var isResumedNow = false; private set

    override fun onResume() {
        super.onResume(); isResumedNow = true; current = this
        // what the other linked devices asked while this was not on screen (new devices, rights)
        linkShowPending()
        askPending()
        com.thoxy.teluma.feature.Updater.onResume(this) // self-update check (Teluma only), see feature/Updater.kt
        showWoken()
    }
    override fun onPause() { super.onPause(); isResumedNow = false }
    /** between onStart and onStop (visible, picture-in-picture included) */
    var isStartedNow = false; private set

    override fun attachBaseContext(newBase: android.content.Context) = super.attachBaseContext(com.thoxy.teluma.util.Lang.wrap(newBase))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // opened again by the system, or from the recent apps: the link or the reminder it once started with was followed then
        if (savedInstanceState != null || (intent?.flags ?: 0) and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) intent = Intent()
        pickFor = savedInstanceState?.getString("pick_for")
        // before the first view is made: each looks at it once
        Rtl.init(this)
        window.decorView.layoutDirection = if (Rtl.on) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        Rtl.follow(window.decorView)
        detectMode()
        keepAwake()
        root = FrameLayout(this).apply { setBackgroundColor(T.BG) }
        video = VideoFrame(this).apply { visibility = View.GONE }
        screens = ScreensFrame(this)
        overlay = FrameLayout(this)
        status = TextView(this).apply {
            style(13f, T.TEXT2)
            background = GradientDrawable().apply { setColor(T.PANEL_SOLID); cornerRadius = dp(8).toFloat() }
            setPadding(dp(14), dp(8), dp(14), dp(8))
            visibility = View.GONE
        }
        root.addView(video, FrameLayout.LayoutParams(0, 0))
        root.addView(screens, FrameLayout.LayoutParams(-1, -1))
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        if (!isTv) mini = MiniPlayer(this, screens).also { root.addView(it.view, root.indexOfChild(overlay), FrameLayout.LayoutParams(0, 0)) }
        root.addView(status, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply { margins(0, 0, dp(24), dp(20)) })
        setContentView(root)
        applyMargins()
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> root.post { placeVideo() } }
        if (Build.VERSION.SDK_INT >= 30) {
            // edge-to-edge (target 35+): keep phone screens clear of the status and navigation bars
            screens.setOnApplyWindowInsetsListener(insetsPad)
            overlay.setOnApplyWindowInsetsListener(insetsPad)
        }
        if (!isTv) arrange()
        if (isTv) immersive(true)

        Repo.statusListeners += statusListener
        current = this
        MediaControls.current = controls
        Reminders.presenter = { r -> isResumedNow.also { if (it) showReminder(r) } }
        Reminders.scheduleAll(this)
        Recorder.scheduleAll(this)
        com.thoxy.teluma.feature.Downloads.start(this)
        // linked devices (feature/link): the group's ways, and what this screen does when it speaks
        linkStart()
        Repo.load(App.prefs.playlistId) { start() }
        // the last channel will start on its own: the player is built while the playlist loads, not after it, and once the
        // first frame is drawn (posted from before that frame's draw, it runs after it), so the window does not wait for it
        if (App.prefs.autoplay && App.prefs.termsAccepted && App.prefs.playlistId >= 0 && App.prefs.lastChannel.isNotEmpty() && (isTv || isTablet))
            root.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    root.viewTreeObserver.removeOnPreDrawListener(this)
                    App.main.post { if (!isDestroyed && isStartedNow) playback.warm() }
                    return true
                }
            })
    }

    private val statusListener: () -> Unit = { showStatus() }

    private val insetsPad = View.OnApplyWindowInsetsListener { v, ins ->
        if (Build.VERSION.SDK_INT >= 30) {
            val b = ins.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            v.setPadding(b.left, b.top, b.right, b.bottom)
        }
        ins
    }

    // ---- touch interface (phones and tablets, see docs/mobile.md): the navigation around the screens

    private var nav: MobileNav? = null
    private var tvBar: TvNowBar? = null
    /** rail | (screens over the bottom bar): the touch interface's frame, padded clear of the system bars */
    private var body: LinearLayout? = null

    /**
     * Puts the screens in the frame of the interface in use: straight in the root for TV, inside the navigation for
     * phones and tablets (called again when Appearance > Layout changes).
     */
    private fun arrange() {
        // Android 8-10 say nothing of the keyboard in the insets ([body] listens to them): there the window makes room for it
        com.thoxy.teluma.util.Compat.keyboardRoom(window, resize = !isTv)
        (screens.parent as? android.view.ViewGroup)?.removeView(screens)
        body?.let { root.removeView(it) }
        body = null; nav = null
        if (isTv) {
            mini?.let { it.hide(); root.removeView(it.view) }; mini = null
            screens.setOnApplyWindowInsetsListener(insetsPad)
            overlay.setOnApplyWindowInsetsListener(insetsPad); overlay.requestApplyInsets()
            root.addView(screens, 1, FrameLayout.LayoutParams(-1, -1))
            (status.layoutParams as FrameLayout.LayoutParams).bottomMargin = dp(20)
            screens.requestApplyInsets()
            return
        }
        screens.setOnApplyWindowInsetsListener(null)
        screens.setPadding(0, 0, 0, 0)
        if (mini == null) mini = MiniPlayer(this, screens).also { root.addView(it.view, root.indexOfChild(overlay), FrameLayout.LayoutParams(0, 0)) }
        val n = MobileNav(this).also { it.build() }
        // the panels reach the edges of the screen and keep clear of the system bars themselves ([sysBars])
        overlay.setOnApplyWindowInsetsListener(null); overlay.setPadding(0, 0, 0, 0)
        val col = BarsColumn(this)
        col.addView(screens, LinearLayout.LayoutParams(-1, 0, 1f))
        // a channel that goes on playing, on a phone held upright: its bar over the navigation
        mini?.let { m -> (m.bar.parent as? android.view.ViewGroup)?.removeView(m.bar); col.addView(m.bar, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(8), dp(4), dp(8), dp(8)) }) }
        // what a TV of the group plays, and its remote (above the navigation, on the sections only)
        val tv = TvNowBar(this).also { tvBar = it }
        col.addView(tv, LinearLayout.LayoutParams(-1, -2).apply { val m = dp(8); setMargins(m, m / 2, m, m / 2) })
        col.addView(n.bar, LinearLayout.LayoutParams(-1, -2))
        val b = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        b.addView(n.rail, LinearLayout.LayoutParams(-2, -1))
        b.addView(col, LinearLayout.LayoutParams(0, -1, 1f))
        // the keyboard takes its room from the bottom: forms keep their buttons above it
        b.setOnApplyWindowInsetsListener { _, ins ->
            if (Build.VERSION.SDK_INT >= 30) {
                val i = ins.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                sysBars.set(i.left, i.top, i.right, i.bottom)
                keyboard = ins.getInsets(WindowInsets.Type.ime()).bottom
                padBars(); relayoutPanels()
            }
            ins
        }
        frame = col
        root.addView(b, 1, FrameLayout.LayoutParams(-1, -1))
        (status.layoutParams as FrameLayout.LayoutParams).bottomMargin = dp(88)
        body = b; nav = n
        n.show(false)
        b.requestApplyInsets()
    }

    /** the room of the system bars and of a cut-out, and the height of the keyboard (touch interface) */
    val sysBars = Rect()
    private var keyboard = 0
    private var frame: BarsColumn? = null

    /**
     * Edge to edge: the navigation (and the bar of a page, [barColor]) goes on under the system bars, what is read or
     * touched stays clear of them. The bottom bar leaves its place to the keyboard.
     */
    private fun padBars() {
        val n = nav ?: return; val c = frame ?: return
        val b = sysBars
        n.typing = keyboard > b.bottom
        val rail = n.rail.visibility == View.VISIBLE; val bar = n.bar.visibility == View.VISIBLE
        // the rail is at the start: on the right in a right-to-left interface
        n.rail.setPadding(if (Rtl.on) 0 else b.left, b.top, if (Rtl.on) b.right else 0, b.bottom)
        n.bar.setPadding(0, 0, 0, b.bottom)
        c.setPadding(if (rail && !Rtl.on) 0 else b.left, b.top, if (rail && Rtl.on) 0 else b.right, if (bar) 0 else maxOf(b.bottom, keyboard))
    }

    /** the colour behind the status bar: that of the page's own bar under it */
    fun barColor(c: Int) { frame?.strip = c }

    /** The navigation follows the screen on top (shown on the sections, hidden on pages and the player). */
    private fun syncNav() {
        val n = nav ?: return
        val s = top?.navSection ?: Section.NONE
        n.show(s != Section.NONE && !isInPictureInPictureMode)
        padBars()
        (top as? MobilePage)?.lift?.show() ?: barColor(T.BG)
        tvBar?.allowed = s != Section.NONE && !isInPictureInPictureMode
        if (s != Section.NONE) n.select(s)
    }

    /** A section of the navigation: TV is the home screen, the others take the place of the one above it. */
    fun openSection(id: Int) {
        if (top?.navSection == id && stack.size <= 2) { (top as? MobileSection)?.reselected(); return }
        if (id == Section.TV) { popToRoot(); return }
        // "PIN required for: Settings" (the TV's menu asks it in SettingsMenu.open)
        if (id == Section.SETTINGS) withPin(App.prefs.pinSettings) { showSection(id) } else showSection(id)
    }

    private fun showSection(id: Int) {
        val s = Section.screen(this, id) ?: return
        // the screens above the home screen leave without it showing (and its preview starting) in between
        while (stack.size > 1) {
            val old = stack.removeAt(stack.size - 1)
            panels.filter { it.owner === old }.forEach { panels.remove(it); overlay.removeView(it.root) }
            old.onHide(); old.onDestroy(); screens.removeView(old.view)
        }
        push(s)
    }

    /** The full-screen player of the interface in use. */
    fun player(fromPreview: Boolean = false): Screen = if (isTv) PlayerScreen(this, fromPreview) else MobilePlayerScreen(this)

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (isTv) return
        // a device folded or unfolded, a window resized: the layout of a phone or of a tablet, as the room says now (the
        // picture-in-picture window is small on every device and shows the video only)
        if (!isInPictureInPictureMode) isPhone = newConfig.smallestScreenWidthDp < 600
        nav?.build()
        syncNav()
        for (p in panels) p.relayout()
        for (s in stack) s.onConfig()
        top?.let { if (it.video == Screen.VIDEO_FULL != immersiveOn) immersive(it.video == Screen.VIDEO_FULL) }
        root.post { placeVideo() }
    }

    private fun detectMode() {
        val ui = getSystemService(UiModeManager::class.java)
        val tvHardware = ui?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
            packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
            !packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)
        isTv = when (App.prefs.layout) { 1 -> true; 2 -> false; else -> tvHardware }
        isPhone = !isTv && resources.configuration.smallestScreenWidthDp < 600
        // phones and tablets follow the system's font size too, up to what the rows have room for ("Very large")
        val system = if (isTv) 1f else resources.configuration.fontScale
        com.thoxy.teluma.util.textScale = (floatArrayOf(0.88f, 1f, 1.15f, 1.3f)[App.prefs.textSize.coerceIn(0, 3)] * system).coerceIn(0.8f, 1.3f)
        T.applyTheme(App.prefs.bgColor, App.prefs.accent, App.prefs.i("sel_color", 0))
        // phones and tablets: Material colours, the system's own or made from the theme colours
        if (!isTv) T.applyTouch(this, App.prefs.touchColors, App.prefs.bgColor, App.prefs.accent, App.prefs.i("sel_color", 0))
    }

    /** the lists were loaded while the app was not on screen: [start] waits for it to come back */
    private var startWaits = false

    private fun start() {
        // left before the lists were read: the last channel must not start behind the launcher, where nothing stops it
        if (isDestroyed || isFinishing) return
        if (!isStartedNow) { startWaits = true; return }
        if (stack.isNotEmpty()) return
        val before = carried; carried = null
        if (!App.prefs.termsAccepted) { push(TermsScreen(this)); return }
        if (Repo.playlist == null) { push(WelcomeScreen(this)); followPick(); return }
        if (App.prefs.parental && App.prefs.b("pin_start", false) && !pinPassed) { askStartPin { start() }; return }
        // who is watching: asked, or the profile left on has a PIN
        val pf = com.thoxy.teluma.feature.Profiles
        if (before == null && !profilePassed && pf.several && (pf.ask || pf.all.any { it.id == pf.current && it.pin && App.prefs.parental })) {
            chooseProfile(must = true) { profilePassed = true; start() }
            return
        }
        profilePassed = true
        startsFilm = before == null && StartMode.film
        push(home())
        // playlists and guides kept on the local network: Android 17 asks once before they are updated (LocalNet)
        if (updateOnStart) com.thoxy.teluma.util.LocalNet.ensure(this, Repo.active.values.flatMap { listOf(it.url) + it.epgSources() }) { Repo.autoSync() }
        // the guide starts the last channel in its preview; open it full screen like a TV would
        if (before != null) { play(before.p); if (before.full && top?.isPlayer != true) push(player()) }
        else if (startsFilm) StartMode.unfinished { p ->
            startsFilm = false
            if (isDestroyed || playing != null || top !== rootScreen) return@unfinished
            if (p != null) { play(p); push(player()) } else openStart()
        } else openStart()
        openReminder(intent)
        openLink(intent)
        openGroupLink(intent)
        com.thoxy.teluma.feature.HomeRows.start(this)
        // once the start is settled
        App.main.postDelayed({ com.thoxy.teluma.feature.TeamGames.look() }, 15_000)
        showWoken()
        followPick()
    }

    /** the unfinished film is being looked up: no channel starts meanwhile */
    var startsFilm = false
        private set

    /** What Settings > General > When the app starts says, over the home screen. */
    private fun openStart() {
        StartMode.section(StartMode.mode)?.let { openSection(it); return }
        if (playing == null && isTv) StartMode.channel?.let { playChannel(it, Repo.groupOf(it) ?: Repo.allGroup) }
        if (App.prefs.autoplay && isTv && playing != null) push(PlayerScreen(this))
    }

    private var pinAsked = false
    /** "PIN when the app starts" (and when it is back after a while): nothing is shown before it; no PIN, no app. */
    private fun askStartPin(then: () -> Unit) {
        if (pinAsked) return
        pinAsked = true
        screens.visible(false); overlay.visible(false); body?.visible(false)
        fun over() { pinAsked = false; screens.visible(true); overlay.visible(true); body?.visible(true) }
        enterPin(getString(R.string.pin_enter), cancelled = { over(); finish() }) { over(); pinPassed = true; then() }
    }

    /** The reminder that woke the device ("Wake up from sleep mode"): shown as soon as the app is in front, in place of its notification. */
    private fun showWoken() {
        val r = Reminders.woken ?: return
        if (stack.isEmpty() || !isResumedNow) return
        Reminders.woken = null
        if (r.stop <= System.currentTimeMillis()) return
        getSystemService(android.app.NotificationManager::class.java)?.cancel(r.id.toInt())
        showReminder(r)
    }

    /** The terms of use of the first start were accepted: they never show again and the app starts. */
    fun termsAccepted() {
        App.prefs.termsAccepted = true
        if (top is TermsScreen) stack.removeAt(stack.size - 1).let { it.onHide(); it.onDestroy(); screens.removeView(it.view) }
        start()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // the lists are still being read: what it asks is followed when they are there ([start])
        if (stack.isEmpty()) { if (intent.data != null || intent.hasExtra(Reminders.EXTRA_CHANNEL)) this.intent = intent; return }
        openReminder(intent)
        openLink(intent)
        openGroupLink(intent)
    }

    /**
     * An entry of the Android TV home screen (feature/HomeRows): its channel or film plays full screen. Posted, so that
     * it comes after onStart, which may start the last channel when the app comes back to the front.
     */
    private fun openLink(i: Intent?) {
        val t = com.thoxy.teluma.feature.HomeRows.parse(i?.dataString) ?: return
        if (stack.isEmpty()) return
        i?.data = null
        if (Repo.playlist == null) return
        App.main.post {
            when (t) {
                is com.thoxy.teluma.feature.HomeRows.Target.Live -> {
                    val c = Repo.channel(t.pl, t.key) ?: Repo.channel(t.key) ?: return@post
                    playChannel(c, Repo.groupOf(c) ?: Repo.allGroup)
                    if (top?.isPlayer != true) push(player())
                }
                is com.thoxy.teluma.feature.HomeRows.Target.Vod -> App.io.execute {
                    // a link of before says no playlist: the one that has the film
                    val pls = if (t.pl != 0L) listOf(t.pl) else Repo.activePlaylists().map { it.id }
                    val pr = pls.firstNotNullOfOrNull { App.db.progress(it, t.key) }
                    if (pr == null) {
                        // a series (the notification of its new episodes): its page
                        val v = pls.firstNotNullOfOrNull { App.db.vodsByKeys(it, com.thoxy.teluma.data.Vod.SERIES, listOf(t.key)).firstOrNull() } ?: return@execute
                        App.main.post { push(SeriesScreen(this, v)) }
                        return@execute
                    }
                    App.main.post {
                        play(com.thoxy.teluma.player.Playing(com.thoxy.teluma.player.Playing.VOD, pr.title, pr.url, resumeKey = pr.key, img = pr.img, startMs = pr.pos, pl = pr.pl))
                        if (top?.isPlayer != true) push(player())
                    }
                }
            }
        }
    }

    /** The notification of a reminder was selected: watch its channel. */
    private fun openReminder(i: Intent?) {
        val key = i?.getStringExtra(Reminders.EXTRA_CHANNEL) ?: return
        if (stack.isEmpty()) return
        i.removeExtra(Reminders.EXTRA_CHANNEL)
        Reminders.woken = null
        val c = Repo.channel(i.getLongExtra(Reminders.EXTRA_PLAYLIST, 0L), key) ?: return
        playChannel(c, null)
        if (top?.isPlayer != true) push(player())
    }

    fun home(): Screen = if (isTv) GuideScreen(this) else MobileLiveScreen(this)

    /** [start] also updates what is out of date */
    private var updateOnStart = true

    /**
     * After the first playlist is added, or the layout setting changed. [update] false: only the look changed, the
     * playlists and guides are not looked at again.
     */
    fun restartUi(update: Boolean = true) {
        updateOnStart = update
        while (panels.isNotEmpty()) panels.last().close()
        // a channel of the playlist that was just left must not keep playing over the new one
        (playing ?: suspendedLive)?.channel?.let { c -> if (Repo.channel(c.pl, c.key) !== c) { stopPlayback(); suspendedLive = null } }
        while (stack.isNotEmpty()) { val s = stack.removeAt(stack.size - 1); s.onHide(); s.onDestroy(); screens.removeView(s.view) }
        val wasTv = isTv
        detectMode(); keepAwake()
        root.setBackgroundColor(T.BG)
        if (!isTv) { barColor(T.BG); tvBar?.paint(); mini?.paint() }
        if (wasTv != isTv) { requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED; immersive(false); arrange() }
        else nav?.build()
        if (isTv) immersive(true)
        start()
    }

    // ---- screens

    fun push(s: Screen) {
        // remote mode: what was picked plays on the TV, this device shows the TV's remote instead of its own player
        val s = remoteInstead(s) ?: return
        val prev = top
        s.reading = prev?.let { DrawnNodes.place(it.view) }
        prev?.onHide()
        prev?.view?.visibility = View.GONE
        stack += s
        screens.addView(s.view, FrameLayout.LayoutParams(-1, -1))
        s.onShow()
        syncPanels()
        videoForScreen()
        if (!isTv && prev != null) comeIn(s, dp(16).toFloat())
    }

    /** Touch interface: a page appears with a short movement (one that shows the video does not: the video would stay behind). */
    private fun comeIn(s: Screen, from: Float) {
        if (s.video != Screen.VIDEO_NONE || !Motion.on) return
        s.view.alpha = 0f; s.view.translationY = from
        s.view.animate().alpha(1f).translationY(0f).setInterpolator(Motion.enter).setDuration(Motion.MEDIUM).start()
    }

    fun pop() {
        if (stack.size <= 1) return
        val s = stack.removeAt(stack.size - 1)
        panels.filter { it.owner === s }.forEach { panels.remove(it); overlay.removeView(it.root) }
        s.onHide(); s.onDestroy()
        screens.removeView(s.view)
        top?.view?.visibility = View.VISIBLE
        top?.onShow()
        syncPanels()
        s.reading?.invoke()
        videoForScreen()
        if (!isTv) top?.let { comeIn(it, 0f) }
    }

    /** Another section of the main menu takes the place of the screen on top (the home screen stays underneath). */
    fun replace(s: Screen) {
        if (stack.size > 1) {
            val old = stack.removeAt(stack.size - 1)
            panels.filter { it.owner === old }.forEach { panels.remove(it); overlay.removeView(it.root) }
            old.onHide(); old.onDestroy()
            screens.removeView(old.view)
        }
        push(s)
    }

    /** Back to the home screen (the TV guide). */
    fun popToRoot() { while (stack.size > 1) pop() }

    private fun videoForScreen() {
        val s = top ?: return
        // the display follows the video in the full-screen player only, also when it opens on a stream already playing
        if (!s.isPlayer) { App.main.removeCallbacks(afrRun); Afr.reset(this) } else if (!buffering && error == null) streamReady()
        val withMini = mini?.wanted(s, playing) == true
        if (s.video == Screen.VIDEO_NONE && playing?.kind == Playing.LIVE && !withMini) {
            val p = playing; stopPlayback(); suspendedLive = p
        } else if ((s.video != Screen.VIDEO_NONE || withMini) && playing == null && suspendedLive != null) {
            val p = suspendedLive!!; suspendedLive = null; play(p)
        }
        if (!isTv) { if (requestedOrientation != s.orientation) requestedOrientation = s.orientation; immersive(s.video == Screen.VIDEO_FULL) }
        syncNav()
        placeVideo()
    }

    private val tmp = Rect()

    /**
     * [placeVideo], the video sliding from where it was to where it goes (Appearance > Player > Channel list,
     * preview mode "animated transition"); without that setting it jumps there.
     */
    fun placeVideoAnimated() {
        if (!App.prefs.b("cl_anim", true) || video.visibility != View.VISIBLE || video.width == 0) { placeVideo(); return }
        val fromL = video.left.toFloat(); val fromT = video.top.toFloat(); val fromW = video.width.toFloat(); val fromH = video.height.toFloat()
        placeVideo()
        video.post {
            if (video.width == 0 || video.height == 0) return@post
            video.pivotX = 0f; video.pivotY = 0f
            video.translationX = fromL - video.left; video.translationY = fromT - video.top
            video.scaleX = fromW / video.width; video.scaleY = fromH / video.height
            video.animate().translationX(0f).translationY(0f).scaleX(1f).scaleY(1f).setDuration(250).start()
        }
    }

    /** The screen on top changed its own kind of video (a tablet player going full screen). */
    fun screenChanged() {
        top?.let { if (!isTv) immersive(it.video == Screen.VIDEO_FULL) }
        placeVideo()
    }

    /** The cross of the mini player: playback stops, the channel does not come back with TV. */
    fun stopMini() { suspendedLive = null; stopPlayback(); placeVideo() }

    /** Appearance > Screen margins: everything but the full-screen picture is drawn smaller, clear of the edges. */
    fun applyMargins() {
        val k = if (isTv) 1f - 2f * App.prefs.uiMargin / 100f else 1f
        for (v in listOf(screens, overlay)) { v.scaleX = k; v.scaleY = k }
        // the margins in the colour of the screens they surround
        root.setBackgroundColor(if (k == 1f) T.BG else T.SURFACE_DARK)
        placeVideo()
    }

    fun placeVideo() {
        val s = top
        val lp = video.layoutParams as FrameLayout.LayoutParams
        val m = mini
        if (m != null) {
            m.sync(s != null && s.video == Screen.VIDEO_NONE && playing != null && m.wanted(s, playing), miniRect)
            if (!miniRect.isEmpty) {
                if (lp.width != miniRect.width() || lp.height != miniRect.height() || lp.leftMargin != miniRect.left || lp.topMargin != miniRect.top) {
                    lp.width = miniRect.width(); lp.height = miniRect.height(); lp.leftMargin = miniRect.left; lp.topMargin = miniRect.top
                    lp.gravity = TOP_LEFT
                    video.layoutParams = lp
                }
                video.mode = 0
                video.visible(true)
                return
            }
        }
        val show = s != null && s.video != Screen.VIDEO_NONE && playing != null
        if (!show) { video.visible(false); return }
        if (s!!.video == Screen.VIDEO_FULL || isInPictureInPictureMode) {
            if (lp.width != -1 || lp.height != -1 || lp.leftMargin != 0 || lp.topMargin != 0) {
                lp.width = -1; lp.height = -1; lp.leftMargin = 0; lp.topMargin = 0; video.layoutParams = lp
            }
            video.mode = if (isInPictureInPictureMode) 0 else displayMode()
        } else {
            tmp.setEmpty(); s.previewRect(tmp)
            if (tmp.isEmpty) { video.visible(false); return }
            // the screens are drawn smaller (Appearance > Screen margins): the picture goes where its hole is
            val k = screens.scaleX
            if (k != 1f) {
                fun x(v: Int) = ((v - screens.width / 2f) * k + screens.width / 2f).toInt()
                fun y(v: Int) = ((v - screens.height / 2f) * k + screens.height / 2f).toInt()
                tmp.set(x(tmp.left), y(tmp.top), x(tmp.right), y(tmp.bottom))
            }
            // touch screens give the rect in their own view: the video lies in the root, under the frame of the navigation
            if (!isTv && s.view.parent != null) root.offsetDescendantRectToMyCoords(s.view, tmp)
            if (lp.width != tmp.width() || lp.height != tmp.height() || lp.leftMargin != tmp.left || lp.topMargin != tmp.top) {
                lp.width = tmp.width(); lp.height = tmp.height(); lp.leftMargin = tmp.left; lp.topMargin = tmp.top
                lp.gravity = TOP_LEFT
                video.layoutParams = lp
            }
            video.mode = 0
        }
        video.visible(true)
        video.post { updatePip() }
    }

    /** Display mode of what plays: the one chosen for this channel in the player, else the one applied to all, else Settings' aspect ratio. */
    fun displayMode(): Int {
        val k = playing?.channel?.key ?: playing?.resumeKey ?: ""
        val all = App.prefs.i("dm_all", -1).let { if (it < 0) App.prefs.aspect else it }
        return App.prefs.i("dm_$k", -1).let { if (it < 0) all else it }
    }

    /** panels open over the screen on top */
    val panelCount get() = panels.count { it.owner === top }

    /** A screen opened from a panel (add playlist, recordings) covers the panels; they come back with their screen. */
    private fun syncPanels() {
        for (p in panels) p.root.visible(p.owner === top)
        activePanel()?.focus()
        syncReading()
        // a page docked in its screen (tablet Settings) finds its pane again once that screen is back on top
        if (!isTv && panels.isNotEmpty()) root.post { relayoutPanels() }
    }

    /** What a panel covers is out of the way of a screen reader, which would go on into it after the last row. */
    private fun syncReading() {
        val on = activePanel()
        val covered = on != null && !on.docked
        fun hide(v: View?, yes: Boolean) { v?.importantForAccessibility = if (yes) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO }
        hide(screens, covered); hide(body, covered); hide(mini?.view, covered)
        for (p in panels) p.shutOut(p !== on && (covered || !p.docked))
    }

    fun refreshPanels() { for (p in panels.toList()) p.rebuild() }
    /** gives the keys back to the panel on top (after a window of the system or a dialog took them) */
    fun focusPanels() { activePanel()?.focus() }
    /** closes the panel on top (the one whose subject just changed) */
    fun closeTopPanel() { activePanel()?.close() }
    /** moves the focus of the panel on top to its row [i] */
    fun focusPanelRow(i: Int) { activePanel()?.focusRow(i) }
    fun panelOpen(p: SidePanel) = p in panels
    /** the panels over the screen on top other than [except] are pages docked in it (or there are none) */
    fun panelsDockedOnly(except: SidePanel) = panels.none { it !== except && it.owner === top && !it.docked }
    /** lays the panels out again (the pane a page docks in moved) */
    fun relayoutPanels() { for (p in panels) p.relayout(); syncReading() }

    fun showPanel(p: SidePanel) {
        p.owner = top
        p.reading = (activePanel()?.root ?: top?.view)?.let { DrawnNodes.place(it) }
        panels += p
        overlay.addView(p.root, FrameLayout.LayoutParams(-1, -1))
        syncReading()
    }

    fun closePanel(p: SidePanel) {
        if (!panels.remove(p)) return
        // touch interface: it slides away, already closed for everything else
        if (isTv || !p.root.isAttachedToWindow || p.owner !== top) overlay.removeView(p.root) else p.slide(out = true) { overlay.removeView(p.root) }
        p.onClose?.invoke()
        val last = activePanel()
        if (last != null) last.focus() else top?.onShow()
        syncReading()
        p.reading?.invoke()
    }

    private fun showStatus() {
        val s = Repo.status
        status.text = s ?: ""
        // the add-playlist steps say themselves what is going on ("Processing…")
        status.visible(s != null && top !is WizardScreen && !isInPictureInPictureMode)
    }

    /** a short notice (none in picture-in-picture: the window shows the video only) */
    fun toast(msg: String) { if (!isInPictureInPictureMode) Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }

    // ---- keys

    private var lastBack = 0L
    /** Back held over a panel has closed them all: its key up has nothing left to do. */
    private var backLong = false
    /** panel that had the keys when Back went down */
    private var backPanel: SidePanel? = null

    private fun closePanels() { while (true) (activePanel() ?: break).close() }
    /** Closes the whole stack of panels over the current screen (an action of a sub-panel is done). */
    fun closeAllPanels() = closePanels()
    private val downScreens = HashMap<Int, Screen?>()

    override fun dispatchKeyEvent(pressed: KeyEvent): Boolean {
        // right-to-left interface: Left and Right change places here, for all the code after this (util/Rtl.kt)
        val e = Rtl.event(pressed)
        if (dark.key(e)) return true
        // someone is there: the count of "Still watching?" starts again (Teluma addition)
        if (e.action == KeyEvent.ACTION_DOWN) { com.thoxy.teluma.feature.VodComfort.stillWatching.userActivity(); idle.touch() }
        // the keys belong to the panel on top: a screen that took the focus back meanwhile (playback restarting after a
        // window of the system) gives it up
        if (e.action == KeyEvent.ACTION_DOWN && e.keyCode != KeyEvent.KEYCODE_BACK) activePanel()?.let { p ->
            val f = currentFocus
            if (f == null || generateSequence(f as android.view.View?) { it.parent as? android.view.View }.none { it === p.root }) p.focus()
        }
        val code = e.keyCode
        // a key up that belongs to a press started on another screen (long Back closed the player...) is dropped
        if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) downScreens[code] = top
        if (e.action == KeyEvent.ACTION_UP && downScreens.remove(code).let { it != null && it !== top }) return true
        if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE) {
            // Settings > Remote control: Back / long Back can be remapped on the guide and the player
            if (!panelsActive && backPanel == null && top?.onBackKey(e) == true) return true
            if (e.action == KeyEvent.ACTION_DOWN) {
                // over a panel: Back closes it, Back held closes the whole stack of panels (Settings and its sub-pages)
                if (e.repeatCount == 0) { backLong = false; backPanel = activePanel() }
                else if (backPanel != null && !backLong && ListPane.heldLong(e)) { backLong = true; closePanels() }
                return true
            }
            if (e.action == KeyEvent.ACTION_UP) {
                val p = backPanel; backPanel = null
                if (e.isCanceled) return true
                if (p != null) {
                    // some systems keep the repeats of a held Back for themselves: the duration of the press tells
                    if (!backLong) { if (ListPane.heldLong(e)) closePanels() else if (p === activePanel() && p.onBack?.invoke() != true) p.close() }
                    backLong = false
                    return true
                }
                if (top?.ignoreLongBack == true && ListPane.heldLong(e)) return true
                goBack()
            }
            return true
        }
        if (!panelsActive && SportBanner.onKey(this, e)) return true
        if (!panelsActive && e.action == KeyEvent.ACTION_DOWN && top?.onKey(e) == true) return true
        if (!panelsActive && e.action == KeyEvent.ACTION_UP && top?.onKeyUp(e) == true) return true
        if (!panelsActive && e.action == KeyEvent.ACTION_DOWN) {
            when (code) {
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { if (engine?.isPlaying == true) pausePlayback() else resumePlayback(); return true }
                KeyEvent.KEYCODE_MEDIA_PAUSE -> { pausePlayback(); return true }
                KeyEvent.KEYCODE_MEDIA_PLAY -> { resumePlayback(); return true }
                KeyEvent.KEYCODE_MEDIA_STOP -> { if (top?.isPlayer == true) pop(); stopPlayback(); return true }
            }
        }
        // Android's own views (a text field, a button) know the layout direction: they take the key as it was pressed
        return super.dispatchKeyEvent(if (currentFocus is DrawnView) e else pressed)
    }

    /** What Back does by default ("Go back"): the screen first, then the previous screen, then exit. */
    fun goBack() {
        if (top?.onBack() == true) return
        if (stack.size > 1) { pop(); return }
        leave()
    }

    /** Leaves the app (Back on the main menu), after the confirmation of Settings > General when it is on. */
    fun leave() {
        if (!App.prefs.exitConfirm || System.currentTimeMillis() - lastBack < 2500) { finish(); return }
        lastBack = System.currentTimeMillis()
        toast(getString(R.string.back_again))
    }

    // ---- playback (the rules live in Playback; the activity gives it the screen)

    private val playback = Playback(this, this)
    fun linkLost(base: String) = playback.linkLost(base)
    val engine: Engine? get() = playback.engine
    val playing: Playing? get() = playback.playing
    val buffering get() = playback.buffering
    val error: String? get() = playback.error
    /** [error] in the user's language */
    val errorWords: String? get() = error?.let { com.thoxy.teluma.player.Fault.text(this, it) }
    val errorAttempt get() = playback.errorAttempt
    val errorFinal get() = playback.errorFinal
    val errorCode get() = playback.errorCode
    val cues: List<com.thoxy.teluma.player.Sub> get() = playback.cues
    val chapters: List<com.thoxy.teluma.player.Chapter> get() = playback.chapters
    fun chooseTrack(type: Int, t: com.thoxy.teluma.player.Track?) = playback.chooseTrack(type, t)
    fun reapplyTracks() = playback.reapplyTracks()
    val canSyncSubs get() = playback.canSyncSubs
    fun syncSubs() = playback.syncSubs()
    val syncLabel: String get() = playback.syncSeconds.let { if (it < 0) getString(R.string.p_sub_sync) else getString(R.string.p_sub_sync_stop, it) }
    val engineName get() = playback.engineName

    /** the engine chosen for the next play only (long press on Watch), then the setting again */
    var nextEngine: Int? = null
    fun play(p: Playing, engineOverride: Int? = null) = playback.play(p, engineOverride ?: nextEngine.also { nextEngine = null })

    /** Long press on a Watch button: ExoPlayer or mpv for this play only, then [go] plays. */
    fun pickEngine(go: () -> Unit) {
        val cur = App.prefs.engine
        com.thoxy.teluma.ui.SidePanel(this, getString(R.string.player_engine), listOf(
            com.thoxy.teluma.ui.MenuItem("ExoPlayer", checked = cur == com.thoxy.teluma.player.Engine.EXO) { nextEngine = com.thoxy.teluma.player.Engine.EXO; go() },
            com.thoxy.teluma.ui.MenuItem("libmpv", checked = cur == com.thoxy.teluma.player.Engine.MPV) { nextEngine = com.thoxy.teluma.player.Engine.MPV; go() },
        )).show()
    }
    fun playChannel(c: Channel, g: Group?) = playback.playChannel(c, g)
    fun playCatchup(c: Channel, prog: Program, g: Group?, startMs: Long = 0) = playback.playCatchup(c, prog, g, startMs)
    fun resetEngine() = playback.resetEngine()
    fun switchEngine() = playback.switchEngine()
    fun stopPlayback() = playback.stop()
    fun savePosition() = playback.saveProgress()
    /** paused and resumed by hand: a live channel kept on disk goes on from where it was paused */
    fun pausePlayback() = playback.pause()
    fun resumePlayback() = playback.resume()
    /** rewinding live TV (Playback.shiftTo): how far back it goes and the moment on screen (wall clock, 0: none, live) */
    val shiftOldest get() = playback.shiftOldest
    val shiftWall get() = playback.shiftWall
    val shifted get() = playback.shifted
    fun shiftTo(wall: Long) = playback.shiftTo(wall)
    fun toLive() = playback.toLive()

    /** "Screen off, sound on" */
    val dark by lazy { DarkScreen(this, root) }
    fun saveProgress() = playback.saveProgress()
    /** frees the decoder (playback stopped from the notification with the app in the background) */
    fun freeEngine() = playback.releaseEngine()
    /** the speed or the audio offset was changed: what plays follows */
    fun refreshRates() = playback.refreshRates()
    /** the PIN question on screen, if any */
    internal var pinDialog: android.app.Dialog? = null
    /** a stream was handed to another player app, which is in front (or about to be) */
    var outside = false; private set

    /** The screen stays on: always on TV (as the app always did), on phones and tablets only while something plays. */
    fun keepAwake() {
        val on = isTv || playing != null && engine?.isPlaying == true
        if (on == awake) return
        awake = on
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
    private var awake = false

    // phones and tablets: session, notification, picture-in-picture buttons, sound in the background (see feature/)
    private val controls = MediaControls(this)
    private val background = BackgroundPlayback(this, controls)

    /** Hands a stream to another player app (VLC, mpv...): the system's default one, or its own question (reference). */
    override fun openExternal(url: String, title: String): Boolean = try {
        startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(android.net.Uri.parse(url), "video/*").putExtra("title", title)
            .addFlags(if (url.startsWith("content://$packageName.")) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0))
        outside = true
        true
    } catch (_: Throwable) { false }

    /** Hands the file of a done recording to another player app (read access granted to it alone). */
    fun openExternalRecording(id: Long, title: String): Boolean = openExternalFile(com.thoxy.teluma.feature.RecordingProvider.uri(this, id), title)

    fun openExternalFile(uri: android.net.Uri, title: String): Boolean = try {
        startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/*")
            .putExtra("title", title).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        true
    } catch (_: Throwable) { false }

    override fun attachVideo(view: View) { video.attach(view); if (dark.on) root.post { dark.hold() } }
    override fun blankVideo(on: Boolean) = video.blank(on)
    override fun videoSize(w: Int, h: Int) { video.setVideoSize(w, h); root.post { updatePip() } }
    override fun playStarted() { suspendedLive = null }
    override fun message(text: String) = toast(text)
    // no code given: the player that was opened for the locked channel, with nothing to play, closes
    override fun pinGate(locked: Boolean, action: () -> Unit) =
        withPin(locked, cancelled = { App.main.post { if (playing == null && top?.isPlayer == true) pop() } }, action = action)
    override fun beforePlay(p: Playing) { for (s in stack) s.yieldStreams() }
    override fun sleepHere() = SleepTimer.ended()
    /** a stream plays: the player's, or those of the multiview */
    val somethingPlays get() = playing != null || top?.ownStreams == true
    private val idle = IdleStop(this)
    override fun dispatchTouchEvent(e: android.view.MotionEvent): Boolean { idle.touch(); return super.dispatchTouchEvent(e) }
    override fun linkGate(p: Playing, pl: com.thoxy.teluma.data.Playlist, retry: () -> Unit) = linkChoice(p, pl, retry)
    override fun linkUnreachable(p: Playing, pl: com.thoxy.teluma.data.Playlist, anyway: () -> Unit) = linkUnreachableChoice(p, pl, anyway)
    override fun redirect(p: Playing): Boolean = remoteRedirect(p)
    override fun relayLost(p: Playing): Boolean = relayLostHere(p)
    // said in a dialog, not a toast: on a TV the stream stopping must come with who took it
    override fun streamTaken(by: String) {
        // taken by a device above this one in the group's priorities: said as such
        val prio = com.thoxy.teluma.feature.link.Link.takenByPriority == by
        com.thoxy.teluma.feature.link.Link.takenByPriority = null
        confirm(getString(if (prio) R.string.link_prio_taken else R.string.link_taken, by), getString(R.string.link_taken_msg), noCancel = true) {}
    }
    /** the settings panels follow the linked devices (who is there, what they play) */
    internal val linkRefresher: () -> Unit = {
        // a watch party begins or ends: everyone at the normal speed in it, back to one's own after it
        com.thoxy.teluma.feature.link.Party.active.let { if (it != inParty) { inParty = it; refreshRates() } }
        refreshPanels()
    }
    private var inParty = false
    /** the choice at the connection limit on screen, if any (a second one replaces it) */
    internal var linkGatePanel: SidePanel? = null
    override fun finished() { if (top?.isPlayer == true) pop() }

    /** "Still watching?" over the player (Teluma addition): Continue / Stop; no answer within a minute stops. */
    override fun askStillWatching(answer: (Boolean) -> Unit): Boolean {
        if (top?.isPlayer != true) return false
        dark.off()
        // not in front: asked by the notification of the sound in the background, or by the buttons of the small window
        if (!isResumedNow || isInPictureInPictureMode) {
            if (!background.active && !isInPictureInPictureMode) return false
            controls.ask(if (background.active) 300_000 else 60_000, answer)
            return true
        }
        var done = false
        fun reply(go: Boolean) { if (!done) { done = true; answer(go) } }
        val d = confirm2(getString(R.string.p_still_q), getString(R.string.p_still_sub), getString(R.string.p_still_continue), getString(R.string.p_still_stop),
            onNo = { reply(false) }) { reply(true) }
        App.main.postDelayed({ if (!done && d.isShowing) { d.dismiss(); reply(false) } }, 60_000)
        return true
    }

    /** The app is in front again with "Still watching?" still open: asked on its screen. */
    private fun askPending() {
        if (isInPictureInPictureMode) return
        val q = controls.takeQuestion() ?: return
        if (!askStillWatching(q)) q(true)
    }

    /** what is drawn over an HDR picture, darker: its white is far brighter than on an ordinary one (Teluma addition) */
    private var dimmed = 0
    private fun dimOverHdr() {
        val by = if (playing != null && playback.engine?.hdr == true) App.prefs.i("hdr_dim", 0) else 0
        if (by == dimmed) return
        dimmed = by
        val k = 1 - by / 100f
        val p = if (by == 0) null else android.graphics.Paint().apply {
            colorFilter = android.graphics.ColorMatrixColorFilter(android.graphics.ColorMatrix().apply { setScale(k, k, k, 1f) }) }
        for (v in listOf(screens, overlay)) v.setLayerType(if (p == null) View.LAYER_TYPE_NONE else View.LAYER_TYPE_HARDWARE, p)
    }

    override fun playbackChanged(item: Boolean) {
        dimOverHdr()
        if (playing == null) com.thoxy.teluma.feature.Measured.over()
        if (playing == null) dark.off() else if (item && dark.on) root.post { dark.hold() }
        if (item || mini != null) placeVideo()
        mini?.bind()
        for (s in stack.toList()) s.onPlayback()
        controls.sync(item)
    }

    /** Pictures are there: Settings > Playback > auto frame rate, in the full-screen player only. */
    override fun streamReady() {
        // one switch at a time: the one still waiting was for the stream before
        App.main.removeCallbacks(afrRun)
        if (top?.isPlayer == true && playing != null) App.main.postDelayed(afrRun, App.prefs.i("afr_delay", 0) * 1000L)
    }

    /** the auto frame rate itself, after its delay: for what plays by then, if the player is still there */
    private val afrRun = Runnable {
        val p = playing
        if (p == null || top?.isPlayer != true || !isStartedNow) return@Runnable
        val afrOn = if (p.kind == Playing.VOD) App.prefs.b("afr_vod", false) else App.prefs.b("afr_live", false)
        val rate = App.prefs.b("afr_refresh", true); val res = App.prefs.b("afr_res", false)
        if (!afrOn || !rate && !res) return@Runnable
        val fps = engine?.frameRate ?: return@Runnable
        // "only for 50/60 FPS" leaves film rates (24/25/30) alone
        Afr.apply(this, fps, rate && (!App.prefs.b("afr_5060", false) || fps > 45f), res, video.videoH)
    }

    // ---- lifecycle

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // phones and tablets on Android 12+: the window enters by itself (auto-enter, kept ready by updatePip)
        if (!isTv && Build.VERSION.SDK_INT >= 31) return
        if ((if (isTv) App.prefs.pipHome else BackgroundPlayback.pipOnLeave) && top?.isPlayer == true && playing != null) enterPip()
    }

    /** the device offers picture-in-picture (many TV boxes do not) */
    val canPip get() = packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

    /** Picture-in-picture with the video's aspect ratio; false when the system refuses it. */
    fun enterPip(): Boolean = try { enterPictureInPictureMode(pipParams()) } catch (_: Throwable) { false }

    /** the video's shape, kept within what the system allows (2.39:1 to 1:2.39) */
    private fun pipRatio(): Rational {
        if (video.videoW <= 0 || video.videoH <= 0) return Rational(16, 9)
        val r = Rational(video.videoW, video.videoH)
        return when { r.toFloat() > 2.39f -> Rational(239, 100); r.toFloat() < 1 / 2.39f -> Rational(100, 239); else -> r }
    }

    /** the picture's place in the window: the system grows the window from there (phones and tablets) */
    private fun pipRect(): Rect? {
        if (!video.isShown || isInPictureInPictureMode) return null
        val r = video.pictureRect() ?: return null
        val at = IntArray(2); video.getLocationInWindow(at)
        r.offset(at[0], at[1])
        return r.takeIf { !it.isEmpty }
    }

    /** a video plays full screen on a phone or tablet: leaving the app shrinks it into a window */
    private fun pipAuto() = !isTv && BackgroundPlayback.pipOnLeave && top?.isPlayer == true && playing != null

    private fun pipParams(): PictureInPictureParams {
        val b = PictureInPictureParams.Builder().setAspectRatio(pipRatio())
        if (!isTv) {
            b.setActions(controls.pipActions())
            pipRect()?.let { b.setSourceRectHint(it) }
            // a video: the system cross-fades a resize instead of redrawing each size (seamless is for app content)
            if (Build.VERSION.SDK_INT >= 31) b.setAutoEnterEnabled(pipAuto()).setSeamlessResizeEnabled(false)
        }
        return b.build()
    }

    private var pipKey: String? = null

    /** Phones and tablets: the picture-in-picture window kept ready (shape, place, buttons, auto-enter); sent on changes only. */
    fun updatePip() {
        if (isTv || !canPip || isDestroyed) return
        val key = "${pipAuto()}|${pipRatio()}|${pipRect()}|${controls.pipKey()}"
        if (key == pipKey) return
        pipKey = key
        try { setPictureInPictureParams(pipParams()) } catch (_: Throwable) {}
    }

    override fun onPictureInPictureModeChanged(inPip: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(inPip, newConfig)
        if (!inPip && isResumedNow) askPending()
        if (inPip) dark.off()
        (body ?: screens).visible(!inPip)
        overlay.visible(!inPip)
        showStatus()
        placeVideo()
    }

    /** an activity of ours (file picker, system page, voice input) is in front: coming back is not a new start */
    private var ownActivity = false
    /** the app went to the background on its own (Home, another app), not for one of its activities */
    private var leftApp = false

    override fun startActivityForResult(intent: Intent, requestCode: Int, options: Bundle?) {
        ownActivity = true
        super.startActivityForResult(intent, requestCode, options)
    }

    override fun onStop() {
        super.onStop()
        isStartedNow = false
        leftAt = android.os.SystemClock.elapsedRealtime()
        idle.stop()
        com.thoxy.teluma.feature.SportAlerts.stop(this)
        leftApp = !ownActivity && !isChangingConfigurations
        ownActivity = false
        App.main.removeCallbacks(afrRun)
        dark.off()
        for (s in stack) s.onStop()
        // phones and tablets, "Keep playing the sound in the background": only the pictures stop
        if (background.onStop()) { com.thoxy.teluma.feature.HomeRows.progressChanged(); return }
        // the small window was closed on the question: that is a no
        controls.answer(false)
        if (playing != null) {
            suspendedOnStop = playing?.also { if (it.kind != Playing.LIVE) it.startMs = engine?.position ?: 0 }
            stopPlayback()
        }
        // free the decoder for other apps
        playback.releaseEngine()
        // the resume point just saved goes to the home screen's "Play next"
        com.thoxy.teluma.feature.HomeRows.progressChanged()
    }

    override fun onStart() {
        super.onStart()
        isStartedNow = true
        com.thoxy.teluma.feature.SportAlerts.start(this)
        outside = false
        // back from an external player: the stream it was handed is over, its place is free again
        com.thoxy.teluma.feature.link.Link.backFromExternal()
        idle.start()
        App.main.removeCallbacks(backupRun); App.main.postDelayed(backupRun, 20_000)
        // the question is still there
        if (pinAsked) return
        val away = leftAt > 0 && android.os.SystemClock.elapsedRealtime() - leftAt >= StartMode.AWAY_MS
        if (away && leftApp) pinPassed = false
        if (startWaits) { startWaits = false; start(); return }
        if (!pinPassed && stack.isNotEmpty() && Repo.playlist != null && App.prefs.parental && App.prefs.b("pin_start", false)) { askStartPin { comeBack(away) }; return }
        comeBack(away)
    }

    private var leftAt = 0L
    private val backupRun = Runnable { App.io.execute { com.thoxy.teluma.feature.AutoBackup.runIfDue(applicationContext) } }

    /** Back in front; [away]: long enough for the start choice to apply again. */
    private fun comeBack(away: Boolean) {
        // back from the background with the sound still playing: the same stream gets its pictures again
        if (background.onStart()) { placeVideo(); return }
        val p = suspendedOnStop
        suspendedOnStop = null
        val left = leftApp
        leftApp = false
        for (s in stack.toList()) s.onStart()
        // multiview plays its own streams again: the last channel does not start beside them
        if (p == null && stack.any { it.ownStreams }) { suspendedLive = null; if (isTv) immersive(true); return }
        // TV, back in front from the launcher, as the reference: a film or episode goes on where it was; otherwise with
        // "Turn on last channel on app start" the last channel plays full screen whatever screen was left, without it
        // the full-screen TV player is closed and nothing plays (the screen underneath stays)
        // (back within a few minutes, as the reference 6.0: everything is as it was left)
        if (left && away && isTv && stack.isNotEmpty() && Repo.playlist != null && (p == null || p.kind == Playing.LIVE)) {
            suspendedLive = null
            val sect = StartMode.section(StartMode.mode)
            val last = StartMode.channel
            if (StartMode.film) { StartMode.unfinished { f -> if (f != null && playing?.kind != Playing.VOD && isStartedNow) { play(f); if (top?.isPlayer != true) push(player()) } } }
            if (sect != null) { popToRoot(); openSection(sect) }
            else if (last != null) {
                playChannel(last, p?.group?.takeIf { last in it.channels } ?: Repo.allGroup)
                if (top?.isPlayer != true) push(player())
                (top as? PlayerScreen)?.showBar()
            } else if (top?.isPlayer == true) pop()
            immersive(true)
            return
        }
        if (p != null) {
            if (top?.video != Screen.VIDEO_NONE || mini?.wanted(top, p) == true) {
                play(p)
                // back in front: the full-screen player shows the info panel of the stream it starts again, as the reference
                (top as? PlayerScreen)?.let { if (p.kind == Playing.LIVE) it.showBar() }
            } else if (p.kind == Playing.LIVE) suspendedLive = p
        }
        if (isTv) immersive(true)
    }

    override fun onDestroy() {
        Repo.statusListeners -= statusListener
        linkStop()
        // made again at once by the system (the language, the size of the text...): what plays goes on in the next one
        if (isChangingConfigurations) carried = (suspendedOnStop ?: suspendedLive ?: playing)?.let { Carried(it, top?.isPlayer == true) }
        playback.detach()
        idle.stop(); App.main.removeCallbacks(backupRun)
        if (!isChangingConfigurations) { pinPassed = false; profilePassed = false }
        if (current === this) { current = null; Reminders.presenter = null }
        controls.release()
        if (MediaControls.current === controls) MediaControls.current = null
        playback.releaseEngine()
        for (s in stack) s.onDestroy()
        super.onDestroy()
    }

    private var permissionCb: ((Boolean) -> Unit)? = null

    /** Asks for one runtime permission; [done] gets the answer on the UI thread. */
    fun withPermission(permission: String, done: (Boolean) -> Unit) {
        if (checkSelfPermission(permission) == android.content.pm.PackageManager.PERMISSION_GRANTED) { done(true); return }
        permissionCb = done
        requestPermissions(arrayOf(permission), REQ_PERMISSION)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMISSION) { val cb = permissionCb; permissionCb = null; cb?.invoke(grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED) }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VOICE) {
            val said = data?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            val cb = voiceCb; voiceCb = null
            if (resultCode == RESULT_OK && !said.isNullOrBlank()) cb?.invoke(said)
            return
        }
        if (requestCode == REQ_TREE) {
            val u = data?.data; val cb = treeCb; treeCb = null
            if (resultCode == RESULT_OK && u != null) {
                try { contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Throwable) {}
                if (cb != null) cb(u.toString()) else pickLeft(u)
            }
            pickFor = null
            return
        }
        if (requestCode == REQ_CREATE) {
            val u = data?.data; val cb = createCb; createCb = null
            if (resultCode == RESULT_OK && u != null) { if (cb != null) cb(u) else pickLeft(u) }
            pickFor = null
            return
        }
        if (requestCode == REQ_FILE && resultCode == RESULT_OK) {
            val uri = data?.data
            if (uri != null) {
                try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Throwable) {}
                val cb = pendingFile
                if (cb != null) cb(uri.toString()) else pickLeft(uri)
            }
        }
        if (requestCode == REQ_FILE) { pendingFile = null; pickFor = null }
    }

    /** what the system's picker in front was opened for ([Picked]): kept when the app is killed under it, unlike its callback */
    private var pickFor: String? = null
    /** a choice whose callback is gone, until the first screen is there: what for, address */
    private var leftPick: Pair<String, String>? = null

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pickFor?.let { outState.putString("pick_for", it) }
    }

    private fun pickLeft(u: android.net.Uri) {
        leftPick = (pickFor ?: return) to u.toString()
        if (stack.isNotEmpty()) followPick()
    }

    private fun followPick() { val (what, uri) = leftPick ?: return; leftPick = null; takePicked(what, uri) }

    private var pendingFile: ((String) -> Unit)? = null
    private var voiceCb: ((String) -> Unit)? = null

    /** Voice search with the recogniser of the system; false when the device has none. */
    fun voiceSearch(prompt: String, done: (String) -> Unit): Boolean {
        voiceCb = done
        return try {
            startActivityForResult(Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT, prompt), REQ_VOICE)
            true
        } catch (_: Throwable) { voiceCb = null; false }
    }

    /** [what]: one of [Picked] */
    fun pickFile(what: String, done: (String) -> Unit) {
        pendingFile = done; pickFor = what
        try {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), REQ_FILE)
        } catch (_: Throwable) { pendingFile = null; pickFor = null; toast(getString(R.string.no_file_picker)) }
    }

    private var immersiveOn = false

    /** a dialog, the keyboard or a system window had the focus: some systems bring the bars back with it, and leave them */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && immersiveOn) immersive(true)
    }

    fun immersive(on: Boolean) {
        immersiveOn = on
        com.thoxy.teluma.util.Compat.systemBars(window, on)
    }

    private var createCb: ((android.net.Uri) -> Unit)? = null
    private var treeCb: ((String) -> Unit)? = null

    /** The system's folder picker (read access kept across restarts); false when the device has none. */
    fun pickFolder(what: String, done: (String) -> Unit): Boolean {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        treeCb = done; pickFor = what
        return try {
            startActivityForResult(i, REQ_TREE); true
        } catch (_: Throwable) { treeCb = null; pickFor = null; false }
    }

    /** The system's "save as" picker; false when there is none. */
    fun createFile(name: String, what: String, done: (android.net.Uri) -> Unit): Boolean {
        createCb = done; pickFor = what
        return try {
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/json").putExtra(Intent.EXTRA_TITLE, name), REQ_CREATE)
            true
        } catch (_: Throwable) { createCb = null; pickFor = null; false }
    }

    companion object {
        // the one activity (singleTask) while it lives: set in onCreate, cleared in onDestroy
        @android.annotation.SuppressLint("StaticFieldLeak")
        var current: MainActivity? = null
        /** the PIN of the start was given, until the app closes or stays a while in the background */
        private var pinPassed = false
        /** the profile was chosen since the app was opened */
        private var profilePassed = false
        /** what played in the activity being replaced ([onDestroy]), and whether full screen: taken by [start] */
        private class Carried(val p: Playing, val full: Boolean)
        private var carried: Carried? = null
        /** the video is placed in real pixels, whatever the direction of the interface */
        @android.annotation.SuppressLint("RtlHardcoded")
        private const val TOP_LEFT = Gravity.TOP or Gravity.LEFT
        const val REQ_CREATE = 8
        const val REQ_FILE = 7
        const val REQ_VOICE = 9
        const val REQ_PERMISSION = 12
        const val REQ_TREE = 10
    }
}
