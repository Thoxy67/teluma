package com.thoxy.teluma.player

import com.thoxy.teluma.util.netLog
import android.content.Context
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import com.thoxy.teluma.App
import com.thoxy.teluma.util.Http
import dev.jdtech.mpv.MPVLib
import java.util.Locale

/** libmpv (ffmpeg inside): plays what MediaCodec/ExoPlayer cannot (odd TS, AC3/DTS, interlaced, ...). */
class MpvEngine(ctx: Context) : Engine, SurfaceHolder.Callback, MPVLib.EventObserver, MPVLib.LogObserver {
    override val name = "mpv"
    private val surface = SurfaceView(ctx)
    override val view: View get() = surface
    override var listener: Engine.Listener? = null

    private val app = ctx.applicationContext
    private val mpv: MPVLib = MPVLib.create(app) ?: throw IllegalStateException("libmpv failed to start")
    // written by the mpv event thread, read by the UI
    @Volatile private var pos = 0.0
    @Volatile private var dur = 0.0
    @Volatile private var paused = false
    private var hasSurface = false
    private var pendingStart = 0L
    private var released = false

    /** the system caption style changed (Settings > Accessibility > Captions): mpv's text subtitles follow it at once */
    private val captions = object : android.view.accessibility.CaptioningManager.CaptioningChangeListener() {
        override fun onEnabledChanged(enabled: Boolean) = applySubStyle()
        override fun onUserStyleChanged(userStyle: android.view.accessibility.CaptioningManager.CaptionStyle) = applySubStyle()
        override fun onFontScaleChanged(fontScale: Float) = applySubStyle()
    }

    private fun applySubStyle() {
        if (released) return
        for ((k, v) in SubStyle.mpvOptions(app)) try { mpv.setPropertyString(k, v) } catch (_: Throwable) {}
    }

