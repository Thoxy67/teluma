package com.thoxy.teluma.feature

import android.os.Build
import com.thoxy.teluma.App
import com.thoxy.teluma.util.DiskLru
import java.io.File

/**
 * What the app keeps that can be thrown away and fetched again (Settings > About > Cache): images (logos, posters),
 * the TV guide's programmes, downloaded updates, temporary files. Playlists, settings, favourites, history, My list,
 * reminders and recordings are not cache and are never touched here.
 *
 * Players: ExoPlayer has no disk cache here (no SimpleCache) and mpv's demuxer cache is in memory (no cache dir set).
 */
object Cache {
    const val IMAGES = 0
    const val EPG = 1
    const val UPDATES = 2
    const val TEMP = 3

    private const val MB = 1L shl 20
    /** choices of Settings > About > Cache > image cache size, MB (0 = from the free space) */
    val IMAGE_LIMITS = listOf(0, 50, 100, 200, 500)

    private val cacheDir get() = App.app.cacheDir
    private val updateDir get() = File(cacheDir, "update")

    /** image cache size chosen in the settings (MB, 0 = automatic) */
    var imageLimitMb: Int
        get() = App.prefs.i("img_cache_mb", 0)
        set(v) { App.prefs.setI("img_cache_mb", v); App.images.diskLimit = imageLimit(); App.io.execute { App.images.trim() } }

    /** automatic: a twentieth of the free space, between 50 and 200 MB (a TV box has little storage) */
    // free space as the file system gives it: what the cache may grow into without asking the system to clear anything
    @android.annotation.SuppressLint("UsableSpace")
    fun autoImageLimit(free: Long = cacheDir.usableSpace): Long = (free / 20).coerceIn(50 * MB, 200 * MB)

    fun imageLimit(): Long = imageLimitMb.let { if (it > 0) it * MB else autoImageLimit() }

    private fun dirSize(d: File): Long = d.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    /** temporary files: what the cache folder holds besides the images, the updates and the live TV kept for rewinding (it goes with its channel), and downloads left half done */
    private fun tempFiles(): List<File> =
        (cacheDir.listFiles()?.filter { it.name != App.images.dir.name && it.name != updateDir.name && it.name != "timeshift" }.orEmpty()
            .flatMap { f -> if (f.isDirectory) f.walkTopDown().filter { it.isFile }.toList() else listOf(f) }) +
            (App.images.dir.listFiles()?.filter { it.name.endsWith(DiskLru.TMP) }.orEmpty())

    /** bytes used per category; slow (walks folders, sums the guide): off the UI thread */
    fun sizes(): LongArray = longArrayOf(
        App.images.disk.size() - (App.images.dir.listFiles()?.filter { it.name.endsWith(DiskLru.TMP) }?.sumOf { it.length() } ?: 0L),
        App.db.epgBytes(),
        if (updateDir.isDirectory) dirSize(updateDir) else 0L,
        tempFiles().sumOf { it.length() },
    )

    /** Empties one category; off the UI thread. The guide is filled again by the caller (an EPG update). */
    fun clear(what: Int) {
        when (what) {
            IMAGES -> { App.images.clearMemory(); App.images.disk.clear(); com.thoxy.teluma.data.Logos.refresh() }
            EPG -> { App.db.clearAllEpg(); App.db.vacuumIfWasteful(0) }
            UPDATES -> updateDir.listFiles()?.forEach { it.delete() }
            TEMP -> tempFiles().forEach { it.delete() }
        }
    }

    fun clearAll() { for (c in IMAGES..TEMP) clear(c) }

    private const val DAY = 86_400_000L

    /** a file of the cache folder's [folder], [age] ms old, is not worth keeping: film details last what MetaCache trusts them for, subtitles as long as a film may be watched again */
    fun expired(folder: String?, age: Long) = age > when (folder) { "meta" -> 7 * DAY; "subs" -> 30 * DAY; else -> 3_600_000L }

    /**
     * Startup pass, off the UI thread: images under their limit and no half downloads, downloaded updates that are
     * installed or old removed, temporary files left by a crash removed; once a day also the programmes older than any
     * replay or past day kept, and the database compacted when much of it is unused.
     */
    @android.annotation.SuppressLint("UsableSpace")
    fun housekeeping(force: Boolean = false) {
        val now = System.currentTimeMillis()
        // every start: images under their limit, no half downloads, no leftovers, no installed updates
        App.images.diskLimit = imageLimit()
        App.images.disk.cleanTemp()
        // little storage left: the images give room first
        val lowStorage = cacheDir.usableSpace < 200 * MB
        App.images.disk.trim(if (lowStorage) minOf(App.images.diskLimit, 25 * MB) else App.images.diskLimit)
        removeObsoleteUpdates()
        PhoneSetup.cleanTrials()
        tempFiles().filter { expired(it.parentFile?.name, now - it.lastModified()) }.forEach { it.delete() }
        // once a day: the guide. Not by a clock known to be wrong (a box before the network set it)
        if (!com.thoxy.teluma.data.SyncGuard.clockPlausible(now)) return
        if (!force && now / DAY <= App.prefs.i("cache_hk_day", 0)) return
        App.prefs.setI("cache_hk_day", (now / DAY).toInt())
        runCatching {
            val keepDays = maxOf(App.prefs.epgPastDays, App.db.playlists().maxOfOrNull { maxCatchupDays(it.id) } ?: 0).coerceIn(1, 30) + 1
            App.db.trimEpg(now - keepDays * DAY)
            App.db.vacuumIfWasteful()
            App.prefs.trimHashes()
        }
    }

    private fun maxCatchupDays(pl: Long): Int = App.prefs.plInt(pl, "cu_days", 0).let { if (it > 0) it else 14 }

    /** an APK in the update folder that is not newer than what runs is of no use any more */
    fun removeObsoleteUpdates() {
        val installed = Updater.installedCode(App.app)
        updateDir.listFiles()?.forEach { f ->
            @Suppress("DEPRECATION")
            val info = runCatching { App.app.packageManager.getPackageArchiveInfo(f.path, 0) }.getOrNull()
            @Suppress("DEPRECATION")
            val code = info?.let { if (Build.VERSION.SDK_INT >= 28) it.longVersionCode else it.versionCode.toLong() } ?: 0L
            if (code <= installed || System.currentTimeMillis() - f.lastModified() > 7 * DAY) f.delete()
        }
    }
}
