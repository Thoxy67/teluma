package com.thoxy.teluma.feature

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.SystemClock
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Epg
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.player.Playing
import com.thoxy.teluma.ui.MainActivity

/**
 * What plays, seen from outside the app (Teluma addition): a framework [MediaSession] (lock screen, headset and
 * Bluetooth buttons, a TV's voice assistant and "now playing" card, the system's media controls) and audio focus; on
 * phones and tablets also the media notification of [PlaybackService], the buttons of the picture-in-picture window
 * and "headphones unplugged".
 *
 * The engines say nothing when they pause or resume (the screens call them directly): a one-second look while
 * something plays keeps all of it in step, and only a change is sent to the system.
 */
class MediaControls(private val act: MainActivity) {
    // made with the activity object, before it has a context: the system services are looked up on first use
    private val am by lazy { act.getSystemService(AudioManager::class.java) }
    private val nm by lazy { act.getSystemService(NotificationManager::class.java) }
    private var sessionMade = false

    private val callback = object : MediaSession.Callback() {
        override fun onPlay() = command(PLAY)
        override fun onPause() = command(PAUSE)
        override fun onStop() = command(STOP)
        override fun onSkipToNext() = command(NEXT)
        override fun onSkipToPrevious() = command(PREV)
        override fun onFastForward() = command(FWD)
        override fun onRewind() = command(REW)
        override fun onSeekTo(pos: Long) { seekTo(pos); sync(true) }
        override fun onCustomAction(action: String, extras: android.os.Bundle?) = command(action)
    }

    private val session: MediaSession by lazy {
        sessionMade = true
        MediaSession(act, "Teluma").apply {
            setCallback(callback, App.main)
            setSessionActivity(openApp(act))
        }
    }

    /** the session is on: something plays (or is paused) in the app */
    var active = false; private set
    /** [PlaybackService] keeps the process alive and shows the notification */
    var foreground = false; private set

    // ---- commands (session, notification, picture-in-picture buttons)

    fun command(a: String) {
        // "Still watching?" waits for an answer: play goes on with the next episode, pause and stop do not
        if (question != null) { answer(a != STOP && a != PAUSE); return }
        val e = act.engine
        when (a) {
            PLAY_PAUSE -> if (e?.isPlaying == true) pause() else play()
            PLAY -> play()
            PAUSE -> pause()
            STOP -> stopAll()
            NEXT -> skip(1)
            PREV -> skip(-1)
            FWD -> seekBy(SEEK_MS)
            REW -> seekBy(-SEEK_MS)
        }
        sync(true)
    }

    private fun play() {
        if (act.engine == null) return
        resumeOnGain = false
        if (requestFocus() || act.isTv) act.resumePlayback()
    }

    // ---- "Still watching?" while the app is not in front (sound in the background, picture-in-picture)

    /** the question waiting in the notification and the session; the app shows its dialog when it comes back in front */
    private var question: ((Boolean) -> Unit)? = null
    private val unanswered = Runnable { answer(false) }

    fun ask(waitMs: Long, answer: (Boolean) -> Unit) {
        question = answer
        App.main.removeCallbacks(unanswered); App.main.postDelayed(unanswered, waitMs)
        sync(true)
    }

    fun answer(go: Boolean) {
        val q = takeQuestion() ?: return
        q(go)
        if (!go && !act.isStartedNow) act.freeEngine()
        sync(true)
    }

    /** The question, to be asked otherwise from here on. */
    fun takeQuestion(): ((Boolean) -> Unit)? { App.main.removeCallbacks(unanswered); return question.also { question = null } }

    private fun pause() { resumeOnGain = false; act.pausePlayback() }

    /** Stop of the notification: nothing plays any more, the player closes, the service and the notification go. */
    fun stopAll() {
        if (act.top?.isPlayer == true) act.pop()
        act.stopPlayback()
        // in the background: the decoder is freed at once (the activity frees it itself when it stops)
        if (!act.isStartedNow) act.freeEngine()
        sync(true)
    }

