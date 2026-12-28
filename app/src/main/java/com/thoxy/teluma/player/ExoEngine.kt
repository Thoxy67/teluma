package com.thoxy.teluma.player

import android.content.Context
import android.net.Uri
import android.view.SurfaceView
import android.view.View
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.text.Cue
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.TsExtractor
import com.thoxy.teluma.App
import com.thoxy.teluma.util.Http

@OptIn(UnstableApi::class)
class ExoEngine(ctx: Context, /** one of the screens of multiview: up to nine share the memory */ private val tile: Boolean = false) : Engine, Player.Listener {
    override val name = "ExoPlayer"
    private val ctx = ctx
    /**
     * The picture's surface. A new one replaces it before another film or after live TV ([freshSurface]): on Amlogic
     * boxes the last picture of the previous stream, kept by the surface, goes back to the video layer as soon as the
     * player shows again, sets the HDMI output for it (HDR10 of another film) and leaves a Dolby Vision start black.
     */
    private var surface: SurfaceView = newSurface()
    override val view: View get() = surface
    /** a picture was shown on [surface] */
    private var shown = false
    /** the player waits for [surface] to exist before it opens the stream (no codec started on a placeholder surface) */
    private var waitSurface = false
    private var pendingPrepare = false
    private val prepareAnyway = Runnable { if (pendingPrepare) { pendingPrepare = false; waitSurface = false; prepareNow() } }

    private fun newSurface(): SurfaceView = SurfaceView(ctx).also { v ->
        v.holder.addCallback(object : android.view.SurfaceHolder.Callback {
            override fun surfaceCreated(h: android.view.SurfaceHolder) {
                if (v === surface) picturesDue()
                if (v !== surface || !pendingPrepare) return
                // after the player's own callback (added first) took the surface
                App.main.post { if (v === surface && pendingPrepare) { App.main.removeCallbacks(prepareAnyway); prepareAnyway.run() } }
            }
            override fun surfaceChanged(h: android.view.SurfaceHolder, f: Int, w: Int, hh: Int) {}
            override fun surfaceDestroyed(h: android.view.SurfaceHolder) {}
        })
    }

    override fun freshSurface(): Boolean {
        if (!shown || released) return false
        player.stop()
        surface = newSurface()
        shown = false
        waitSurface = true
        player.setVideoSurfaceView(surface)
        return true
    }
    override var listener: Engine.Listener? = null

    private val http = DefaultHttpDataSource.Factory()
        .setUserAgent(Http.ua())
        .setAllowCrossProtocolRedirects(true)
        .setConnectTimeoutMs(15_000)
        .setReadTimeoutMs(20_000)
        .setTransferListener(object : androidx.media3.datasource.TransferListener {
            override fun onTransferInitializing(source: androidx.media3.datasource.DataSource, spec: androidx.media3.datasource.DataSpec, network: Boolean) {}
            override fun onTransferStart(source: androidx.media3.datasource.DataSource, spec: androidx.media3.datasource.DataSpec, network: Boolean) {}
            override fun onTransferEnd(source: androidx.media3.datasource.DataSource, spec: androidx.media3.datasource.DataSpec, network: Boolean) {}
            override fun onBytesTransferred(source: androidx.media3.datasource.DataSource, spec: androidx.media3.datasource.DataSpec, network: Boolean, bytes: Int) =
                meter.add(bytes, android.os.SystemClock.elapsedRealtime())
        })
    private val selector = DefaultTrackSelector(ctx).apply {
        parameters = buildUponParameters()
            // subtitles only when asked for (Playback decides per channel)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .setTunnelingEnabled(App.prefs.tunneling)
            .apply { if (App.prefs.surround) setPreferredAudioMimeTypes(MimeTypes.AUDIO_E_AC3_JOC, MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_AC3, MimeTypes.AUDIO_DTS) }
            .setSelectUndeterminedTextLanguage(true)
            .build()
    }
    private val player: ExoPlayer
    private var retries = 0
    @Volatile private var lastUrl: String? = null
    /** the cookies and the login of the stream playing */
    @Volatile private var session = StreamSession()
    @Volatile override var live = false
    private var startMs = 0L
    /** the address says what the stream is (.m3u8, .ts): no second guess when it fails */
    private var typedUrl = false
    private var triedHls = false
    /** the stream was loaded again as HLS after it failed as a file: it is remembered as HLS ([knownHls]) once it plays */
    private var hlsRetry = false
    /** opened as HLS at once because the address was HLS earlier ([knownHls]), not yet confirmed by playing */
    private var guessedHls = false
    private var released = false
    /** decoders that failed on the current stream: the next one in line (often the software one) gets its chance */
    private val badDecoders = HashSet<String>()
    private var reportedTracks = false
    private val tsFlags = DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS or
        DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS
    private val dataSources: DefaultDataSource.Factory
    /** where the file playing was cut the last time ([GatedDataSource]) */
    @Volatile private var shortEnd = ShortEnd()
    private val gate = ConnGate()
    private var userAgent = Http.ua()
    // a refusal of the server (404, 403...) fails at once: the player tries the stream again itself, 5 times 3 s apart
    // ("Retrying (1/5)..." on screen, as the reference); other load errors are retried by the loader
    private val loadErrors = object : DefaultLoadErrorHandlingPolicy(6) {
        override fun getRetryDelayMsFor(info: androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo): Long =
            // a refused certificate is refused again; a one-use link is never opened twice: the player asks the provider for a new one instead
            if (singleUse || Retry.isCertificate(info.exception) || info.exception is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) C.TIME_UNSET
            // an account of one or two streams: a request with no answer is a panel at its limit, not tried again here
            else if (scarce && Retry.timeout(info.exception)) C.TIME_UNSET
            else super.getRetryDelayMsFor(info)
    }
    private val retry = Runnable { if (!released && lastUrl != null) reopen() }

    /**
     * The stream opened again after a failure: its connections of before count as those of a stream left (waited for, and
     * cut when they hang). A pause pressed meanwhile stays.
     */
    private fun reopen() { gate.next(wait = true); player.prepare() }

    /** DRM of the current stream (from the playlist), used by [drmProvider] */
    private var drm: com.thoxy.teluma.data.Drm? = null
    /** headers of the current stream from the playlist, the user agent apart (Referer, Origin, Cookie...) */
    @Volatile private var extraHeaders: Map<String, String> = emptyMap()

