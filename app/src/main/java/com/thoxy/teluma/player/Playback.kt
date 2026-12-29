package com.thoxy.teluma.player

import android.content.Context
import android.view.View
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Custom
import com.thoxy.teluma.data.Drm
import com.thoxy.teluma.data.M3u
import com.thoxy.teluma.data.StreamOpts
import com.thoxy.teluma.data.Epg
import com.thoxy.teluma.data.Group
import com.thoxy.teluma.data.LiveFallback
import com.thoxy.teluma.data.Program
import com.thoxy.teluma.data.Progress
import com.thoxy.teluma.data.Repo

/**
 * What plays and how: engine choice (ExoPlayer / mpv, fallback, external player), reconnection of live streams,
 * resume points, chaining of catch-up programmes and episodes. It knows no screen: the interface around it is [Host].
 */
class Playback(private val ctx: Context, private val host: Host) : Engine.Listener {

    interface Host {
        /** A new engine was created: its video view has to go on screen. */
        fun attachVideo(view: View)
        fun videoSize(w: Int, h: Int)
        /** [item] true: something else plays, or playback stopped. false: buffering, error or subtitles changed. */
        fun playbackChanged(item: Boolean)
        /** Called when a stream starts in the app (not when it was handed to an external player). */
        fun playStarted()
        /** [p] is about to ask for its stream: a screen that plays streams of its own (multiview) lets them go first. */
        fun beforePlay(p: Playing) {}
        /** what plays is over: true when the sleep timer waited for that (nothing plays after it) */
        fun sleepHere(): Boolean = false
        /** Pictures are there (buffering ended). */
        fun streamReady()
        /** Hides the last picture of the previous stream until the new one has pictures. */
        fun blankVideo(on: Boolean) {}
        /** A film or the last episode ended; playback stops right after. */
        fun finished()
        /** Short notice for the user (fallback to mpv...). */
        fun message(text: String)
        /** Hands a stream to another player app; false when none took it. */
        fun openExternal(url: String, title: String): Boolean
        /** Runs [action], after the parental PIN when [locked]. */
        fun pinGate(locked: Boolean, action: () -> Unit)
        /**
         * "Still watching?" before the next episode starts by itself: [answer] true plays it, false stops. Returns
         * false when the question cannot be asked (the episode then plays on).
         */
        fun askStillWatching(answer: (Boolean) -> Unit): Boolean = false
        /**
         * The account of [p] (the playlist [pl]) has no stream left: the other devices of the group, or this device's
         * own recordings and multiview screens, hold them all. The interface says so, and offers to take a stream
         * over from a device or to watch through it; [retry] asks for [p] again (after a take-over).
         */
        fun linkGate(p: Playing, pl: com.thoxy.teluma.data.Playlist, retry: () -> Unit) {}
        /**
         * [p] cannot have its place: the linked devices cannot be reached. The interface says why, and may offer to
         * play it anyway ([anyway]: one stream, only when no device of the group is known to watch the account).
         */
        fun linkUnreachable(p: Playing, pl: com.thoxy.teluma.data.Playlist, anyway: () -> Unit) {}
        /** Another device of the group took this device's stream (it stopped): [by], its name. */
        fun streamTaken(by: String) {}
        /**
         * Remote mode (phones and tablets used as a TV's remote): [p] plays on that TV instead of here; true when it was
         * sent there (nothing plays on this device).
         */
        fun redirect(p: Playing): Boolean = false
        /**
         * [p], watched through a device's relay, failed: that device stopped serving it (its app closed, it went
         * away). True when the interface took it (it offers to play it here); no retry of the relay then.
         */
        fun relayLost(p: Playing): Boolean = false
    }

    /**
     * What the linked devices' relays need of this player: when a device of the group asks for what plays, the
     * player lets the provider's connection go ([halt]), the relay opens in its place, and the player opens the same
     * item again through it ([reopen]): one connection, never two.
     */
    private val relayPlayer = object : com.thoxy.teluma.feature.link.RelayHub.Player {
        override fun halt() {
            val p = playing ?: return
            // a film goes on where it is, read through the relay
            if (p.kind == Playing.VOD) engine?.position?.takeIf { it > 0 }?.let { p.startMs = it }
            App.main.removeCallbacks(liveRetry); App.main.removeCallbacks(vodRetry); App.main.removeCallbacks(watch)
            engine?.stop()
            buffering = true; error = null; shiftStart = 0
            host.playbackChanged(false)
        }
        override fun reopen() { playing?.let { p -> if (p.kind != Playing.CATCHUP) play(p, if (triedFallback) engineType.takeIf { it >= 0 } else null) } }
        override val position get() = engine?.position ?: 0L
    }

    init { com.thoxy.teluma.feature.link.RelayHub.player = relayPlayer }

    /**
     * The activity is let go: the relays ask nothing more of this player, and its place among the account's streams is
     * free (nothing plays any more, and nobody is left to stop it). Another activity that wired itself meanwhile keeps its own.
     */
    fun detach() {
        saveProgress()
        val own = com.thoxy.teluma.feature.link.RelayHub.player === relayPlayer
        if (own) com.thoxy.teluma.feature.link.RelayHub.player = null
        asking = null; placeholder = false; playing = null
        forgetYielded()
        App.main.removeCallbacks(saver)
        releaseEngine()
        if (own) com.thoxy.teluma.feature.link.Link.stopped()
    }

    /** the playlist (account) a stream comes from: a channel's own, a film's carried with it, else the one its address names (null: none known) */
    private fun playlistOf(p: Playing) = playlistFor(p.channel?.let { Repo.playlistOf(it) }, p.pl, Repo.active, p.url)

    /**
     * The playlist whose account [p] takes a stream of; null when it takes none: a file of this device, or the relay
     * of a linked device (that device's stream, served again).
     */
    private fun slotOf(p: Playing): com.thoxy.teluma.data.Playlist? {
        val u = p.url
        if (p.via != null || com.thoxy.teluma.feature.link.Link.relayPeer(u) != null) return null
        if (u.startsWith("/") || u.startsWith("file:") || u.startsWith("content:") || u.startsWith("android.resource:")) return null
        if (com.thoxy.teluma.feature.RecordWatch.isUrl(u) || com.thoxy.teluma.feature.Downloads.local(p) != null) return null
        // Jellyfin: as many streams as wanted, no place to take
        if (com.thoxy.teluma.data.Jellyfin.isUrl(u)) return null
        return playlistOf(p)?.takeIf { it.type != com.thoxy.teluma.data.Playlist.TYPE_JELLYFIN }
    }

    /** what the group knows a stream by: a channel's key, a film's or an episode's own (catch-ups are not shared) */
    private fun shareKey(p: Playing) = when (p.kind) { Playing.LIVE -> p.channel?.key; Playing.VOD -> com.thoxy.teluma.feature.link.Link.sharedKey(p.resumeKey, p.url); else -> null }

    /** the item that waits for its place among its account's streams ([askSlot]) */
    private var asking: Playing? = null
    /** [playing] is only shown as loading: its place is being asked for, nothing was opened */
    private var placeholder = false

    /**
     * [p] needs a stream of an account it has no place in yet: the place is asked for first (this device's other
     * streams, then the linked devices: [com.thoxy.teluma.feature.link.Link.acquire]), and [p] only plays once it is
     * given. What plays meanwhile goes on (another account's channel); with nothing playing, [p] shows as loading.
     */
    private fun askSlot(p: Playing, pl: com.thoxy.teluma.data.Playlist, engineOverride: Int?) {
        val link = com.thoxy.teluma.feature.link.Link
        asking = p
        if (playing == null || placeholder) {
            App.main.removeCallbacks(liveRetry); App.main.removeCallbacks(vodRetry)
            host.playStarted()
            rec.forget()
            playing = p; placeholder = true; error = null; buffering = true; cues = emptyList()
            host.playbackChanged(true)
        }
        link.acquire(link.PLAYER, pl, shareKey(p), link.sharedTitle(p.channel?.name ?: p.title), p.kind == Playing.VOD, lost = ::slotLost) { g ->
            if (asking !== p) return@acquire
            asking = null
            if (g == com.thoxy.teluma.feature.link.Link.Grant.OK) { play(p, engineOverride); return@acquire }
            // the channel is being recorded here, which may be what holds the only stream: shown from what is recorded
            recorded(p)?.let { host.message(ctx.getString(R.string.rec_watch_file)); play(it, engineOverride); return@acquire }
            if (placeholder && playing === p) stop()
            if (g == com.thoxy.teluma.feature.link.Link.Grant.FULL) host.linkGate(p, pl) { play(p, engineOverride) }
            else host.linkUnreachable(p, pl) {
                if (link.acquireAnyway(link.PLAYER, pl, shareKey(p), link.sharedTitle(p.channel?.name ?: p.title), p.kind == Playing.VOD, lost = ::slotLost)) play(p, engineOverride)
                else host.message(ctx.getString(R.string.link_unreachable))
            }
        }
    }