    /** the screen changed its mode (auto frame rate, a new HDMI sink): mpv times its frames by the new refresh rate */
    private val displays = object : android.hardware.display.DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) {}
        override fun onDisplayRemoved(id: Int) {}
        override fun onDisplayChanged(id: Int) {
            if (released || id != android.view.Display.DEFAULT_DISPLAY) return
            refreshRate()?.let { try { mpv.setPropertyString("display-fps-override", it) } catch (_: Throwable) {} }
        }
    }

    /** the refresh rate of the screen's mode of the moment, as mpv takes it; null when the system does not tell */
    private fun refreshRate(): String? = try {
        app.getSystemService(android.hardware.display.DisplayManager::class.java)?.getDisplay(android.view.Display.DEFAULT_DISPLAY)
            ?.mode?.refreshRate?.takeIf { it > 1f }?.toString()
    } catch (_: Throwable) { null }

    init {
        // demuxer cache (native memory): small on boxes with 1-2 GB of RAM, where a big one gets the app killed
        val am = ctx.getSystemService(android.app.ActivityManager::class.java)
        val mi = android.app.ActivityManager.MemoryInfo().also { am?.getMemoryInfo(it) }
        val cacheMb = when {
            am?.isLowRamDevice == true || mi.totalMem in 1..(1500L shl 20) -> 24
            mi.totalMem in 1..(2600L shl 20) || Runtime.getRuntime().maxMemory() <= 300L shl 20 -> 48
            else -> 96
        }
        val o = mapOf(
            "vo" to "gpu", "gpu-context" to "android", "opengl-es" to "yes",
            "hwdec" to if (App.prefs.mpvHw) "mediacodec,mediacodec-copy" else "no",
            "hwdec-codecs" to "h264,hevc,mpeg4,mpeg2video,vp8,vp9,av1",
            "ao" to "audiotrack,opensles", "audio-set-media-role" to "yes",
            "tls-verify" to "yes", "cache" to "yes", "cache-pause" to "yes",
            "cache-pause-initial" to if (App.prefs.prebufferMs >= 1000) "yes" else "no",
            // after a stall mpv resumes once this much is buffered again (the start is cache-pause-initial's business);
            // the picture comes back ~0.45 s after that much is in (measured: 2.5 s -> 2.9-3.0 s, 3 s -> 3.3-3.6 s after the
            // data), ExoPlayer's ~0.2 s: 0.25 s less makes both resume about when the reference does (3.0-3.3 s at 3 s)
            "cache-pause-wait" to rebufferWait,
            "cache-secs" to "${App.prefs.buffer.coerceIn(5, 300)}",
            "demuxer-max-bytes" to "${cacheMb * 1024 * 1024}", "demuxer-max-back-bytes" to "${minOf(16, cacheMb / 2) * 1024 * 1024}",
            "demuxer-readahead-secs" to "${App.prefs.buffer.coerceIn(5, 300)}",
            "network-timeout" to "20", "stream-lavf-o" to MpvOptions.RECONNECT,
            "keepaspect" to "no", "idle" to "yes", "force-window" to "no", "input-default-bindings" to "no",
            "user-agent" to Http.ua(), "alang" to "", "slang" to "", "sid" to "no",
            // closed captions of the H.264 / MPEG-2 picture are a track like the others (ExoPlayer offers them too)
            "sub-create-cc-track" to "yes",
            "save-position-on-quit" to "no", "vd-lavc-film-grain" to "cpu",
            "video-sync" to "audio", "interpolation" to "no", "deinterlace" to "auto",
            "audio-spdif" to MpvOptions.spdif(App.prefs.passthrough, outputTakes(ctx)),
            "vd-lavc-threads" to "0",
        )
        // mpv's own defaults are those of a desktop GPU (lanczos and hermite scalers in linear light, dithering, the HDR
        // peak measured by a compute shader on every frame): a 4K HDR film stuttered on a Mali-G31 box where the mpv app,
        // which starts from this profile, played it smoothly. First, so that the options below still have the last word
        mpv.setOptionString("profile", "fast")
        for ((k, v) in o) mpv.setOptionString(k, v)
        // Android's GPU context tells mpv no refresh rate: without one it cannot tell a late frame from one on time
        refreshRate()?.let { mpv.setOptionString("display-fps-override", it) }
        // text subtitles look like the system caption style (Settings > Accessibility > Captions), as ExoPlayer's do
        for ((k, v) in SubStyle.mpvOptions(ctx)) mpv.setOptionString(k, v)
        mpv.init()
        // (ready before the first stream needs it)
        if (!CaBundle.acceptAny) App.io.execute { CaBundle.file(app) }
        app.getSystemService(android.view.accessibility.CaptioningManager::class.java)?.addCaptioningChangeListener(captions)
        try { app.getSystemService(android.hardware.display.DisplayManager::class.java)?.registerDisplayListener(displays, android.os.Handler(android.os.Looper.getMainLooper())) } catch (_: Throwable) {}
        // the library asks for verbose messages: hundreds of logcat lines per stream, each through JNI. Warnings are enough.
        try { mpv.requestLogMessages("warn") } catch (_: Throwable) {}
        mpv.addObserver(this)
        // ffmpeg's warnings say the HTTP status of a refused stream ("HTTP error 403 Forbidden"): Playback reads it
        // as ExoPlayer's (a busy account, a refusal right after a zap)
        try { mpv.addLogObserver(this) } catch (_: Throwable) {}
        for ((p, f) in listOf(
            "time-pos" to MPVLib.MpvFormat.MPV_FORMAT_DOUBLE, "duration" to MPVLib.MpvFormat.MPV_FORMAT_DOUBLE,
            "pause" to MPVLib.MpvFormat.MPV_FORMAT_FLAG, "paused-for-cache" to MPVLib.MpvFormat.MPV_FORMAT_FLAG,
            "video-out-params/dw" to MPVLib.MpvFormat.MPV_FORMAT_INT64, "video-out-params/dh" to MPVLib.MpvFormat.MPV_FORMAT_INT64,
            "idle-active" to MPVLib.MpvFormat.MPV_FORMAT_FLAG, "seekable" to MPVLib.MpvFormat.MPV_FORMAT_FLAG,
            "frame-drop-count" to MPVLib.MpvFormat.MPV_FORMAT_INT64, "decoder-frame-drop-count" to MPVLib.MpvFormat.MPV_FORMAT_INT64,
            "container-fps" to MPVLib.MpvFormat.MPV_FORMAT_DOUBLE,
            "track-list" to MPVLib.MpvFormat.MPV_FORMAT_NONE, "aid" to MPVLib.MpvFormat.MPV_FORMAT_NONE, "sid" to MPVLib.MpvFormat.MPV_FORMAT_NONE,
            "chapter-list" to MPVLib.MpvFormat.MPV_FORMAT_NONE,
        )) mpv.observeProperty(p, f)
        surface.holder.addCallback(this)
    }

    /**
     * mpv waits for cache-pause-wait seconds of stream both at the start (cache-pause-initial) and after a stall: the
     * start would wait for the rebuffer amount (3 s by default) instead of the prebuffer one (1.5 s), as ExoPlayer
     * does. The start gets the prebuffer amount, and the rebuffer amount comes back once the stream plays.
     */
    private val rebufferWait get() = "%.2f".format(Locale.US, ((App.prefs.rebufferMs - 250).coerceAtLeast(500) + relayExtra) / 1000.0)
    private val startWait get() = "%.2f".format(Locale.US, (startMs + relayExtra) / 1000.0)
    @Volatile override var live = false
    @Volatile override var archive = false
    /** the stream wanted before this one starts ([QuickStart] for a channel) */
    private var startMs = 1_000
    private var quickUrl: String? = null
    @Volatile private var playsSince = 0L
    /** a relayed stream waits for this much more ([Engine.relayed]; mpv: fixed, no raise after a stall) */
    @Volatile private var relayExtra = 0L
    override var relayed: Boolean
        get() = relayExtra > 0
        set(v) { relayExtra = if (v) RELAY_START_EXTRA_MS else 0L }
    @Volatile private var starting = false
    @Volatile private var restarted = false
    @Volatile private var cachePaused = false
    @Volatile private var restartPos = 0.0

    /** the stream plays: later stalls wait for the rebuffer amount again */
    private fun started() {
        if (!starting) return
        starting = false
        playsSince = android.os.SystemClock.elapsedRealtime()
        try { mpv.setPropertyString("cache-pause-wait", rebufferWait) } catch (_: Throwable) {}
    }

    /**
     * Which undecoded sounds ([MpvOptions.SPDIF]) the sound output of the moment takes (HDMI sink, its EDID), as
     * ExoPlayer finds out for its own passthrough. When that cannot be asked, all of them, as before.
     */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun outputTakes(ctx: Context): (String) -> Boolean = try {
        val caps = androidx.media3.exoplayer.audio.AudioCapabilities.getCapabilities(ctx, androidx.media3.common.AudioAttributes.DEFAULT, null, emptyList())
        val takes: (String) -> Boolean = { name ->
            when (name) {
                "ac3" -> caps.supportsEncoding(androidx.media3.common.C.ENCODING_AC3)
                "eac3" -> caps.supportsEncoding(androidx.media3.common.C.ENCODING_E_AC3) || caps.supportsEncoding(androidx.media3.common.C.ENCODING_E_AC3_JOC)
                "dts" -> caps.supportsEncoding(androidx.media3.common.C.ENCODING_DTS)
                "dts-hd" -> caps.supportsEncoding(androidx.media3.common.C.ENCODING_DTS_HD)
                "truehd" -> caps.supportsEncoding(androidx.media3.common.C.ENCODING_DOLBY_TRUEHD)
                else -> false
            }
        }
        takes
    } catch (_: Throwable) { { _: String -> true } }

    private var dw = 0L
    private var dh = 0L

    /** mpv's counters of the pictures it did not show, and the rate of the stream (0: not stated) */
    @Volatile private var dropped = 0L
    @Volatile private var decoderDropped = 0L
    @Volatile private var fps = 0.0
    private val frames = FrameWatch()
    /** asked once a second by [Recovery.tick]; the values come with mpv's events: asking mpv could hold the main thread */
    override val frozenMs: Long get() =
        if (released || !hasSurface || !surface.isShown || vidBefore != null || paused || cachePaused || starting || dw <= 0) 0
        else frames.look(android.os.SystemClock.elapsedRealtime(), (pos * 1000).toLong(), fps, dropped + decoderDropped)

    override fun play(url: String, opts: com.thoxy.teluma.data.StreamOpts?, startMs: Long) {
        httpCode = 0; timedOut = false; certRefused = false; opened = false
        // certificates are checked as ExoPlayer checks them, unless Settings > Playback says otherwise
        val check = !CaBundle.acceptAny
        mpv.setPropertyString("tls-verify", if (check) "yes" else "no")
        wantPause = false
        // the panel of an account of one or two streams that does not answer is likely at its limit: ffmpeg must not ask it again by itself
        mpv.setPropertyString("stream-lavf-o", if (scarce) MpvOptions.RECONNECT_SCARCE else MpvOptions.RECONNECT)
        val h = MpvOptions.headers(opts?.extraHeaders.orEmpty())
        mpv.setPropertyString("user-agent", opts?.userAgent?.ifBlank { null } ?: h.userAgent ?: Http.ua())
        applyOpts(opts, h)
        mpv.setPropertyString("start", if (startMs > 0) "%.1f".format(Locale.US, startMs / 1000.0) else "none")
        pendingStart = startMs
        pos = 0.0; dur = 0.0; canSeek = true
        starting = true; restarted = false; playsSince = 0L
        val preload = App.prefs.prebufferMs.coerceIn(250, 30_000)
        this.startMs = QuickStart.startMs(url, live && !archive, preload)
        quickUrl = if (this.startMs < preload) url else null
        mpv.setPropertyString("cache-pause-wait", startWait)
        listener?.onBuffering(true)
        val host = if (url.startsWith("http", true)) try { java.net.URL(url).host } catch (_: Throwable) { null } else null
        // the stream playing goes first (its connection closes before the next one opens: one-connection accounts)
        if (streamHost != null && streamHost == host) { leaving(); mpv.command(arrayOf("stop")) }
        else leaving()
        streamHost = host
        val seq = ++loads
        if (host == null && !(check && TLS_SCHEME.containsMatchIn(url))) { if (hasSurface) load(url) else pendingUrl = url; return }
        // mpv opens its connection at once: it first waits (off the main thread) for what this device is closing to the
        // same server (the other engine's stream, a relay, a recording, the stream just stopped)
        Thread({
            if (host != null) ConnGate.settle(host, ConnGate.SCARCE_WAIT_MS)
            // (a plain http address can lead to an https one)
            val ca = if (check) CaBundle.file(app) else null
            App.main.post { if (loads != seq || released) return@post; if (ca != null) mpv.setPropertyString("tls-ca-file", ca)
                // nothing to check with (no store, no room for the file; CaBundle wrote it down): this stream plays unchecked, else none over https would
                else if (check) { mpv.setPropertyString("tls-verify", "no"); com.thoxy.teluma.feature.Journal.add("player", "no authorities for mpv: certificate not checked") }
                if (hasSurface) load(url) else pendingUrl = url }
        }, "mpv-settle").apply { isDaemon = true }.start()
    }

    /** loads asked for: a settle that ends after another play or a stop loads nothing */
    @Volatile private var loads = 0

    /** the server of the stream playing, and the one whose connection mpv is closing (until its end-file event) */
    private var streamHost: String? = null
    @Volatile private var closingHost: String? = null
    private fun leaving() {
        val h = streamHost ?: return
        streamHost = null
        closedNow()
        closingHost = h
        closingLog = streamLog; streamLog = null
        ConnGate.leaving(h)
        // mpv says when the file ended; if it never does, the gate's own bound lets what waits go
        App.main.postDelayed({ if (closingHost == h) closedNow() }, ConnGate.SCARCE_WAIT_MS + 1_000)
    }
    // asked by the main thread and by mpv's: the gate must hear once that the connection closed
    @Synchronized private fun closedNow() { closingHost?.let { closingHost = null; ConnGate.left(it) }; netLog.end(closingLog); closingLog = null }
    /** the stream's connection and the one being closed, in the debug build's request log ([netLog]) */
    @Volatile private var streamLog: Any? = null
    @Volatile private var closingLog: Any? = null

    private var pendingUrl: String? = null

    /**
     * The playlist's headers for this stream (they would stay for the next one otherwise): Referer as mpv's referrer,
     * the others as http-header-fields (one item each, commas in values kept). ClearKey keys go to ffmpeg's demuxers
     * (decryption_key: one key, MP4 / CENC); Widevine and PlayReady cannot be played by mpv.
     */
    private fun applyOpts(opts: com.thoxy.teluma.data.StreamOpts?, h: MpvOptions.Headers) {
        try {
            mpv.setPropertyString("referrer", h.referrer)
            mpv.command(arrayOf("change-list", "http-header-fields", "clr", ""))
            for (f in h.fields) mpv.command(arrayOf("change-list", "http-header-fields", "append", f))
            mpv.command(arrayOf("change-list", "demuxer-lavf-o", "clr", ""))
            val key = opts?.drm?.takeIf { it.scheme == com.thoxy.teluma.data.Drm.CLEARKEY }?.keys?.values?.firstOrNull()
            if (key != null) {
                mpv.command(arrayOf("change-list", "demuxer-lavf-o", "append", "decryption_key=$key"))
                mpv.command(arrayOf("change-list", "demuxer-lavf-o", "append", "cenc_decryption_key=$key"))
            }
        } catch (_: Throwable) { /* an older libmpv without one of these: the stream is tried without */ }
    }

    private fun load(url: String) {
        if (streamHost != null) { netLog.end(streamLog); streamLog = netLog.begin(url, "mpv $loads") }
        // a recording or another local file: opened here, mpv gets its descriptor (see LocalMedia.mpvTarget)
        mpv.command(arrayOf("loadfile", LocalMedia.mpvTarget(url, ::openFd), "replace"))
        // a pause pressed while the stream was opening stays
        mpv.setPropertyBoolean("pause", wantPause)
    }

    /** A local path or a content:// URI opened read-only; the descriptor is detached: mpv owns and closes it. */
    private fun openFd(target: String): Int? {
        val pfd = if (target.startsWith("/")) android.os.ParcelFileDescriptor.open(java.io.File(target), android.os.ParcelFileDescriptor.MODE_READ_ONLY)
            else app.contentResolver.openFileDescriptor(android.net.Uri.parse(target), "r")
        return pfd?.detachFd()
    }

    override fun addSubtitle(path: String, lang: String?, label: String?): Boolean =
        try { mpv.command(arrayOf("sub-add", path, "select", label.orEmpty(), lang.orEmpty())); true } catch (_: Throwable) { false }

    override fun stop() { pendingUrl = null; loads++; leaving(); mpv.command(arrayOf("stop")) }
    private var wantPause = false
    @Volatile override var scarce = false
    override fun pause() { wantPause = true; mpv.setPropertyBoolean("pause", true) }
    override fun resume() { wantPause = false; mpv.setPropertyBoolean("pause", false) }
    override val isPlaying get() = !paused
    override fun seekTo(ms: Long) { if (ms <= 0 || canSeek) mpv.command(arrayOf("seek", "%.2f".format(Locale.US, ms / 1000.0), "absolute")) }
    @Volatile override var canSeek = true; private set
    /** until mpv says where it is, the place it was asked to start at (0 would be kept as the resume point) */
    override val position get() = if (starting && pos == 0.0) pendingStart else (pos * 1000).toLong()
    /** of a stream without a length mpv gives what it has read so far, which would make any moment the end: not known then */
    override val duration get() = if (canSeek) (dur * 1000).toLong() else 0L

    override fun chapters(): List<Chapter> = Chapters.tidy((0 until (mpv.getPropertyInt("chapter-list/count") ?: 0)).mapNotNull { i ->
        mpv.getPropertyDouble("chapter-list/$i/time")?.let { Chapter((it * 1000).toLong(), mpv.getPropertyString("chapter-list/$i/title")) }
    })

    override fun tracks(type: Int): List<Track> {
        val want = when (type) { Engine.TRACK_AUDIO -> "audio"; Engine.TRACK_TEXT -> "sub"; else -> "video" }
        val n = mpv.getPropertyInt("track-list/count") ?: 0
        val out = ArrayList<Track>()
        // an MP4 file states the bitrate of each track (btrt / esds, read by ExoPlayer): libavformat gives the same figure
        val mp4 = mpv.getPropertyString("file-format").orEmpty().let { "mp4" in it || "mov" in it }
        for (i in 0 until n) {
            if (mpv.getPropertyString("track-list/$i/type") != want) continue
            val id = mpv.getPropertyInt("track-list/$i/id") ?: continue
            fun b(k: String) = mpv.getPropertyBoolean("track-list/$i/$k") == true
            val codec = Codecs.ofFfmpeg(mpv.getPropertyString("track-list/$i/codec"))
            // no decoder in this build (teletext needs libzvbi); with ExoPlayer the app decodes them itself ([TeletextReader])
            if (codec == "dvb_teletext") continue
            var flags = 0
            if (b("forced")) flags = flags or Track.FORCED
            if (b("default")) flags = flags or Track.DEFAULT
            if (b("hearing-impaired") || codec == "cea608") flags = flags or Track.SDH
            if (b("visual-impaired")) flags = flags or Track.DESCRIBES_VIDEO
            out += Track(id.toString(), type, mpv.getPropertyString("track-list/$i/lang"), mpv.getPropertyString("track-list/$i/title"), codec,
                mpv.getPropertyInt("track-list/$i/demux-channel-count") ?: 0, if (mp4 || codec in BITRATE_CODECS) mpv.getPropertyInt("track-list/$i/demux-bitrate") ?: 0 else 0,
                mpv.getPropertyInt("track-list/$i/demux-w") ?: 0, mpv.getPropertyInt("track-list/$i/demux-h") ?: 0, flags, b("selected"))
        }
        // closed captions of the picture come first, as ExoPlayer lists them (with the video track they ride on)
        return when (type) {
            Engine.TRACK_TEXT -> out.sortedBy { if (it.codec == "cea608" || it.codec == "cea708") 0 else 1 }
            // ExoPlayer lists the sounds of the device's decoders first, then those of its software decoder (AC-3, DTS...
            // on most boxes): the reference shows them in that order, so this list does too
            Engine.TRACK_AUDIO -> out.sortedBy { if (Codecs.platformDecodes(it.codec)) 0 else 1 }
            else -> out
        }
    }

    override fun selectTrack(type: Int, id: String?) {
        val p = when (type) { Engine.TRACK_AUDIO -> "aid"; Engine.TRACK_TEXT -> "sid"; else -> "vid" }
        mpv.setPropertyString(p, id ?: "no")
    }

    override fun prefer(audio: List<String>, text: List<String>) {
        // options for the next file: the picks of the last one are dropped
        mpv.setPropertyString("alang", audio.joinToString(","))
        mpv.setPropertyString("aid", "auto")
        mpv.setPropertyString("slang", text.joinToString(","))
        mpv.setPropertyString("sid", if (text.isEmpty()) "no" else "auto")
    }

    override val drawsSubtitles = true

    private companion object {
        /** ExoPlayer knows the bitrate of these sounds only (from their frame headers): the same names with both engines */
        val BITRATE_CODECS = setOf("ac3", "eac3", "dts")
        /** TLS outside of http */
        val TLS_SCHEME = Regex("^(rtsps|rtmps|rtmpts|tls)://", RegexOption.IGNORE_CASE)
    }

    override fun badges(): List<String> = Engine.badgesOf(mpv.getPropertyInt("video-params/h") ?: 0,
        (mpv.getPropertyDouble("container-fps") ?: mpv.getPropertyDouble("estimated-vf-fps") ?: 0.0).toFloat(),
        mpv.getPropertyInt("audio-params/channel-count") ?: 0)

    override fun info(): String = listOfNotNull(
        mpv.getPropertyInt("video-params/w")?.let { w -> "$w×${mpv.getPropertyInt("video-params/h")}" },
        mpv.getPropertyString("video-codec")?.substringBefore(' '),
        // the transfer of the picture (mpv draws it itself, tone-mapped for the screen)
        when (mpv.getPropertyString("video-params/gamma")) { "pq" -> "HDR10"; "hlg" -> "HLG"; else -> null },
        mpv.getPropertyString("hwdec-current")?.takeIf { it != "no" }?.let { "hw:$it" },
        mpv.getPropertyString("audio-codec-name")?.let { a -> a + (mpv.getPropertyInt("audio-params/channel-count")?.let { " ${it}ch" } ?: "") },
        mpv.getPropertyDouble("estimated-vf-fps")?.let { "%.0ffps".format(it) },
        // frames the decoder or the screen could not show in time: a picture that stutters says so here
        ((mpv.getPropertyInt("frame-drop-count") ?: 0) + (mpv.getPropertyInt("decoder-frame-drop-count") ?: 0)).takeIf { it > 0 }?.let { "drop:$it" },
    ).joinToString("  ·  ")

    override var volume: Float
        get() = (mpv.getPropertyDouble("volume") ?: 100.0).toFloat() / 100f
        set(v) { mpv.setPropertyDouble("volume", v * 100.0) }

    override val frameRate get() = (mpv.getPropertyDouble("container-fps") ?: 0.0).toFloat()

    override fun setAudioDelay(ms: Int): Boolean { mpv.setPropertyDouble("audio-delay", ms / 1000.0); return true }
    override fun filterSdh(on: Boolean) { mpv.setPropertyString("sub-filter-sdh", if (on) "yes" else "no") }
    override fun setSubtitleDelay(ms: Int): Boolean { mpv.setPropertyDouble("sub-delay", ms / 1000.0); return true }
    override val bitsPerSecond get() = ((mpv.getPropertyDouble("video-bitrate") ?: 0.0) + (mpv.getPropertyDouble("audio-bitrate") ?: 0.0)).toLong()
    override fun stats(): List<String> = listOfNotNull(
        info(),
        bitsPerSecond.takeIf { it > 0 }?.let { "%.1f Mbps".format(it / 1e6) },
        mpv.getPropertyDouble("demuxer-cache-duration")?.let { "buffer: %.1f s".format(it) },
        mpv.getPropertyDouble("avsync")?.let { "a/v: %.0f ms".format(it * 1000) },
        frameRate.takeIf { it > 0 }?.let { "%.2f fps".format(it) },
    )
    override fun setSpeed(speed: Float): Boolean { mpv.setPropertyDouble("speed", speed.toDouble()); return true }
    // mpv does not tell its audio session: its own gain (12 dB at most). This build has no compressor: no night mode
    override fun setSound(boostDb: Int, night: Boolean): Boolean { try { mpv.setPropertyDouble("volume-gain", boostDb.toDouble()) } catch (_: Throwable) {}; return false }

    /** the video track chosen before the pictures went off ("vid=no"), given back after */
    private var vidBefore: String? = null

    override fun setVideoEnabled(on: Boolean) {
        if (released) return
        try {
            if (!on) { if (vidBefore == null) vidBefore = mpv.getPropertyString("vid")?.takeIf { it != "no" } ?: "auto"; mpv.setPropertyString("vid", "no") }
            else vidBefore?.let { vidBefore = null; mpv.setPropertyString("vid", it) }
        } catch (_: Throwable) {}
    }

    override fun release() {
        if (released) return
        released = true
        app.getSystemService(android.view.accessibility.CaptioningManager::class.java)?.removeCaptioningChangeListener(captions)
        try { app.getSystemService(android.hardware.display.DisplayManager::class.java)?.unregisterDisplayListener(displays) } catch (_: Throwable) {}
        surface.holder.removeCallback(this)
        mpv.removeObserver(this)
        try { mpv.removeLogObserver(this) } catch (_: Throwable) {}
        try { mpv.command(arrayOf("stop")) } catch (_: Throwable) {}
        // its events no longer come: destroying mpv closes its connections; a moment is given for the socket to go
        streamHost?.let { ConnGate.linger(it) }; streamHost = null
        if (hasSurface) { mpv.detachSurface(); hasSurface = false }
        mpv.destroy()
        closedNow()
        netLog.end(streamLog); streamLog = null
    }

    // ---- surface

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (released) return
        mpv.attachSurface(holder.surface)
        hasSurface = true
        mpv.setOptionString("force-window", "yes")
        val u = pendingUrl
        pendingUrl = null
        if (u != null) load(u) else mpv.setPropertyString("vo", "gpu")
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (!released) mpv.setPropertyString("android-surface-size", "${width}x$height")
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        if (released) return
        mpv.setPropertyString("vo", "null")
        mpv.setOptionString("force-window", "no")
        mpv.detachSurface()
        hasSurface = false
    }

    // ---- events (mpv thread)

    override fun eventProperty(property: String) {
        when (property) { "track-list", "aid", "sid" -> App.main.post { if (!released) listener?.onTracksChanged() }
            "chapter-list" -> App.main.post { if (!released) listener?.onChapters() } }
    }
    override fun eventProperty(property: String, value: Long) {
        when (property) {
            "video-out-params/dw" -> { dw = value; size(); ZapTrace.mark("mpv.videoOut $value", first = true) }
            "video-out-params/dh" -> { dh = value; size() }
            "frame-drop-count" -> dropped = value
            "decoder-frame-drop-count" -> decoderDropped = value
        }
    }

    private fun size() {
        val w = dw.toInt(); val h = dh.toInt()
        if (w > 0 && h > 0) App.main.post { listener?.onVideoSize(w, h) }
    }

    override fun eventProperty(property: String, value: Double) {
        when (property) {
            "time-pos" -> { pos = value; if (starting && restarted && !cachePaused && value > restartPos + 0.2) started() }
            "duration" -> dur = value
            "container-fps" -> fps = value
        }
    }

    override fun eventProperty(property: String, value: Boolean) {
        when (property) {
            "pause" -> paused = value
            "seekable" -> canSeek = value
            // nothing is open any more, whatever ended it
            "idle-active" -> if (value) closedNow()
            "paused-for-cache" -> {
                ZapTrace.mark("mpv.pausedForCache $value")
                cachePaused = value
                val since = playsSince
                if (value && since > 0) quickUrl?.let { QuickStart.stalled(it, android.os.SystemClock.elapsedRealtime() - since) }
                if (!value && restarted) started()
                App.main.post { listener?.onBuffering(value) }
            }
        }
    }

    override fun eventProperty(property: String, value: String) {}

    /** subtitle files of the next stream: added once the file is loaded (sub-add needs it) */
    @Volatile private var sideSubs: List<SideSub> = emptyList()
    override fun sideSubtitles(subs: List<SideSub>) { sideSubs = subs }

    override fun event(eventId: Int) {
        if (ZapTrace.on) when (eventId) {
            MPVLib.MpvEvent.MPV_EVENT_START_FILE -> ZapTrace.mark("mpv.startFile")
            MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED -> ZapTrace.mark("mpv.fileLoaded")
            MPVLib.MpvEvent.MPV_EVENT_AUDIO_RECONFIG -> ZapTrace.mark("mpv.audioReconfig")
            MPVLib.MpvEvent.MPV_EVENT_VIDEO_RECONFIG -> ZapTrace.mark("mpv.videoReconfig")
            MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART -> ZapTrace.mark("mpv.PLAYBACK_RESTART (picture and sound run)")
        }
        when (eventId) {
            MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART, MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED -> App.main.post { listener?.onBuffering(false) }
        }
        if (eventId == MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED) { opened = true; startTracks() }
        // the stream left is closed: its connection with it
        if (eventId == MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED) streamLog?.let { l -> netLog.answered(l, 200, "", -1) }
        if (eventId == MPVLib.MpvEvent.MPV_EVENT_END_FILE) {
            // a file that ended while nothing was leaving it: it failed or came to its end
            if (closingHost == null && eventId == MPVLib.MpvEvent.MPV_EVENT_END_FILE) { netLog.end(streamLog); streamLog = null }
            closedNow()
        }
        if (eventId == MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART) { restartPos = pos; restarted = true }
        if (eventId == MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED) for (s in sideSubs)
            try { mpv.command(arrayOf("sub-add", s.url, "auto", s.title ?: s.lang ?: s.format, s.lang ?: "")) } catch (_: Throwable) {}
    }

    /**
     * The file is open, its sound not started yet: the sound Playback would pick is selected here, on mpv's event thread
     * (the main thread can be held by mpv while it opens the stream, and the track list reaches it only once the
     * stream plays: the stream would start on mpv's pick and switch a moment later).
     */
    private fun startTracks() {
        if (released) return
        try {
            val all = tracks(Engine.TRACK_AUDIO)
            val a = listener?.startAudio(all) ?: return
            if (!a.selected) { ZapTrace.mark("mpv starts on audio $a"); mpv.setPropertyString("aid", a.id) }
        } catch (_: Throwable) {}
    }

    /** the HTTP status of the stream's last failed request, as ffmpeg told it (0: none) */
    @Volatile private var httpCode = 0
    override val lastHttpCode get() = httpCode

    /** ffmpeg said that the server did not answer in time */
    @Volatile private var timedOut = false
    private val httpError = Regex("(?:HTTP error|Server returned) (\\d{3})")
    override fun logMessage(prefix: String, level: Int, text: String) {
        httpError.find(text)?.let { httpCode = it.groupValues[1].toInt() }
        if (text.contains("timed out", true)) timedOut = true
        if (!certRefused && CaBundle.refused(text)) {
            certRefused = true
            // said at once: ffmpeg would ask the same server again and again before it gives up
            if (!opened) certificate()
        }
    }

    /** the server's certificate was refused, and whether the stream had opened before that */
    @Volatile private var certRefused = false
    @Volatile private var opened = false
    private fun certificate() {
        val seq = loads
        App.main.post { if (!released && loads == seq && certRefused) { stop(); listener?.onCertificate() } }
    }

    override fun eventEndFile(reason: Int, error: Int) {
        // reason: 0 eof, 2 stop, 3 quit, 4 error, 5 redirect
        when (reason) {
            0 -> App.main.post { listener?.onEnded() }
            4 -> if (certRefused) certificate() else App.main.post { listener?.onError("mpv error $error" + if (timedOut) " (timeout)" else "", false) }
        }
    }
}