    /**
     * DRM session of the current stream: Widevine / PlayReady / ClearKey license servers through the media item's
     * configuration; ClearKey keys given in the playlist answered locally. None when the stream has no DRM.
     */
    private val drmProvider = androidx.media3.exoplayer.drm.DrmSessionManagerProvider { item ->
        val d = drm
        if (d != null && d.scheme == com.thoxy.teluma.data.Drm.CLEARKEY && d.keys.isNotEmpty()) {
            androidx.media3.exoplayer.drm.DefaultDrmSessionManager.Builder()
                .setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID, androidx.media3.exoplayer.drm.FrameworkMediaDrm.DEFAULT_PROVIDER)
                .setMultiSession(false)
                .build(androidx.media3.exoplayer.drm.LocalMediaDrmCallback(d.clearKeyJson().toByteArray(Charsets.UTF_8)))
        } else if (item.localConfiguration?.drmConfiguration != null) {
            androidx.media3.exoplayer.drm.DefaultDrmSessionManagerProvider().apply { setDrmHttpDataSourceFactory(http) }.get(item)
        } else androidx.media3.exoplayer.drm.DrmSessionManager.DRM_UNSUPPORTED
    }

    init {
        val p = App.prefs
        val buf = p.buffer.coerceIn(5, 300) * 1000
        val start = p.prebufferMs.coerceIn(250, 30_000)
        val rebuf = p.rebufferMs.coerceIn(500, 30_000)
        val min = maxOf(rebuf, start, minOf(15_000, buf))
        // CEA-608 captions in the H.264 SEI of streams that do not declare them (most IPTV): offered as a track
        // ("Closed captions 1"), as older ExoPlayer versions and the reference do. 1.11 offers none by default.
        val captions = listOf(Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_CEA608).build())
        val extractors = TeletextExtractors(DefaultExtractorsFactory()
            .setTsExtractorFlags(tsFlags)
            .setTsSubtitleFormats(captions)
            .setTsExtractorTimestampSearchBytes(TS_SEARCH)
            .setConstantBitrateSeekingEnabled(true)) { parsers, flags ->
            // the same for transport streams, with their teletext subtitles
            TsExtractor(TsExtractor.MODE_SINGLE_PMT, flags, parsers, androidx.media3.common.util.TimestampAdjuster(0),
                TeletextReaders(DefaultTsPayloadReaderFactory(tsFlags, captions)), TS_SEARCH)
        }
        // playlists and manifests come compressed when the server can (zstd, br, gzip, deflate), media never;
        // the playlist's headers of the stream (Referer, Cookie...) go on every request, through both paths
        // on a channel change, the new stream's connections wait for the old one's to close (one-connection accounts)
        dataSources = DefaultDataSource.Factory(ctx, androidx.media3.datasource.ResolvingDataSource.Factory(GatedDataSource.Factory(CompressedDataSource.Factory(http, { userAgent }, { archive }), gate,
            endless = { spec -> live && spec.uri.toString() == lastUrl && endlessAddress(spec.uri.path.orEmpty()) }, answered = { url, answer -> session.answered(url, answer) },
            whole = { spec -> if (live || spec.uri.toString() != lastUrl) null else shortEnd })) { spec ->
            val h = session.headers(spec.uri.toString(), extraHeaders)
            if (h.isEmpty()) spec else spec.withAdditionalHeaders(h)
        })
        val sources = DefaultMediaSourceFactory(dataSources, extractors).setLoadErrorHandlingPolicy(loadErrors).setDrmSessionManagerProvider(drmProvider)
        // the stream kept in memory, whatever the buffer asked in seconds: a third of what the app may use (4K at 50 Mbps
        // fills a small box's in seconds), and for the nine screens of multiview together no more than that
        val heap = Runtime.getRuntime().maxMemory()
        val maxBytes = (if (tile) (heap / 27).coerceIn(8L shl 20, 32L shl 20) else (heap / 3).coerceIn(24L shl 20, 144L shl 20)).toInt()
        // that amount gives way to the few seconds always loaded ahead (setPrioritizeTimeOverSizeThresholds), which at a
        // very high bitrate do not fit the memory: past half of the heap nothing more is loaded, as long as something plays
        val cap = if (tile) Long.MAX_VALUE else heap / 2
        // software decoders on request (Settings > Playback > decoders); fall back to anything if none exists
        val codecSelector = androidx.media3.exoplayer.mediacodec.MediaCodecSelector { mime, secure, tunneling ->
            val all = androidx.media3.exoplayer.mediacodec.MediaCodecUtil.getDecoderInfos(mime, secure, tunneling)
            val wantSw = if (MimeTypes.isAudio(mime)) com.thoxy.teluma.data.Custom.nowSwAudio ?: p.swAudio else if (MimeTypes.isVideo(mime)) com.thoxy.teluma.data.Custom.nowSwVideo ?: p.swVideo else false
            val usable = if (badDecoders.isEmpty()) all else all.filter { it.name !in badDecoders }
            if (wantSw) usable.filter { it.softwareOnly }.ifEmpty { usable } else usable
        }
        val renderers = object : DefaultRenderersFactory(ctx) {
            // passthrough off: always decode to PCM (no capabilities but stereo PCM); on: what the device and the TV take.
            // The sound output is kept from one channel to the next (WarmAudioOutputProvider).
            override fun buildAudioSink(context: android.content.Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): androidx.media3.exoplayer.audio.AudioSink? =
                androidx.media3.exoplayer.audio.DefaultAudioSink.Builder(context)
                    .setAudioOutputProvider(WarmAudioOutputProvider(androidx.media3.exoplayer.audio.TelumaAudioOutputs.audioTrackProvider(context,
                        if (p.passthrough) null else androidx.media3.exoplayer.audio.AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES)))
                    .setEnableFloatOutput(enableFloatOutput).setEnableAudioOutputPlaybackParameters(enableAudioTrackPlaybackParams).build()

            // the audio renderer is the clock of the player: the one built here can report it shifted (audio offset)
            override fun buildAudioRenderers(context: android.content.Context, extensionRendererMode: Int, mediaCodecSelector: androidx.media3.exoplayer.mediacodec.MediaCodecSelector,
                enableDecoderFallback: Boolean, audioSink: androidx.media3.exoplayer.audio.AudioSink, eventHandler: android.os.Handler,
                eventListener: androidx.media3.exoplayer.audio.AudioRendererEventListener, out: ArrayList<androidx.media3.exoplayer.Renderer>) {
                val from = out.size
                super.buildAudioRenderers(context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback, audioSink, eventHandler, eventListener, out)
                for (i in from until out.size) if (out[i].javaClass == androidx.media3.exoplayer.audio.MediaCodecAudioRenderer::class.java)
                    out[i] = OffsetAudioRenderer(context, codecAdapterFactory, mediaCodecSelector, enableDecoderFallback, eventHandler, eventListener, audioSink)
            }

            // Dolby Vision without a decoder for its profile: the base layer on the usual decoder ([BaseLayerVideoRenderer])
            override fun buildVideoRenderers(context: android.content.Context, extensionRendererMode: Int, mediaCodecSelector: androidx.media3.exoplayer.mediacodec.MediaCodecSelector,
                enableDecoderFallback: Boolean, eventHandler: android.os.Handler, eventListener: androidx.media3.exoplayer.video.VideoRendererEventListener,
                allowedVideoJoiningTimeMs: Long, out: ArrayList<androidx.media3.exoplayer.Renderer>) {
                val from = out.size
                super.buildVideoRenderers(context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback, eventHandler, eventListener, allowedVideoJoiningTimeMs, out)
                for (i in from until out.size) if (out[i].javaClass == androidx.media3.exoplayer.video.MediaCodecVideoRenderer::class.java)
                    out[i] = BaseLayerVideoRenderer(context, androidx.media3.exoplayer.video.MediaCodecVideoRenderer.Builder(context)
                        .setCodecAdapterFactory(codecAdapterFactory).setMediaCodecSelector(mediaCodecSelector)
                        .setAllowedJoiningTimeMs(allowedVideoJoiningTimeMs).setEnableDecoderFallback(enableDecoderFallback)
                        .setEventHandler(eventHandler).setEventListener(eventListener)
                        .setMaxDroppedFramesToNotify(androidx.media3.exoplayer.DefaultRenderersFactory.MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY))
            }

            // closed captions of the H.264 / MPEG-2 picture (CEA-608 / 708) are not turned into cues while the stream
            // is read: the text renderer decodes them itself, so they are a subtitle track like in the reference
            override fun buildTextRenderers(context: android.content.Context, output: androidx.media3.exoplayer.text.TextOutput,
                outputLooper: android.os.Looper, extensionRendererMode: Int, out: ArrayList<androidx.media3.exoplayer.Renderer>) {
                // still the only way to decode CEA-608/708 in the text renderer
                @Suppress("DEPRECATION")
                out += LateRenderer(androidx.media3.exoplayer.text.TextRenderer(output, outputLooper).apply { experimentalSetLegacyDecodingEnabled(true) }) { subOffsetUs }
            }
        }.setEnableDecoderFallback(true).setMediaCodecSelector(codecSelector)
        player = ExoPlayer.Builder(ctx, renderers)
            .setMediaSourceFactory(sources)
            .setTrackSelector(selector)
            .setLoadControl(RelayLoadControl(DefaultLoadControl.Builder().setBufferDurationsMs(min, maxOf(buf, min), start, rebuf)
                .setTargetBufferBytes(maxBytes).setPrioritizeTimeOverSizeThresholds(!tile).build(), start.toLong(), rebuf.toLong(), min.toLong(), cap).also { loads = it })
            // a decoder of a slow box can take over 2 s to let its surface go (the default wait): the player would report an
            // error for a picture that was only late. The main thread waits meanwhile: well below the 5 s of an ANR
            .setDetachSurfaceTimeoutMs(3_000)
            // live streams play at the speed they are sent. ExoPlayer would go 3 % faster or slower to keep the distance
            // to live its playlist asks for: a sound passed through to an amplifier cannot change speed, and the
            // margin the user's buffer settings built would be played away
            .setLivePlaybackSpeedControl(androidx.media3.exoplayer.DefaultLivePlaybackSpeedControl.Builder().setFallbackMinPlaybackSpeed(1f).setFallbackMaxPlaybackSpeed(1f).build())
            .setHandleAudioBecomingNoisy(true)
            .build()
        player.setVideoSurfaceView(surface)
        player.addListener(this)
    }

    /** the zap timeline ([ZapTrace]): no work when it is off */
    private val trace = object : androidx.media3.exoplayer.analytics.AnalyticsListener {
        override fun onLoadStarted(t: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, l: androidx.media3.exoplayer.source.LoadEventInfo, m: androidx.media3.exoplayer.source.MediaLoadData, retry: Int) =
            ZapTrace.mark("exo.loadStarted type=${m.dataType} track=${m.trackType} ${l.uri.lastPathSegment}")
        override fun onLoadCompleted(t: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, l: androidx.media3.exoplayer.source.LoadEventInfo, m: androidx.media3.exoplayer.source.MediaLoadData) =
            ZapTrace.mark("exo.loadCompleted type=${m.dataType} track=${m.trackType} ${l.bytesLoaded} B in ${l.loadDurationMs} ms ${l.uri.lastPathSegment}")
        override fun onVideoDecoderInitialized(t: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, name: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
            videoDecoder = name
            ZapTrace.mark("exo.videoDecoder $name (${initializationDurationMs} ms)")
        }
        override fun onVideoInputFormatChanged(t: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, f: Format, e: androidx.media3.exoplayer.DecoderReuseEvaluation?) =
            ZapTrace.mark("exo.videoFormat ${f.sampleMimeType} ${f.width}x${f.height} reuse=${e?.result}")
        override fun onRenderedFirstFrame(t: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) =
            ZapTrace.mark("exo.FIRST_FRAME pos=${t.currentPlaybackPositionMs}")
        override fun onAudioEnabled(t: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, c: androidx.media3.exoplayer.DecoderCounters) = ZapTrace.mark("exo.audioEnabled")
        override fun onAudioDisabled(t: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, c: androidx.media3.exoplayer.DecoderCounters) = ZapTrace.mark("exo.audioDisabled")
        override fun onAudioInputFormatChanged(t: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, f: Format, e: androidx.media3.exoplayer.DecoderReuseEvaluation?) =
            ZapTrace.mark("exo.audioFormat ${f.sampleMimeType} ${f.channelCount}ch ${f.language} reuse=${e?.result}")
        override fun onAudioDecoderInitialized(t: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, name: String, initializedTimestampMs: Long, initializationDurationMs: Long) =
            ZapTrace.mark("exo.audioDecoder $name (${initializationDurationMs} ms)")
        override fun onAudioTrackInitialized(t: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, c: androidx.media3.exoplayer.audio.AudioSink.AudioTrackConfig) =
            ZapTrace.mark("exo.audioTrackInit enc=${c.encoding} ${c.sampleRate} Hz buf=${c.bufferSize} tunneling=${c.tunneling}")
        override fun onAudioTrackReleased(t: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, c: androidx.media3.exoplayer.audio.AudioSink.AudioTrackConfig) =
            ZapTrace.mark("exo.audioTrackReleased enc=${c.encoding}")
        override fun onAudioPositionAdvancing(t: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, playoutStartSystemTimeMs: Long) =
            ZapTrace.mark("exo.AUDIO_PLAYING (playout ${playoutStartSystemTimeMs - System.currentTimeMillis()} ms from now) pos=${t.currentPlaybackPositionMs}")
        override fun onPlaybackStateChanged(t: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, state: Int) = ZapTrace.mark("exo.state $state")
        override fun onIsPlayingChanged(t: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, playing: Boolean) = ZapTrace.mark("exo.isPlaying $playing")
        override fun onTracksChanged(t: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, tracks: androidx.media3.common.Tracks) {
            if (!ZapTrace.on || tracks.isEmpty) return
            val a = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
            ZapTrace.mark("exo.tracks audio=${a.size} selected=" + a.flatMap { g -> (0 until g.length).filter { g.isTrackSelected(it) }.map { g.getTrackFormat(it).let { f -> "${f.sampleMimeType}/${f.language}/${f.channelCount}ch" } } })
        }
        override fun onDroppedVideoFrames(t: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, n: Int, elapsedMs: Long) = ZapTrace.mark("exo.dropped $n frames")
    }
    init { player.addAnalyticsListener(trace) }

    /**
     * Frame rate of streams that do not state one (MPEG-TS, most HLS): the shortest gap between the presentation times
     * of the first [FPS_FRAMES] pictures (a dropped picture only makes one gap longer), as the reference shows "25 FPS" for them.
     */
    @Volatile private var measuredFps = 0f
    private var fpsLastUs = -1L
    private var fpsMinGapUs = Long.MAX_VALUE
    private var fpsFrames = 0
    /** when the last picture was given to the screen (monotonic), 0 before the first; [picturesDue] starts the count again */
    @Volatile private var lastFrameAt = 0L
    private fun picturesDue() { if (lastFrameAt != 0L) lastFrameAt = android.os.SystemClock.elapsedRealtime() }
    private var videoOn = true
    override val frozenMs: Long get() {
        val at = lastFrameAt
        // a slide show, a hidden picture or a sound alone are not a frozen picture
        if (at == 0L || !videoOn || player.videoFormat == null || stateFps() < 10f || !surface.isShown || surface.holder.surface?.isValid != true) return 0
        return android.os.SystemClock.elapsedRealtime() - at
    }
    override val aheadMs get() = player.totalBufferedDuration
    @Volatile private var lastPictureUs = -1L
    override val pictureMs get() = if (videoOn && lastPictureUs >= 0) lastPictureUs / 1000 else -1L

    private val frameMeter = androidx.media3.exoplayer.video.VideoFrameMetadataListener { pts, _, _, _ ->
        lastFrameAt = android.os.SystemClock.elapsedRealtime()
        lastPictureUs = pts
        if (measuredFps > 0f) return@VideoFrameMetadataListener
        val gap = pts - fpsLastUs
        fpsLastUs = pts
        // two pictures with almost the same time (renditions of an HLS stream joining) say nothing of the rate
        if (gap < 4_000 || gap > 1_000_000) return@VideoFrameMetadataListener
        if (gap < fpsMinGapUs) fpsMinGapUs = gap
        if (++fpsFrames >= FPS_FRAMES) measuredFps = 1_000_000f / fpsMinGapUs
    }
    /** the video decoder of what plays (a Dolby Vision one or not: what the information line says) */
    @Volatile private var videoDecoder: String? = null

    private fun stateFps(): Float = player.videoFormat?.frameRate?.takeIf { it > 0 } ?: measuredFps

    override fun play(url: String, opts: com.thoxy.teluma.data.StreamOpts?, startMs: Long) {
        userAgent = opts?.userAgent?.ifBlank { null } ?: Http.ua()
        http.setUserAgent(userAgent)
        extraHeaders = opts?.extraHeaders.orEmpty()
        session = StreamSession()
        // Teluma's own auto frame rate picks the screen's mode: ExoPlayer's hint for the same screen would compete with it
        player.videoChangeFrameRateStrategy = if (App.prefs.b("afr_live", false) || App.prefs.b("afr_vod", false)) C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF
            else C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS
        drm = opts?.drm
        App.main.removeCallbacks(retry)
        retries = 0
        lastUrl = url
        shortEnd = ShortEnd()
        // an account of one or two connections: a stalled one is cut ([ConnGate.abortLater]), and the new stream waits
        // longer for it rather than open beside it
        gate.waitMs = if (scarce) ConnGate.SCARCE_WAIT_MS else 1_500
        ConnGate.abortStalled = com.thoxy.teluma.App.prefs.b("gate_abort", true)
        gate.next(wait = !overlapOk)
        this.startMs = startMs.coerceAtLeast(0)
        playsSince = 0L
        val preload = App.prefs.prebufferMs.coerceIn(250, 30_000)
        loads.quickUs = QuickStart.startMs(url, live && !archive, preload).let { if (it < preload) it * 1000L else 0L }
        val lower = url.lowercase().substringBefore('?')
        val mime = when {
            opts?.isDash(url) == true -> MimeTypes.APPLICATION_MPD
            opts?.manifest == "hls" -> MimeTypes.APPLICATION_M3U8
            lower.endsWith(".mpd") -> MimeTypes.APPLICATION_MPD
            lower.endsWith(".m3u8") || lower.endsWith(".m3u") -> MimeTypes.APPLICATION_M3U8
            lower.endsWith(".ts") -> MimeTypes.VIDEO_MP2T
            else -> null
        }
        typedUrl = mime != null
        // an address that turned out to be HLS earlier in the session is opened as HLS at once, instead of first as a
        // file that fails to parse: the state is then the one the HLS retry below leaves (tried, no type)
        guessedHls = mime == null && url.startsWith("http", true) && url.substringBefore('?') in knownHls
        triedHls = guessedHls
        hlsRetry = false
        badDecoders.clear()
        videoDecoder = null
        reportedTracks = false
        measuredFps = 0f; fpsLastUs = -1L; fpsMinGapUs = Long.MAX_VALUE; fpsFrames = 0
        lastFrameAt = 0L; lastPictureUs = -1L
        hiddenAudio = false
        // the second reading of this very address never came to play: it is not tried again
        val key = silentKey(url)
        if (secondOf == key) knownSilent += key
        secondOf = null
        allCodecs = key in knownHidden
        player.setVideoFrameMetadataListener(frameMeter)
        addedSubs.clear()
        lastMime = mime
        load(url, if (guessedHls) MimeTypes.APPLICATION_M3U8 else mime)
    }

    /** subtitle files added to what plays (online subtitles), and the type of the stream to load it again with them */
    private val addedSubs = ArrayList<MediaItem.SubtitleConfiguration>()
    private var lastMime: String? = null

    override fun addSubtitle(path: String, lang: String?, label: String?): Boolean {
        val url = lastUrl ?: return false
        addedSubs += MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(java.io.File(path)))
            .setMimeType(SubFile.mime(path)).setId(ADDED + addedSubs.size)
            .setLanguage(lang).setLabel(label).setSelectionFlags(C.SELECTION_FLAG_DEFAULT).build()
        // the stream again from where it is, the new file among its subtitle tracks, picked
        startMs = player.currentPosition.coerceAtLeast(0)
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).apply { if (lang != null) setPreferredTextLanguages(lang) }.build()
        reportedTracks = false
        guessedHls = false; hlsRetry = false
        load(url, lastMime)
        return true
    }

    override val fileToSync: String? get() {
        if (!pcm) return null
        val g = player.currentTracks.groups.firstOrNull { it.type == C.TRACK_TYPE_TEXT && it.isSelected } ?: return null
        // (the id of the file, after the number of its source)
        val id = (0 until g.length).firstOrNull { g.isTrackSelected(it) }?.let { g.getTrackFormat(it).id }?.substringAfter(ADDED, "")?.toIntOrNull() ?: return null
        return addedSubs.getOrNull(id)?.uri?.path
    }

    override fun listen(meter: VoiceMeter?) { ear = meter }
    @Volatile private var ear: VoiceMeter? = null
    /** the sound playing is decoded here to samples [VoiceMeter] reads */
    @Volatile private var pcm = false

    private fun drmConfig(): MediaItem.DrmConfiguration? {
        val d = drm ?: return null
        val uuid = when (d.scheme) {
            com.thoxy.teluma.data.Drm.WIDEVINE -> C.WIDEVINE_UUID
            com.thoxy.teluma.data.Drm.PLAYREADY -> C.PLAYREADY_UUID
            com.thoxy.teluma.data.Drm.CLEARKEY -> if (d.keys.isEmpty()) C.CLEARKEY_UUID else return null
            else -> return null
        }
        return MediaItem.DrmConfiguration.Builder(uuid).apply {
            d.licenseUrl?.let { setLicenseUri(it) }
            if (d.headers.isNotEmpty()) setLicenseRequestHeaders(d.headers)
        }.build()
    }

    /** subtitle files of the next stream, given beside it */
    @Volatile private var sideSubs: List<SideSub> = emptyList()
    override fun sideSubtitles(subs: List<SideSub>) { sideSubs = subs }

    private fun subtitleConfigs(): List<MediaItem.SubtitleConfiguration> = sideSubs.map { s ->
        MediaItem.SubtitleConfiguration.Builder(Uri.parse(s.url))
            .setMimeType(when (s.format) { "ass", "ssa" -> MimeTypes.TEXT_SSA; "vtt", "webvtt" -> MimeTypes.TEXT_VTT; else -> MimeTypes.APPLICATION_SUBRIP })
            .setLanguage(s.lang).setLabel(s.title).build()
    }

    private fun load(url: String, mime: String?) {
        val item = MediaItem.Builder().setUri(LocalMedia.path(url)?.let { Uri.fromFile(java.io.File(it)) } ?: Uri.parse(url)).apply {
            if (mime != null) setMimeType(mime); drmConfig()?.let { setDrmConfiguration(it) }
            if (sideSubs.isNotEmpty() || addedSubs.isNotEmpty()) setSubtitleConfigurations(subtitleConfigs() + addedSubs)
        }.build()
        // with subtitle files added from the player, the default sources merge them in (the HLS reading options below are left out then)
        if (mime == MimeTypes.APPLICATION_M3U8 && addedSubs.isEmpty()) {
            // HLS segments get the same lenient TS reading as plain TS streams (the default factory reads them strictly)
            player.setMediaSource(androidx.media3.exoplayer.hls.HlsMediaSource.Factory(dataSources)
                .setExtractorFactory(HlsReaders(androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory(tsFlags, true)))
                // prepared from its first segment: the CEA-608 captions of a picture whose playlist does not declare them
                // show up as a track ("Closed captions 1"), as on the reference; from the playlist alone they would not
                .setAllowChunklessPreparation(false)
                .setDrmSessionManagerProvider(drmProvider)
                .setLoadErrorHandlingPolicy(loadErrors).createMediaSource(item), startMs)
        } else player.setMediaItem(item, startMs)
        App.main.removeCallbacks(prepareAnyway)
        if (waitSurface && surface.holder.surface?.isValid != true) {
            // the new surface comes with the next layout; a player that is not on screen does not wait long
            pendingPrepare = true
            App.main.postDelayed(prepareAnyway, SURFACE_WAIT_MS)
            return
        }
        pendingPrepare = false; waitSurface = false
        prepareNow()
    }

    private fun prepareNow() {
        if (released) return
        player.prepare()
        player.playWhenReady = true
    }

    override fun stop() { App.main.removeCallbacks(retry); App.main.removeCallbacks(prepareAnyway); pendingPrepare = false; player.stop(); player.clearMediaItems(); lastUrl = null; gate.retire() }
    override fun pause() { player.playWhenReady = false }
    override fun resume() { picturesDue(); player.playWhenReady = true }
    override val isPlaying get() = player.playWhenReady
    // ExoPlayer starts such a stream again from 0 wherever it is asked to go
    override fun seekTo(ms: Long) { if (ms <= 0 || canSeek) player.seekTo(ms.coerceAtLeast(0)) }
    private val seekWindow = androidx.media3.common.Timeline.Window()
    override val canSeek: Boolean get() {
        val t = player.currentTimeline
        if (t.isEmpty) return true
        t.getWindow(player.currentMediaItemIndex, seekWindow)
        return seekWindow.isPlaceholder || seekWindow.isSeekable
    }
    override val position get() = player.currentPosition
    override val duration get() = player.duration.let { if (it == C.TIME_UNSET || player.isCurrentMediaItemLive) 0 else it }

    override fun tracks(type: Int): List<Track> {
        val t = exoType(type)
        val out = ArrayList<Track>()
        for ((gi, g) in player.currentTracks.groups.withIndex()) {
            if (g.type != t) continue
            for (i in 0 until g.length) {
                // a sound this device cannot decode is still offered (the reference decodes AC-3 / DTS in software):
                // picking it hands the stream to mpv. Pictures and subtitles it cannot show are left out.
                val ok = g.isTrackSupported(i, true)
                if (!ok && (type != Engine.TRACK_AUDIO || !App.prefs.exoFallback)) continue
                out += track("$gi:$i", type, g.getTrackFormat(i), g.isTrackSelected(i), ok)
            }
        }
        // teletext after the subtitles the stream has beside it (of the same language, those are looked for first)
        return if (type == Engine.TRACK_TEXT) out.sortedBy { if (it.codec == "teletext") 1 else 0 } else out
    }

    private fun track(id: String, type: Int, f: Format, selected: Boolean, supported: Boolean = true): Track {
        var flags = 0
        if (f.selectionFlags and C.SELECTION_FLAG_FORCED != 0) flags = flags or Track.FORCED
        if (f.selectionFlags and C.SELECTION_FLAG_DEFAULT != 0) flags = flags or Track.DEFAULT
        val r = f.roleFlags
        if (r and (C.ROLE_FLAG_CAPTION or C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND) != 0) flags = flags or Track.SDH
        if (r and C.ROLE_FLAG_COMMENTARY != 0) flags = flags or Track.COMMENTARY
        if (r and C.ROLE_FLAG_ALTERNATE != 0) flags = flags or Track.ALTERNATE
        if (r and C.ROLE_FLAG_SUPPLEMENTARY != 0) flags = flags or Track.SUPPLEMENTARY
        if (r and C.ROLE_FLAG_DESCRIBES_VIDEO != 0) flags = flags or Track.DESCRIBES_VIDEO
        val mime = f.sampleMimeType ?: f.codecs?.let { MimeTypes.getMediaMimeType(it) }
        // text parsed while the stream is read comes as media3 cues: the original format is in codecs
        val codec = if (mime == MimeTypes.APPLICATION_MEDIA3_CUES) Codecs.ofMime(f.codecs) else Codecs.ofMime(mime)
        val bitrate = f.averageBitrate.takeIf { it > 0 } ?: f.peakBitrate.takeIf { it > 0 } ?: f.bitrate.coerceAtLeast(0)
        // an HLS rendition says nothing of its sound until it plays: the decoder's format tells it then
        val channels = f.channelCount.takeIf { it > 0 } ?: if (selected && type == Engine.TRACK_AUDIO) player.audioFormat?.channelCount?.coerceAtLeast(0) ?: 0 else 0
        return Track(id, type, f.language, f.label, codec, channels, bitrate,
            f.width.coerceAtLeast(0), f.height.coerceAtLeast(0), flags, selected, supported)
    }

    override fun selectTrack(type: Int, id: String?) {
        val t = exoType(type)
        val b = player.trackSelectionParameters.buildUpon()
        if (id == null) { b.clearOverridesOfType(t).setTrackTypeDisabled(t, true) } else {
            // an id that is not of this engine's tracks (kept from another stream or engine) selects nothing
            val at = id.split(':').mapNotNull { it.toIntOrNull() }
            if (at.size != 2) return
            val (gi, i) = at
            val g = player.currentTracks.groups.getOrNull(gi) ?: return
            if (i !in 0 until g.length) return
            // no decoder here for that sound: mpv plays the stream (the choice was kept by language and codec)
            if (!g.isTrackSupported(i, true)) { listener?.onUnsupportedTracks(audio = true, video = false); return }
            b.setTrackTypeDisabled(t, false).setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i))
        }
        player.trackSelectionParameters = b.build()
    }

    override fun prefer(audio: List<String>, text: List<String>) {
        // the choices of the last stream go: this one starts on the preferred languages
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .clearOverrides()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
            .setPreferredAudioLanguages(*audio.toTypedArray())
            .setPreferredTextLanguages(*text.toTypedArray())
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, text.isEmpty())
            .build()
    }

    override val drawsSubtitles = false

    private fun exoType(type: Int) = when (type) { Engine.TRACK_AUDIO -> C.TRACK_TYPE_AUDIO; Engine.TRACK_TEXT -> C.TRACK_TYPE_TEXT; else -> C.TRACK_TYPE_VIDEO }

    override fun badges(): List<String> = Engine.badgesOf(player.videoFormat?.height ?: 0, stateFps(), player.audioFormat?.channelCount ?: 0)

    override fun info(): String {
        val v = player.videoFormat; val a = player.audioFormat
        return listOfNotNull(
            v?.let { "${it.width}×${it.height}" + (if (it.frameRate > 0) " %.0ffps".format(it.frameRate) else "") + " " + (it.sampleMimeType?.substringAfter('/') ?: "") },
            v?.let { Hdr.label(it.sampleMimeType, it.codecs, it.colorInfo?.colorTransfer ?: -1, videoDecoder?.contains("dolby-vision", true) ?: true) },
            a?.let { "${it.sampleMimeType?.substringAfter('/')} ${it.channelCount}ch" },
            v?.bitrate?.takeIf { it > 0 }?.let { "%.1f Mbps".format(it / 1e6) },
        ).joinToString("  ·  ")
    }

    /**
     * Audio offset: the video follows the clock of the audio renderer, so that clock is reported [ms] later (audio
     * heard later than the picture) or earlier. Nothing is resampled or buffered; the picture catches up or waits.
     */
    override fun setAudioDelay(ms: Int): Boolean { audioOffsetUs = ms * 1000L; return true }
    override fun setSpeed(speed: Float): Boolean { player.setPlaybackSpeed(speed); return true }

    private val fx = SoundFx()
    override fun setSound(boostDb: Int, night: Boolean): Boolean {
        // an effect only makes louder: softer is the player's own volume
        val v = volume
        trim = SoundFx.factor(boostDb)
        volume = v
        fx.set(boostDb.coerceAtLeast(0), night); fx.session(player.audioSessionId); return SoundFx.canNight
    }
    /** the part of the volume that belongs to the channel (Playback.volumeOffset below 0) */
    private var trim = 1f
    override fun onAudioSessionIdChanged(audioSessionId: Int) { fx.session(audioSessionId) }

    @Volatile private var audioOffsetUs = 0L
    /** restarts after a failure of the audio output, since the last time pictures came */
    private var audioRetries = 0

    private inner class OffsetAudioRenderer(
        ctx: Context, codecs: androidx.media3.exoplayer.mediacodec.MediaCodecAdapter.Factory, selector: androidx.media3.exoplayer.mediacodec.MediaCodecSelector,
        fallback: Boolean, handler: android.os.Handler, events: androidx.media3.exoplayer.audio.AudioRendererEventListener, sink: androidx.media3.exoplayer.audio.AudioSink,
    ) : androidx.media3.exoplayer.audio.MediaCodecAudioRenderer(ctx, codecs, selector, fallback, handler, events, sink) {
        override fun getPositionUs(): Long = super.getPositionUs() + audioOffsetUs

        // the samples as they leave the decoder, with their time in the film: no audio processor is needed, which would
        // copy the sound all the time, and not know when it is played
        private var rate = 0; private var channels = 0; private var float = false
        private var heardUs = C.TIME_UNSET
        override fun onOutputFormatChanged(format: Format, mediaFormat: android.media.MediaFormat?) {
            super.onOutputFormatChanged(format, mediaFormat)
            val encoding = when {
                // passed through, or offloaded
                mediaFormat == null || codec == null -> C.ENCODING_INVALID
                // a protected sound only decrypted here, still Dolby or DTS
                format.sampleMimeType != MimeTypes.AUDIO_RAW && codecInfo?.name.orEmpty().contains("raw", true) -> C.ENCODING_INVALID
                format.sampleMimeType == MimeTypes.AUDIO_RAW -> format.pcmEncoding
                mediaFormat.containsKey(android.media.MediaFormat.KEY_PCM_ENCODING) -> mediaFormat.getInteger(android.media.MediaFormat.KEY_PCM_ENCODING)
                else -> C.ENCODING_PCM_16BIT
            }
            float = encoding == C.ENCODING_PCM_FLOAT
            pcm = float || encoding == C.ENCODING_PCM_16BIT
            if (pcm) { rate = mediaFormat!!.getInteger(android.media.MediaFormat.KEY_SAMPLE_RATE); channels = mediaFormat.getInteger(android.media.MediaFormat.KEY_CHANNEL_COUNT) }
        }
        override fun onDisabled() { pcm = false; super.onDisabled() }
        override fun processOutputBuffer(positionUs: Long, elapsedRealtimeUs: Long, codec: androidx.media3.exoplayer.mediacodec.MediaCodecAdapter?, buffer: java.nio.ByteBuffer?,
            bufferIndex: Int, bufferFlags: Int, sampleCount: Int, bufferPresentationTimeUs: Long, isDecodeOnlyBuffer: Boolean, isLastBuffer: Boolean, format: Format): Boolean {
            val m = ear
            // (the same buffer comes again until the output has room for it)
            if (m == null) heardUs = C.TIME_UNSET
            else if (pcm && codec != null && buffer != null && !isDecodeOnlyBuffer && bufferPresentationTimeUs != heardUs) {
                heardUs = bufferPresentationTimeUs
                try { m.add(buffer, bufferPresentationTimeUs - outputStreamOffsetUs, rate, channels, float) } catch (_: RuntimeException) { ear = null }
            }
            return super.processOutputBuffer(positionUs, elapsedRealtimeUs, codec, buffer, bufferIndex, bufferFlags, sampleCount, bufferPresentationTimeUs, isDecodeOnlyBuffer, isLastBuffer, format)
        }
    }

    override var volume: Float
        get() = (player.volume / trim).coerceAtMost(1f)
        set(v) { player.volume = (v * trim).coerceIn(0f, 1f) }

    @Volatile private var subOffsetUs = 0L
    override fun setSubtitleDelay(ms: Int): Boolean { subOffsetUs = ms * 1000L; return true }

    private val meter = RateMeter()
    override val bitsPerSecond get() = meter.bits(android.os.SystemClock.elapsedRealtime())

    override val hdr get() = player.videoFormat?.colorInfo?.colorTransfer.let { it == C.COLOR_TRANSFER_ST2084 || it == C.COLOR_TRANSFER_HLG }

    override fun stats(): List<String> {
        val v = player.videoDecoderCounters
        return listOfNotNull(
            info(),
            videoDecoder?.let { "video: $it" },
            bitsPerSecond.takeIf { it > 0 }?.let { "%.1f Mbps".format(it / 1e6) },
            "buffer: %.1f s".format(aheadMs / 1000f),
            v?.let { it.ensureUpdated(); "frames: ${it.renderedOutputBufferCount}  ·  dropped: ${it.droppedBufferCount}" },
            stateFps().takeIf { it > 0 }?.let { "%.2f fps".format(it) },
        )
    }

    override val frameRate get() = stateFps()
    @Volatile override var archive = false
    @Volatile override var singleUse = false
    override var overlapOk = false
    override val overlapping get() = gate.olderOpen()

    /** what this relayed stream waits for beyond the settings (0: not relayed) */
    @Volatile private var extraMs = 0L
    override var relayed: Boolean
        get() = extraMs > 0
        set(v) { val was = extraMs > 0; extraMs = if (!v) 0 else if (was) extraMs else RELAY_START_EXTRA_MS; loads.extraUs = extraMs * 1000 }
    private lateinit var loads: RelayLoadControl
    private var playedOnce = false
    /** when this stream first played ([QuickStart]; 0: not yet) */
    private var playsSince = 0L
    @Volatile override var scarce = false
    private var httpCode = 0
    override val lastHttpCode get() = httpCode

    /** the video track is left out of the selection: no decoding, and adaptive streams load the sound only */
    override fun setVideoEnabled(on: Boolean) {
        if (released) return
        videoOn = on; picturesDue()
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, !on).build()
    }

    override fun release() {
        released = true; lastUrl = null
        App.main.removeCallbacks(retry); App.main.removeCallbacks(prepareAnyway)
        fx.release()
        player.removeListener(this); player.release()
        // its connections close a moment later: what opens next to the same server, in another player, waits for them
        gate.retire()
    }

    // ---- Player.Listener

    override fun onPlaybackStateChanged(state: Int) {
        // idle = stopped or failed: both are reported on their own (an error must not be wiped by "not buffering")
        if (state == Player.STATE_IDLE) return
        listener?.onBuffering(state == Player.STATE_BUFFERING)
        // a relayed stream that stalled once it played: it waits for more the next time (up to [RELAY_MAX_WAIT_MS])
        if (state == Player.STATE_BUFFERING && playedOnce && extraMs > 0) {
            extraMs = relayRaise(extraMs, App.prefs.rebufferMs.toLong())
            loads.extraUs = extraMs * 1000
        }
        if (state == Player.STATE_READY) playedOnce = true
        if (state == Player.STATE_READY && playsSince == 0L) playsSince = android.os.SystemClock.elapsedRealtime()
        if (state == Player.STATE_BUFFERING && playsSince > 0 && loads.quickUs > 0 && player.playWhenReady)
            lastUrl?.let { if (QuickStart.stalled(it, android.os.SystemClock.elapsedRealtime() - playsSince)) loads.quickUs = 0 }
        if (state == Player.STATE_READY) {
            picturesDue()
            retries = 0; audioRetries = 0
            guessedHls = false
            if (hlsRetry) { hlsRetry = false; lastUrl?.let { knownHls += it.substringBefore('?') } }
        }
        if (state == Player.STATE_ENDED) listener?.onEnded()
    }

    override fun onRenderedFirstFrame() { shown = true }

    /** Matroska and MP4 chapters: Media3 gives them with the format of a track. */
    override fun chapters(): List<Chapter> = Chapters.tidy(player.currentTracks.groups.flatMap { g -> (0 until g.length).flatMap { i ->
        val m = g.getTrackFormat(i).metadata ?: return@flatMap emptyList()
        (0 until m.length()).mapNotNull { (m.get(it) as? androidx.media3.extractor.metadata.Chapter)?.takeIf { c -> !c.isHidden && c.startTimeMs != C.TIME_UNSET } }.map { Chapter(it.startTimeMs, it.title?.value) }
    } })

    override fun onVideoSizeChanged(size: VideoSize) {
        if (size.width > 0 && size.height > 0) listener?.onVideoSize((size.width * size.pixelWidthHeightRatio).toInt(), size.height)
    }

    override fun onCues(cueGroup: CueGroup) {
        listener?.onCues(cueGroup.cues.mapNotNull { c ->
            if (c.text.isNullOrEmpty() && c.bitmap == null) return@mapNotNull null
            fun f(v: Float) = if (v == Cue.DIMEN_UNSET) Sub.UNSET else v
            fun anchor(a: Int) = when (a) { Cue.ANCHOR_TYPE_START -> 0; Cue.ANCHOR_TYPE_END -> 2; Cue.ANCHOR_TYPE_MIDDLE -> 1; else -> -1 }
            Sub(c.text, c.bitmap, f(c.line), c.lineType == Cue.LINE_TYPE_NUMBER, anchor(c.lineAnchor).let { if (it < 0) 0 else it },
                f(c.position), anchor(c.positionAnchor).let { if (it < 0) 1 else it }, f(c.size), f(c.bitmapHeight), c.textAlignment,
                if (c.windowColorSet) c.windowColor else null)
        })
    }

    /**
     * A stream whose sound or picture this device has no decoder for (AC-3, DTS, MPEG-2...) does not fail: it would
     * play mute or black. Reported as a format problem so mpv can take it.
     */
    override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
        if (!tracks.isEmpty && secondReading(tracks)) return
        if (!tracks.isEmpty) { listener?.onTracksChanged(); listener?.onChapters() }
        if (reportedTracks || tracks.isEmpty) return
        val noAudio = tracks.containsType(C.TRACK_TYPE_AUDIO) && !tracks.isTypeSupported(C.TRACK_TYPE_AUDIO, true)
        val noVideo = tracks.containsType(C.TRACK_TYPE_VIDEO) && !tracks.isTypeSupported(C.TRACK_TYPE_VIDEO, true)
        if (noVideo && unplayableDv(tracks)) { reportedTracks = true; listener?.onUnplayable(App.app.getString(com.thoxy.teluma.R.string.p_dv5_unsupported)); return }
        if (noAudio || noVideo) { reportedTracks = true; listener?.onUnsupportedTracks(audio = noAudio, video = noVideo) }
    }

    /**
     * The picture is Dolby Vision without a base layer another decoder could play (profile 5, 10.0) and no decoder
     * here declares it: nothing shows it right (mpv neither: green and purple colours).
     */
    private fun unplayableDv(tracks: androidx.media3.common.Tracks): Boolean = tracks.groups.any { g ->
        g.type == C.TRACK_TYPE_VIDEO && (0 until g.length).any { i ->
            val f = g.getTrackFormat(i)
            f.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION &&
                Hdr.baseLayerMime(Hdr.dvProfile(f.codecs), f.colorInfo?.colorTransfer ?: -1, f.colorInfo?.colorRange == C.COLOR_RANGE_FULL) == null
        }
    }

    /** the playlist of the stream names the codecs of its picture and none for the sound: an AAC sound in its segments is then left out by the reader */
    @Volatile private var hiddenAudio = false
    /** the stream is read again without minding the codecs its playlist names ([secondReading]) */
    @Volatile private var allCodecs = false
    /** the address whose second reading has not played yet */
    private var secondOf: String? = null
    private fun silentKey(url: String) = url.substringBefore('?')

    /**
     * An HLS stream without any sound, whose playlist names the codecs of its picture only: it is read once more
     * without minding that list. One that is really silent is remembered, and never read twice again.
     */
    private fun secondReading(tracks: androidx.media3.common.Tracks): Boolean {
        val url = lastUrl ?: return false
        val sound = tracks.containsType(C.TRACK_TYPE_AUDIO)
        if (allCodecs) {
            secondOf = null
            if (sound) knownHidden += silentKey(url) else { knownSilent += silentKey(url); knownHidden -= silentKey(url) }
            return false
        }
        if (!hiddenAudio || sound || singleUse || !tracks.containsType(C.TRACK_TYPE_VIDEO) || silentKey(url) in knownSilent) return false
        hiddenAudio = false; allCodecs = true; secondOf = silentKey(url)
        ZapTrace.mark("exo: no sound named by the playlist, read again")
        startMs = if (live) 0 else player.currentPosition.coerceAtLeast(0)
        // not from inside the player's own event
        App.main.post { if (!released && lastUrl == url && allCodecs) { listener?.onBuffering(true); gate.next(wait = true); load(url, MimeTypes.APPLICATION_M3U8) } }
        return true
    }

    /** The readers of HLS segments, which note a playlist that names no sound and can be told to look for it anyway. */
    private inner class HlsReaders(private var d: androidx.media3.exoplayer.hls.HlsExtractorFactory) : androidx.media3.exoplayer.hls.HlsExtractorFactory {
        override fun createExtractor(uri: Uri, format: Format, muxedCaptionFormats: List<Format>?, timestampAdjuster: androidx.media3.common.util.TimestampAdjuster,
                                     responseHeaders: Map<String, List<String>>, sniffingExtractorInput: androidx.media3.extractor.ExtractorInput,
                                     playerId: androidx.media3.exoplayer.analytics.PlayerId): androidx.media3.exoplayer.hls.HlsMediaChunkExtractor {
            val pictureOnly = namesPictureOnly(format.codecs)
            if (pictureOnly) hiddenAudio = true
            val read = if (pictureOnly && allCodecs) format.buildUpon().setCodecs(null).build() else format
            val e = d.createExtractor(uri, read, muxedCaptionFormats, timestampAdjuster, responseHeaders, sniffingExtractorInput, playerId)
            // (kept from a segment to the next: MPEG-TS or fragmented MP4) a transport stream is read with its teletext
            if (!e.isReusable) return e
            val ts = hlsTsExtractor(tsFlags, read, muxedCaptionFormats, timestampAdjuster, if (parsed) parsers else null)
            val isTs = try { ts.sniff(sniffingExtractorInput) } catch (_: java.io.EOFException) { false } finally { sniffingExtractorInput.resetPeekPosition() }
            return if (isTs) androidx.media3.exoplayer.hls.BundledHlsMediaChunkExtractor(ts, read, timestampAdjuster) else e
        }
        private var parsers: androidx.media3.extractor.text.SubtitleParser.Factory = androidx.media3.extractor.text.DefaultSubtitleParserFactory()
        private var parsed = false
        override fun setSubtitleParserFactory(f: androidx.media3.extractor.text.SubtitleParser.Factory): androidx.media3.exoplayer.hls.HlsExtractorFactory { parsers = f; d = d.setSubtitleParserFactory(f); return this }
        @Deprecated("as in Media3")
        override fun experimentalParseSubtitlesDuringExtraction(on: Boolean): androidx.media3.exoplayer.hls.HlsExtractorFactory { parsed = on; d = d.experimentalParseSubtitlesDuringExtraction(on); return this }
        override fun experimentalSetCodecsToParseWithinGopSampleDependencies(codecs: Int): androidx.media3.exoplayer.hls.HlsExtractorFactory { d = d.experimentalSetCodecsToParseWithinGopSampleDependencies(codecs); return this }
        override fun getOutputTextFormat(f: Format): Format = d.getOutputTextFormat(f)
    }

    /** The decoder named in the error chain, when a decoder is what failed. */
    private fun failedDecoder(error: PlaybackException): androidx.media3.exoplayer.mediacodec.MediaCodecInfo? {
        var c: Throwable? = error.cause
        while (c != null) {
            if (c is androidx.media3.exoplayer.mediacodec.MediaCodecDecoderException) return c.codecInfo
            c = c.cause
        }
        return null
    }

    /** true when another decoder was put in line and playback restarted */
    private fun tryNextDecoder(error: PlaybackException): Boolean {
        val bad = failedDecoder(error) ?: return false
        if (!badDecoders.add(bad.name)) return false
        val left = try { androidx.media3.exoplayer.mediacodec.MediaCodecUtil.getDecoderInfos(bad.mimeType, false, false).filter { it.name !in badDecoders } } catch (_: Exception) { emptyList() }
        if (left.isEmpty()) return false
        // software decoding of full HD and above is beyond a TV box: mpv (its own decoders) does better there
        val height = (error as? androidx.media3.exoplayer.ExoPlaybackException)?.rendererFormat?.height ?: player.videoFormat?.height ?: 0
        if (MimeTypes.isVideo(bad.mimeType) && height > 720 && left.all { it.softwareOnly }) return false
        listener?.onBuffering(true)
        reopen()
        return true
    }

    private companion object {
        /**
         * Addresses without a type (no .m3u8) that turned out to be HLS, for the session (without the query, which often
         * holds a token): each zap to them would otherwise open them as a file, fail to parse and load them again.
         */
        val knownHls: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet<String>())
        /** HLS addresses whose sound was found by the second reading: read that way at once */
        val knownHidden: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet<String>())
        /** HLS addresses that have no sound, or did not play when it was looked for ([secondReading]), for the session */
        val knownSilent: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet<String>())
    }

    override fun onPlayerError(error: PlaybackException) {
        val code = error.errorCode
        if (code == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
            player.seekToDefaultPosition(); player.prepare(); return
        }
        val url = lastUrl
        // opened as HLS from memory, and it does not parse as HLS (any more): forgotten, and opened the plain way, as the
        // first time (which tries HLS again if the file fails to parse); 3001..3004 are the parsing errors (container, manifest)
        if (guessedHls && url != null && code in 3001..3004) {
            guessedHls = false; triedHls = false
            knownHls -= url.substringBefore('?')
            listener?.onBuffering(true)
            load(url, null)
            return
        }
        // HLS behind an address without .m3u8 (portal links, redirects): the container sniffing fails on the playlist text
        val unknownContainer = code == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED || code == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED
        if (unknownContainer && !typedUrl && !triedHls && url != null && url.startsWith("http", true)) {
            triedHls = true
            hlsRetry = true
            listener?.onBuffering(true)
            load(url, MimeTypes.APPLICATION_M3U8)
            return
        }
        // a certificate this device refuses (expired, self-signed, of another server)
        if (Retry.isCertificate(error)) { httpCode = 0; listener?.onCertificate(); return }
        // TLS this device cannot agree on with the server: mpv has its own; without it, the usual error
        if (Retry.isTls(error)) {
            httpCode = 0
            listener?.onError(error.errorCodeName.removePrefix("ERROR_CODE_").replace('_', ' ').lowercase() + (error.message?.let { " — $it" } ?: ""), true)
            return
        }
        // live streams drop: reconnect a few times before giving up
        // (a refusal by the server, 403 / 404..., was already retried 6 times by the loader: report it, the caller keeps trying;
        // a one-use link is not opened again either: the caller asks for a new one)
        // (nor on an account of one or two streams one that got no answer: the panel is likely at its limit, and each
        // try is one more connection for it; the caller asks again, slowly)
        val reader = Retry.readerFault(error)
        val network = code in 2000..2999 && code != PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS && !reader
        if (network && !singleUse && !(scarce && Retry.timeout(error)) && retries < 5 && url != null) {
            retries++
            listener?.onBuffering(true)
            App.main.removeCallbacks(retry)
            App.main.postDelayed(retry, 1000L * retries)
            return
        }
        // the audio output failed (track could not start or a write failed, e.g. after an HDMI / audio route change):
        // the stream itself is fine, so the player starts again where it was instead of freezing until a zap
        // (or a surface was not let go in time: the player starts again on the new one)
        if ((code in 5000..5999 || code == PlaybackException.ERROR_CODE_TIMEOUT) && audioRetries < 3 && url != null) {
            audioRetries++
            listener?.onBuffering(true)
            App.main.removeCallbacks(retry)
            App.main.postDelayed(retry, 300L * audioRetries)
            return
        }
        // the hardware decoder gave up while it claimed to handle the format: the next decoder may play it
        if (code in 4001..4003 && tryNextDecoder(error)) return
        // a broken stream (FLV most of all) that upsets the reader itself is not a network error: mpv may read it
        val format = code in 3000..3999 || code in 4000..4999 || reader
        httpCode = generateSequence(error.cause) { it.cause }.filterIsInstance<androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException>().firstOrNull()?.responseCode ?: 0
        listener?.onError(error.errorCodeName.removePrefix("ERROR_CODE_").replace('_', ' ').lowercase() + (error.message?.let { " — $it" } ?: ""), format)
    }
}

