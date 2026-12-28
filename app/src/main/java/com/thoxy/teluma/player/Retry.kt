package com.thoxy.teluma.player

/**
 * How a live stream that failed is tried again: always [ATTEMPTS] times ("Retrying (n/5)", then the error screen,
 * as the reference), but not at the same pace for every failure.
 */
object Retry {
    const val ATTEMPTS = 5
    /** refusals, network loss, a stalled stream: the reference's pace */
    const val DEFAULT_MS = 3_000L
    /** account busy (its connection limit reached, often by the stream just left): the panel needs time to free it */
    private val BUSY_MS = longArrayOf(5_000, 10_000, 15_000, 20_000, 30_000)

    /** no answer in time (connect or read timeout): what a panel at its connection limit often does instead of a 458 */
    fun timeout(t: Throwable?): Boolean {
        var c = t
        var n = 0
        while (c != null && n++ < 12) {
            if (c is java.net.SocketTimeoutException) return true
            if (c is androidx.media3.datasource.HttpDataSource.HttpDataSourceException &&
                c.reason == androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT) return true
            c = c.cause
        }
        return false
    }

    /** "max connections reached" / rate limit answers of IPTV panels and proxies */
    fun busy(httpCode: Int) = httpCode == 458 || httpCode == 509 || httpCode == 429 || httpCode == 407 || httpCode == 456

    /** wait before attempt [attempt] (1..ATTEMPTS) after an error with [httpCode] (0 = none) */
    fun delayMs(httpCode: Int, attempt: Int): Long =
        if (busy(httpCode)) BUSY_MS[(attempt - 1).coerceIn(0, BUSY_MS.size - 1)] else DEFAULT_MS

    /** the waits before the attempts after a refusal of a stream that had just opened ([zapRefusal]) */
    val ZAP_MS = longArrayOf(1_500, 3_000)

    /**
     * A refusal (403 and the "busy" answers) of a live stream that has just been opened ([sinceOpenMs]) and shown no
     * picture, on an account of one or two streams ([scarce]): what a panel says while it still counts the stream just
     * left (it closes on its side a moment after the device did). The first [ZAP_MS] attempts ask again soon, in the
     * same format; after them it is an ordinary error.
     */
    fun zapRefusal(scarce: Boolean, httpCode: Int, attempt: Int, pictured: Boolean, sinceOpenMs: Long): Boolean =
        scarce && !pictured && (httpCode == 403 || busy(httpCode)) && attempt in 1..ZAP_MS.size && sinceOpenMs < 15_000

    /** a film, an episode or a catch-up that failed mid-way is opened again this many times, where it was */
    const val VOD_ATTEMPTS = 3
    private val VOD_MS = longArrayOf(2_000, 5_000, 10_000)

    /**
     * Wait before the film / catch-up attempt [attempt] (1..[VOD_ATTEMPTS]) after an error, null when it is not worth
     * one: a format the engines cannot read ([format]), a refusal of the server (4xx: gone, forbidden), the attempts
     * used up. A network error, a timeout, a 5xx or an account busy with its connections is tried again.
     */
    fun vodDelayMs(format: Boolean, httpCode: Int, attempt: Int): Long? {
        if (format || attempt !in 1..VOD_ATTEMPTS) return null
        if (busy(httpCode)) return BUSY_MS[(attempt - 1).coerceIn(0, BUSY_MS.size - 1)]
        if (httpCode in 400..499 && httpCode != 408) return null
        return VOD_MS[attempt - 1]
    }

    /**
     * Wait before a live stream that came to its end is opened again, the [n]th time (1..) since it last played for a
     * while: longer and longer, and null after [ENDS] times (a provider that closes the stream as soon as it opens would
     * otherwise be asked for ever). A relay ([relay]) ends its answer where the provider's stream started again: the
     * first times are at once.
     */
    fun endDelayMs(n: Int, relay: Boolean): Long? =
        if (relay && n <= 3) 100L else END_MS.getOrElse(n - 1) { if (n <= ENDS) END_MS.last() else null }
    private val END_MS = arrayOf(1_500L, 3_000L, 6_000L, 10_000L, 15_000L)
    const val ENDS = 8