    /** The player's place among its account's streams is lost (see [com.thoxy.teluma.feature.link.Link.acquire]): it stops. */
    private fun slotLost(by: String?) {
        val p = playing
        stop()
        if (by != null) { host.streamTaken(by); return }
        // given to a recording of this device: when it records this very channel, the picture comes back from it
        if (p?.kind == Playing.LIVE && slotOf(p) != null) { yielded = p; yieldTries = 0; App.main.postDelayed(backFromRecording, 1_000) }
    }

    // ---- the channel being recorded on this device (com.thoxy.teluma.feature.RecordWatch, Teluma addition)

    /** [p] played from the recording of its channel that runs on this device (no place among the account's streams); null: there is none */
    private fun recorded(p: Playing): Playing? {
        val c = p.channel?.takeIf { p.kind == Playing.LIVE } ?: return null
        val url = com.thoxy.teluma.feature.RecordWatch.url(playlistOf(p)?.id ?: return null, c.key) ?: return null
        return Playing(Playing.LIVE, p.title, url, channel = c, group = p.group, fallbackOf = p.fallbackOf, tried = p.tried).also { it.admitted = true; it.direct = true }
    }

    /** The recording [p] was watched from is over (its end, or stopped): the channel itself, which asks for its place like any other. */
    private fun recordingOver(p: Playing) {
        val c = p.channel ?: return
        // (nothing plays any more: the channel shows as loading while its place is asked for)
        playing = null
        play(Playing(Playing.LIVE, p.title, Repo.liveUrl(c), channel = c, group = p.group, fallbackOf = p.fallbackOf, tried = p.tried).also { it.admitted = true })
    }

    private var yielded: Playing? = null
    private var yieldTries = 0
    /** the recording takes a moment to open its stream; what the user does meanwhile ends the wait ([play], [stop]) */
    private val backFromRecording: Runnable = object : Runnable {
        override fun run() {
            val p = yielded ?: return
            val r = recorded(p)
            if (r != null) { host.message(ctx.getString(R.string.rec_watch_file)); play(r) }
            else if (++yieldTries < 15) App.main.postDelayed(this, 1_000) else yielded = null
        }
    }
    private fun forgetYielded() { yielded = null; App.main.removeCallbacks(backFromRecording) }

    var engine: Engine? = null; private set
    private var engineType = -1
    var playing: Playing? = null; private set
    var buffering = false; private set
    var error: String? = null; private set
    var cues: List<Sub> = emptyList(); private set
    /** The chapters of the film playing: those of its file, else those its Jellyfin server knows; empty without. */
    val chapters: List<Chapter> get() = ofFile.ifEmpty { playing?.takeIf { it.kind == Playing.VOD }?.let { com.thoxy.teluma.data.JellyfinSync.chapters(it.url) }.orEmpty() }
    private var ofFile: List<Chapter> = emptyList()
    override fun onChapters() {
        ofFile = if (playing?.kind == Playing.VOD) engine?.chapters().orEmpty() else emptyList()
        host.playbackChanged(false)
    }
    private var triedFallback = false
    /** headers and DRM of what plays */
    private var curOpts: StreamOpts? = null

    private fun protectedDrm(o: StreamOpts?) = o?.drm?.scheme.let { it == Drm.WIDEVINE || it == Drm.PLAYREADY }
    /** addresses ExoPlayer could not play in this session: mpv takes them at once the next time */
    private val needsMpv = HashSet<String>()

    val engineName get() = engine?.name ?: if (App.prefs.engine == Engine.MPV) "mpv" else "ExoPlayer"

    private fun ensureEngine(type: Int): Engine {
        engine?.let { if (engineType == type) return it }
        releaseEngine()
        val e = try { Engine.create(ctx, type) } catch (t: Throwable) {
            host.message(ctx.getString(R.string.mpv_failed, t.message ?: ""))
            if (type != Engine.EXO) Engine.create(ctx, Engine.EXO) else throw t
        }
        engineType = if (e.name == "mpv") Engine.MPV else Engine.EXO
        e.listener = this
        host.attachVideo(e.view)
        engine = e
        return e
    }

    /**
     * Builds the preferred engine before anything plays (app start, while the playlist loads), so the first channel
     * does not wait for the player to be made on the UI thread. An idle engine is what a stop leaves: the first stream
     * uses it, or swaps it like any change of engine. Quiet: a failure here is met again, and told, when a stream starts.
     */
    fun warm() {
        if (engine != null || playing != null) return
        val e = try { Engine.create(ctx, App.prefs.engine) } catch (_: Throwable) { return }
        engineType = if (e.name == "mpv") Engine.MPV else Engine.EXO
        e.listener = this
        host.attachVideo(e.view)
        engine = e
    }

    /** the kind (live, film, catch-up) of the last stream started */
    private var lastKind = -1

    /** A new video surface unless live TV goes on from a channel to the next (zapping keeps its frozen picture). */
    private fun freshSurface(p: Playing): Boolean {
        val zap = p.kind == Playing.LIVE && lastKind == Playing.LIVE
        lastKind = p.kind
        val e = engine ?: return false
        if (zap || !e.freshSurface()) return false
        host.attachVideo(e.view)
        return true
    }

    /** Frees the decoder (app in the background, settings that need a new player). */
    fun releaseEngine() {
        App.main.removeCallbacks(liveRetry)
        App.main.removeCallbacks(watch)
        App.main.removeCallbacks(vodRetry)
        network.off()
        Repo.playing(null)
        engine?.let { it.listener = null; it.release() }
        engine = null; engineType = -1
    }

    /**
     * The PIN is wanted before [p]: its channel is locked, whatever starts it (the lists, a catch-up, a linked device,
     * a party, a reminder). Not again for the channel already playing (a seek in its archive, a retry).
     */
    private fun wantsPin(p: Playing): Boolean {
        val c = p.channel ?: return false
        val cur = playing?.takeIf { it.admitted }?.channel
        return needsPin(Repo.isLocked(c), p.admitted, cur != null && cur.key == c.key && cur.pl == c.pl)
    }

    fun play(p: Playing, engineOverride: Int? = null) {
        forgetYielded()
        // "until switching to not blocked channel": the PIN is wanted again once a free channel was chosen
        if (!p.admitted && p.fallbackOf == null) p.channel?.let { if (!Repo.lockedRaw(it)) Repo.unlockedSwitch = false }
        if (wantsPin(p)) { host.pinGate(true) { p.admitted = true; play(p, engineOverride) }; return }
        p.admitted = true
        if (playing !== p && host.redirect(p)) return
        if (playing !== p) host.beforePlay(p)
        val link = com.thoxy.teluma.feature.link.Link
        val pl = slotOf(p)
        // a stream of a provider opens only in a place taken among its account's streams; a change of channel keeps its place
        if (pl != null && !link.has(link.PLAYER, pl)) { askSlot(p, pl, engineOverride); return }
        asking = null
        if (placeholder) { placeholder = false; if (playing !== p) playing = null }
        if (pl == null) link.release(link.PLAYER)
        ZapTrace.start(p.title)
        // downloaded: from its file, whatever its provider's address is
        com.thoxy.teluma.feature.Downloads.local(p)?.let { start(p, it, engineOverride); return }
        if (!Repo.isDeferred(p.url)) { start(p, p.url, engineOverride); return }
        // the provider gives the address when playback starts (Stalker portal): show the item as loading meanwhile
        saveProgress()
        App.main.removeCallbacks(liveRetry)
        engine?.stop()
        freshSurface(p)
        host.playStarted()
        if (playing !== p || errorFinal) rec.forget()
        playing = p; error = null; buffering = true; cues = emptyList()
        host.playbackChanged(true)
        // a Jellyfin film: the server is told where it starts (its transcoding begins there)
        Repo.resolve(p.url, p.startMs, playlistOf(p)) { url, err ->
            if (playing !== p) return@resolve
            // (the engine's last HTTP status is not this failure's)
            if (url != null) start(p, url, engineOverride) else { rec.noStatus(); onError(err?.message ?: "", false) }
        }
    }