/** [codecs] of an HLS playlist name a picture and no sound */
@OptIn(UnstableApi::class)
internal fun namesPictureOnly(codecs: String?): Boolean {
    val l = codecs?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: return false
    return l.any { MimeTypes.isVideo(MimeTypes.getMediaMimeType(it)) } && l.none { MimeTypes.isAudio(MimeTypes.getMediaMimeType(it)) }
}

/** the address of a live channel ([path]) is a stream without end, not a file of a 24/7 channel: MPEG-TS, or no type given */
internal fun endlessAddress(path: String): Boolean =
    path.substringAfterLast('/').substringAfterLast('.', "").lowercase().let { it.isEmpty() || it == "ts" || it.all { c -> c.isDigit() } }

/** the ids of the subtitle files added to what plays, before their number */
private const val ADDED = "added-"
/** how far the times of a transport stream are looked for at its start and its end (bytes) */
private const val TS_SEARCH = 1500 * 188
/** pictures counted to measure the frame rate of a stream that does not state it */
private const val FPS_FRAMES = 25
/** longest wait for a new video surface before the stream opens anyway */
private const val SURFACE_WAIT_MS = 600L

/**
 * The video renderer, with the base layer of a Dolby Vision picture for a decoder without Dolby Vision when no
 * decoder here declares the picture's profile: Media3 does it for profiles 8, 9 and 10, not for 4 and 7 (dual layer:
 * the HDR10 base layer plays, the enhancement layer is left out, as Kodi does). Profile 5 has no such layer.
 */
