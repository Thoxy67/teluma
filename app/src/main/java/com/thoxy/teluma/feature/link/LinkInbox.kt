package com.thoxy.teluma.feature.link

/**
 * What is fresh among the messages of the group, without comparing this device's clock with another's (LinkClockTest).
 *
 * A message carries its sender's session `s`, counter `n` and clock `at`. The clocks of two devices may be anything
 * apart (a TV box with no battery clock, a phone set by hand), and relays hand old "ephemeral" events again to whoever
 * subscribes. So for each sender's session this device learns once how far that sender's clock is from its own
 * ([Sess.skew]), from a message that is fresh for sure:
 * - one that came over the iroh link of that device's own endpoint; over the local network, only one of a device of 1.2
 *   ([lanProves]): anyone on it may post an old message again;
 * - a status that echoes a nonce this device put in one of its own statuses less than [maxAge] ago (that status was
 *   written after the nonce was heard).
 * Then a message of that session is stale when it is older than [maxAge] by its sender's clock set right.
 *
 * Until a session is proven ([Verdict.UNPROVEN]), what it says may be an old copy: its streams are counted but never
 * let go of, and its orders are not followed. A stale or unproven message can then only make the count bigger, never
 * free a place or stop a stream.
 */
internal class LinkInbox(private val maxAge: Long = Link.MAX_AGE_MS) {
    enum class Verdict { FRESH, UNPROVEN, STALE, DUP }

    private class Sess { var skew: Long? = null }
    private val sessions = object : LinkedHashMap<String, Sess>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Sess>?) = size > 256
    }
    private val seen = object : LinkedHashMap<String, Boolean>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?) = size > 4096
    }
    /** nonces this device said in its statuses, and when (monotonic) */
    private val issued = object : LinkedHashMap<String, Long>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?) = size > 64
    }

    /** A new nonce for this device's next status: a device that echoes it has heard that status. */
    @Synchronized fun issue(): String = LinkCrypto.hex(LinkCrypto.randomBytes(4)).also { issued[it] = LinkClock.now() }

    /** when [nonce] was said by this device (monotonic), if it is one of its nonces of the last [maxAge] */
    @Synchronized fun issuedAt(nonce: String?): Long? = nonce?.let { issued[it] }?.takeIf { LinkClock.since(it) < maxAge }

    /**
     * The message [n] of session [s] of device [from], dated [at] by its sender's clock; [direct]: it came straight
     * from that device; [echo]: the nonce of this device it echoes, if any.
     */
    @Synchronized
    fun judge(from: String, s: String?, n: Long, at: Long, direct: Boolean, echo: String?): Verdict =
        judge0(from, s, n, at, direct, echo).also { tally[it.ordinal]++ }

    /** how many messages got each [Verdict] (the debug bridge shows it) */
    val tally = IntArray(Verdict.entries.size)

    private fun judge0(from: String, s: String?, n: Long, at: Long, direct: Boolean, echo: String?): Verdict {
        if (seen.put("$from/$s/$n", true) != null) return Verdict.DUP
        val sess = sessions.getOrPut("$from/$s") { Sess() }
        val wall = LinkClock.wall()
        if (direct || issuedAt(echo) != null) { sess.skew = wall - at; return Verdict.FRESH }
        val skew = sess.skew ?: return Verdict.UNPROVEN
        return if (wall - at - skew > maxAge) Verdict.STALE else Verdict.FRESH
    }

    /** the age of a message of a proven session, by its sender's clock set right; null when the session is not proven */
    @Synchronized fun age(from: String, s: String?, at: Long): Long? = sessions["$from/$s"]?.skew?.let { LinkClock.wall() - at - it }

    /** session [s] of [from] is proven (its messages are judged by their age) */
    @Synchronized fun proven(from: String, s: String?) = sessions["$from/$s"]?.skew != null

    @Synchronized fun clear() { sessions.clear(); seen.clear() }

    companion object {
        /**
         * Whether a message is fresh for having come over the local network: only one of a device of 1.2 ([version] 1 of
         * the messages), which echoes nothing, and which has no key here yet ([pinned]: it has been updated since).
         */
        fun lanProves(version: Int?, pinned: Boolean) = version == 1 && !pinned
    }
}
