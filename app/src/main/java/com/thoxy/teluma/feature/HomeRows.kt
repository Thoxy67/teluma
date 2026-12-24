package com.thoxy.teluma.feature

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.media.tv.TvContract
import android.net.Uri
import android.util.Log
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Group
import com.thoxy.teluma.data.Repo
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Android TV home screen (Teluma addition): a "Favorites" row and a "Recently watched" row of the channels, and the films
 * and episodes left half-way in the system's "Play next" row. Picking one opens Teluma on it. Uses the platform
 * TvContract provider (Android 8+); on a launcher without app rows (Fire TV, phones, launchers that ignore the TV
 * provider) nothing is written, or what is written is simply never shown.
 */
object HomeRows {
    private const val TAG = "Teluma"
    private const val MAX = 20
    private const val WATCH_NEXT_MAX = 10
    private const val ROW_FAV = "fav"
    private const val ROW_RECENT = "recent"
    const val SCHEME = "teluma"

    /** Settings > General > Android TV home screen rows (on by default where the system has them) */
    var enabled: Boolean
        get() = App.prefs.b("home_rows", true)
        set(v) { App.prefs.setB("home_rows", v); if (v) { last.clear(); schedule() } else App.io.execute { runCatching { removeAll(App.app) } } }

    // ------------------------------------------------------------------ deep links

    /** What a home screen entry opens: a channel of a playlist, or a film / episode by its resume key. */
    sealed class Target {
        data class Live(val pl: Long, val key: String) : Target()
        /** [pl]: its playlist, 0 in the links written before it was kept in them */
        data class Vod(val key: String, val pl: Long = 0) : Target()
    }

    fun channelLink(pl: Long, key: String) = "$SCHEME://channel?p=$pl&k=" + URLEncoder.encode(key, "UTF-8")
    fun vodLink(key: String, pl: Long = 0) = "$SCHEME://vod?" + (if (pl > 0) "p=$pl&" else "") + "k=" + URLEncoder.encode(key, "UTF-8")

    /** The entry a link names; null for anything else. */
    fun parse(link: String?): Target? {
        val u = runCatching { URI(link ?: return null) }.getOrNull() ?: return null
        if (u.scheme != SCHEME) return null
        val q = (u.rawQuery ?: return null).split('&').associate {
            it.substringBefore('=') to (runCatching { URLDecoder.decode(it.substringAfter('=', ""), "UTF-8") }.getOrNull() ?: "")
        }
        val key = q["k"]?.takeIf { it.isNotEmpty() } ?: return null
        return when (u.host) {
            "channel" -> Target.Live(q["p"]?.toLongOrNull() ?: return null, key)
            "vod" -> Target.Vod(key, q["p"]?.toLongOrNull() ?: 0)
            else -> null
        }
    }

    // ------------------------------------------------------------------ support

    private var supportedCache: Boolean? = null

    /** An Android TV system with the TV provider (not Fire TV, whose home screen shows no app rows). */
    fun supported(ctx: Context): Boolean = supportedCache ?: run {
        val pm = ctx.packageManager
        pm.hasSystemFeature("android.software.leanback") &&
            !pm.hasSystemFeature("amazon.hardware.fire_tv") &&
            runCatching { pm.resolveContentProvider(TvContract.AUTHORITY, 0) != null }.getOrDefault(false)
    }.also { supportedCache = it }

    // ------------------------------------------------------------------ keeping the rows in step

    private var started = false
    /** what each row holds now, to write only what changed */
    private val last = HashMap<String, List<String>>()

    /** From now on the rows follow the favourites and the recently watched channels (Repo calls [schedule]). */
    fun start(ctx: Context) {
        if (started || !supported(ctx)) return
        started = true
        Repo.listeners += { schedule() }
        schedule()
    }

    /** Something changed: the rows are written once things settle (a burst of zapping or a sync writes them once). */
    fun schedule() {
        if (!started) return
        App.main.removeCallbacks(publish)
        App.main.postDelayed(publish, 3_000)
    }

    private class Item(val pl: Long, val key: String, val name: String, val logo: String?, val sub: String)

    /** On the UI thread: the channels of the two rows as the lists show them (hidden and locked channels left out). */
    private fun snapshot(): Pair<List<Item>, List<Item>> {
        fun keep(c: Channel) = !Repo.lockedRaw(c)
        fun item(c: Channel) = Item(c.pl, c.key, c.name, c.logo, Repo.groupOf(c)?.let { Repo.groupLabel(it) } ?: "")
        val favGroups = Repo.groups.filter { it.special == Group.FAV }
        // "All playlists" holds them all; each playlist's own group otherwise; without the category, the starred channels
        val favs = (favGroups.firstOrNull { it.pl == Group.ALL_PLAYLISTS } ?: favGroups.takeIf { it.isNotEmpty() }?.let { gs -> Group("", gs.flatMap { it.channels }) })
            ?.channels ?: Repo.channels.filter { it.fav }
        val recent = Repo.groups.firstOrNull { it.special == Group.RECENT }?.channels ?: emptyList()
        return favs.filter(::keep).distinctBy { "${it.pl}/${it.key}" }.take(MAX).map(::item) to recent.filter(::keep).take(MAX).map(::item)
    }

