package com.thoxy.teluma.feature.link

/**
 * The clocks of the linked devices. Every interval measured on this device (a device not heard for a while, a claim
 * that stands, a fence) is read on [now], a clock that only moves forward and does not jump when the date is set (a TV
 * box that boots in 2015 and gets the date from the network a minute later). [wall], the date, only goes on the wire
 * (a message's `at`) and into the claims' stamps: it is never compared with another device's.
 *
 * Both are variables so the tests can drive them.
 */
object LinkClock {
    @Volatile var mono: () -> Long = { android.os.SystemClock.elapsedRealtime() }
    @Volatile var wall: () -> Long = { System.currentTimeMillis() }

    /** ms on the monotonic clock */
    fun now(): Long = mono()

    /** ms since [t] (a [now] reading; 0: never, as long ago as can be) */
    fun since(t: Long): Long = if (t == 0L) Long.MAX_VALUE / 2 else now() - t
}