    /**
     * A film that ended at [pos] of [dur] was cut short (the server closed the stream): far from its end, credits and
     * rounded lengths apart. False when the length is not known.
     */
    fun cutShort(pos: Long, dur: Long): Boolean = dur > 0 && pos > 0 && dur - pos > maxOf(60_000L, dur / 20)

    /** a fault of the engine's own reader on what the server sent (not the network): another engine may read it */
    fun readerFault(t: Throwable?): Boolean = generateSequence(t) { it.cause }.take(12).any { it.javaClass.name.endsWith("Loader\$UnexpectedLoaderException") }

    /**
     * What a film / catch-up retry is about, so its attempts carry over: a catch-up is asked again at another address
     * (the minute it failed at), so it is the channel and programme; a film its address.
     */
    fun itemKey(kind: Int, url: String, channel: String?, programStart: Long?): String =
        if (kind == Playing.CATCHUP) "c|$channel|$programStart" else "u|$url"

    /** a certificate the device refuses: expired, signed by nobody it knows, or of another server */
    fun isCertificate(t: Throwable?): Boolean = generateSequence(t) { it.cause }.take(12).any {
        it is java.security.cert.CertificateException || it is java.security.cert.CertPathValidatorException || it is javax.net.ssl.SSLPeerUnverifiedException
    }

    /** the TLS connection failed, its certificate or anything else: mpv, which has its own TLS, may do better */
    fun isTls(t: Throwable?): Boolean {
        var c = t
        var n = 0
        while (c != null && n++ < 12) {
            if (c is javax.net.ssl.SSLException || c is java.security.cert.CertificateException || c is java.security.cert.CertPathValidatorException) return true
            c = c.cause
        }
        return false
    }
}

/**
 * Tells a live stream that is stuck without an error: still loading after [loadingMs] (the server trickles bytes, the
 * spinner turns for ever), or playing with its position frozen for [frozenMs] (no new pictures). Fed once a second.
 */
class StallWatch(private val frozenMs: Long = 10_000, private val loadingMs: Long = 20_000) {
    private var loadingSince = NONE
    private var lastPos = Long.MIN_VALUE
    private companion object { const val NONE = Long.MIN_VALUE }
    private var posSince = 0L

    fun reset() { loadingSince = NONE; lastPos = Long.MIN_VALUE; posSince = 0 }

    /** true once the stream is to be taken as failed (the watch starts again from there) */
    fun tick(now: Long, playing: Boolean, buffering: Boolean, position: Long): Boolean {
        // paused by the user: nothing is expected to move
        if (!playing) { reset(); return false }
        if (buffering) {
            if (loadingSince == NONE) loadingSince = now
            lastPos = Long.MIN_VALUE
            if (now - loadingSince >= loadingMs) { reset(); return true }
            return false
        }
        loadingSince = NONE
        if (position != lastPos) { lastPos = position; posSince = now; return false }
        if (now - posSince >= frozenMs) { reset(); return true }
        return false
    }
}

/**
 * Tells a picture that stands still while mpv goes on, from what mpv counts: over a stretch of the stream, as many
 * pictures as its rate gives, less those said dropped, came on screen. Asked about once a second.
 */
class FrameWatch {
    private var shownAt = 0L
    private var askedAt = -1L
    private var pos = 0L
    private var dropped = 0L

    /** how long no picture came (ms); [fps] 0 = not stated: nothing can be said */
    fun look(now: Long, pos: Long, fps: Double, dropped: Long): Long {
        val gone = pos - this.pos
        val missed = dropped - this.dropped
        // not asked for a while (paused, hidden, loading), a seek, another stream: the count starts again
        val again = askedAt < 0 || now - askedAt > 3_000 || gone < 0 || missed < 0 || gone > 10_000
        if (again || fps < 10 || gone * fps / 1000 - missed > 0.5) shownAt = now
        askedAt = now; this.pos = pos; this.dropped = dropped
        return now - shownAt
    }
}