    private val publish = Runnable {
        if (!enabled) return@Runnable
        val (fav, recent) = snapshot()
        val ctx = App.app
        val favTitle = ctx.getString(R.string.favorites)
        val recentTitle = ctx.getString(R.string.recent)
        val pls = Repo.active.keys.ifEmpty { setOfNotNull(Repo.playlist?.id) }.toList()
        App.io.execute {
            try {
                // the favourites first: the first row an app adds is the one the home screen shows without asking
                row(ctx, ROW_FAV, favTitle, fav)
                row(ctx, ROW_RECENT, recentTitle, recent)
                watchNext(ctx, pls)
            } catch (t: Throwable) { Log.w(TAG, "home screen rows not updated: $t") }
        }
    }

    // ------------------------------------------------------------------ provider writes (background thread)

    private fun appLink(ctx: Context, link: String): String =
        Intent(Intent.ACTION_VIEW, Uri.parse(link)).setClassName(ctx, "com.thoxy.teluma.ui.MainActivity").toUri(Intent.URI_INTENT_SCHEME)

    /** Our preview channel with that internal id, if the provider still has it. */
    private fun findChannel(ctx: Context, id: String): Long? =
        ctx.contentResolver.query(TvContract.Channels.CONTENT_URI, arrayOf(TvContract.Channels._ID, TvContract.Channels.COLUMN_INTERNAL_PROVIDER_ID), null, null, null)?.use { c ->
            var found: Long? = null
            while (c.moveToNext()) if (c.getString(1) == id) { found = c.getLong(0); break }
            found
        }

    @Synchronized
    private fun row(ctx: Context, id: String, title: String, items: List<Item>) {
        val sig = listOf(title) + items.map { "${it.pl}/${it.key}/${it.name}/${it.logo}/${it.sub}" }
        if (last[id] == sig) return
        val r = ctx.contentResolver
        val values = ContentValues().apply {
            put(TvContract.Channels.COLUMN_TYPE, TvContract.Channels.TYPE_PREVIEW)
            put(TvContract.Channels.COLUMN_DISPLAY_NAME, title)
            put(TvContract.Channels.COLUMN_APP_LINK_INTENT_URI, appLink(ctx, "$SCHEME://home"))
            put(TvContract.Channels.COLUMN_INTERNAL_PROVIDER_ID, id)
        }
        var ch = findChannel(ctx, id)
        if (ch != null) r.update(TvContract.buildChannelUri(ch), values, null, null)
        else {
            ch = ContentUris.parseId(r.insert(TvContract.Channels.CONTENT_URI, values) ?: return)
            storeLogo(ctx, ch)
            // shows the row (the first one without asking; the launcher may ask the user for the next ones, or ignore it)
            runCatching { TvContract.requestChannelBrowsable(ctx, ch) }
        }
        // at most 20 entries: replaced as a whole, which is as quick as matching them up
        r.delete(TvContract.buildPreviewProgramsUriForChannel(ch), null, null)
        val fallback = "android.resource://${ctx.packageName}/${R.drawable.banner}"
        for ((i, it) in items.withIndex()) {
            val logo = it.logo?.takeIf { l -> l.startsWith("http://") || l.startsWith("https://") }
            r.insert(TvContract.PreviewPrograms.CONTENT_URI, ContentValues().apply {
                put(TvContract.PreviewPrograms.COLUMN_CHANNEL_ID, ch)
                put(TvContract.PreviewPrograms.COLUMN_TYPE, TvContract.PreviewPrograms.TYPE_CHANNEL)
                put(TvContract.PreviewPrograms.COLUMN_TITLE, it.name)
                if (it.sub.isNotEmpty()) put(TvContract.PreviewPrograms.COLUMN_SHORT_DESCRIPTION, it.sub)
                put(TvContract.PreviewPrograms.COLUMN_POSTER_ART_URI, logo ?: fallback)
                put(TvContract.PreviewPrograms.COLUMN_POSTER_ART_ASPECT_RATIO,
                    if (logo != null) TvContract.PreviewPrograms.ASPECT_RATIO_1_1 else TvContract.PreviewPrograms.ASPECT_RATIO_16_9)
                put(TvContract.PreviewPrograms.COLUMN_LIVE, 1)
                put(TvContract.PreviewPrograms.COLUMN_INTENT_URI, appLink(ctx, channelLink(it.pl, it.key)))
                put(TvContract.PreviewPrograms.COLUMN_INTERNAL_PROVIDER_ID, "${it.pl}/${it.key}")
                put(TvContract.PreviewPrograms.COLUMN_WEIGHT, items.size - i) // keeps Teluma's order
            })
        }
        last[id] = sig
    }

