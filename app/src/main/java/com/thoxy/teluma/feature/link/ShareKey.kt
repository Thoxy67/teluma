package com.thoxy.teluma.feature.link

import com.thoxy.teluma.data.Playlist
import com.thoxy.teluma.data.Xtream

/**
 * How a film or an episode is named to other devices. This device's own key may be its address ("e:http://...", an
 * episode, a film of an M3U list), which holds the login and the password of the account: that never leaves the device,
 * even sealed (the members of a watch party open what is sealed for them). An address of an Xtream account goes without
 * its server and its login ("e:#series/123.mkv"), which a device with the same account puts back ([open]); any other
 * one is a hash, that only its own device can find.
 */
internal object ShareKey {
    private const val MARK = "#"
    private val ADDRESS = Regex("^https?://[^/]+/(movie|series)/[^/]+/[^/]+/([\\w-]+(?:\\.\\w+)?)(?:\\?.*)?$", RegexOption.IGNORE_CASE)
    private val TAIL = Regex("(movie|series)/[\\w-]+(\\.\\w+)?")

    /** [key] as the others may know it */
    fun hide(key: String): String {
        val i = key.indexOf("http")
        if ("://" !in key) return key
        val head = if (i in 0..3) key.substring(0, i) else ""
        val url = if (i in 0..3) key.substring(i) else key
        val m = ADDRESS.find(url) ?: return head + MARK + hashed(url)
        return head + MARK + m.groupValues[1].lowercase() + "/" + m.groupValues[2]
    }

    /** [key], heard from a device of the same account, as [pl] names it here; null: nothing of this device's */
    fun open(key: String, pl: Playlist?): String? {
        val i = key.indexOf(MARK)
        if (i !in 0..3 || "://" in key) return key
        val tail = key.substring(i + 1)
        if (pl == null || !TAIL.matches(tail) || "://" !in pl.url) return null
        val (user, pass) = Slots.credentials(pl.url, pl.user, pl.pass)?.takeIf { it.second.isNotEmpty() } ?: return null
        val base = pl.url.trim().let { it.substringBefore("://") + "://" + it.substringAfter("://").substringBefore('/').substringBefore('?').substringAfterLast('@') }
        return key.substring(0, i) + base + "/" + tail.substringBefore('/') + "/" + Xtream.seg(user) + "/" + Xtream.seg(pass) + "/" + tail.substringAfter('/')
    }

    /** a title as the others may see it: a stream opened by its address has nothing else for a name */
    fun title(t: String): String = if ("://" in t) t.substringAfter("://").substringBefore('?').substringAfterLast('/', "").ifEmpty { "Stream" } else t
}