@OptIn(UnstableApi::class)
private class BaseLayerVideoRenderer(private val ctx: Context, b: androidx.media3.exoplayer.video.MediaCodecVideoRenderer.Builder) : androidx.media3.exoplayer.video.MediaCodecVideoRenderer(b) {
    private fun baseMime(f: Format): String? = if (f.sampleMimeType != MimeTypes.VIDEO_DOLBY_VISION) null
        else Hdr.baseLayerMime(Hdr.dvProfile(f.codecs), f.colorInfo?.colorTransfer ?: -1, f.colorInfo?.colorRange == C.COLOR_RANGE_FULL)

    /**
     * [f] as its base layer alone, which is what the usual decoder is asked about: with the Dolby Vision type and
     * profile left in, Media3 answers "not supported" for every decoder of another type (it only knows the base layer
     * of profiles 4, 8, 9 and 10), so the base layer of a profile 7 picture was never found playable.
     */
    private fun baseFormat(f: Format, mime: String): Format = f.buildUpon().setSampleMimeType(mime).setCodecs(null).build()

    override fun supportsFormat(selector: androidx.media3.exoplayer.mediacodec.MediaCodecSelector, format: Format): Int {
        val r = super.supportsFormat(selector, format)
        if (androidx.media3.exoplayer.RendererCapabilities.getFormatSupport(r) == C.FORMAT_HANDLED) return r
        val mime = baseMime(format) ?: return r
        val base = selector.getDecoderInfos(mime, false, false)
        val asBase = baseFormat(format, mime)
        return if (base.any { it.isFormatSupported(ctx, asBase) }) androidx.media3.exoplayer.RendererCapabilities.create(C.FORMAT_HANDLED,
            androidx.media3.exoplayer.RendererCapabilities.ADAPTIVE_NOT_SEAMLESS, androidx.media3.exoplayer.RendererCapabilities.TUNNELING_NOT_SUPPORTED) else r
    }

