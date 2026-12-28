package com.thoxy.teluma.player

/** How fast bytes come, over the last [windowMs] (a live stream: its bitrate, since it cannot be read faster than it is sent). */
class RateMeter(private val windowMs: Long = 10_000L) {
    private val at = LongArray(SLOTS)
    private val sum = LongArray(SLOTS)
    private val slotMs = windowMs / (SLOTS - 1)

    @Synchronized fun add(bytes: Int, now: Long) {
        val n = now / slotMs
        val i = (n % SLOTS).toInt()
        if (at[i] != n) { at[i] = n; sum[i] = 0 }
        sum[i] += bytes.toLong()
    }

    /** bits per second over the whole slots of the window (the one being filled is left out); 0 when nothing came */
    @Synchronized fun bits(now: Long): Long {
        val n = now / slotMs
        var total = 0L; var first = n
        for (i in at.indices) if (at[i] in n - SLOTS + 1 until n && sum[i] > 0) { total += sum[i]; if (at[i] < first) first = at[i] }
        return if (first == n) 0 else total * 8000 / ((n - first) * slotMs)
    }

    private companion object { const val SLOTS = 11 }
}
