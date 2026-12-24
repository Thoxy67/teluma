package com.thoxy.teluma.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.view.View
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Tiny image loader: memory LRU + disk cache, decoded at the size it is drawn.
 * Newest requests run first (LIFO), so fast scrolling shows what is on screen now.
 * Disk: files named after the address (kept across restarts), least recently used ones removed above [diskLimit]
 * (checked by Cache.housekeeping after the start and every [TRIM_EVERY] downloads); one download per address at a time, whatever the drawn sizes.
 * Memory: a sixth of what the system gives the app, emptied when the system runs short ([trimMemory]).
 */
class Images(ctx: Context) {
    val dir = File(ctx.cacheDir, "img").apply { mkdirs() }
    val disk = DiskLru(dir)
    /** bytes the disk cache may use (Cache.imageLimit: set in Settings > About > Cache, else from the free space) */
    @Volatile var diskLimit: Long = 150L shl 20
    private val downloads = java.util.concurrent.ConcurrentHashMap<String, Any>()
    private val written = java.util.concurrent.atomic.AtomicInteger()
    /** (drawn width, address). Lookups from onDraw reuse [probe], so a cache hit allocates nothing. */
    private class Key(@JvmField var w: Int, @JvmField var url: String) {
        override fun equals(other: Any?) = other is Key && other.w == w && other.url == url
        override fun hashCode() = url.hashCode() * 31 + w
    }
    private val probe = Key(0, "")
    private val mem = object : LruCache<Key, Bitmap>(memoryBytes(ctx)) {
        override fun sizeOf(key: Key, value: Bitmap) = value.allocationByteCount
    }
    /** failed downloads with the time of the failure: tried again after [RETRY_MS] (the network may have been down) */
    private val failed = HashMap<Key, Long>()
    private val waiting = HashMap<Key, MutableList<WeakReference<View>>>()

    private fun hasFailed(k: Key): Boolean {
        val at = failed[k] ?: return false
        if (android.os.SystemClock.elapsedRealtime() - at < RETRY_MS) return true
        failed.remove(k); return false
    }

    /**
     * Two pools, both newest first: [pool] reads the disk cache (and images on the device), a few ms each; [net]
     * downloads. A logo host that no longer answers holds a thread for the connect timeout: on its own pool it no
     * longer keeps the cached images waiting behind it.
     */
    private val pool = lifoPool()
    private val net = lifoPool()

    /**
     * Newest first, and at most [MAX_QUEUED] waiting: holding Down on a poster wall asks for ~140 posters a second, which
     * would otherwise be downloaded and decoded for minutes after they were scrolled past. The oldest requests are
     * dropped; their views are redrawn, so one still on screen asks for its image again from its draw.
     */
    private fun lifoPool() = ThreadPoolExecutor(4, 4, 30, TimeUnit.SECONDS, object : LinkedBlockingDeque<Runnable>() {
        override fun offer(e: Runnable): Boolean {
            offerFirst(e)
            while (size > MAX_QUEUED) { val d = pollLast() ?: break; if (d is Job) dropped(d.key) }
            return true
        }
    }).apply { allowCoreThreadTimeOut(true) }

    /** hosts whose last connection failed (unreachable, unknown, silent), with the time: their images give up at once for [DEAD_HOST_MS] */
    private val deadHosts = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun hostOf(url: String): String? = try { java.net.URL(url).host } catch (_: Exception) { null }

    private fun hostDead(url: String): Boolean {
        val host = hostOf(url) ?: return false
        val at = deadHosts[host] ?: return false
        if (android.os.SystemClock.elapsedRealtime() - at < DEAD_HOST_MS) return true
        deadHosts.remove(host, at); return false
    }

    /** One image to load; [download] once the disk cache has missed and the network is needed. */
    private inner class Job(@JvmField val key: Key, private val h: Int, private val opaque: Boolean, private val download: Boolean = false) : Runnable {
        override fun run() {
            val url = key.url
            val bmp = try {
                when {
                    download -> fetch(url, key.w, h, opaque)
                    !url.startsWith("http", true) -> local(url, key.w, h, opaque)
                    else -> {
                        val f = file(url)
                        if (f.isFile && f.length() > 0L) { disk.touch(f); decodeFile(f, key.w, h, opaque) }
                        else if (hostDead(url)) null
                        else { net.execute(Job(key, h, opaque, true)); return }
                    }
                }
            } catch (_: Throwable) { null }
            done(key, bmp)
        }
    }

    /** Bitmap if cached; otherwise starts loading and invalidates [view] when ready. Call it from the UI thread. */
    fun get(url: String?, w: Int, h: Int, view: View?, opaque: Boolean = false): Bitmap? {
        if (url.isNullOrBlank() || w <= 0) return null
        probe.w = w; probe.url = url
        mem.get(probe)?.let { return it }
        val key = Key(w, url)
        synchronized(waiting) {
            if (hasFailed(key)) return null
            val list = waiting[key]
            if (list != null) { if (view != null && list.none { it.get() === view }) list.add(WeakReference(view)); return null }
            waiting[key] = mutableListOf<WeakReference<View>>().also { if (view != null) it.add(WeakReference(view)) }
        }
        pool.execute(Job(key, h, opaque))
        return null
    }

    /** the end of a load, from either pool: failure remembered, waiting views redrawn */
    private fun done(key: Key, bmp: Bitmap?) {
        val views = synchronized(waiting) {
            if (bmp == null) failed[key] = android.os.SystemClock.elapsedRealtime()
            waiting.remove(key)
        }
        if (bmp != null) {
            mem.put(key, bmp)
            views?.forEach { it.get()?.postInvalidateOnAnimation() }
        }
    }