    override fun getDecoderInfos(selector: androidx.media3.exoplayer.mediacodec.MediaCodecSelector, format: Format, requiresSecureDecoder: Boolean): List<androidx.media3.exoplayer.mediacodec.MediaCodecInfo> {
        val l = super.getDecoderInfos(selector, format, requiresSecureDecoder)
        val mime = baseMime(format) ?: return l
        if (l.any { it.mimeType == mime }) return l
        // first the Dolby Vision decoders that declare this profile, then the usual decoder with the base layer, and
        // last the Dolby Vision decoders that do not declare it (a box with decoders for 5 and 8 only, given a 7):
        // sorted together they all count as "not supported" and the ones that cannot play it came first
        val (declared, others) = l.partition { it.isFormatSupported(ctx, format) }
        val base = androidx.media3.exoplayer.mediacodec.MediaCodecUtil.getDecoderInfosSortedByFormatSupport(ctx,
            selector.getDecoderInfos(mime, requiresSecureDecoder, false), baseFormat(format, mime))
        return declared + base + others
    }
}

/** the stream wanted before a relayed stream starts: the settings' amount plus [extraUs], below what the player loads ([loadsMs]) */
internal fun relayWantUs(baseMs: Long, extraUs: Long, loadsMs: Long): Long = minOf(baseMs * 1000 + extraUs, (loadsMs - 500).coerceAtLeast(baseMs) * 1000)

