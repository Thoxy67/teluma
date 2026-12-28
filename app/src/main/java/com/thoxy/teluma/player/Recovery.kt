package com.thoxy.teluma.player

/**
 * What is done when a stream fails, gets stuck or ends too soon: how often it is opened again, how long to wait, when
 * to give up. It counts and decides, and touches nothing: [Playback] tells it what happens and carries out the [Step]
 * it answers. It reads the engine through [Engine] and the time through [now], so it is tested without either.
 */
class Recovery(private val now: () -> Long, private val offline: () -> Boolean) {

    sealed interface Step {
        /** the stream goes to mpv */
        data object Mpv : Step
        /** the archive's next plausible address */
        data object NextArchive : Step
        /** a film or a catch-up is opened again where it was ([vodAt]); [waits]: not before the network is back */
        data class RetryVod(val delay: Long, val waits: Boolean) : Step
        /** the live stream is asked for again, its error on screen meanwhile */
        data class RetryLive(val delay: Long, val waits: Boolean) : Step
        /** a live stream that ended is opened again, as loading */
        data class Reopen(val delay: Long) : Step
        /** the attempts are used up: the same channel elsewhere, else the error stays */
        data object OtherSource : Step
        data object GiveUp : Step
        /** a film came to its end */
        data object Over : Step
    }

    /** live stream failing: the attempt to connect again (1..[Retry.ATTEMPTS]), 0 when none; past the last one it is given up */
    var attempt = 0; private set
    val gaveUp get() = attempt > Retry.ATTEMPTS
    /** HTTP status of the failure, 0 when unknown */
    var code = 0; private set
    /** where the film / catch-up was when it failed (engine position) */
    var vodAt = 0L; private set
    /** the live stream's last failure was a refusal of a stream that had just opened ([Retry.zapRefusal]) */
    var zapRefused = false; private set

    /** film / catch-up attempts after an error (1..[Retry.VOD_ATTEMPTS]), 0 when none */
    private var vodAttempt = 0
    /** the item ([Retry.itemKey]) the next start retries: its attempts count on */
    private var retryOf: String? = null
    /** attempts in a row at a relayed stream that failed while its device still serves it */
    private var relayAttempt = 0
    /** times in a row the live stream came to its end ([Retry.endDelayMs]), or froze with its sound going on */
    private var ends = 0
    private var freezes = 0
    /** where the film ended the last time, short of its length (-1: it did not) */
    private var cutAt = -1L
    /** the film's length as it was first known: a file cut short may state another once its end was met */
    private var length = 0L
    /** when the item playing was opened, and whether it showed a picture since */
    private var openedAt = 0L
    private var pictured = false
    /** since when the stream plays without a break (0: it does not) */
    private var steadySince = 0L
    /** a live stream stuck without an error: loading for ever, or its position frozen */
    private val stall = StallWatch()
    /** the failure being reported carries no HTTP status (the engine's last one belongs to an older error) */
    private var stalled = false

    /** Something else is asked for: the live attempts of the last item are forgotten. */
    fun forget() { attempt = 0 }

    /** The stream of [item] opens. [new]: another item than the one playing; [again]: asked by the user after it was given up. */
    fun opened(item: String, new: Boolean, again: Boolean) {
        if (new) {
            attempt = 0; openedAt = now(); pictured = false; ends = 0; freezes = 0
            // the same film opened again by a retry keeps its count, the length it had and where it was cut
            if (retryOf != item) { vodAttempt = 0; length = 0; cutAt = -1 }
        } else if (again) { attempt = 0; ends = 0 }
        retryOf = null
        steadySince = 0
        // the new stream's own position from here (a film keeps its resume point in startMs, a catch-up in base)
        vodAt = 0
        stall.reset()
    }

    /** The film or catch-up [item] is about to be opened again by a retry. */
    fun retrying(item: String) { retryOf = item }

    /** A picture came. */
    fun picture() { attempt = 0; relayAttempt = 0; pictured = true; zapRefused = false }

    /** No address, or the watch below: the failure reported next has no HTTP status of its own. */
    fun noStatus() { stalled = true }

    /** No engine here can show the stream: no further attempt. */
    fun unplayable() { attempt = Retry.ATTEMPTS + 1; code = 0 }

    fun failed(kind: Int?, msg: String, format: Boolean, e: Engine?, canMpv: Boolean, archives: Boolean): Step {
        val bare = stalled
        stalled = false
        if (format && canMpv) return Step.Mpv
        if (archives) return Step.NextArchive
        code = if (bare) 0 else e?.lastHttpCode ?: 0
        if (kind == null) return Step.GiveUp
        // a film or a catch-up that dropped (network, timeout, 5xx): opened again where it was, without an error screen
        if (kind != Playing.LIVE) return film(format, e?.position ?: 0) ?: Step.GiveUp
        // no network on the device: the attempts are kept for when it is back (Teluma addition)
        if (offline()) { attempt = attempt.coerceAtLeast(1); return Step.RetryLive(Retry.DEFAULT_MS, true) }
        attempt++
        val scarce = e?.scarce == true
        // an account of one or two streams that refuses a stream it has just been asked for: the panel most often
        // still counts the stream just left (it lets it go a second or two later). Asked again soon, in the same
        // format: not taken as a channel that only plays in the other one
        zapRefused = Retry.zapRefusal(scarce, code, attempt, pictured, now() - openedAt)
        // an account of one or two streams whose panel did not answer: it is likely at its limit, given time
        // like one that says so (458...): 5, 10, 15, 20, 30 s
        val busyLike = scarce && code == 0 && msg.contains("timeout", true)
        return when {
            zapRefused -> Step.RetryLive(Retry.ZAP_MS[attempt - 1], false)
            !gaveUp -> Step.RetryLive(Retry.delayMs(if (busyLike) 458 else code, attempt), false)
            else -> Step.OtherSource
        }
    }