    /** Live: the next / previous channel of the group playing (locked ones skipped); a film or a catch-up: 10 s. */
    private fun skip(dir: Int) {
        val p = act.playing ?: return
        val from = p.fallbackOf ?: p.channel
        if (p.kind != Playing.LIVE || from == null) { seekBy(dir * SEEK_MS); return }
        val list = p.group?.channels?.takeIf { it.isNotEmpty() } ?: Repo.channels
        if (list.isEmpty()) return
        val i = list.indexOfFirst { it.key == from.key }.coerceAtLeast(0)
        for (k in 1..list.size) {
            val c = list[Math.floorMod(i + dir * k, list.size)]
            if (!Repo.isLocked(c)) { act.playChannel(c, p.group); return }
        }
    }

    private fun seekBy(d: Long) {
        val p = act.playing ?: return
        val e = act.engine ?: return
        when (p.kind) {
            Playing.VOD -> seekTo(e.position + d)
            Playing.CATCHUP -> seekTo(p.base + e.position + d)
        }
    }

    /** [pos] in the film, or in the programme of a catch-up (its archive is asked again from there). */
    private fun seekTo(pos: Long) {
        val p = act.playing ?: return
        val e = act.engine ?: return
        when (p.kind) {
            Playing.VOD -> { val dur = e.duration; if (dur > 0) e.seekTo(pos.coerceIn(0, (dur - 1000).coerceAtLeast(0))) }
            Playing.CATCHUP -> {
                val c = p.channel ?: return; val prog = p.program ?: return
                act.playCatchup(c, prog, p.group, pos.coerceIn(0, (prog.stop - prog.start - 1000).coerceAtLeast(0)))
            }
        }
    }

    // ---- audio focus and "headphones unplugged"

    private var focusReq: AudioFocusRequest? = null
    private var hasFocus = false
    /** paused by a short loss of focus (a call, a voice assistant): plays on when the focus comes back */
    private var resumeOnGain = false
    private var duckedFrom = -1f
    /** when the system last said no; asked again a while later only */
    private var refusedAt = -FOCUS_AGAIN_MS

    private val focusListener = AudioManager.OnAudioFocusChangeListener { f ->
        val e = act.engine
        when (f) {
            AudioManager.AUDIOFOCUS_LOSS -> { hasFocus = false; resumeOnGain = false; unduck(); act.pausePlayback() }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> if (e?.isPlaying == true) { resumeOnGain = true; act.pausePlayback() }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> if (e != null && duckedFrom < 0) { duckedFrom = e.volume; e.volume = duckedFrom * 0.25f }
            AudioManager.AUDIOFOCUS_GAIN -> { hasFocus = true; unduck(); if (resumeOnGain) { resumeOnGain = false; act.resumePlayback() } }
        }
        sync(true)
    }

    private fun unduck() { if (duckedFrom >= 0) { act.engine?.volume = duckedFrom; duckedFrom = -1f } }

    private fun requestFocus(): Boolean {
        if (hasFocus) return true
        val am = am ?: return true
        val r = focusReq ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
            .setOnAudioFocusChangeListener(focusListener, App.main)
            .build().also { focusReq = it }
        hasFocus = am.requestAudioFocus(r) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (!hasFocus) refusedAt = SystemClock.elapsedRealtime()
        return hasFocus
    }

