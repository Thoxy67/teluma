package com.thoxy.teluma.player

import com.thoxy.teluma.App

/**
 * Fast channel change: a live channel starts with [START_MS] of stream instead of the preload of the settings. That is
 * enough with a provider that sends faster than the channel plays; one that stalls soon after such a start
 * ([stalled]) gets the preload of the settings again, for as long as the app runs.
 */
object QuickStart {
    const val START_MS = 500
    /** a stall this soon after the start is the start's fault; later, the network's */
    const val SOON_MS = 20_000L

    var on: Boolean
        get() = App.prefs.b("zap_quick", true)
        set(v) = App.prefs.setB("zap_quick", v)

    private val slow = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** server of an address, without its port; null: not a web address */
    fun host(url: String): String? = if (!url.startsWith("http", true)) null
        else url.substringAfter("://", "").substringBefore('/').substringBefore('?').substringAfterLast('@').lowercase().ifEmpty { null }

    /** stream wanted before [url] starts (ms), [set] being what the settings ask for */
    fun startMs(url: String, live: Boolean, set: Int, on: Boolean = this.on): Int =
        if (!on || !live || set <= START_MS || host(url).let { it == null || it in slow }) set else START_MS

    /** [url] stopped to load [playedMs] after it started: true when its server now gets the whole preload */
    fun stalled(url: String, playedMs: Long): Boolean = playedMs in 0 until SOON_MS && host(url)?.let { slow.add(it) } == true

    fun forget() = slow.clear()
}