/** the next wait of a relayed stream after a stall: [RELAY_START_EXTRA_MS] more, the whole wait at most [RELAY_MAX_WAIT_MS] */
internal fun relayRaise(extraMs: Long, rebufferMs: Long): Long = minOf(extraMs + RELAY_START_EXTRA_MS, (RELAY_MAX_WAIT_MS - rebufferMs).coerceAtLeast(extraMs))

/**
 * [allocated] bytes of stream are held and that is all there is room for ([cap]). Never below [CAP_FLOOR_US] of stream
 * ahead: that much is loaded whatever it weighs, so that the cap never stops playback.
 */
internal fun loadCapped(allocated: Long, cap: Long, aheadUs: Long): Boolean = allocated >= cap && aheadUs >= CAP_FLOOR_US
internal const val CAP_FLOOR_US = 1_000_000L

/**
 * ExoPlayer's load control, with [extraUs] more stream wanted before playback starts or starts again ([Engine.relayed]).
 * Every call goes to [d], the stock one; only when to start is decided here.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class RelayLoadControl(private val d: androidx.media3.exoplayer.LoadControl, private val startMs: Long, private val rebufMs: Long,
                                /** what the player always loads ahead (min buffer): never wait for more than that, it would never come */
                                private val loadsMs: Long,
                                /** the most the stream may take in memory ([loadCapped]) */
                                private val capBytes: Long = Long.MAX_VALUE) : androidx.media3.exoplayer.LoadControl {
    private fun capped(p: androidx.media3.exoplayer.LoadControl.Parameters) = capBytes != Long.MAX_VALUE &&
        loadCapped(d.getAllocator(p.playerId).totalBytesAllocated.toLong(), capBytes, p.bufferedDurationUs)
    @Volatile var extraUs = 0L
    /** a channel that starts with less than the settings' amount ([QuickStart]); 0: the settings' */
    @Volatile var quickUs = 0L
    override fun onPrepared(playerId: androidx.media3.exoplayer.analytics.PlayerId) = d.onPrepared(playerId)
    override fun onTracksSelected(parameters: androidx.media3.exoplayer.LoadControl.Parameters, trackGroups: androidx.media3.exoplayer.source.TrackGroupArray,
                                  trackSelections: Array<out androidx.media3.exoplayer.trackselection.ExoTrackSelection?>) = d.onTracksSelected(parameters, trackGroups, trackSelections)
    override fun onStopped(playerId: androidx.media3.exoplayer.analytics.PlayerId) = d.onStopped(playerId)
    override fun onReleased(playerId: androidx.media3.exoplayer.analytics.PlayerId) = d.onReleased(playerId)
    override fun getAllocator(playerId: androidx.media3.exoplayer.analytics.PlayerId) = d.getAllocator(playerId)
    override fun getBackBufferDurationUs(playerId: androidx.media3.exoplayer.analytics.PlayerId) = d.getBackBufferDurationUs(playerId)
    override fun retainBackBufferFromKeyframe(playerId: androidx.media3.exoplayer.analytics.PlayerId) = d.retainBackBufferFromKeyframe(playerId)
    override fun shouldContinueLoading(parameters: androidx.media3.exoplayer.LoadControl.Parameters): Boolean { val more = d.shouldContinueLoading(parameters); return more && !capped(parameters) }
    override fun shouldContinuePreloading(playerId: androidx.media3.exoplayer.analytics.PlayerId, timeline: androidx.media3.common.Timeline,
                                          mediaPeriodId: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId, bufferedDurationUs: Long) =
        d.shouldContinuePreloading(playerId, timeline, mediaPeriodId, bufferedDurationUs)
    override fun shouldStartPlayback(parameters: androidx.media3.exoplayer.LoadControl.Parameters): Boolean {
        // nothing more is loaded: what is there plays, or it would wait for ever
        if (capped(parameters)) return true
        val extra = extraUs
        if (extra > 0 && parameters.bufferedDurationUs < relayWantUs(if (parameters.rebuffering) rebufMs else startMs, extra, loadsMs)) return false
        val quick = quickUs
        if (quick > 0 && extra <= 0 && !parameters.rebuffering && parameters.bufferedDurationUs >= quick) return true
        return d.shouldStartPlayback(parameters)
    }
}