    private fun abandonFocus() {
        focusReq?.let { am?.abandonAudioFocusRequest(it) }
        hasFocus = false; resumeOnGain = false; unduck()
    }

    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { if (i.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) { pause(); sync(true) } }
    }

    // ---- keeping in step

    private val ticker = object : Runnable {
        override fun run() { sync(); if (active) App.main.postDelayed(this, 1000) }
    }

    private var lastKey: String? = null
    private var lastPos = 0L
    private var lastAt = 0L
    private var art: Bitmap? = null
    private var artUrl: String? = null

    /** Something changed (or may have): the session, the notification and the picture-in-picture buttons follow. */
    fun sync(force: Boolean = false) {
        act.keepAwake()
        val p = act.playing
        if (p == null) { if (question != null && active) publishQuestion() else if (active) deactivate(); return }
        if (!active) activate()
        val e = act.engine
        val wants = e?.isPlaying == true
        if (foreground) PlaybackService.hold(wants)
        // a phone in a call stays silent; a TV plays on: what is on its screen is what is being watched, and some boxes
        // have a system app that never gives the focus back
        if (wants && !hasFocus) { if (!act.isTv) { if (!requestFocus()) e?.pause() } else if (SystemClock.elapsedRealtime() - refusedAt > FOCUS_AGAIN_MS) requestFocus() }
        val st = when {
            e?.isPlaying != true -> PlaybackState.STATE_PAUSED
            act.buffering || act.error != null && !act.errorFinal -> PlaybackState.STATE_BUFFERING
            else -> PlaybackState.STATE_PLAYING
        }
        val pos = position(p)
        val now = SystemClock.elapsedRealtime()
        // a seek (or a stall) moved the position away from where the system draws it
        val jumped = st == PlaybackState.STATE_PLAYING && pos >= 0 && kotlin.math.abs(lastPos + (now - lastAt) - pos) > 2500
        val (title, sub) = texts(p)
        val url = p.img ?: p.channel?.logo
        if (url != artUrl) { artUrl = url; art = null }
        if (art == null && url != null) art = App.images.get(url, ART_PX, ART_PX, null)
        val key = "${System.identityHashCode(p)}|$st|$title|$sub|${duration(p)}|${art != null}|$foreground"
        if (!force && !jumped && key == lastKey) return
        lastKey = key; lastPos = pos; lastAt = now
        publish(p, st, pos, title, sub)
        if (foreground) try { nm?.notify(NOTIFICATION_ID, notification()) } catch (_: Throwable) {}
        act.updatePip()
    }

    private fun activate() {
        active = true
        session.isActive = true
        if (!act.isTv) try {
            if (Build.VERSION.SDK_INT >= 33) act.registerReceiver(noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), Context.RECEIVER_NOT_EXPORTED)
            else act.registerReceiver(noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        } catch (_: Throwable) {}
        App.main.removeCallbacks(ticker); App.main.postDelayed(ticker, 1000)
    }

    private fun publishQuestion() {
        if (lastKey == ASKING) return
        lastKey = ASKING
        if (foreground) PlaybackService.hold(false)
        session.setPlaybackState(PlaybackState.Builder().setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP)
            .setState(PlaybackState.STATE_PAUSED, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 0f)
            .addCustomAction(PlaybackState.CustomAction.Builder(STOP, act.getString(R.string.p_still_stop), R.drawable.ic_stop).build()).build())
        session.setMetadata(MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, act.getString(R.string.p_still_q))
            .putString(MediaMetadata.METADATA_KEY_ARTIST, act.getString(R.string.p_still_sub)).build())
        if (foreground) try { nm?.notify(NOTIFICATION_ID, notification()) } catch (_: Throwable) {}
        act.updatePip()
    }

    private fun deactivate() {
        active = false; lastKey = null; art = null; artUrl = null
        App.main.removeCallbacks(ticker)
        try { act.unregisterReceiver(noisy) } catch (_: Throwable) {}
        abandonFocus()
        session.setPlaybackState(PlaybackState.Builder().setState(PlaybackState.STATE_STOPPED, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 0f).build())
        session.isActive = false
        stopService()
        act.updatePip()
    }

    /** The activity is gone: everything is let go. */
    fun release() {
        takeQuestion()
        if (active) deactivate()
        stopService()
        if (sessionMade) session.release()
    }

    private fun position(p: Playing): Long {
        val e = act.engine ?: return -1
        return when (p.kind) { Playing.VOD -> e.position; Playing.CATCHUP -> p.base + e.position; else -> -1 }
    }

    private fun duration(p: Playing): Long = when (p.kind) {
        Playing.VOD -> act.engine?.duration?.coerceAtLeast(0) ?: 0
        Playing.CATCHUP -> p.program?.let { it.stop - it.start } ?: 0
        else -> 0
    }

    /** title and the line under it: the channel and its programme now, the programme of a catch-up, the film / episode */
    private fun texts(p: Playing): Pair<String, String?> {
        val c = p.fallbackOf ?: p.channel
        return when (p.kind) {
            Playing.LIVE -> (c?.name ?: p.title) to c?.let { Epg.now(it)?.title }
            Playing.CATCHUP -> p.title to c?.name
            else -> p.title to p.subtitle
        }
    }

    private fun publish(p: Playing, st: Int, pos: Long, title: String, sub: String?) {
        val live = p.kind == Playing.LIVE
        var actions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP
        actions = actions or if (live) PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS
            else PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_FAST_FORWARD or PlaybackState.ACTION_REWIND
        val b = PlaybackState.Builder().setActions(actions)
            .setState(st, if (pos >= 0) pos else PlaybackState.PLAYBACK_POSITION_UNKNOWN, if (st == PlaybackState.STATE_PLAYING) 1f else 0f)
        // Android 13+ draws its media controls from the session: the ±10 s of a film take the side slots, stop comes last
        if (!live) {
            b.addCustomAction(PlaybackState.CustomAction.Builder(REW, act.getString(R.string.m_rewind, SEEK_MS / 1000), R.drawable.ic_replay10).build())
            b.addCustomAction(PlaybackState.CustomAction.Builder(FWD, act.getString(R.string.m_forward, SEEK_MS / 1000), R.drawable.ic_forward10).build())
        }
        b.addCustomAction(PlaybackState.CustomAction.Builder(STOP, act.getString(R.string.v_stop), R.drawable.ic_stop).build())
        session.setPlaybackState(b.build())
        val m = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, title)
        sub?.let { m.putString(MediaMetadata.METADATA_KEY_ARTIST, it).putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, it) }
        duration(p).takeIf { it > 0 }?.let { m.putLong(MediaMetadata.METADATA_KEY_DURATION, it) }
        art?.let { m.putBitmap(MediaMetadata.METADATA_KEY_ART, it) }
        session.setMetadata(m.build())
    }

    // ---- picture-in-picture buttons

    /** Play / pause between previous / next channel (live), or between 10 s back / forward (film, catch-up). */
    fun pipActions(): List<RemoteAction> {
        if (question != null) return listOf(remote(R.drawable.ic_play, act.getString(R.string.p_still_continue), PLAY), remote(R.drawable.ic_stop, act.getString(R.string.p_still_stop), STOP))
        val p = act.playing ?: return emptyList()
        val on = act.engine?.isPlaying == true
        val pp = remote(if (on) R.drawable.ic_pause else R.drawable.ic_play, act.getString(if (on) R.string.ctl_pause else R.string.ctl_play), PLAY_PAUSE)
        return if (p.kind == Playing.LIVE) listOf(
            remote(R.drawable.ic_prev, act.getString(R.string.km_a_prev_ch), PREV), pp, remote(R.drawable.ic_next, act.getString(R.string.km_a_next_ch), NEXT))
        else listOf(
            remote(R.drawable.ic_replay10, act.getString(R.string.m_rewind, SEEK_MS / 1000), REW), pp,
            remote(R.drawable.ic_forward10, act.getString(R.string.m_forward, SEEK_MS / 1000), FWD))
    }

    /** a short key of [pipActions]: the window's buttons are only sent again when it changes */
    fun pipKey(): String = if (question != null) ASKING else act.playing?.let { "${it.kind == Playing.LIVE}|${act.engine?.isPlaying == true}" } ?: ""

    private fun remote(icon: Int, title: String, a: String) =
        RemoteAction(Icon.createWithResource(act, icon), title, title, actionIntent(act, a))

    // ---- notification and service

    fun startService() {
        if (foreground) return
        foreground = true
        try { act.startForegroundService(Intent(act, PlaybackService::class.java)) } catch (_: Throwable) { foreground = false }
        sync(true)
    }

    /** The service takes its notification down and stops itself (never stopped before it went to the foreground). */
    fun stopService() {
        if (!foreground) return
        foreground = false
        PlaybackService.finish()
    }

    fun notification(): Notification {
        channel(act)
        val p = act.playing
        val asking = question != null
        val (title, sub) = if (asking) act.getString(R.string.p_still_q) to act.getString(R.string.p_still_sub) else p?.let { texts(it) } ?: (act.getString(R.string.app_name) to null)
        val on = act.engine?.isPlaying == true
        fun action(icon: Int, label: String, a: String) = Notification.Action.Builder(Icon.createWithResource(act, icon), label, actionIntent(act, a)).build()
        val pp = action(if (on) R.drawable.ic_pause else R.drawable.ic_play, act.getString(if (on) R.string.ctl_pause else R.string.ctl_play), PLAY_PAUSE)
        val actions = if (asking) listOf(action(R.drawable.ic_play, act.getString(R.string.p_still_continue), PLAY))
        else if (p?.kind == Playing.LIVE) listOf(
            action(R.drawable.ic_prev, act.getString(R.string.km_a_prev_ch), PREV), pp, action(R.drawable.ic_next, act.getString(R.string.km_a_next_ch), NEXT))
        else listOf(
            action(R.drawable.ic_replay10, act.getString(R.string.m_rewind, SEEK_MS / 1000), REW), pp,
            action(R.drawable.ic_forward10, act.getString(R.string.m_forward, SEEK_MS / 1000), FWD))
        val b = Notification.Builder(act, CHANNEL)
            .setSmallIcon(R.drawable.ic_tv)
            .setContentTitle(title).setContentText(sub)
            .setLargeIcon(art)
            .setContentIntent(openApp(act))
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setShowWhen(false).setOngoing(true)
            .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken).apply { if (asking) setShowActionsInCompactView(0, 1) else setShowActionsInCompactView(0, 1, 2) })
        for (a in actions) b.addAction(a)
        b.addAction(action(R.drawable.ic_stop, act.getString(if (asking) R.string.p_still_stop else R.string.v_stop), STOP))
        return b.build()
    }

    companion object {
        const val NOTIFICATION_ID = 11
        const val CHANNEL = "playback"
        const val SEEK_MS = 10_000L
        private const val ART_PX = 320
        /** a refused focus is asked for again after this long (TV) */
        private const val FOCUS_AGAIN_MS = 60_000L
        private const val ASKING = "asking"
        const val PLAY_PAUSE = "com.thoxy.teluma.media.PLAY_PAUSE"
        const val PLAY = "com.thoxy.teluma.media.PLAY"
        const val PAUSE = "com.thoxy.teluma.media.PAUSE"
        const val STOP = "com.thoxy.teluma.media.STOP"
        const val NEXT = "com.thoxy.teluma.media.NEXT"
        const val PREV = "com.thoxy.teluma.media.PREV"
        const val FWD = "com.thoxy.teluma.media.FWD"
        const val REW = "com.thoxy.teluma.media.REW"

        /** the controls of the activity there is (one at a time: the activity is singleTask) */
        var current: MediaControls? = null

        fun channel(ctx: Context) {
            ctx.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                NotificationChannel(CHANNEL, ctx.getString(R.string.p_bg_channel), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        }

        /** back to the app as it was (its task brought to the front, nothing started again) */
        fun openApp(ctx: Context): PendingIntent = PendingIntent.getActivity(ctx, 0,
            Intent(ctx, MainActivity::class.java).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        private fun actionIntent(ctx: Context, a: String): PendingIntent = PendingIntent.getBroadcast(ctx, a.hashCode(),
            Intent(ctx, MediaActionReceiver::class.java).setAction(a), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }
}

/** The buttons of the notification and of the picture-in-picture window (not exported: only our own intents). */
class MediaActionReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) { i.action?.let { MediaControls.current?.command(it) } }
}