    private fun film(format: Boolean, at: Long): Step.RetryVod? {
        // waiting for the network does not use an attempt: it comes back when the device is online again
        val waits = !format && offline()
        val delay = if (waits) NO_NETWORK_MS else Retry.vodDelayMs(format, code, vodAttempt + 1) ?: return null
        if (!waits) vodAttempt++
        if (at > 0) vodAt = at
        return Step.RetryVod(delay, waits)
    }

    /** A relayed stream failed: the wait before its device is asked again, null when that is over ([Playback.relayRetry]). */
    fun relayFailed(online: Boolean, served: Boolean): Long? = Playback.relayRetry(online, served, ++relayAttempt).also { if (it == null) relayAttempt = 0 }

    /** The stream came to its end. [relay]: it is read from a relay, which ends where the provider's stream started again. */
    fun ended(kind: Int, e: Engine?, relay: Boolean): Step {
        if (kind == Playing.VOD) return if (e == null) Step.Over else cut(e) ?: Step.Over
        val wait = Retry.endDelayMs(++ends, relay)
        if (wait == null) { ends = 0; return Step.OtherSource }
        return Step.Reopen(wait)
    }

    /**
     * The server closed the stream before the film's end: opened again where the last picture was. Null when that is the
     * end: near the length known, or ending twice at the same place, whatever its length says.
     */
    private fun cut(e: Engine): Step? {
        val at = lastPicture(e)
        if (!Retry.cutShort(at, maxOf(length, e.duration)) || cutAt >= 0 && kotlin.math.abs(at - cutAt) <= SAME_PLACE_MS) return null
        cutAt = at; code = 0
        return film(false, at)
    }

    /**
     * Where the film really is: ExoPlayer's clock runs on to the length the file states when its data ended before, on
     * a still picture; the last picture shown tells.
     */
    private fun lastPicture(e: Engine): Long { val pos = e.position; return e.pictureMs.takeIf { it in 0 until pos - SAME_PLACE_MS } ?: pos }

    /**
     * Once a second while [e] plays. Null: all is well; else what is wrong: a live stream to report as failed
     * ([Stuck.format]: the engine is at fault, not the network), or a film whose data ended ([Stuck.film]).
     */
    fun tick(kind: Int, e: Engine, buffering: Boolean, failed: Boolean): Stuck? {
        // an error is already being retried
        if (failed) { stall.reset(); steadySince = 0; return null }
        val frozen = !buffering && e.isPlaying && e.frozenMs >= FROZEN_MS
        if (kind != Playing.LIVE) {
            if (kind != Playing.VOD) return null
            if (length <= 0 && !buffering) length = e.duration
            // it plays on after a drop: the next one has all its attempts
            if (!e.isPlaying || buffering || frozen) steadySince = 0
            else if (steadySince == 0L) steadySince = now()
            else if (now() - steadySince >= STEADY_MS) vodAttempt = 0
            if (!frozen || !Retry.cutShort(lastPicture(e), maxOf(length, e.duration))) return null
            return Stuck(film = cut(e) ?: Step.Over)
        }
        val t = now()
        // it plays, sound alone or not: the attempts of an earlier cut are forgotten (a picture tells it sooner)
        if (!e.isPlaying || buffering) steadySince = 0
        else if (steadySince == 0L) steadySince = t
        else if (t - steadySince >= STEADY_MS) {
            attempt = 0; relayAttempt = 0; ends = 0
            if (!frozen && t - steadySince >= HEALED_MS) freezes = 0
        }
        // enough of the stream is there and nothing comes out: the engine is stuck, not the network
        val stuck = buffering && e.aheadMs >= STUCK_AHEAD_MS
        // a picture that freezes again and again under a good sound, in both engines: the sound is left alone
        val picture = frozen && freezes < FREEZES
        if (!stall.tick(t, e.isPlaying, buffering, e.position) && !picture) return null
        stall.reset()
        stalled = true
        // a picture that froze under its sound is opened again once, then left to mpv
        return Stuck(format = stuck || picture && ++freezes > 1)
    }

    class Stuck(val format: Boolean = false, val film: Step? = null)

    companion object {
        /** a stream that played this long without a break is well: its next cut starts the count of attempts again */
        const val STEADY_MS = 20_000L
        /** this long without a frozen picture: the freezes before are forgotten */
        const val HEALED_MS = 600_000L
        /** loading with this much of the stream already read: nothing is missing from the network */
        const val STUCK_AHEAD_MS = 12_000L
        /** no picture for this long while the sound goes on */
        const val FROZEN_MS = 15_000L
        /** times a frozen picture is worth opening the stream again */
        const val FREEZES = 4
        /** while the device has no network, a film waits this long between looks (the network callback is quicker) */
        const val NO_NETWORK_MS = 15_000L
        private const val SAME_PLACE_MS = 5_000L
    }
}