    /** Plays [p] at [url], its address of the moment ([Playing.url] stays what identifies it). */
    private fun start(p: Playing, address: String, engineOverride: Int?) {
        // movies and episodes of an M3U list carry their headers in the address (url|Header=value), channels in their options
        val (url, pipe) = if ('|' in address) M3u.splitHeaders(address) else address to emptyMap()
        // the user agent of the stream's own playlist when the channel sets none (not the one of the playlist on screen)
        // (watched from its recording, the channel's own headers, kind of stream and protection are not this file's)
        val fromFile = com.thoxy.teluma.feature.RecordWatch.isUrl(p.url)
        val opts = optsFor((p.channel?.opts?.takeIf { !fromFile } ?: StreamOpts()).plus(pipe), playlistOf(p)?.let { com.thoxy.teluma.util.Http.uaFor(it) })
        val ext = App.prefs.i("external", 0)
        // channel / group options of the guide come before the global setting
        val useExt = p.channel?.let { Repo.externalFor(it, p.group) } ?: (ext == 1 || ext == 2 && p.kind == Playing.VOD)
        if (useExt && engineOverride == null) {
            // external player: hand the stream to another app (VLC, mpv...). Nothing goes on playing here beside it,
            // and the place this player took is free: what the other app does with the stream is its own
            // its place stays taken while that app plays (it holds the account's connection now): see Link.handOverExternal
            com.thoxy.teluma.feature.Downloads.lent(p)?.let { if (host.openExternal(it.toString(), p.title)) { stop(); return } }
            if (host.openExternal(com.thoxy.teluma.data.Servers.now(url), p.title)) { com.thoxy.teluma.feature.link.Link.handOverExternal(); com.thoxy.teluma.data.JellyfinSync.handOver(com.thoxy.teluma.data.Stalker.PLAYER); stop(); return }
        }
        if (playing !== p) saveProgress()
        App.main.removeCallbacks(liveRetry)
        App.main.removeCallbacks(vodRetry)
        host.playStarted()
        // (again: asked by the user after it was given up)
        rec.opened(Retry.itemKey(p.kind, p.url, p.channel?.key, p.program?.start), new = playing !== p, again = errorFinal)
        playing = p; error = null; buffering = true; cues = emptyList()
        triedFallback = engineOverride != null
        shiftStart = 0; heldAt = 0
        curOpts = opts
        swapFmt = null
        // protected streams (Widevine / PlayReady, DASH or HLS) need ExoPlayer: mpv has no DRM
        val needsExo = protectedDrm(opts) && Engine.exoCanOpen(url)
        // rtsp, rtmp, rtp, mms...: ExoPlayer cannot open them, mpv can
        // an HDR / Dolby Vision film (as its server says) goes to ExoPlayer, which passes it to the display as it is:
        // mpv draws the picture itself, in SDR; a choice of mpv for this film (engine switch) is kept
        val hdr = com.thoxy.teluma.data.JellyfinSync.videoRange(p.url).let { it.isNotEmpty() && it != "SDR" }
        val pref = if (hdr && engineOverride == null && Engine.exoCanOpen(url)) Engine.EXO else App.prefs.engine
        val e = ensureEngine(engineOverride ?: if (needsExo || Engine.exoCanOpen(url) && !(App.prefs.exoFallback && p.url in needsMpv)) (if (needsExo) Engine.EXO else pref) else Engine.MPV)
        freshSurface(p)
        // decoders chosen for this channel in its options (ExoPlayer asks when it opens the stream)
        // (filed under the channel's own playlist, as its options are)
        val plId = p.channel?.let { Repo.playlistOf(it) }?.id
        Custom.nowSwAudio = p.channel?.let { c -> plId?.let { Custom.swAudio(it, c.key) } }
        Custom.nowSwVideo = p.channel?.let { c -> plId?.let { Custom.swVideo(it, c.key) } }
        // Appearance > Player > black screen when changing channels: no frozen picture of the channel that was left
        host.blankVideo(App.prefs.b("black_zap", false) && p.kind == Playing.LIVE)
        preferTracks(e, p)
        ofFile = emptyList()
        e.archive = p.kind == Playing.CATCHUP
        e.live = p.kind == Playing.LIVE
        // a Jellyfin film's subtitle files, offered as tracks
        e.sideSubtitles(com.thoxy.teluma.data.JellyfinSync.subtitles(p.url))
        // a portal's temporary link serves one connection: on an error a new one is asked, never the same one again
        e.singleUse = Repo.singleUse(p.url)
        // an Xtream account with a connection to spare (max_connections): the new channel does not wait for the old
        // one's connection to close; unknown limits (M3U...) keep waiting, for one-connection accounts
        // (the streams of this device and of the linked devices all counted)
        // (the streams of this device and of the linked devices all counted). The overlap takes a place of its own for
        // as long as the old connection is open (GATE-10): the group counts two streams, not one
        // (through a linked device, nothing opens on the account here: no place to take)
        e.overlapOk = p.via == null && !fromFile && p.channel?.let { c -> Repo.playlistOf(c)?.takeIf { !it.isJellyfin }?.let { com.thoxy.teluma.feature.link.Link.holdSpare(it, c.key, c.name) } } == true
        if (e.overlapOk) releaseSpare(e)
        // one or two streams for the account: a request left unanswered is not hammered (see Engine.scarce)
        e.scarce = !fromFile && playlistOf(p)?.let { com.thoxy.teluma.data.Connections.limit(it) }?.let { it in 1..2 } == true
        // through a linked device's relay: a little more stream before it starts (RELAY_START_EXTRA_MS)
        e.relayed = p.via != null || com.thoxy.teluma.feature.link.Link.relayPeer(url) != null
        com.thoxy.teluma.feature.link.RelayHub.receiving = e.relayed
        // a portal stream: the box is kept marked as on while it plays
        Repo.playing(p.url.takeIf { com.thoxy.teluma.feature.Downloads.local(p) == null }, playlistOf(p))
        App.main.removeCallbacks(watch)
        if (p.kind != Playing.CATCHUP) App.main.postDelayed(watch, 1000)
        // the speed chosen for a film stays in the engine: a live stream would run out of data
        applyRates(e, p)
        App.main.removeCallbacks(saver)
        if (p.kind == Playing.VOD) App.main.postDelayed(saver, SAVE_MS)
        // the whole guide of the channel playing: its programme list, descriptions and catch-up chaining read it
        p.channel?.let { Epg.full(it) }
        // linked devices: what this device plays (the account it holds a stream of, or the device it watches through),
        // and a live channel through this device's own relay once a device of the group watches it too
        val link = com.thoxy.teluma.feature.link.Link
        val hub = com.thoxy.teluma.feature.link.RelayHub
        val relayedBy = link.relayPeer(url)
        val vod = p.kind == Playing.VOD
        val shareKey = shareKey(p)
        // never a relay for Jellyfin: its server serves every device itself
        val relayable = shareKey != null && relayedBy == null && p.via == null && !fromFile && url.startsWith("http") && opts?.drm == null && opts?.isDash(url) != true &&
            !com.thoxy.teluma.data.Jellyfin.isUrl(p.url) && playlistOf(p)?.type != com.thoxy.teluma.data.Playlist.TYPE_JELLYFIN
        // devices watch through this one, and what starts can be served too: it opens through its relay from the
        // start (they follow), instead of straight and then again
        // the same when live TV can be rewound: the relay's connection fills the window on disk. Once for an item: a
        // channel whose relay could not open, or gave up, plays straight
        val keeps = relayable && p.kind == Playing.LIVE && shiftTried !== p && com.thoxy.teluma.feature.link.TimeShift.wants(url)
        val follow = relayable && (keeps || hub.followed(shareKey!!)) && hub.route(shareKey, url) == null
        if (keeps) shiftTried = p
        // the relay reads with the stream's own headers, and the user agent of its playlist
        val headers = (opts?.headers ?: emptyMap()).let { h -> if (h.keys.any { it.equals("User-Agent", true) }) h else h + ("User-Agent" to (opts?.userAgent?.ifBlank { null } ?: com.thoxy.teluma.util.Http.uaFor(playlistOf(p)))) }
        hub.upstream(if (relayable) shareKey else null, url, headers, vod)
        val playUrl = (if (relayable) hub.route(shareKey, url) else null) ?: url
        link.playing(shareKey, link.sharedTitle(p.channel?.name ?: p.title), relayedBy?.id, vod)
        // a watch party: the host's new item goes to the guests; a guest takes the catch-up it was asked for as the party's
        com.thoxy.teluma.feature.link.Party.let { party -> if (party.host) party.started(p) else party.startedAsGuest(p) }
        if (follow) {
            // the relay opens (the player's own connection let go first), then this item again, through it
            hub.share(shareKey!!) {}
            host.playbackChanged(true)
            return
        }
        ZapTrace.mark("engine.play ${e.name} $playUrl")
        e.play(com.thoxy.teluma.data.Servers.now(playUrl), opts, p.startMs)
        // opened again after an error while it was paused: it stays paused
        if (keepPause) e.pause()
        keepPause = false
        // a Jellyfin item: the server follows the playback (resume point, watched)
        com.thoxy.teluma.data.JellyfinSync.onStart(p.url, p.startMs) { if (playing === p) engine?.let { it.position to !it.isPlaying } else null }
        // the same channel from another playlist stands in for the one chosen: that one stays the last / recent channel
        // (incognito: neither the last channel nor a recent one)
        p.channel?.takeIf { p.fallbackOf == null && !com.thoxy.teluma.feature.Incognito.hides(vod = false) }?.let { c ->
            if (p.kind == Playing.LIVE) {
                App.prefs.lastChannel = c.key; App.prefs.lastChannelPl = c.pl
                p.group?.let { App.prefs.lastGroup = it.key }
                // Appearance > Player > Recent channels: a channel counts once it was watched for the chosen time
                val wait = App.prefs.i("recent_delay", 0)
                if (wait <= 0) Repo.markRecent(c)
                else App.main.postDelayed({ if (playing === p) Repo.markRecent(c) }, wait * 1000L)
            }
        }
        host.playbackChanged(true)
    }

