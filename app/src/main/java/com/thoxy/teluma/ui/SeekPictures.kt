package com.thoxy.teluma.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import com.thoxy.teluma.App
import com.thoxy.teluma.data.Jellyfin
import com.thoxy.teluma.data.JellyfinSync
import com.thoxy.teluma.util.Http
import java.util.concurrent.Executors

/**
 * The picture of the moment aimed at while seeking in a film (a Jellyfin server makes them). They come by sheets of a
 * hundred or so: the last sheets are kept as the files they are, and only the picture shown is decoded, so that a box
 * of little memory does not hold a sheet of 3200 x 1800. Used from the UI thread; [changed] redraws once one is there.
 */
class SeekPictures(private val changed: () -> Unit) {
    private val worker = Executors.newSingleThreadExecutor()
    private val sheets = object : LinkedHashMap<String, ByteArray>(4, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, ByteArray>?) = size > 3
    }
    /** sheets the server did not give: not asked again */
    private val missing = HashSet<String>()
    @Volatile private var wanted = ""
    private var shownFor = ""
    private var shown: Bitmap? = null

    /** The picture of [url] at [posMs]: the last one shown until the new one is there; null when there is none for it. */
    fun at(url: String, posMs: Long): Bitmap? {
        val t = JellyfinSync.tile(url, posMs) ?: return null
        // another film: never a picture of the one before
        if (shownFor != url) { shownFor = url; shown = null }
        val k = "${t.url}#${t.x},${t.y}"
        if (k != wanted) {
            wanted = k
            if (!worker.isShutdown) worker.execute { if (wanted == k) load(t, k) }
        }
        return shown
    }

    private fun load(t: Jellyfin.Companion.Tile, k: String) {
        if (t.url in missing) return
        val b = try {
            val sheet = sheets[t.url] ?: read(t.url).also { sheets[t.url] = it }
            @Suppress("DEPRECATION")
            val d = BitmapRegionDecoder.newInstance(sheet, 0, sheet.size, false) ?: return
            try {
                val r = Rect(t.x, t.y, minOf(t.x + t.w, d.width), minOf(t.y + t.h, d.height))
                if (r.isEmpty) null else d.decodeRegion(r, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 })
            } finally { d.recycle() }
        } catch (e: Http.Status) { missing += t.url; null } catch (_: Throwable) { null }
        // failed for another reason (the network): asked again at the next move
        App.main.post { if (wanted == k) { if (b == null) wanted = "" else { shown = b; changed() } } }
    }

    private fun read(url: String): ByteArray {
        val c = Http.open(url, 10_000, connectTimeout = 6_000)
        return try { Http.body(c).use { Http.readCapped(it, MAX_SHEET) } } finally { c.disconnect() }
    }

    /** The player closed. */
    fun close() { wanted = ""; shown = null; worker.shutdownNow() }

    private companion object { const val MAX_SHEET = 12 shl 20 }
}
