package com.thoxy.teluma.data

/** What an update may replace of what is kept. */
object SyncGuard {
    /**
     * Whether a finished download may replace the list kept: [fresh] items now, [old] before. An answer that brings
     * nothing where there was something (a provider hiccup, an error page, a suspended account) does not wipe the
     * list: the old one stays and the update reports an error, as the reference does.
     */
    fun mayReplace(fresh: Int, old: Int): Boolean = fresh > 0 || old == 0

    /**
     * The same, also refusing a collapse: a list of at least 200 that comes back with less than a quarter (a panel that
     * stopped half-way and closed the answer cleanly). [refusedBefore]: what the last refused update brought (-1:
     * none); the same count twice in a row is a list that really shrank, and is taken.
     */
    fun mayReplace(fresh: Int, old: Int, refusedBefore: Int): Boolean {
        if (!mayReplace(fresh, old)) return false
        if (old < 200 || fresh * 4 >= old) return true
        return refusedBefore > 0 && kotlin.math.abs(fresh - refusedBefore) <= refusedBefore / 10
    }

    private const val H = 3_600_000L

    /**
     * What an update at [now] does for a playlist: (list, guide). The list is due after [plHours], or at each start
     * ([plOnStart]); the guide after [epgHours], at each start ([epgOnStart]), or with every list update
     * ([epgWithPlaylist]); a guide due is done with the list when both are (one did hide the other). A date written
     * in the future (a clock that was wrong) is due: it would otherwise not be for years. [hasGuide]: the playlist
     * has guide sources (or is a portal).
     */
    fun plan(now: Long, updated: Long, epgUpdated: Long, plHours: Int, epgHours: Int, plOnStart: Boolean, epgOnStart: Boolean,
             epgWithPlaylist: Boolean, hasGuide: Boolean): Pair<Boolean, Boolean> {
        fun due(t: Long, hours: Int) = now - t > hours * H || t > now + H
        val list = plOnStart || due(updated, plHours)
        val guide = hasGuide && (epgOnStart || due(epgUpdated, epgHours) || list && epgWithPlaylist)
        return list to guide
    }

    /**
     * The key under which a guide download's validators (ETag, Last-Modified) are kept: everything that changes what
     * the same file gives (the source, the settings, the channels and their ids), and whether programmes are stored at
     * all (a guide cleared, or all trimmed, must be downloaded again even if the file did not change). [MATCH_RULES]
     * too: the matches kept are those of the rules of their time.
     */
    fun epgValidatorKey(plId: Long, source: String, pastDays: Int, days: Int, srcOffset: Int, desc: Boolean, channels: Int, signature: Int, hasProgrammes: Boolean) =
        "epg|$MATCH_RULES|$plId|$source|$pastDays|$days|$srcOffset|$desc|$channels|$signature|${if (hasProgrammes) 1 else 0}"

    /** raised when [Xmltv.norm] or the way channels are matched changes */
    private const val MATCH_RULES = 2

    /**
     * Whether a guide may be asked for "if changed": unless the last parse left days out ([cutTo]: the end of the
     * window then, 0: nothing left out) and the window now reaches 12 h past it (those days are needed now).
     */
    fun mayAskConditionally(now: Long, ahead: Long, cutTo: Long): Boolean = cutTo == 0L || now + ahead - cutTo < 12 * H

    /** A guide address as the log shows it: its server alone (a path may carry a login and a password: /user/pass/epg.xml). */
    fun logName(src: String): String = runCatching { java.net.URI(src).host }.getOrNull() ?: "local"

    /**
     * A moment this version cannot run before (2026-12-01 UTC; raised from time to time, it only has to be in the
     * past): a clock behind it is wrong (a box without a battery-backed clock, before the network set it), and a guide
     * read now would keep the wrong days and be pinned by its validators.
     */
    const val CLOCK_FLOOR = 1_796_083_200_000L

    /** whether this device's clock [now] can be right */
    fun clockPlausible(now: Long): Boolean = now >= CLOCK_FLOOR

    /** The device's clock is behind [CLOCK_FLOOR]: the guide is not read, the old one stays. */
    class ClockWrong : java.io.IOException("the device's date is wrong: set the date and time, then update the guide")

    /** The playlist an update was for is gone or is another one now: nothing of the update is kept. */
    class Gone : java.io.IOException("the playlist changed or was deleted during its update")

    /** whether playlist [now] (kind, address, login; null: deleted) is still the one an update started with ([started]) */
    fun sameTarget(started: Triple<Int, String, String>, now: Triple<Int, String, String>?): Boolean = now == started

    /** the id of a new playlist: after every id ever given ([seq], kept) and every id in the table ([maxInTable]) */
    fun nextId(seq: Long, maxInTable: Long): Long = maxOf(seq, maxInTable) + 1
}