    /**
     * The audio offset kept for [p] (its own, else the one for all) and the speed, set where every stream starts:
     * the guide's preview and the mini player have them too, not the full-screen player alone.
     */
    private fun applyRates(e: Engine, p: Playing) {
        e.setAudioDelay(audioOffset(p))
        // a live stream would run out of data, and a watch party counts its time at the normal speed
        e.setSpeed(if (p.kind == Playing.LIVE || com.thoxy.teluma.feature.link.Party.active) 1f else speed)
        e.setSubtitleDelay(subtitleDelay(p))
        e.filterSdh(SdhFilter.on)
        e.setSound(SoundFx.boost + volumeOffset(p), SoundFx.nightMode)
    }

    // ---- a subtitle file synced with the sound (on demand)

    private var syncRun: SubSyncRun? = null
    val canSyncSubs get() = playing?.kind == Playing.VOD && engine?.fileToSync != null
    /** seconds heard so far, -1 when no sync is under way */
    val syncSeconds: Int get() = syncRun?.takeIf { it.running }?.seconds ?: -1

    /** Starts to listen to the film to set the delay of the subtitle file shown, or stops. */
    fun syncSubs() {
        if (syncSeconds >= 0) { syncRun?.stop(); syncRun = null; return }
        val p = playing ?: return
        val e = engine ?: return
        val f = e.fileToSync ?: return
        syncRun = SubSyncRun(e, f, { playing === p && engine === e && e.fileToSync.let { it == null && buffering || it == f } }) { late ->
            syncRun = null
            val key = p.resumeKey
            if (late == null || key == null) { host.message(ctx.getString(com.thoxy.teluma.R.string.p_sub_sync_unsure)); return@SubSyncRun }
            // the sound itself may be played later than the picture (audio offset): the cues follow what is heard
            val d = (late + audioOffset(p)).coerceIn(-60_000, 60_000)
            App.prefs.setI("so_$key", d)
            refreshRates()
            host.message(ctx.getString(com.thoxy.teluma.R.string.p_sub_sync_done, (if (d > 0) "+" else "") + ctx.getString(com.thoxy.teluma.R.string.ms, d)))
        }
        host.message(ctx.getString(com.thoxy.teluma.R.string.p_sub_sync_start))
    }

    /** the speed, a watch party or a sound setting changed: what plays follows */
    fun refreshRates() { applyRates(engine ?: return, playing ?: return) }

    fun playChannel(c: Channel, g: Group?) = play(Playing(Playing.LIVE, c.name, Repo.liveUrl(c), channel = c, group = g))

    /**
     * The archive from [startMs] into the programme: the address asks the provider for that moment (to the minute, as
     * archive addresses go), since archive streams cannot be sought in.
     */
    fun playCatchup(c: Channel, prog: Program, g: Group?, startMs: Long = 0): Boolean {
        val wall = prog.start + startMs.coerceAtLeast(0)
        val from = if (startMs <= 0) prog.start else maxOf(prog.start, wall - wall % 60_000L)
        val urls = Repo.catchupUrls(c, if (from == prog.start) prog else Program(from, prog.stop, prog.title))
        val url = urls.firstOrNull() ?: return false
        play(Playing(Playing.CATCHUP, prog.title, url, channel = c, program = prog, group = g, base = from - prog.start, alternates = urls.drop(1)))
        return true
    }

    // ---- rewinding live TV (com.thoxy.teluma.feature.link.TimeShift)

    /** the item whose relay was asked for to fill the window */
    private var shiftTried: Playing? = null
    /** live TV played from the window on disk: when its first picture was broadcast; 0: live */
    private var shiftStart = 0L
    /** since when a live channel that can be rewound is paused (0: it is not) */
    private var heldAt = 0L

    /** the live channel plays from the window, late */
    val shifted get() = shiftStart > 0
    /** the moment of the broadcast on screen, when it is not the live one; else 0 */
    val shiftWall get() = if (shiftStart > 0) shiftStart + (engine?.position ?: 0L).coerceAtLeast(0) else heldAt
    /** how far back the live channel can go (wall clock), 0 when it cannot */
    val shiftOldest get() = playing?.takeIf { it.kind == Playing.LIVE }?.let { com.thoxy.teluma.feature.link.TimeShift.oldest(shareKey(it)) } ?: 0L

    /** The live channel from [wall] on, out of the window; near the present, the live stream again. False: it cannot be rewound. */
    fun shiftTo(wall: Long, after: Boolean = false): Boolean {
        val p = playing?.takeIf { it.kind == Playing.LIVE } ?: return false
        val e = engine ?: return false
        if (shiftOldest == 0L) return false
        heldAt = 0
        val from = if (wall >= System.currentTimeMillis() - LIVE_EDGE_MS) null else com.thoxy.teluma.feature.link.TimeShift.url(shareKey(p), wall, after)
        if (from == null) { toLive(); return true }
        App.main.removeCallbacks(liveRetry)
        shiftStart = from.first
        error = null; buffering = true; cues = emptyList()
        preferTracks(e, p)
        e.play(from.second, curOpts, 0)
        host.playbackChanged(true)
        return true
    }

    /** Back to the present. */
    fun toLive() { heldAt = 0; playing?.takeIf { it.kind == Playing.LIVE }?.let { play(it, if (triedFallback) engineType else null) } }

    fun pause() {
        val e = engine ?: return
        if (e.isPlaying && !shifted && shiftOldest > 0) heldAt = System.currentTimeMillis()
        e.pause()
        trakt("pause")
    }

    /** Goes on; a live channel paused for a while, from the moment it was paused at when the window has it. */
    fun resume() {
        val at = heldAt
        heldAt = 0
        if (at > 0 && !shifted && System.currentTimeMillis() - at > HOLD_MIN_MS && shiftTo(at)) return
        engine?.resume()
        trakt("start")
    }

    private fun trakt(step: String) {
        val p = playing?.takeIf { it.kind == Playing.VOD && it.via == null } ?: return
        val e = engine ?: return
        com.thoxy.teluma.feature.Trakt.playing(p.vod, step, e.position, e.duration)
    }

    /** Buffer settings changed: rebuild the player (with the same stream) so they apply now. */
    fun resetEngine() {
        val p = playing
        val pos = engine?.position ?: 0
        releaseEngine()
        if (p != null) { if (p.kind != Playing.LIVE) p.startMs = pos; play(p) }
    }

