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
        JSONObject().put("ch", c.key).put("start", p.start).put("stop", p.stop).toString())

    fun entryOf(v: Vod) = Db.ListEntry(v.key, if (v.kind == Vod.MOVIE) MOVIE else SERIES, if (v.kind == Vod.EPISODE) v.series ?: v.name else v.name, v.img,
        listOfNotNull(v.year, v.group).joinToString(" · "),
        JSONObject().put("id", v.id).put("kind", v.kind).put("name", v.name).put("img", v.img).put("grp", v.group).put("url", v.url)
            .put("sid", v.sid).put("ext", v.ext).put("rating", v.rating).put("year", v.year).put("series", v.series).toString())

    fun vodOf(e: Db.ListEntry): Vod? = try {
        val o = JSONObject(e.data ?: return null)
        Vod(o.optLong("id"), o.optInt("kind"), o.optString("name"), o.optString("img").ifBlank { null }, o.optString("grp"),
            o.optString("url").ifBlank { null }, o.optString("sid").ifBlank { null }, o.optString("ext").ifBlank { null },
            o.optString("rating").ifBlank { null }, o.optString("year").ifBlank { null }, o.optString("series").ifBlank { null }, 0, 0)
    } catch (_: Throwable) { null }

    /** Adds the entry, or removes it when it is already there; [done] gets the new state on the UI thread. */
    fun toggle(e: Db.ListEntry, done: (added: Boolean) -> Unit) {
        val pl = Repo.playlist ?: return
        App.io.execute {
            val on = !App.db.inMyList(pl.id, e.k)
            App.db.setMyList(pl.id, e, on)
            com.thoxy.teluma.data.JellyfinSync.favourite(e.k, on)
            App.main.post { done(on) }
        }
    }
}