    /** The row's logo: the app icon on a dark square (the home screen wants an opaque one). */
    private fun storeLogo(ctx: Context, ch: Long) = runCatching {
        val size = 160
        val b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.drawColor(0xFF101418.toInt())
        ctx.packageManager.getApplicationIcon(ctx.packageName).apply { setBounds(0, 0, size, size); draw(c) }
        ctx.contentResolver.openOutputStream(TvContract.buildChannelLogoUri(ch))?.use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        b.recycle()
    }

    /** Films and episodes left half-way, newest first, in the system's "Play next" row (replaced as a whole). */
    @Synchronized
    private fun watchNext(ctx: Context, pls: List<Long>) {
        // the latest of all the playlists together, not one playlist's after another's
        val list = App.db.continueWatching(pls)
            .filter { (it.key.startsWith("v:") || it.key.startsWith("e:")) && it.resumable }
            .take(WATCH_NEXT_MAX)
        val sig = list.map { "${it.pl}/${it.key}/${it.pos / 60_000}" }
        if (last["watch_next"] == sig) return
        val r = ctx.contentResolver
        r.query(TvContract.WatchNextPrograms.CONTENT_URI, arrayOf(TvContract.WatchNextPrograms._ID), null, null, null)?.use { c ->
            val ids = ArrayList<Long>(); while (c.moveToNext()) ids += c.getLong(0)
            for (i in ids) r.delete(TvContract.buildWatchNextProgramUri(i), null, null)
        }
        val now = System.currentTimeMillis()
        for ((i, p) in list.withIndex()) {
            r.insert(TvContract.WatchNextPrograms.CONTENT_URI, ContentValues().apply {
                put(TvContract.WatchNextPrograms.COLUMN_WATCH_NEXT_TYPE, TvContract.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE)
                put(TvContract.WatchNextPrograms.COLUMN_TYPE,
                    if (p.key.startsWith("e:")) TvContract.PreviewPrograms.TYPE_TV_EPISODE else TvContract.PreviewPrograms.TYPE_MOVIE)
                put(TvContract.WatchNextPrograms.COLUMN_TITLE, p.title)
                p.img?.takeIf { it.startsWith("http://") || it.startsWith("https://") }?.let {
                    put(TvContract.WatchNextPrograms.COLUMN_POSTER_ART_URI, it)
                    put(TvContract.WatchNextPrograms.COLUMN_POSTER_ART_ASPECT_RATIO, TvContract.PreviewPrograms.ASPECT_RATIO_2_3)
                }
                put(TvContract.WatchNextPrograms.COLUMN_LAST_PLAYBACK_POSITION_MILLIS, p.pos.toInt())
                if (p.dur > 0) put(TvContract.WatchNextPrograms.COLUMN_DURATION_MILLIS, p.dur.toInt())
                // the order of Teluma's own list (the database gives no time here)
                put(TvContract.WatchNextPrograms.COLUMN_LAST_ENGAGEMENT_TIME_UTC_MILLIS, now - i * 1000L)
                put(TvContract.WatchNextPrograms.COLUMN_INTENT_URI, appLink(ctx, vodLink(p.key, p.pl)))
                put(TvContract.WatchNextPrograms.COLUMN_INTERNAL_PROVIDER_ID, "${p.pl}/${p.key}")
            })
        }
        last["watch_next"] = sig
    }

    /** The switch was turned off: our rows and "Play next" entries leave the home screen. */
    @Synchronized
    private fun removeAll(ctx: Context) {
        if (!supported(ctx)) return
        val r = ctx.contentResolver
        for (id in listOf(ROW_FAV, ROW_RECENT)) findChannel(ctx, id)?.let { r.delete(TvContract.buildChannelUri(it), null, null) }
        r.query(TvContract.WatchNextPrograms.CONTENT_URI, arrayOf(TvContract.WatchNextPrograms._ID), null, null, null)?.use { c ->
            val ids = ArrayList<Long>(); while (c.moveToNext()) ids += c.getLong(0)
            for (i in ids) r.delete(TvContract.buildWatchNextProgramUri(i), null, null)
        }
        last.clear()
    }

    /** A film / episode was left or the app goes to the background: "Play next" follows soon after the resume point is saved. */
    fun progressChanged() { if (started) schedule() }
}