    /** a request dropped from a full queue: forgotten (not failed), so the next draw that still needs it asks again */
    private fun dropped(key: Key) {
        val views = synchronized(waiting) { waiting.remove(key) }
        views?.forEach { it.get()?.postInvalidateOnAnimation() }
    }

    private fun file(url: String) = File(dir, Integer.toHexString(url.hashCode()) + "_" + url.length)

    /** Downloads into the disk cache (once per address, whatever the drawn sizes) and decodes. */
    private fun fetch(url: String, w: Int, h: Int, opaque: Boolean): Bitmap? {
        val f = file(url)
        // the same address drawn at two sizes is downloaded once: the second waits for the first
        synchronized(downloads.getOrPut(f.name) { Any() }) {
            if (!f.isFile || f.length() == 0L) {
                // a host that failed a moment ago (it may have queued many images): no new wait for its timeout
                if (hostDead(url)) throw java.io.IOException("host unreachable")
                val tmp = File(f.path + DiskLru.TMP)
                try {
                    // a logo host that does not answer gives up after 6 s, not the 15 s a playlist or a stream is given
                    val c = try { Http.open(url, 20_000, connectTimeout = 6_000) } catch (e: java.io.IOException) {
                        if (e is java.net.SocketTimeoutException || e is java.net.ConnectException || e is java.net.NoRouteToHostException ||
                            e is java.net.UnknownHostException) hostOf(url)?.let { deadHosts[it] = android.os.SystemClock.elapsedRealtime() }
                        throw e
                    }
                    try {
                        if (c.getHeaderFieldLong("Content-Length", -1) > MAX_IMAGE) throw java.io.IOException("image too large")
                        Http.body(c).use { i -> tmp.outputStream().use { o ->
                            val b = ByteArray(16 * 1024)
                            var all = 0L
                            while (true) { val n = i.read(b); if (n < 0) break; all += n; if (all > MAX_IMAGE) throw java.io.IOException("image too large"); o.write(b, 0, n) }
                        } }
                    } finally { c.disconnect() }
                    tmp.renameTo(f)
                } finally { tmp.delete() }
                if (written.incrementAndGet() % TRIM_EVERY == 0) trim()
            } else disk.touch(f)
        }
        downloads.remove(f.name)
        return decodeFile(f, w, h, opaque)
    }

    private fun decodeFile(f: File, w: Int, h: Int, opaque: Boolean): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, o)
        if (o.outWidth <= 0) { f.delete(); return null }
        return decode(o, w, h, opaque) { BitmapFactory.decodeFile(f.path, it) }
    }

    /** Images on the device (logos folder: a path or a content:// document): read where they are, not copied to the cache. */
    private fun local(url: String, w: Int, h: Int, opaque: Boolean): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        Http.stream(url).use { BitmapFactory.decodeStream(it, null, o) }
        if (o.outWidth <= 0) return null
        return decode(o, w, h, opaque) { d -> Http.stream(url).use { BitmapFactory.decodeStream(it, null, d) } }
    }

    /** Decodes at the drawn size: [o] holds the bounds, [read] decodes with the options it is given. */
    private inline fun decode(o: BitmapFactory.Options, w: Int, h: Int, opaque: Boolean, read: (BitmapFactory.Options) -> Bitmap?): Bitmap? {
        var s = 1
        while (o.outWidth / (s * 2) >= w && o.outHeight / (s * 2) >= h) s *= 2
        val d = BitmapFactory.Options().apply {
            inSampleSize = s
            inPreferredConfig = if (opaque) Bitmap.Config.RGB_565 else Bitmap.Config.ARGB_8888
        }
        val b = read(d) ?: return null
        // scale down to the drawn size so the memory cache holds many more images
        val scale = minOf(w.toFloat() / b.width, h.toFloat() / b.height)
        if (scale < 0.75f) {
            val r = Bitmap.createScaledBitmap(b, (b.width * scale).toInt().coerceAtLeast(1), (b.height * scale).toInt().coerceAtLeast(1), true)
            if (r !== b) b.recycle()
            return r
        }
        return b
    }

    /** keeps the disk cache under its limit (down to 3/4 of it once it is reached) */
    fun trim() { disk.trim(diskLimit) }

    /** ComponentCallbacks2 levels: the memory cache is halved while the app runs short, emptied once it is in the background. */
    @Suppress("DEPRECATION") // the "running low" level is only deprecated for apps in the background, still sent in front
    fun trimMemory(level: Int) {
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) mem.evictAll()
        else if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) mem.trimToSize(mem.size() / 2)
    }

    /** bytes of the memory cache now */
    fun memoryUsed() = mem.size().toLong()

    /** true when the image has no URL or could not be loaded (draw a placeholder instead). */
    fun missing(url: String?, w: Int): Boolean {
        if (url.isNullOrBlank()) return true
        probe.w = w; probe.url = url
        return synchronized(waiting) { failed.containsKey(probe) }
    }

    fun clearMemory() { mem.evictAll(); synchronized(waiting) { failed.clear() } }

    private companion object {
        const val RETRY_MS = 5 * 60_000L
        /** a logo or a poster is never this large: a wrong address (a video, an endless answer) does not fill the storage */
        private const val MAX_IMAGE = 20L shl 20
        const val TRIM_EVERY = 50
        /** queued requests kept per pool: more than any one screen shows */
        const val MAX_QUEUED = 96
        const val DEAD_HOST_MS = 60_000L
        /** a sixth of the heap the system gives the app (the smaller of its memory class and the VM limit) */
        fun memoryBytes(ctx: Context): Int {
            val cls = (ctx.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager)?.memoryClass ?: 0
            val heap = if (cls > 0) minOf(cls.toLong() shl 20, Runtime.getRuntime().maxMemory()) else Runtime.getRuntime().maxMemory()
            return (heap / 6).toInt()
        }
    }
}