    fun switchEngine() {
        val p = playing ?: return
        val pos = engine?.position ?: 0
        val other = if (engineType == Engine.MPV) Engine.EXO else Engine.MPV
        if (p.kind != Playing.LIVE) p.startMs = pos
        play(p, other)
    }

    fun stop() {
        forgetYielded()
        saveProgress()
        // the programme left enters the history
        com.thoxy.teluma.feature.History.tick(null, null)
        App.main.removeCallbacks(liveRetry)
        App.main.removeCallbacks(watch)
        App.main.removeCallbacks(vodRetry)
        App.main.removeCallbacks(saver)
        network.off()
        Repo.playing(null)
        engine?.stop()
        playing = null; buffering = false; error = null; cues = emptyList(); shiftStart = 0; heldAt = 0; shiftTried = null
        asking = null; placeholder = false
        com.thoxy.teluma.feature.link.RelayHub.receiving = false
        com.thoxy.teluma.feature.link.RelayHub.upstream(null, null, emptyMap())
        com.thoxy.teluma.feature.link.Link.stopped()
        host.playbackChanged(true)
    }

    /** Remembers where a film / episode / recording is, to resume it later. */
    fun saveProgress() {
        val p = playing ?: return
        val e = engine ?: return
        if (p.kind == Playing.VOD && p.via != null) { storeRelayed(p, e); return }
        if (p.kind != Playing.VOD || p.resumeKey == null) return
        com.thoxy.teluma.data.JellyfinSync.onLeave(p.url, e.position, e.duration)
        trakt("stop")
        storeProgress(p, e)
    }

    /** the resume point is kept while the film plays too: a power cut or a killed app loses a minute, not the evening */
    private val saver = object : Runnable {
        override fun run() {
            val p = playing ?: return
            val e = engine ?: return
            if (p.kind != Playing.VOD) return
            App.main.postDelayed(this, SAVE_MS)
            if (p.via != null) { if (e.isPlaying && !buffering) storeRelayed(p, e) }
            else if (p.resumeKey != null && e.isPlaying && !buffering && e.duration > 0) storeProgress(p, e)
        }
    }

    /** A film watched through a relay: its resume point goes to this device's own copy of it, when it has the same account. */
    private fun storeRelayed(p: Playing, e: Engine) {
        val pos = e.position; val dur = e.duration
        if (p.relayKey == null || p.pl == null || pos <= 0 || dur <= 0 || com.thoxy.teluma.feature.Incognito.hides(vod = true)) return
        App.io.execute { ownCopy(p.relayKey, p.pl, p.title)?.let { o -> App.db.saveProgress(p.pl, Progress(o.resumeKey ?: return@let, pos, dur, o.title, o.img, o.url)) } }
    }

    private fun storeProgress(p: Playing, e: Engine) {
        if (p.resumeKey == null || com.thoxy.teluma.feature.Incognito.hides(vod = true)) return
        // under the title's own playlist: two accounts may number their films alike
        val pl = p.pl ?: Repo.playlist?.id ?: return
        val pr = Progress(p.resumeKey, e.position, e.duration, p.title, p.img, p.url)
        App.io.execute { App.db.saveProgress(pl, pr) }
    }

    // ---- Engine.Listener

    override fun onBuffering(b: Boolean) {
        ZapTrace.mark("playback.buffering $b")
        buffering = b; if (!b) error = null
        // pictures in the other format: the channel is played that way from now on
        if (!b) swapFmt?.let { f -> playing?.channel?.takeIf { playing?.kind == Playing.LIVE }?.let { Repo.rememberFormat(it, f) }; swapFmt = null }
        host.playbackChanged(false)
        App.main.removeCallbacks(rateWatch)
        if (!b) {
            host.blankVideo(false); host.streamReady()
            if (engine?.isPlaying == true) trakt("start")
            if ((engine?.frameRate ?: 0f) <= 0f) { rateTries = RATE_TRIES; App.main.postDelayed(rateWatch, RATE_WAIT_MS) }
        }
    }

    /**
     * The frame rate of a stream that does not state one (MPEG-TS, most HLS) is measured by ExoPlayer on its first
     * pictures: about a second after [Host.streamReady], which reads it for the auto frame rate and got none for
     * those streams (most live TV). The host is told once more when the rate is known; a stream without pictures
     * (radio) is given up after a few looks.
     */
    private var rateTries = 0
    private val rateWatch = object : Runnable {
        override fun run() {
            val e = engine ?: return
            if (playing == null || buffering || error != null) return
            if (e.frameRate > 0f) { host.streamReady(); return }
            if (--rateTries > 0) App.main.postDelayed(this, RATE_WAIT_MS)
        }
    }

    override fun onVideoSize(w: Int, h: Int) {
        rec.picture(); host.videoSize(w, h)
        playing?.takeIf { it.kind == Playing.LIVE }?.channel?.let { com.thoxy.teluma.feature.Measured.saw(it, w, h) }
    }

    /** what is done about failures, stalls and ends */
    private val rec = Recovery(android.os.SystemClock::elapsedRealtime, ::offline)
    /** the next start of the stream is a retry of one the user had paused */
    private var keepPause = false

    /** The place of an overlapping zap is let go once the old stream's connections are closed (at most [SPARE_MS]). */
    private fun releaseSpare(e: Engine, since: Long = android.os.SystemClock.elapsedRealtime()) {
        App.main.postDelayed({
            if (engine === e && e.overlapping && android.os.SystemClock.elapsedRealtime() - since < SPARE_MS) releaseSpare(e, since)
            else com.thoxy.teluma.feature.link.Link.release(com.thoxy.teluma.feature.link.Link.ZAP)
        }, 250)
    }

    override fun onCues(cues: List<Sub>) { this.cues = if (SdhFilter.on) SdhFilter.apply(cues) else cues; host.playbackChanged(false) }

    // ---- audio and subtitle tracks

    /** the remembered choices went to the tracks of the stream playing */
    private var tracksApplied = false
    /** the sound was turned off by hand for the stream playing (not remembered) */
    private var soundOff = false
    /** the tracks the choices were applied to: a live stream can list them again, others, while it plays */
    private var tracksSeen = ""
    private fun trackList(e: Engine) = listOf(Engine.TRACK_AUDIO, Engine.TRACK_TEXT).joinToString("#") { t -> e.tracks(t).joinToString("|") { "${it.id}/${it.language}/${it.title}" } }

    /** Where the track choices of [p] are kept: per channel (live and catch-up), per movie or episode. */
    private fun trackKey(p: Playing) = p.channel?.key ?: p.resumeKey ?: p.url

    private fun choice(type: Int, p: Playing): TrackChoice? =
        TrackChoice.decode(App.prefs.sv((if (type == Engine.TRACK_AUDIO) "tk_a_" else "tk_s_") + trackKey(p)))

    /** "Show closed captions for all channels if available" (the switch of the subtitles card) */
    private val subsForAll get() = App.prefs.b("cc_all", false)

    /** The stream opens on the languages chosen before (no flash of another sound), then [applyTracks] refines. */
    private fun preferTracks(e: Engine, p: Playing) {
        tracksApplied = false; soundOff = false
        e.prefer(TrackRules.audioLanguages(choice(Engine.TRACK_AUDIO, p), TrackRules.wantedAudio), TrackRules.textLanguages(choice(Engine.TRACK_TEXT, p), subsForAll, textLangs()))
    }

    /** the languages of the subtitles, most wanted first: the one of the settings, then the device's */
    private fun textLangs() = (listOfNotNull(TrackRules.wantedText) + TrackRules.systemLanguages()).distinct()

    /** Once the tracks are known: the sound and subtitles remembered for this channel / movie, by language and kind. */
    private fun applyTracks() {
        val p = playing ?: return
        val e = engine ?: return
        val all = e.tracks(Engine.TRACK_AUDIO)
        if (all.isEmpty() && e.tracks(Engine.TRACK_VIDEO).isEmpty()) return
        // a sound without a decoder here is only picked when mpv can take the stream
        val audio = if (canFallBack()) all else all.filter { it.supported }
        tracksApplied = true; tracksSeen = trackList(e)
        val sys = TrackRules.systemLanguages()
        val ac = choice(Engine.TRACK_AUDIO, p)
        val a = TrackRules.audio(audio, ac, sys, App.prefs.surround, TrackRules.wantedAudio)
        if (a != null && !a.selected && !soundOff) { ZapTrace.mark("applyTracks reselects audio $a (was ${audio.firstOrNull { it.selected }})"); e.selectTrack(Engine.TRACK_AUDIO, a.id) }
        // that sound moved the stream to mpv: the new engine applies the choices itself
        if (engine !== e) return
        val playingLang = (a ?: audio.firstOrNull { it.selected })?.lang
        val tc = choice(Engine.TRACK_TEXT, p)
        val text = e.tracks(Engine.TRACK_TEXT)
        val t = TrackRules.text(text, tc, subsForAll, TrackRules.textLanguages(tc, true, textLangs()), playingLang, TrackRules.foreignSubs)
        val now = text.firstOrNull { it.selected }
        if (t?.id != now?.id) e.selectTrack(Engine.TRACK_TEXT, t?.id)
    }

