package com.thoxy.teluma.feature

import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Db
import com.thoxy.teluma.data.Program
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.data.Vod
import org.json.JSONObject

/** "My list": programmes, movies and series kept for later (storage and keys; the screen is in ui). */
object MyList {
    const val PROGRAM = 0
    const val MOVIE = 1
    const val SERIES = 2

    fun keyOf(c: Channel, p: Program) = "p:${c.key}|${p.start}"

    fun entryOf(c: Channel, p: Program) = Db.ListEntry(keyOf(c, p), PROGRAM, p.title, c.logo, c.name,
        JSONObject().put("ch", c.key).put("pl", c.pl).put("start", p.start).put("stop", p.stop).toString())

    /** the playlist (0: added before it was kept) and the key of the channel of a programme */
    fun channelOf(e: Db.ListEntry): Pair<Long, String>? = try { plOf(e) to JSONObject(e.data!!).getString("ch") } catch (_: Throwable) { null }

    fun entryOf(v: Vod) = Db.ListEntry(v.key, if (v.kind == Vod.MOVIE) MOVIE else SERIES, if (v.kind == Vod.EPISODE) v.series ?: v.name else v.name, v.img,
        listOfNotNull(v.year, v.group).joinToString(" · "),
        // the lists of the main playlist hold the titles of the others too: each says where it comes from
        JSONObject().put("id", v.id).put("pl", v.pl).put("kind", v.kind).put("name", v.name).put("img", v.img).put("grp", v.group).put("url", v.url)
            .put("sid", v.sid).put("ext", v.ext).put("rating", v.rating).put("year", v.year).put("series", v.series).toString())

    fun vodOf(e: Db.ListEntry): Vod? = try {
        val o = JSONObject(e.data ?: return null)
        Vod(o.optLong("id"), o.optInt("kind"), o.optString("name"), o.optString("img").ifBlank { null }, o.optString("grp"),
            o.optString("url").ifBlank { null }, o.optString("sid").ifBlank { null }, o.optString("ext").ifBlank { null },
            o.optString("rating").ifBlank { null }, o.optString("year").ifBlank { null }, o.optString("series").ifBlank { null }, 0, 0).also { it.pl = plOf(e) }
    } catch (_: Throwable) { null }

    /** the playlist an entry is kept under, or is to be: its item's own (0: not known, the main one) */
    private fun plOf(e: Db.ListEntry): Long = if (e.pl != 0L) e.pl else try { JSONObject(e.data!!).optLong("pl") } catch (_: Throwable) { 0L }

    /** Adds the entry, or removes it when it is already there; [done] gets the new state on the UI thread. */
    fun toggle(e: Db.ListEntry, done: (added: Boolean) -> Unit) {
        val pl = plOf(e).takeIf { it != 0L } ?: Repo.playlist?.id ?: return
        App.io.execute {
            val on = !App.db.inMyList(pl, e.k)
            App.db.setMyList(pl, e, on)
            com.thoxy.teluma.data.JellyfinSync.favourite(e.k, on)
            if (e.kind != PROGRAM) vodOf(e)?.let { v -> Trakt.listed(com.thoxy.teluma.player.VodRef(null, if (v.kind == Vod.EPISODE) v.series ?: v.name else v.name, v.year), v.kind == Vod.MOVIE, on) }
            App.main.post { done(on) }
        }
    }
}