    /** The same choice as [applyTracks] makes, for an engine that asks before the stream plays (its event thread). */
    override fun startAudio(tracks: List<Track>): Track? {
        val p = playing ?: return null
        val audio = if (canFallBack()) tracks else tracks.filter { it.supported }
        return TrackRules.audio(audio, choice(Engine.TRACK_AUDIO, p), TrackRules.systemLanguages(), App.prefs.surround, TrackRules.wantedAudio)
    }

    /** A rule changed (subtitles for all channels): the tracks of the stream playing follow it now. */
    fun reapplyTracks() { tracksApplied = false; applyTracks() }

    override fun onTracksChanged() {
        // a live stream that lists its tracks again (a new programme, another encoder) forgets the choice made
        if (tracksApplied && playing?.kind == Playing.LIVE) engine?.let { if (trackList(it) != tracksSeen) tracksApplied = false }
        if (!tracksApplied) applyTracks()
        host.playbackChanged(false)
    }

    /** The user picked [t] (null = subtitles off): played now and remembered for this channel / movie. */
    fun chooseTrack(type: Int, t: Track?) {
        val p = playing ?: return
        val e = engine ?: return
        // kept first: picking a sound ExoPlayer cannot decode restarts the stream in mpv, which takes the choice
        // sound off is for now only: the next stream has sound again
        if (type == Engine.TRACK_AUDIO) soundOff = t == null
        if (type == Engine.TRACK_AUDIO && t == null) { e.selectTrack(type, null); return }
        if (type != Engine.TRACK_VIDEO) {
            val c = if (t == null) TrackChoice.OFF else TrackChoice.of(e.tracks(type), t)
            App.prefs.setSv((if (type == Engine.TRACK_AUDIO) "tk_a_" else "tk_s_") + trackKey(p), c.encode())
        }
        e.selectTrack(type, t?.id)
    }

    /** ExoPlayer cannot play the current stream and mpv may: switch without a word, like one player would. */
    private fun canFallBack() = !triedFallback && App.prefs.exoFallback && engineType == Engine.EXO

    /** [forced]: the setting of the engines does not hold it back */
    private fun fallBackToMpv(forced: Boolean = false) {
        val p = playing ?: return
        // mpv has no Widevine / PlayReady: the protected stream would not play there either
        if (!forced && !canFallBack() || protectedDrm(curOpts)) return
        needsMpv += p.url
        if (p.kind != Playing.LIVE) p.startMs = engine?.position ?: 0
        play(p, Engine.MPV)
    }

    override fun onUnsupportedTracks(audio: Boolean, video: Boolean) { fallBackToMpv() }

    override fun onUnplayable(msg: String) {
        App.main.removeCallbacks(liveRetry); App.main.removeCallbacks(vodRetry)
        engine?.stop()
        error = msg; buffering = false
        // no further attempt: the live screen shows it as given up
        rec.unplayable()
        host.playbackChanged(false)
    }

    /**
     * The server's certificate was refused. After ExoPlayer, mpv is asked only when it may see it otherwise: it accepts
     * any (Settings > Playback), or the user added authorities, which ExoPlayer does not look at. Else it is said, once.
     */
    override fun onCertificate() {
        val p = playing
        com.thoxy.teluma.feature.Journal.add("player", "certificate refused engine=${engine?.name} ${p?.url}")
        // (the viewer who accepts any certificate wants it played: the setting of the engines does not hold it back)
        val may = CaBundle.acceptAny && !triedFallback && engineType == Engine.EXO || CaBundle.ofUser && canFallBack()
        if (may && !protectedDrm(curOpts)) { fallBackToMpv(forced = true); return }
        if (p?.kind == Playing.LIVE && otherSource(p)) return
        onUnplayable(Fault.CERTIFICATE_REFUSED)
    }

    /** live stream failing: the attempt to connect again (1..[Retry.ATTEMPTS]), 0 when none; past the last one it gives up */
    val errorAttempt get() = rec.attempt
    val errorFinal get() = error != null && rec.gaveUp
    /** HTTP status of the failure, 0 when unknown */
    val errorCode get() = rec.code

    /** the relayed stream whose device is being asked again */
    private var relayAsking: Playing? = null

    /** The direct link at [base] ("127.0.0.1:port") is over: what is watched through it asks for another, without waiting for the player to notice. */
    fun linkLost(base: String) { if (playing?.via != null && playing?.url?.startsWith("http://$base/") == true) onError("direct link lost", false) }

    override fun onError(msg: String, format: Boolean) {
        val p = playing
        // the window on disk failed, not the channel: back to live
        if (p != null && shifted) { ZapTrace.mark("time shift error $msg"); toLive(); return }
        if (p != null && com.thoxy.teluma.feature.RecordWatch.isUrl(p.url) && !com.thoxy.teluma.feature.RecordWatch.runs(p.url)) { recordingOver(p); return }
        if (p?.via != null) {
            // a Wi-Fi blip, a read that timed out: while the device still serves it, the relay is asked again (that
            // touches no provider); only a device gone, or one that serves it no more, ends it
            val link = com.thoxy.teluma.feature.link.Link
            // (the engine and the link may both say it: once)
            if (relayAsking === p) return
            val peer = link.relayPeer(p.url)
            val key = if (p.kind == Playing.VOD) p.relayKey ?: link.sharedKey(p.resumeKey, p.url) else p.channel?.key
            val h = peer?.holds?.firstOrNull { link.relayable(it) && (key == null || it.ch == key) }
            val wait = rec.relayFailed(peer?.online == true && peer.watchable, h != null && !link.relayMoving)
            if (wait != null && peer != null && h != null) {
                ZapTrace.mark("relay retry in $wait ms: $msg")
                buffering = true; host.playbackChanged(false)
                val pos = if (p.kind == Playing.VOD) engine?.position ?: 0L else 0L
                engine?.stop()
                relayAsking = p
                // this device changed network: it asks once it is back on the server, not before (no attempt is wasted)
                val until = com.thoxy.teluma.feature.link.LinkClock.now() + RELAY_BACK_MS
                fun ask() {
                    if (playing !== p) { if (relayAsking === p) relayAsking = null; return }
                    if (!link.mayAskAgain(peer) && com.thoxy.teluma.feature.link.LinkClock.now() < until) { App.main.postDelayed({ ask() }, 500); return }
                    link.askRelayAt(peer, h.acct, h.ch ?: return) { url, _ ->
                        if (relayAsking === p) relayAsking = null
                        if (playing !== p) return@askRelayAt
                        // no path yet: tried again, a few times; its device said no: over
                        if (url == null && link.wayless(peer)) { onError(msg, format); return@askRelayAt }
                        if (url == null) { if (!host.relayLost(p)) onError(msg, format); return@askRelayAt }
                        play(Playing(p.kind, p.title, url, channel = p.channel, group = p.group, resumeKey = p.resumeKey, img = p.img, subtitle = p.subtitle,
                            startMs = pos, vod = p.vod, via = p.via, pl = p.pl, relayKey = p.relayKey).also { it.direct = true })
                    }
                }
                App.main.postDelayed({ ask() }, wait)
                return
            }
            if (host.relayLost(p)) return
        }
        ZapTrace.mark("error http=${engine?.lastHttpCode} $msg")
        com.thoxy.teluma.feature.Journal.add("player", "error kind=${p?.kind} engine=${engine?.name} http=${engine?.lastHttpCode} attempt=${rec.attempt} ${p?.url}: $msg")
        if (p != null && p.via == null) otherServer(p)
        val step = rec.failed(p?.kind, msg, format, engine, canMpv = p != null && canFallBack() && !protectedDrm(curOpts), archives = p?.nextArchive() != null)
        // a Jellyfin film neither engine here can play: its server converts it, from where it was
        if (p != null && p.kind == Playing.VOD && (format && step != Recovery.Step.Mpv || step == Recovery.Step.GiveUp) && com.thoxy.teluma.data.JellyfinSync.convert(p.url)) {
            (engine?.position ?: 0L).takeIf { it > 0 }?.let { p.startMs = it }
            // opened as a new item: the attempts start again
            rec.forget(); playing = null
            play(p)
            return
        }
        when (step) {
            Recovery.Step.Mpv -> { fallBackToMpv(); return }
            Recovery.Step.NextArchive -> { p?.nextArchive()?.let { play(it) }; return }
            is Recovery.Step.RetryVod -> { retryVod(step); return }
            else -> {}
        }
        error = msg; buffering = false
        if (step is Recovery.Step.RetryLive) { retryLive(step.delay); if (step.waits) network.on() }
        // the attempts are used up: the same channel from another playlist (Teluma addition)
        else if (step == Recovery.Step.OtherSource && p != null && otherSource(p)) return
        host.playbackChanged(false)
    }

    /**
     * The server of [p] does not answer, or answers with an error of its own: the playlist's backup servers are tried
     * (Teluma addition, [com.thoxy.teluma.data.Servers]) and the same stream is asked of the one that answers, at once.
     */
    private fun otherServer(p: Playing) {
        val servers = com.thoxy.teluma.data.Servers
        val code = engine?.lastHttpCode ?: 0
        if (code in 1..499 || !servers.watches(p.url) || offline()) return
        val at = servers.now(p.url)
        App.net.execute {
            if (!servers.failed(p.url, at)) return@execute
            App.main.post {
                if (playing !== p || error == null && !buffering) return@post
                host.message(ctx.getString(R.string.srv_switched))
                rec.forget()
                if (p.kind == Playing.LIVE) retryLive(0) else { App.main.removeCallbacks(vodRetry); App.main.post(vodRetry) }
            }
        }
    }

    private fun retryVod(s: Recovery.Step.RetryVod) {
        buffering = true; error = null
        App.main.removeCallbacks(vodRetry)
        App.main.postDelayed(vodRetry, s.delay)
        if (s.waits) network.on()
        host.playbackChanged(false)
    }

    private val vodRetry = Runnable {
        val p = playing ?: return@Runnable
        if (p.kind == Playing.LIVE) return@Runnable
        rec.retrying(Retry.itemKey(p.kind, p.url, p.channel?.key, p.program?.start))
        val vodAt = rec.vodAt
        val keep = if (triedFallback) engineType else null
        keepPause = engine?.isPlaying == false
        if (p.kind == Playing.CATCHUP) {
            val c = p.channel; val prog = p.program
            if (c != null && prog != null) playCatchup(c, prog, p.group, p.base + vodAt)
            return@Runnable
        }
        if (vodAt > 0) p.startMs = vodAt
        // the same item again: play() sees no new item, the attempts go on
        playing = null
        play(p, keep)
    }

    /**
     * The device's network coming back: a stream waiting for it (live or film) is tried at once instead of at its next
     * attempt. Listened to only while something waits.
     */
    private val network = object : android.net.ConnectivityManager.NetworkCallback() {
        private var registered = false
        fun on() {
            if (registered) return
            try { ctx.getSystemService(android.net.ConnectivityManager::class.java)?.registerDefaultNetworkCallback(this); registered = true } catch (_: Throwable) {}
        }
        fun off() {
            if (!registered) return
            registered = false
            try { ctx.getSystemService(android.net.ConnectivityManager::class.java)?.unregisterNetworkCallback(this) } catch (_: Throwable) {}
        }
        override fun onCapabilitiesChanged(n: android.net.Network, caps: android.net.NetworkCapabilities) {
            if (!caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) return
            App.main.post {
                val p = playing ?: return@post
                off()
                if (p.kind == Playing.LIVE) { if (error != null) retryLive(500) }
                else if (buffering && error == null) { App.main.removeCallbacks(vodRetry); App.main.postDelayed(vodRetry, 500) }
            }
        }
    }

    /** the other format (.ts / .m3u8) being tried for the live channel playing; remembered once it shows pictures */
    private var swapFmt: String? = null

    private fun offline(): Boolean = try {
        val cm = ctx.getSystemService(android.net.ConnectivityManager::class.java)
        val n = cm?.activeNetwork
        cm != null && (n == null || cm.getNetworkCapabilities(n)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) != true)
    } catch (_: Throwable) { false }

    /**
     * The first retry of an Xtream channel asks for it in the other format (/live/u/p/id.ts <-> .m3u8), when the account
     * allows it: panels often serve a channel in one of the two only. Not for an account busy with its connections.
     */
    private fun swapAddress(p: Playing, url: String): String? {
        // waiting for the network keeps the attempt at 1: the channel's own format is asked meanwhile
        if (rec.attempt != 1 || Retry.busy(rec.code) || rec.zapRefused || offline()) return null
        // another device's relay serves what that device plays, in the format it plays it
        if (slotOf(p) == null) return null
        val c = p.channel ?: return null
        if (Repo.playlistOf(c)?.type != com.thoxy.teluma.data.Playlist.TYPE_XTREAM) return null
        val other = LiveFallback.otherFormat(url, App.prefs.xtAllowed(c.pl)) ?: return null
        swapFmt = LiveFallback.xtreamFormat(other)
        return other
    }

    /**
     * Teluma addition (Settings > Playback): once the attempts are used up, the same channel from another playlist that is
     * on (same guide id, else same cleaned name), with a short note of where it plays from. Each source is tried once.
     */
    private val OWN_COPIES = 3
    private fun otherSource(p: Playing): Boolean {
        if (!App.prefs.b("live_failover", true)) return false
        val c = p.channel ?: return false
        val orig = p.fallbackOf ?: c
        val tried = p.tried + "${c.pl}/${c.key}" + "${orig.pl}/${orig.key}"
        val order = Repo.active.keys.toList()
        val cands = Repo.channels.filter { "${it.pl}/${it.key}" !in tried && !Repo.lockedRaw(it) }.sortedBy { order.indexOf(it.pl) }
        // then the other copies its own playlist has of it (another quality), a few of them
        val alt = LiveFallback.sameChannel(orig, cands)
            ?: (if (tried.size > OWN_COPIES + Repo.active.size) null else LiveFallback.sources(orig, cands.filter { it.pl == orig.pl }, 1).firstOrNull()) ?: return false
        host.message(ctx.getString(R.string.live_other_source, if (alt.pl == orig.pl) alt.name else Repo.active[alt.pl]?.name ?: ""))
        play(Playing(Playing.LIVE, alt.name, Repo.liveUrl(alt), channel = alt, group = p.group, fallbackOf = orig, tried = tried))
        return true
    }

    private fun retryLive(delay: Long = Retry.DEFAULT_MS) { App.main.removeCallbacks(liveRetry); App.main.postDelayed(liveRetry, delay) }

    /** looks once a second for what fails without an error ([Recovery.tick]) */
    private val watch = object : Runnable {
        override fun run() {
            val p = playing ?: return
            val e = engine ?: return
            if (p.kind == Playing.CATCHUP) return
            App.main.postDelayed(this, 1000)
            val s = rec.tick(p.kind, e, buffering, error != null) ?: return
            when (val film = s.film) {
                null -> onError("io network connection timeout", s.format)
                is Recovery.Step.RetryVod -> retryVod(film)
                else -> filmOver(p)
            }
        }
    }

    /** Reconnects the failed live stream; the error stays on screen until pictures come back. */
    private val liveRetry = Runnable {
        val p = playing
        val e = engine
        if (p != null && e != null && p.kind == Playing.LIVE && error != null) {
            // a deferred address is asked again: the one that failed was made for a single connection
            Repo.resolve(p.url, 0, playlistOf(p)) { url0, err ->
                if (playing !== p || engine !== e) return@resolve
                swapFmt = null
                // the format remembered for the channel, and on the first retry the other one
                val own = slotOf(p) != null
                // this device's relay serves the channel to others: the player stays on it (the relay connects again by
                // itself), never straight to the provider beside it
                val relay = if (own) com.thoxy.teluma.feature.link.RelayHub.route(shareKey(p), url0.orEmpty()) else null
                val url = relay ?: url0?.let { u -> p.channel?.takeIf { own }?.let { c -> Repo.formatOf(c)?.let { LiveFallback.withFormat(u, it) } } ?: u }
                    ?.let { u -> swapAddress(p, u) ?: u }
                if (url != null) {
                    shiftStart = 0
                    val held = !e.isPlaying
                    preferTracks(e, p); e.play(com.thoxy.teluma.data.Servers.now(url), curOpts, 0)
                    // paused by the user when it failed: it stays so
                    if (held) e.pause()
                }
                // no address: an attempt like another
                else { rec.noStatus(); onError(err?.message ?: error ?: "", false) }
            }
        }
    }

    override fun onEnded() {
        val p = playing ?: return
        when (p.kind) {
            Playing.VOD -> when (val s = rec.ended(p.kind, engine, false)) { is Recovery.Step.RetryVod -> retryVod(s); else -> filmOver(p) }
            Playing.CATCHUP -> p.channel?.let { c ->
                if (host.sleepHere()) { stop(); return }
                // keep watching in time-shift: next programme from the archive, or live once we caught up
                val guide = p.program?.let { cur -> Epg.full(c) ?: Epg.of(c, cur.stop) }
                val next = p.program?.let { cur -> guide?.firstOrNull { it.start >= cur.stop }
                    // no guide at all (Go back to…): the next hours
                    ?: if (guide.isNullOrEmpty() && cur.stop < System.currentTimeMillis() - 180_000) com.thoxy.teluma.ui.GoBack.blank(c.name, cur.stop) else null }
                if (next != null && (next.stop <= System.currentTimeMillis() - 60_000 || guide.isNullOrEmpty()) && playCatchup(c, next, p.group)) Unit
                else playChannel(c, p.group)
            }
            else -> {
                // the window goes on after a break of the provider's stream (or it is over: live again)
                if (shifted) { if (!shiftTo(shiftWall, after = true)) toLive(); return }
                // live stream dropped: reconnect, with the engine that plays it when ExoPlayer had to give up on it
                val keep = if (triedFallback) engineType else null
                // a relay ends its response where the provider's stream started again (RelaySession epochs): opened
                // again at once, on the new stream's start
                // (a recording watched while it runs does the same)
                val file = com.thoxy.teluma.feature.RecordWatch.isUrl(p.url)
                if (file && !com.thoxy.teluma.feature.RecordWatch.runs(p.url)) { recordingOver(p); return }
                val relay = file || p.via != null || com.thoxy.teluma.feature.link.RelayHub.route(shareKey(p), p.url) != null
                val s = rec.ended(p.kind, engine, relay) as? Recovery.Step.Reopen
                if (s == null) { if (!otherSource(p)) onUnplayable("live stream ended"); return }
                buffering = true; host.playbackChanged(false)
                App.main.postDelayed({ if (playing === p) play(p, keep) }, s.delay)
            }
        }
    }

    /** The film or episode [p] was seen to its end: marked as watched, then the next episode, or nothing more. */
    private fun filmOver(p: Playing) {
        val dur = engine?.duration ?: 0
        com.thoxy.teluma.data.JellyfinSync.onLeave(p.url, dur, dur)
        // (the series page then offers the next episode, a movie starts again)
        if (!com.thoxy.teluma.feature.Incognito.hides(vod = true)) p.resumeKey?.let { k -> (p.pl ?: Repo.playlist?.id)?.let { pl -> App.io.execute { App.db.saveProgress(pl, com.thoxy.teluma.feature.NextUp.ended(k, dur, p.title, p.img, p.url)) } } }
        val n = p.next?.invoke()
        playing = null
        if (host.sleepHere()) { stop(); return }
        if (n != null) {
            // "Still watching?" (Teluma addition): after a few episodes in a row with no key, the next one waits for an answer
            val sw = com.thoxy.teluma.feature.VodComfort.stillWatching
            if (sw.mustAsk(com.thoxy.teluma.feature.VodComfort.askStillWatching) &&
                host.askStillWatching { go -> if (go) { sw.answered(); play(n) } else { host.finished(); stop() } }) return
            sw.autoplayed(); play(n); return
        }
        host.finished()
        stop()
    }

    companion object {
        /** the longest an overlapping zap keeps its second place ([releaseSpare]) */
        const val SPARE_MS = 6_000L
        /** rewound to less than this from the present: the live stream itself */
        private const val LIVE_EDGE_MS = 12_000L
        /** a pause shorter than this goes on from the player's own buffer */
        private const val HOLD_MIN_MS = 4_000L
        /**
         * The playlist a stream counts against: a channel's own; a film's or an episode's, carried with it; else the one
         * its address names ([Repo.playlistForStream]); null when none is known.
         */
        internal fun playlistFor(ofChannel: com.thoxy.teluma.data.Playlist?, pl: Long?, active: Map<Long, com.thoxy.teluma.data.Playlist>, url: String,
                                 byUrl: (String) -> com.thoxy.teluma.data.Playlist? = { Repo.playlistForStream(it) }) =
            ofChannel ?: pl?.let { active[it] } ?: byUrl(url)

        /** the speed of films and replays, kept from one to the next while the app runs */
        @Volatile var speed = 1f

        /** the audio offset of [p] (ms): the one of its channel or film, else the one for all */
        fun audioOffset(p: Playing): Int = App.prefs.i("ao_" + (p.channel?.key ?: p.resumeKey ?: ""), App.prefs.i("ao_all", 0))

        /** the subtitle delay of [p] (ms), kept like the audio offset */
        fun subtitleDelay(p: Playing): Int = App.prefs.i("so_" + (p.channel?.key ?: p.resumeKey ?: ""), 0)
        /** how much louder or softer than the others the channel of [p] plays (dB), chosen by the viewer to even them out */
        fun volumeOffset(p: Playing): Int = p.channel?.let { App.prefs.i("vo_" + it.key, 0).coerceIn(-SoundFx.OFFSET_MAX, SoundFx.OFFSET_MAX) } ?: 0

        /** the one rule of the parental lock: [locked] and neither let through already nor the channel on screen */
        internal fun needsPin(locked: Boolean, admitted: Boolean, sameAsPlaying: Boolean) = locked && !admitted && !sameAsPlaying

        /**
         * The film or episode the group knows as [said] ("v:..." / "e:...": the key of the playlist [pl], the same
         * account here), ready to play from this device's own playlist; null when it is not there. Reads the database.
         */
        fun ownCopy(said: String?, pl: Long?, title: String): Playing? {
            if (said == null || pl == null) return null
            val key = com.thoxy.teluma.feature.link.ShareKey.open(said, Repo.active[pl]) ?: return null
            if (key.startsWith("e:")) return key.removePrefix("e:").takeIf { it.isNotEmpty() }?.let { Playing(Playing.VOD, title, it, resumeKey = key, pl = pl) }
            val v = App.db.vodsByKeys(pl, com.thoxy.teluma.data.Vod.MOVIE, listOf(key)).firstOrNull() ?: return null
            return Playing(Playing.VOD, v.name, v.url ?: return null, resumeKey = v.key, img = v.img, subtitle = v.year, vod = VodRef(null, v.name, v.year), pl = pl)
        }

        /** A stream's options: [base], with [playlistUa] as its user agent when it has none of its own. */
        fun optsFor(base: StreamOpts, playlistUa: String?): StreamOpts? =
            (if (base.userAgent.isNullOrBlank() && !playlistUa.isNullOrBlank()) base.plus(mapOf("User-Agent" to playlistUa)) else base).takeIf { !it.isEmpty }

        /**
         * A relayed stream failed for the [attempt]-th time in a row: the wait before asking the relay again (300 ms,
         * 1 s, 2 s, 4 s), or null: its device is gone from this network, no longer serves it, or four tries failed.
         */
        fun relayRetry(peerOnline: Boolean, stillServed: Boolean, attempt: Int): Long? =
            if (!peerOnline || !stillServed) null else RELAY_RETRY_MS.getOrNull(attempt - 1)

        /** how long a device that changed network has to be back before its relay is given up */
        private const val RELAY_BACK_MS = 45_000L
        private val RELAY_RETRY_MS = longArrayOf(300, 1_000, 2_000, 4_000)

        /** looks for the frame rate ExoPlayer measures, after the pictures came: every half second, for 5 s */
        private const val RATE_TRIES = 10
        private const val RATE_WAIT_MS = 500L
        /** how often the resume point of the film playing is stored */
        private const val SAVE_MS = 60_000L
    }
}
