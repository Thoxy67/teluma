package com.thoxy.teluma.data

import android.content.ContentValues
import com.thoxy.teluma.App
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.database.sqlite.SQLiteStatement

class Db(ctx: Context) : SQLiteOpenHelper(ctx, "teluma.db", null, Schema.VERSION) {

    init { setWriteAheadLoggingEnabled(true) }

    override fun onConfigure(db: SQLiteDatabase) {
        db.execSQL("PRAGMA synchronous=NORMAL")
        // Android checkpoints the log every 100 pages (400 KB), each time with an fsync: a guide update of a million
        // programmes did it hundreds of times. 1000 pages (4 MB) still keeps the log small between updates.
        // The pragma answers with a row (rawQuery, not execSQL); a refusal never stops the database from opening.
        try { db.rawQuery("PRAGMA wal_autocheckpoint=1000", null).use { it.moveToFirst() } } catch (_: Exception) {}
    }

    override fun onCreate(db: SQLiteDatabase) = Schema.create(db::execSQL)

    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {
        Schema.upgrade(old, db::execSQL)
        // the rows stay as they are when this cannot be told: never a reason not to open the database
        if (old < 12) try { refile(db) } catch (e: Exception) { android.util.Log.w("Teluma", "rows left under their playlist: $e") }
    }

    /** An older version of the app over a newer database: see [Schema.rebuild]. */
    override fun onDowngrade(db: SQLiteDatabase, old: Int, new: Int) = Schema.rebuild(db::execSQL) { q ->
        db.rawQuery(q, null).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
    }

    /**
     * Resume points, My list and reminders used to be filed under the primary playlist, whichever one they came from:
     * each goes under its own when what is stored tells it (its address holds the account, or its title or channel is
     * in the list of one other playlist alone), and stays where it is otherwise.
     */
    private fun refile(db: SQLiteDatabase) {
        val pls = db.rawQuery("SELECT id,name,type,url,user,pass FROM playlist", null).use { c ->
            buildList { while (c.moveToNext()) add(Playlist(c.getLong(0), c.s(1), c.getInt(2), c.s(3), c.s(4), c.s(5), "", "", 0, 0, "")) }
        }
        if (pls.size < 2) return
        class Row(val table: String, val pl: Long, val k: String, val url: String?, val sid: String?, val ch: String?, val name: String)
        val rows = ArrayList<Row>()
        db.rawQuery("SELECT pl,k,url,title FROM progress", null).use { c -> while (c.moveToNext()) rows += Row("progress", c.getLong(0), c.getString(1), c.getString(2), null, null, c.s(3)) }
        db.rawQuery("SELECT pl,k,data,title,sub FROM mylist", null).use { c ->
            while (c.moveToNext()) {
                val o = try { org.json.JSONObject(c.s(2)) } catch (_: Exception) { continue }
                fun t(k: String) = if (o.isNull(k)) null else o.optString(k).ifEmpty { null }
                val ch = t("ch")
                rows += Row("mylist", c.getLong(0), c.getString(1), t("url"), t("sid"), ch, if (ch != null) c.s(4) else c.s(3))
            }
        }
        db.rawQuery("SELECT pl,id,ch,chname FROM reminder", null).use { c -> while (c.moveToNext()) rows += Row("reminder", c.getLong(0), c.getString(1), null, null, c.s(2), c.s(3)) }
        // what the lists hold of the titles and channels whose address tells nothing: read in a few scans, not one per row
        val held = HashMap<String, HashSet<Long>>()
        fun look(sql: String, keys: List<String>) {
            for (chunk in keys.distinct().chunked(400)) db.rawQuery(sql.replace("#", chunk.joinToString(",") { "?" }), chunk.toTypedArray()).use { c ->
                while (c.moveToNext()) held.getOrPut(c.s(1)) { HashSet() }.add(c.getLong(0))
            }
        }
        val dark = rows.filter { r -> r.url == null || Refile.byAddress(r.url, pls).isEmpty() }
        look("SELECT pl, 'u:'||url FROM vod WHERE url IN (#)", dark.mapNotNull { it.url })
        look("SELECT pl, 's:'||sid||':'||name FROM vod WHERE sid IN (#)", dark.filter { it.url == null }.mapNotNull { it.sid })
        look("SELECT pl, 'c:'||k||':'||name FROM channel WHERE k IN (#)", dark.mapNotNull { it.ch })
        for (x in rows) {
            val found = if (x.url != null) Refile.byAddress(x.url, pls).ifEmpty { held["u:" + x.url].orEmpty() }
                else held[if (x.ch != null) "c:${x.ch}:${x.name}" else "s:${x.sid}:${x.name}"].orEmpty()
            val to = Refile.owner(x.pl, found, pls)
            if (to != x.pl) db.execSQL("UPDATE OR IGNORE ${x.table} SET pl=? WHERE pl=? AND ${if (x.table == "reminder") "id" else "k"}=?", arrayOf<Any>(to, x.pl, x.k))
        }
    }

    private val r get() = readableDatabase
    private val w get() = writableDatabase

    // ---- playlists

    fun playlists(): List<Playlist> = r.rawQuery("SELECT id,name,type,url,user,pass,epg,epg_auto,updated,epg_updated,info,opts FROM playlist ORDER BY id", null).use { c ->
        buildList { while (c.moveToNext()) add(Playlist(c.getLong(0), c.getString(1), c.getInt(2), c.getString(3), c.s(4), c.s(5), c.s(6), c.s(7), c.getLong(8), c.getLong(9), c.s(10), c.getInt(11))) }
    }

    /**
     * A new playlist, under an id never used before (ids are not taken back: an update still running for a deleted
     * playlist, or a setting kept under its id, never lands on a new one).
     */
    @Synchronized
    fun addPlaylist(name: String, type: Int, url: String, user: String, pass: String, epg: String, opts: Int = 3): Long {
        val max = r.rawQuery("SELECT COALESCE(MAX(id),0) FROM playlist", null).use { if (it.moveToFirst()) it.getLong(0) else 0L }
        val id = SyncGuard.nextId(App.prefs.plSeq, max)
        App.prefs.plSeq = id
        return w.insert("playlist", null, ContentValues().apply {
            put("id", id); put("name", name); put("type", type); put("url", url); put("user", user); put("pass", pass); put("epg", epg); put("opts", opts)
        })
    }

    // The settings panels show these counts and are rebuilt on every click, on the UI thread: counting a big
    // playlist or a million programmes each time froze them. Kept until the tables change.
    private val countCache = HashMap<Long, Triple<Int, Int, Int>>()
    private val epgCountCache = HashMap<Long, Int>()
    private var countGen = 0
    private fun countsChanged() { synchronized(countCache) { countGen++; countCache.clear(); epgCountCache.clear(); dataGen++ } }

    /** Goes up whenever channels or programmes change: what was worked out of them (the Sport section) is then stale. */
    @Volatile var dataGen = 0; private set

    /** channels, movies, series of a playlist */
    fun counts(pl: Long): Triple<Int, Int, Int> {
        val gen = synchronized(countCache) { countCache[pl]?.let { return it }; countGen }
        val a = arrayOf(pl.toString())
        fun n(sql: String) = r.rawQuery(sql, a).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        return Triple(n("SELECT COUNT(*) FROM channel WHERE pl=?"), n("SELECT COUNT(*) FROM vod WHERE pl=? AND kind=0"),
            n("SELECT COUNT(*) FROM vod WHERE pl=? AND kind=1") + n("SELECT COUNT(DISTINCT series) FROM vod WHERE pl=? AND kind=2"))
            .also { synchronized(countCache) { if (gen == countGen) countCache[pl] = it } }
    }

    /**
     * The columns of a playlist row by who writes them: the user ([USER_COLUMNS]: its name, its own guide sources),
     * an update of the list ([SYNC_COLUMNS]) and an update of the guide ([GUIDE_COLUMNS]). Each writes its own only:
     * an update that started before a rename never writes the old name back.
     */
    companion object {
        private const val CHANNEL_COLS = "id,num,name,logo,grp,url,epg,cu,cu_days,cu_src,sid,k,ua,tvg_name,also"
        val USER_COLUMNS = setOf("name", "epg")
        val SYNC_COLUMNS = setOf("updated", "info", "epg_auto")
        val GUIDE_COLUMNS = setOf("epg_updated")
    }

    /** What the user changes of a playlist: its name and its own guide sources. */
    fun setPlaylistUser(p: Playlist) {
        w.update("playlist", ContentValues().apply { put("name", p.name); put("epg", p.epg) }, "id=?", arrayOf(p.id.toString()))
    }

    /** The guide address a playlist says of itself (the assistant clears it when the user chose the guide) */
    fun setEpgAuto(id: Long, epgAuto: String) {
        w.update("playlist", ContentValues().apply { put("epg_auto", epgAuto) }, "id=?", arrayOf(id.toString()))
    }

    /**
     * A list update ended: when, the account line, the guide address the list gave; only on the playlist the update
     * started with (same kind, address and login: one deleted or changed meanwhile is left alone).
     */
    fun playlistSynced(p: Playlist): Boolean = w.update("playlist", ContentValues().apply {
        put("updated", p.updated); put("info", p.info); put("epg_auto", p.epgAuto)
    }, "id=? AND type=? AND url=? AND user=?", arrayOf(p.id.toString(), p.type.toString(), p.url, p.user)) > 0

    /** A guide update ended, on the playlist it started with. */
    fun guideSynced(p: Playlist): Boolean = w.update("playlist", ContentValues().apply { put("epg_updated", p.epgUpdated) },
        "id=? AND url=? AND user=?", arrayOf(p.id.toString(), p.url, p.user)) > 0

    /** kind, address and login of playlist [id] now (null: gone) */
    fun playlistIdentity(id: Long): Triple<Int, String, String>? =
        r.rawQuery("SELECT type,url,user FROM playlist WHERE id=?", arrayOf(id.toString())).use { c -> if (c.moveToFirst()) Triple(c.getInt(0), c.s(1), c.s(2)) else null }

    /** M3U address found to be an Xtream Codes account, or back to M3U (see XtreamDetect) */
    fun updatePlaylistType(id: Long, type: Int) {
        w.update("playlist", ContentValues().apply { put("type", type) }, "id=?", arrayOf(id.toString()))
    }

    fun updatePlaylistLogin(id: Long, url: String, user: String, pass: String, opts: Int) {
        val old = playlists().firstOrNull { it.id == id }
        w.update("playlist", ContentValues().apply { put("url", url); put("user", user); put("pass", pass); put("opts", opts) }, "id=?", arrayOf(id.toString()))
        val now = playlists().firstOrNull { it.id == id }
        if (old == null || now == null || now.isJellyfin || Refile.change(old, now) == Refile.Change.NONE) return
        if (Refile.forgets(old, now)) {
            // what the other account or server said (its limit, time zone, formats) says nothing of this one; the account
            // line holds the limit too
            App.prefs.forgetAccount(id, Refile.otherLogin(old, now))
            w.update("playlist", ContentValues().apply { put("info", "") }, "id=?", arrayOf(id.toString()))
        }
        if (Refile.change(old, now) == Refile.Change.SAME) relogin(id) { u -> Refile.relogin(u, old, now) }
    }

    /**
     * The addresses kept for playlist [id] outside its lists (resume points, My list, planned recordings) hold its login:
     * [changed] gives them with the new one, null for those left as they are. The keys made of an address follow it.
     */
    private fun relogin(id: Long, changed: (String) -> String?) {
        fun key(k: String): String? = if (k.startsWith("v:") || k.startsWith("e:")) changed(k.substring(2))?.let { k.substring(0, 2) + it } else null
        val a = arrayOf(id.toString())
        w.beginTransactionNonExclusive()
        try {
            for ((k, url) in r.rawQuery("SELECT k,url FROM progress WHERE pl=?", a).use { c -> buildList { while (c.moveToNext()) add(c.getString(0) to c.s(1)) } }) {
                val u = changed(url); val k2 = key(k)
                if (u != null || k2 != null) w.execSQL("UPDATE OR IGNORE progress SET k=?, url=? WHERE pl=? AND k=?", arrayOf<Any>(k2 ?: k, u ?: url, id, k))
            }
            for (e in myList(id)) {
                val o = try { org.json.JSONObject(e.data ?: continue) } catch (_: Exception) { continue }
                val u = changed(o.optString("url")) ?: continue
                w.execSQL("UPDATE OR IGNORE mylist SET k=?, data=? WHERE pl=? AND k=?", arrayOf<Any>(key(e.k) ?: e.k, o.put("url", u).toString(), id, e.k))
            }
            for (x in recordings()) if (x.pl == id && x.state == Recording.SCHEDULED) changed(x.url)?.let { w.execSQL("UPDATE recording SET url=? WHERE id=?", arrayOf<Any>(it, x.id)) }
            for (d in downloads()) if (d.pl == id) { val u = changed(d.url); val k2 = key(d.k); if (u != null || k2 != null) rekeyDownload(d.id, k2 ?: d.k, u ?: d.url) }
            parkedRows(id) { t, k, o -> when (t) {
                "progress" -> { val u = changed(o.optString("url")); val k2 = key(k); if (u != null) o.put("url", u); if (u == null && k2 == null) null else k2 ?: k }
                "mylist" -> titleOf(o)?.let { d -> changed(d.optString("url"))?.let { u -> o.put("data", d.put("url", u).toString()); key(k) ?: k } }
                else -> null
            } }
            parkedHistory(id, key = ::key)
            w.setTransactionSuccessful()
        } finally { w.endTransaction() }
        App.prefs.rekeyVodHistory(id, key = ::key)
    }

    /**
     * What the profiles not in use keep of playlist [pl] follows a change of keys too: [change] gets the table, the key
     * and the row, which it may alter, and gives the key it has now; null: left as it is.
     */
    private fun parkedRows(pl: Long, change: (tbl: String, k: String, o: org.json.JSONObject) -> String?) {
        class Row(val prof: Int, val tbl: String, val k: String, val row: String)
        val l = r.rawQuery("SELECT prof,tbl,k,row FROM parked WHERE pl=? AND tbl IN ('progress','mylist','fav','recent')", arrayOf(pl.toString())).use { c ->
            buildList { while (c.moveToNext()) add(Row(c.getInt(0), c.s(1), c.s(2), c.s(3))) } }
        for (x in l) {
            val o = try { org.json.JSONObject(x.row) } catch (_: Exception) { continue }
            val k = change(x.tbl, x.k, o) ?: continue
            w.execSQL("UPDATE OR IGNORE parked SET k=?, row=? WHERE prof=? AND tbl=? AND pl=? AND k=?", arrayOf<Any>(k, o.put("k", k).toString(), x.prof, x.tbl, pl, x.k))
        }
    }
    /** the title of My list a parked row holds */
    private fun titleOf(o: org.json.JSONObject): org.json.JSONObject? = try { org.json.JSONObject(o.optString("data")) } catch (_: Exception) { null }
    /** the films and series watched, of the profiles not in use ([com.thoxy.teluma.data.Prefs.rekeyVodHistory]) */
    private fun parkedHistory(pl: Long, lists: List<String> = listOf("vhist0", "vhist1"), key: (String) -> String?) {
        for (name in lists.map { "${it}_$pl" }) for ((prof, v) in r.rawQuery("SELECT prof,row FROM parked WHERE tbl='file:teluma' AND k=?", arrayOf(name)).use { c -> buildList { while (c.moveToNext()) add(c.getInt(0) to c.s(1)) } }) {
            // (its first letter is the type, Profiles.typed)
            if (!v.startsWith("s") || v.length < 2) continue
            val new = "s" + v.substring(1).split('\n').map { key(it) ?: it }.distinct().joinToString("\n")
            if (new != v) w.execSQL("UPDATE parked SET row=? WHERE prof=? AND tbl='file:teluma' AND k=?", arrayOf<Any>(new, prof, name))
        }
    }

    /**
     * A list read as M3U is now read as an Xtream account, or back ([xtream]): the films and episodes of the same address
     * change key (Refile.xtreamKey), and what is kept of them follows.
     */
    private fun rekeyVod(pl: Long, xtream: Boolean) {
        if (!xtream) { rekeyToM3u(pl); return }
        fun key(k: String, url: String): String? = Refile.xtreamKey(url)?.takeIf { it != k && k == "v:$url" }
        for (p in progressOf(listOf(pl))) key(p.key, p.url)?.let { w.execSQL("UPDATE OR IGNORE progress SET k=? WHERE pl=? AND k=?", arrayOf<Any>(it, pl, p.key)) }
        for (d in downloads()) if (d.pl == pl) key(d.k, d.url)?.let { rekeyDownload(d.id, it, d.url) }
        for (e in myList(pl)) if (e.k.startsWith("v:http")) {
            val url = e.k.substring(2)
            val k = key(e.k, url)?.takeIf { it.startsWith("v:") } ?: continue
            val o = try { org.json.JSONObject(e.data ?: continue) } catch (_: Exception) { continue }
            w.execSQL("UPDATE OR IGNORE mylist SET k=?, data=? WHERE pl=? AND k=?", arrayOf<Any>(k, o.put("sid", k.substring(2)).toString(), pl, e.k))
        }
        parkedRows(pl) { t, k, o -> when (t) {
            "progress" -> key(k, o.optString("url"))
            "mylist" -> if (!k.startsWith("v:http")) null else key(k, k.substring(2))?.takeIf { it.startsWith("v:") }?.let { k2 -> titleOf(o)?.let { d -> o.put("data", d.put("sid", k2.substring(2)).toString()); k2 } }
            else -> null
        } }
        parkedHistory(pl) { k -> Refile.xtreamKey(k.removePrefix("v:"))?.takeIf { it.startsWith("v:") && k.startsWith("v:") } }
    }

    /**
     * [rekeyVod] from the numbers of an Xtream account to the addresses of its M3U list, which are read from the new list:
     * they may name another server or container than those kept. (A series of My list has no equivalent: an M3U list
     * holds episodes alone; it waits for the account to come back.)
     */
    private fun rekeyToM3u(pl: Long) {
        val points = progressOf(listOf(pl)).filter { Refile.keyNumber(it.key) != null }
        val mine = myList(pl).filter { it.kind == com.thoxy.teluma.feature.MyList.MOVIE && Refile.keyNumber(it.k) != null }
        val seen = App.prefs.plStr(pl, "vhist0").split('\n').mapNotNull(Refile::keyNumber)
        val wanted = HashSet(seen)
        points.mapNotNullTo(wanted) { Refile.keyNumber(it.key) }; mine.mapNotNullTo(wanted) { Refile.keyNumber(it.k) }
        val saved = downloads().filter { it.pl == pl && Refile.keyNumber(it.k) != null }
        saved.mapNotNullTo(wanted) { Refile.keyNumber(it.k) }
        parkedRows(pl) { t, k, _ -> if (t == "progress" || t == "mylist") Refile.keyNumber(k)?.let { wanted += it }; null }
        parkedHistory(pl, listOf("vhist0")) { k -> Refile.keyNumber(k)?.let { wanted += it }; null }
        // nearly every update ends here: the list was an M3U one before
        if (wanted.isEmpty()) return
        val films = HashMap<String, String>()
        r.rawQuery("SELECT url FROM vod WHERE pl=? AND kind=0 AND url LIKE '%/movie/%'", arrayOf(pl.toString())).use { c ->
            while (c.moveToNext()) { val u = c.getString(0); Refile.filmNumber(u)?.let { if (it in wanted) films.putIfAbsent(it, u) } }
        }
        for (p in points) Refile.m3uAddress(p.key, p.url, films)?.let { w.execSQL("UPDATE OR IGNORE progress SET k=?, url=? WHERE pl=? AND k=?", arrayOf<Any>("v:$it", it, pl, p.key)) }
        for (d in saved) Refile.m3uAddress(d.k, d.url, films)?.let { rekeyDownload(d.id, "v:$it", it) }
        for (e in mine) {
            val o = try { org.json.JSONObject(e.data ?: continue) } catch (_: Exception) { continue }
            val url = Refile.m3uAddress(e.k, if (o.isNull("url")) null else o.optString("url"), films) ?: continue
            o.remove("sid")
            w.execSQL("UPDATE OR IGNORE mylist SET k=?, data=? WHERE pl=? AND k=?", arrayOf<Any>("v:$url", o.put("url", url).toString(), pl, e.k))
        }
        parkedRows(pl) { t, k, o -> when (t) {
            "progress" -> Refile.m3uAddress(k, o.optString("url"), films)?.let { o.put("url", it); "v:$it" }
            "mylist" -> if (o.optInt("kind") != com.thoxy.teluma.feature.MyList.MOVIE || Refile.keyNumber(k) == null) null else titleOf(o)?.let { d ->
                Refile.m3uAddress(k, if (d.isNull("url")) null else d.optString("url"), films)?.let { u -> d.remove("sid"); o.put("data", d.put("url", u).toString()); "v:$u" } }
            else -> null
        } }
        if (films.isNotEmpty()) parkedHistory(pl, listOf("vhist0")) { k -> Refile.m3uAddress(k, null, films)?.let { "v:$it" } }
        if (films.isNotEmpty()) App.prefs.rekeyVodHistory(pl, listOf("vhist0")) { k -> Refile.m3uAddress(k, null, films)?.let { "v:$it" } }
    }

    /** The favourites, flags, reminders... of channels and groups an update renamed, under their new keys ([Refile.Renames]). */
    private fun rekey(pl: Long, n: Refile.Renames) {
        for (t in listOf("fav", "recent", "chepg")) for (k in keys(t, pl)) n.channels[k]?.let { w.execSQL("UPDATE OR IGNORE $t SET k=? WHERE pl=? AND k=?", arrayOf<Any>(it, pl, k)) }
        for (kind in listOf("hide", "lock")) for (k in flags(pl, kind)) n.item(k)?.let { w.execSQL("UPDATE OR IGNORE flag SET k=? WHERE pl=? AND kind=? AND k=?", arrayOf<Any>(it, pl, kind, k)) }
        for (e in myList(pl)) n.programme(e.k)?.let { (k, ch) ->
            val o = try { org.json.JSONObject(e.data ?: "{}") } catch (_: Exception) { return@let }
            w.execSQL("UPDATE OR IGNORE mylist SET k=?, data=? WHERE pl=? AND k=?", arrayOf<Any>(k, o.put("ch", ch).toString(), pl, e.k))
        }
        parkedRows(pl) { t, k, o -> when (t) {
            "fav", "recent" -> n.channels[k]
            "mylist" -> n.programme(k)?.let { (k2, ch) -> titleOf(o)?.let { d -> o.put("data", d.put("ch", ch).toString()); k2 } }
            else -> null
        } }
        // their history of programmes, and the channel they left on (settings kept with the rows, Profiles.typed)
        val zap = "file:" + Prefs.ZAP
        val kept = r.rawQuery("SELECT prof,k,row FROM parked WHERE tbl=?", arrayOf(zap)).use { c -> buildList { while (c.moveToNext()) add(Triple(c.getInt(0), c.s(1), c.s(2))) } }
        for ((prof, k, v) in kept) {
            val new = when {
                k == "history_$pl" && v.startsWith("s") -> "s" + v.substring(1).split('\n').joinToString("\n") { l -> n.channels[l.substringBefore('\u0001')]?.let { it + l.substring(l.indexOf('\u0001').coerceAtLeast(0)) } ?: l }
                k == "last_channel" && (prof to "l$pl") in kept.mapNotNull { if (it.second == "last_channel_pl") it.first to it.third else null } -> n.channels[v.drop(1)]?.let { "s$it" }
                else -> null
            }
            if (new != null && new != v) w.execSQL("UPDATE parked SET row=? WHERE prof=? AND tbl=? AND k=?", arrayOf<Any>(new, prof, zap, k))
        }
        for (x in reminders()) if (x.pl == pl) n.channels[x.ch]?.let { w.execSQL("UPDATE reminder SET ch=? WHERE id=?", arrayOf<Any>(it, x.id)) }
        for (x in recordings()) if (x.pl == pl) n.channels[x.ch]?.let { w.execSQL("UPDATE recording SET ch=? WHERE id=?", arrayOf<Any>(it, x.id)) }
        for (x in recRules()) if (x.pl == pl) n.channels[x.ch]?.let { w.execSQL("UPDATE recrule SET ch=? WHERE id=?", arrayOf<Any>(it, x.id)) }
    }

    fun clearEpg(pl: Long) {
        // both guide slots ([stage]): the current one and what an update left in the other
        val both = arrayOf(pl.toString(), stage(pl).toString())
        w.delete("prog", "pl IN (?,?)", both)
        w.delete("chlogo", "pl IN (?,?)", both)
        // the guide's channels and the matches go too: the next update must download and match again (with them
        // kept, an unchanged file answered "not modified" and the guide stayed empty)
        w.delete("epgch", "pl IN (?,?)", both)
        w.delete("chepg", "pl=?", arrayOf(pl.toString()))
        w.update("playlist", ContentValues().apply { put("epg_updated", 0) }, "id=?", arrayOf(pl.toString()))
        countsChanged()
    }

    // ---- housekeeping (feature/Cache.kt)

    /** about how many bytes the guide takes (programmes and EPG logos: text plus the row overhead) */
    fun epgBytes(): Long =
        (r.rawQuery("SELECT COALESCE(SUM(LENGTH(ch) + LENGTH(title) + COALESCE(LENGTH(descr), 0) + 40), 0) FROM prog", null).use { if (it.moveToFirst()) it.getLong(0) else 0L }) +
            (r.rawQuery("SELECT COALESCE(SUM(LENGTH(ch) + LENGTH(url) + 16), 0) FROM chlogo", null).use { if (it.moveToFirst()) it.getLong(0) else 0L })

    /** Programmes that ended before [before] (older than any replay or past day kept): returns how many went. */
    fun trimEpg(before: Long): Int {
        val n = w.delete("prog", "stop<?", arrayOf(before.toString()))
        if (n > 0) countsChanged()
        return n
    }

    /** The whole guide of every playlist (Settings > About > Cache); the next EPG update fills it again. */
    fun clearAllEpg() {
        w.delete("prog", null, null)
        w.delete("chlogo", null, null)
        w.delete("epgch", null, null)
        w.delete("chepg", null, null)
        w.update("playlist", ContentValues().apply { put("epg_updated", 0) }, null, null)
        countsChanged()
    }

    /**
     * Gives the space of deleted rows back to the system when it is worth it: more than [minBytes] unused, and more than
     * what is used. The guide lives in two slots by turns, so one guide's worth of free pages is there after every update
     * and the next one fills it: compacting for it rewrote the whole database, writes waiting, nearly every day.
     */
    fun vacuumIfWasteful(minBytes: Long = 16L shl 20): Boolean {
        fun n(pragma: String) = w.rawQuery("PRAGMA $pragma", null).use { if (it.moveToFirst()) it.getLong(0) else 0L }
        val free = n("freelist_count")
        if (free * n("page_size") < minBytes || minBytes > 0 && free * 2 < n("page_count")) return false
        w.execSQL("VACUUM")
        return true
    }

    fun deletePlaylist(id: Long) {
        val a = arrayOf(id.toString())
        w.beginTransaction()
        try {
            for (t in listOf("channel", "vod", "vodalso", "prog", "fav", "recent", "progress", "mylist", "reminder", "recrule", "flag", "parked", "chlogo", "epgch", "chepg")) w.delete(t, "pl=?", a)
            // what an update that was cut off left aside
            val st = arrayOf(stage(id).toString())
            for (t in listOf("channel", "vod", "vodalso", "prog", "chlogo", "epgch")) w.delete(t, "pl=?", st)
            // its planned recordings (their alarm finds nothing); those made stay
            w.delete("recording", "pl=? AND state=${Recording.SCHEDULED}", a)
            w.delete("playlist", "id=?", a)
            orphanDownloads(id)
            w.setTransactionSuccessful()
        } finally { w.endTransaction() }
        Custom.deletePlaylist(id)
        // its settings ("<key>_<id>") go with it
        App.prefs.forgetPlaylist(id)
        countsChanged()
    }

    // ---- channels / vod (bulk replace on refresh)

    /**
     * The second id the rows of playlist [pl] may be kept under: a negative playlist id, never a playlist of its own.
     * Channels, films and series: where an update writes until it is complete, which no screen reads; the finished
     * list then takes the place of the old one in one short transaction ([Writer.commit]). The guide (prog, chlogo,
     * epgch): one of two slots, [pl] (slot 0) and this id (slot 1), playlist.epg_slot naming the current one; an
     * update writes the other and [EpgWriter.commit] flips the column. Either way an update that fails or is cut
     * off leaves the old rows as they were.
     */
    fun stage(pl: Long) = -pl - 1

    /**
     * The guide id a playlist's programmes, EPG logos and EPG channels are read under, in place of the "?" of "pl=?"
     * (same argument, the playlist id): its current slot ([stage]), worked out inside the statement, so that a
     * reader sees the guide before or after a flip, never a stale slot. A scalar subquery that does not depend on
     * the row is evaluated once: the indexes on (pl, ...) are still used.
     */
    private val GUIDE_PL = "(SELECT CASE epg_slot WHEN 1 THEN -id-1 ELSE id END FROM playlist WHERE id=?)"

    /**
     * While an update writes: a page cache that holds the indexes it adds to, and a longer log. With SQLite's 2 MB each
     * row of a list of 100,000 films read and wrote back pages of four indexes, over and over: half of the update's time.
     */
    private fun roomy(on: Boolean) {
        try {
            w.beginTransactionNonExclusive()
            // (inside a transaction, so that both go to the connection that writes)
            try {
                w.rawQuery("PRAGMA cache_size=${if (on) -20_000 else -2_000}", null).use { it.moveToFirst() }
                w.setTransactionSuccessful()
            } finally { w.endTransaction() }
            w.beginTransactionNonExclusive()
            try { w.rawQuery("PRAGMA wal_autocheckpoint=${if (on) 4000 else 1000}", null).use { it.moveToFirst() }; w.setTransactionSuccessful() } finally { w.endTransaction() }
        } catch (e: Exception) { android.util.Log.w("Teluma", "cache: $e") }
    }

    /** rows written between two commits of an update: other writes (favourites, recents...) wait one batch at most */
    private val BATCH = 5000
    /** nor kept waiting longer than this while a slow download feeds the rows */
    private val BATCH_NS = 500_000_000L
    /** batches handed to the writing thread and not yet written: the parser waits beyond (bounded memory) */
    private val BATCHES_WAITING = 2

    /**
     * The rows of an update, kept in memory and written [BATCH] at a time in one short transaction: the write lock is
     * only held while rows are written, never while the update waits on the network (a panel's guide asked channel
     * by channel took minutes, and adding a playlist or a Jellyfin server waited on it all along).
     * The batches are written by a thread of their own while the next one is downloaded and parsed (a big guide
     * spent as long writing as reading); it is started when a batch is handed over and ends as soon as none waits.
     */
    private inner class Rows {
        private var rows = ArrayList<Pair<SQLiteStatement, Array<Any?>>>()
        private var since = 0L
        private val lock = java.util.concurrent.locks.ReentrantLock()
        private val changed = lock.newCondition()
        private val waiting = ArrayDeque<ArrayList<Pair<SQLiteStatement, Array<Any?>>>>()
        /** a batch is being written; [thread]: the writing thread, null when none runs */
        private var writing = false
        private var thread: Thread? = null
        /** the first failure of the writing thread: what was handed over after it is not written */
        @Volatile private var failure: Throwable? = null

        fun add(st: SQLiteStatement, vararg v: Any?) {
            failure?.let { throw rethrown(it) }
            if (rows.isEmpty()) since = System.nanoTime()
            rows += st to arrayOf(*v)
            if (rows.size >= BATCH || System.nanoTime() - since >= BATCH_NS) handOver()
        }

        /** The current batch to the writing thread, a new one started at once; waits while [BATCHES_WAITING] wait. */
        private fun handOver() {
            if (rows.isEmpty()) return
            val b = rows
            rows = ArrayList()
            lock.lock()
            try {
                while (waiting.size >= BATCHES_WAITING && failure == null) changed.await()
                failure?.let { throw rethrown(it) }
                waiting.addLast(b)
                if (thread == null) thread = Thread({ drain() }, "teluma-rows").also { it.start() }
            } finally { lock.unlock() }
        }

        private fun drain() {
            while (true) {
                lock.lock()
                val b = try {
                    val x = waiting.removeFirstOrNull()
                    if (x == null) { thread = null; changed.signalAll(); return }
                    writing = true
                    x
                } finally { lock.unlock() }
                var err: Throwable? = null
                try { write(b) } catch (t: Throwable) { err = t }
                lock.lock()
                try {
                    if (err != null) { if (failure == null) failure = err; waiting.clear() }
                    writing = false
                    changed.signalAll()
                } finally { lock.unlock() }
            }
        }

        private fun write(b: List<Pair<SQLiteStatement, Array<Any?>>>) {
            w.beginTransactionNonExclusive()
            try {
                for ((st, v) in b) {
                    st.clearBindings()
                    for ((i, x) in v.withIndex()) when (x) {
                        null -> st.bindNull(i + 1)
                        is Long -> st.bindLong(i + 1, x)
                        is Int -> st.bindLong(i + 1, x.toLong())
                        else -> st.bindString(i + 1, x.toString())
                    }
                    st.executeInsert()
                }
                w.setTransactionSuccessful()
            } finally { w.endTransaction() }
        }

        /** Every row added is written when this returns; a failure of the writing thread is thrown here. */
        fun flush() {
            handOver()
            lock.lock()
            try {
                while ((waiting.isNotEmpty() || writing) && failure == null) changed.await()
                failure?.let { throw rethrown(it) }
            } finally { lock.unlock() }
        }

        /** Drops what is not written yet (the batch being written is waited for) and forgets a failure. */
        fun clear() {
            rows = ArrayList()
            lock.lock()
            try {
                waiting.clear()
                while (writing) changed.await()
                failure = null
            } finally { lock.unlock() }
        }

        /** the writing thread's failure, of its own type when unchecked (SQLiteException...) */
        private fun rethrown(t: Throwable): Throwable = if (t is RuntimeException || t is Error) t else IllegalStateException("rows not written", t)
    }

    /**
     * Writes a new channel / film / series list of a playlist aside ([stage]); [commit] then swaps in the sections
     * that came complete, each on its own: a failed series download keeps the old series and still takes the new
     * channels. Nothing is visible before [commit]; [abort] drops what was written.
     */
    inner class Writer(private val pl: Long,
                       /** kind, address and login of the playlist the update started with: the rows only go to it ([commit]) */
                       private val expect: Triple<Int, String, String>? = null) : M3u.Sink {
        private val db = w
        private val stagePl = stage(pl)
        private val ch: SQLiteStatement = db.compileStatement("INSERT INTO channel(pl,num,name,logo,grp,url,epg,cu,cu_days,cu_src,sid,k,ua,tvg_name,also) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")
        private val vod: SQLiteStatement = db.compileStatement("INSERT INTO vod(pl,kind,name,img,grp,url,sid,ext,rating,year,series,season,episode,also,added,genre,fk,tmdb) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")
        private val vodAlso: SQLiteStatement = db.compileStatement("INSERT OR IGNORE INTO vodalso(pl,kind,grp,sid) VALUES(?,?,?,?)")
        var channels = 0; var vods = 0
        /** rows written of each kind: movies, series (Xtream / Stalker series rows and M3U episodes) */
        var movies = 0; var series = 0
        var skipVod = false; var skipLive = false
        /** M3U lists, as on the reference: episodes are movies; [vodOnly] (a "VOD playlist") makes every entry a movie */
        var episodesAsMovies = false; var vodOnly = false
        private val rows = Rows()

        fun begin() { rows.clear(); roomy(true); dropStage(); channels = 0; vods = 0; movies = 0; series = 0 }

        /**
         * The lists of playlist [from] (a trial of the account this one was given: feature/PhoneSetup) become what this
         * update brings, instead of a second download of them.
         */
        fun take(from: Long) {
            val (c, m, s) = counts(from)
            rows.flush()
            db.beginTransactionNonExclusive()
            try {
                for (t in listOf("channel", "vod", "vodalso")) db.execSQL("UPDATE $t SET pl=? WHERE pl=?", arrayOf<Any>(stagePl, from))
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            channels = c; movies = m; series = s; vods = m + s
        }

        /** The episodes an M3U list had stay in the new one (the panel lists its series without them, see [PanelList]). */
        fun keepEpisodes() {
            rows.flush()
            val cols = "kind,name,img,grp,url,sid,ext,rating,year,series,season,episode,also,added,genre,fk,tmdb"
            val n = db.compileStatement("INSERT INTO vod(pl,$cols) SELECT ?,$cols FROM vod WHERE pl=? AND kind=0 AND url LIKE '%/series/%'").use {
                it.bindLong(1, stagePl); it.bindLong(2, pl); it.executeUpdateDelete()
            }
            vods += n; movies += n
        }

        private fun dropStage() {
            val a = arrayOf(stagePl.toString())
            for (t in listOf("channel", "vod", "vodalso")) db.delete(t, "pl=?", a)
        }

        /** [also]: the other groups the panel lists it in */
        fun channel(num: Int, name: String, logo: String?, grp: String, url: String, epg: String?, cu: String?, cuDays: Int, cuSrc: String?, sid: String?, key: String, ua: String?, tvgName: String? = null, also: List<String> = emptyList()) {
            if (skipLive) return
            rows.add(ch, stagePl, num, name, logo, grp, url, epg?.lowercase()?.trim() ?: "", cu, cuDays, cuSrc, sid, key, ua, tvgName, Also.pack(also))
            channels++
        }

        fun vod(kind: Int, name: String, img: String?, grp: String, url: String?, sid: String?, ext: String?, rating: String?, year: String?, series: String? = null, season: Int = 0, episode: Int = 0, also: List<String> = emptyList(), added: Long = 0, genre: String? = null, tmdb: String? = null) {
            if (skipVod) return
            // the year only the name says is the title's as well: shown, filtered by, and searched for with it
            val year = year?.ifBlank { null } ?: if (kind == Vod.EPISODE) null else VodFilter.yearIn(name).let { if (it > 0) it.toString() else null }
            rows.add(vod, stagePl, kind, name, img, grp, url, sid, ext, rating, year, series, season, episode, Also.pack(also), added, genre?.trim()?.ifEmpty { null },
                if (kind == Vod.EPISODE) null else FilmName.parse(name, year?.trim()?.take(4)?.toIntOrNull() ?: 0).key,
                tmdb?.trim()?.toIntOrNull()?.takeIf { it > 0 } ?: 0)
            if (sid != null) for (g in also) rows.add(vodAlso, stagePl, if (kind == Vod.MOVIE) 0 else 1, g, sid)
            vods++
            if (kind == Vod.MOVIE) movies++ else this.series++
        }

        /** An M3U entry: a channel (its stream options go in the "ua" column), a movie or an episode. */
        override fun add(e: M3u.Entry) {
            if (e.kind == M3u.Entry.LIVE && vodOnly) vod(Vod.MOVIE, e.name, e.logo, e.group, e.url, null, e.ext, null, e.year)
            else if (e.kind == Vod.EPISODE && episodesAsMovies) vod(Vod.MOVIE, e.name, e.logo, e.group, e.url, null, e.ext, null, e.year)
            else if (e.kind == M3u.Entry.LIVE) channel(e.num, e.name, e.logo, e.group, e.url, e.tvgId, e.catchup, e.catchupDays, e.catchupSrc, null, e.key, e.opts?.encode(), e.tvgName)
            else vod(e.kind, e.name, e.logo, e.group, e.url, null, e.ext, null, e.year, e.series, e.season, e.episode)
        }

        /**
         * The new rows take the place of the old ones, for the sections asked: [live] channels, [movies] films,
         * [series] series and episodes. The sections not asked keep their old rows; what was written for them goes.
         * [part] (an update that stopped before the last category): the film and series categories it did not read to
         * their end keep their old rows. null: the update brought them all.
         * What the user keeps of a channel or a film whose key changed follows it, in the same transaction.
         */
        fun commit(live: Boolean, movies: Boolean, series: Boolean, dropLive: Boolean = false, dropVod: Boolean = false, part: PartialVod? = null) {
            rows.flush()
            var renamed: Refile.Renames? = null
            db.beginTransactionNonExclusive()
            try {
                val a = arrayOf(pl.toString()); val st = arrayOf(stagePl.toString())
                // the playlist was deleted (or its address changed, or a backup restored) while this update ran: what
                // was downloaded is for nobody
                if (expect != null && !SyncGuard.sameTarget(expect, playlistIdentity(pl))) {
                    dropStage()
                    db.setTransactionSuccessful()
                    throw SyncGuard.Gone()
                }
                if (live) {
                    renamed = renames()?.also { rekey(pl, it) }
                    db.delete("channel", "pl=?", a); db.execSQL("UPDATE channel SET pl=? WHERE pl=?", arrayOf<Any>(pl, stagePl))
                }
                val sections = listOfNotNull((Vod.MOVIE to "0").takeIf { movies }, (Vod.SERIES to "1,2").takeIf { series })
                val swapped = part == null && sections.isNotEmpty() && swapBig(sections.joinToString(",") { it.second })
                for ((kind, kinds) in sections) {
                    if (swapped) {}
                    else if (part == null) db.delete("vod", "pl=? AND kind IN ($kinds)", a)
                    else {
                        val cats = part.cats[kind]; val read = part.read[kind].orEmpty()
                        for (g in vodGroups(pl, kind).map { it.first }) if (g in read || cats != null && g !in cats) db.delete("vod", "pl=? AND kind IN ($kinds) AND grp=?", arrayOf(pl.toString(), g))
                        // what came again of the category it stopped in is not there twice
                        db.execSQL("DELETE FROM vod WHERE pl=? AND kind IN ($kinds) AND sid IN (SELECT sid FROM vod WHERE pl=? AND kind IN ($kinds))", arrayOf<Any>(pl, stagePl))
                    }
                    if (!swapped) db.execSQL("UPDATE vod SET pl=? WHERE pl=? AND kind IN ($kinds)", arrayOf<Any>(pl, stagePl))
                    if (part == null) db.delete("vodalso", "pl=? AND kind=$kind", a)
                    db.execSQL("INSERT OR IGNORE INTO vodalso(pl,kind,grp,sid) SELECT ?,kind,grp,sid FROM vodalso WHERE pl=? AND kind=$kind", arrayOf<Any>(pl, stagePl))
                    // a title some panels send once for each of its categories is there with its own row already
                    db.execSQL("DELETE FROM vodalso WHERE pl=? AND kind=$kind AND EXISTS(SELECT 1 FROM vod v WHERE v.pl=vodalso.pl AND v.sid=vodalso.sid AND +v.kind=vodalso.kind AND +v.grp=vodalso.grp)", arrayOf<Any>(pl))
                }
                if (movies && expect != null && (expect.first == Playlist.TYPE_XTREAM || expect.first == Playlist.TYPE_M3U)) rekeyVod(pl, expect.first == Playlist.TYPE_XTREAM)
                // a section the user switched off ("Include live", "Include VOD", a VOD list): its old rows go (favourites
                // and flags are kept apart: switched on again, they come back)
                if (dropLive && !live) db.delete("channel", "pl=?", a)
                if (dropVod && !movies && !series) { db.delete("vod", "pl=?", a); db.delete("vodalso", "pl=?", a) }
                dropStage()
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            close()
            renamed?.let { n ->
                android.util.Log.i("Teluma", "playlist $pl: ${n.channels.size} channels and ${n.groups.size} groups renamed")
                Custom.rekey(pl, n)
                App.prefs.rekey(pl, n)
                com.thoxy.teluma.feature.History.rekey(pl, n)
            }
            if (movies && expect?.first == Playlist.TYPE_XTREAM) App.prefs.rekeyVodHistory(pl) { k -> Refile.xtreamKey(k.removePrefix("v:"))?.takeIf { it.startsWith("v:") && k.startsWith("v:") } }
            countsChanged()
        }

        /**
         * The old films and series of [kinds] out, the new ones in, for a big list: the indexes are put away and made
         * again once at the end, instead of being corrected four times for each of 200,000 rows (25 s on a TV box,
         * nothing else written meanwhile). Part of the caller's transaction: readers see the old list with its indexes
         * until its end, and a failure leaves everything as it was. False (nothing done) for a list of a usual size.
         */
        private fun swapBig(kinds: String): Boolean {
            if (vods < 20_000) return false
            val indexes = db.rawQuery("SELECT name,sql FROM sqlite_master WHERE type='index' AND tbl_name='vod' AND sql IS NOT NULL", null).use { c ->
                buildList { while (c.moveToNext()) add(c.getString(0) to c.getString(1)) }
            }
            for ((name, _) in indexes) db.execSQL("DROP INDEX $name")
            db.execSQL("DELETE FROM vod WHERE pl=? AND kind IN ($kinds)", arrayOf<Any>(pl))
            db.execSQL("UPDATE vod SET pl=? WHERE pl=? AND kind IN ($kinds)", arrayOf<Any>(pl, stagePl))
            for ((_, sql) in indexes) db.execSQL(sql)
            return true
        }

        private fun close() { ch.close(); vod.close(); vodAlso.close(); roomy(false) }

        /** The channels and groups of the old list that the new one has under another key; null when there are none. */
        private fun renames(): Refile.Renames? {
            // most updates change no key: the two lists are compared in the database, only what differs is read
            fun only(of: Long, not: Long) = db.rawQuery("SELECT k,name,url,sid FROM channel WHERE pl=? AND k NOT IN (SELECT k FROM channel WHERE pl=?)", arrayOf(of.toString(), not.toString())).use { c ->
                buildList { while (c.moveToNext()) add(Refile.Chan(c.getString(0), c.s(1), c.s(2), c.getString(3))) }
            }
            val gone = only(pl, stagePl)
            val chans = if (gone.isEmpty()) emptyMap() else Refile.renamed(gone, only(stagePl, pl))
            // every category of a channel counts: a panel that names them in another order renames nothing
            val before = channelGroups(pl).toSet(); val after = channelGroups(stagePl).toSet()
            val goneGroups = before - after
            val fresh = if (goneGroups.isEmpty()) emptySet() else after - before
            var renamed = emptyMap<String, String>()
            if (fresh.isNotEmpty()) {
                val was = HashMap<String, List<String>>()
                fun each(of: Long, f: (String, List<String>) -> Unit) = db.rawQuery("SELECT k,grp,also FROM channel WHERE pl=?", arrayOf(of.toString())).use { c ->
                    while (c.moveToNext()) f(c.getString(0), listOf(c.s(1)) + Also.unpack(c.getString(2)))
                }
                each(pl) { k, g -> g.filter { it in goneGroups }.let { if (it.isNotEmpty()) was[chans[k] ?: k] = it } }
                val moved = ArrayList<Pair<String, String?>>()
                each(stagePl) { k, g -> was[k]?.let { moved += Refile.movedGroups(it, g.filter { x -> x in fresh }) } }
                renamed = Refile.renamedGroups(moved)
            }
            return Refile.Renames(chans, renamed).takeUnless { it.isEmpty }
        }

        /**
         * Numbers the channels written so far in the order they came (an M3U list that gives tvg-chno to some of its
         * channels only, [M3u.Result.chnoPartial]): rows get increasing ids as they are written.
         */
        fun fileOrder() {
            rows.flush()
            val ids = db.rawQuery("SELECT id FROM channel WHERE pl=? ORDER BY id", arrayOf(stagePl.toString())).use { c ->
                LongArray(c.count).also { a -> var i = 0; while (c.moveToNext()) a[i++] = c.getLong(0) }
            }
            db.beginTransactionNonExclusive()
            try {
                db.compileStatement("UPDATE channel SET num=? WHERE id=?").use { u ->
                    for ((i, id) in ids.withIndex()) { u.bindLong(1, i + 1L); u.bindLong(2, id); u.executeUpdateDelete() }
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }

        /** Drops what was written: the old list stays. */
        fun abort() {
            rows.clear()
            try { dropStage() } catch (_: Throwable) {}
            close()
        }
    }

    /** The address of one film of an M3U list of an Xtream account, null when it has none. */
    fun filmSample(pl: Long): String? =
        r.rawQuery("SELECT url FROM vod WHERE pl=? AND kind=0 AND url LIKE '%/movie/%' LIMIT 1", arrayOf(pl.toString())).use { if (it.moveToFirst()) it.getString(0) else null }

    /** addresses of channels spread over the whole list [pl] (see [StreamLogin]) */
    fun streamSample(pl: Long): List<String> {
        val a = arrayOf(pl.toString())
        val n = r.rawQuery("SELECT COUNT(*) FROM channel WHERE pl=?", a).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        return r.rawQuery("SELECT url FROM channel WHERE pl=? AND id % ${(n / 200).coerceAtLeast(1)} = 0 LIMIT 300", a).use { c -> ArrayList<String>(c.count).also { l -> while (c.moveToNext()) c.getString(0)?.let { l += it } } }
    }

    /** One channel by its key, without its favourite state nor its guide match (a recording needs its address and options). */
    fun channel(pl: Long, key: String): Channel? =
        r.rawQuery("SELECT $CHANNEL_COLS FROM channel WHERE pl=? AND k=? LIMIT 1", arrayOf(pl.toString(), key)).use { c ->
            if (c.moveToNext()) channelOf(c).also { it.pl = pl } else null
        }

    private fun channelOf(c: Cursor) = Channel(c.getLong(0), c.getInt(1), c.getString(2), c.getString(3), c.getString(4), c.getString(5),
        c.getString(6), c.getString(7), c.getInt(8), c.getString(9), c.getString(10), c.getString(11), c.getString(12), c.getString(13), Also.unpack(c.getString(14)))

    /** The keys of the favourites of a playlist. */
    fun favKeys(pl: Long): Set<String> = keys("fav", pl)

    /** The channels of a playlist with their guide channels, as the last updates left them (what the user did apart: [favKeys], flags). */
    fun channels(pl: Long): List<Channel> {
        val matched = guideMatches(pl)
        return r.rawQuery("SELECT $CHANNEL_COLS FROM channel WHERE pl=? ORDER BY num, id", arrayOf(pl.toString())).use { c ->
            ArrayList<Channel>(c.count).apply {
                while (c.moveToNext()) add(channelOf(c).also {
                    it.pl = pl
                    matched[it.key]?.let { e -> it.epg = e }
                })
            }
        }
    }

    /**
     * What the guide update needs of the channels (id, name, tvg-name, EPG id, key, Stalker id, archive days), without
     * their addresses, logos, groups and options: a second full copy of a big list is not made during an update.
     */
    fun channelsForEpg(pl: Long): List<Channel> =
        r.rawQuery("SELECT id,name,epg,cu_days,sid,k,tvg_name FROM channel WHERE pl=?", arrayOf(pl.toString())).use { c ->
            ArrayList<Channel>(c.count).apply {
                while (c.moveToNext()) add(Channel(c.getLong(0), 0, c.getString(1), null, "", "", c.getString(2), null, c.getInt(3), null,
                    c.getString(4), c.getString(5), null, c.getString(6)).also { it.pl = pl })
            }
        }

    /** The group names of a playlist's channels (Manage groups > show newly added groups). */
    fun channelGroups(pl: Long): List<String> =
        r.rawQuery("SELECT grp, also FROM channel WHERE pl=? GROUP BY grp, also", arrayOf(pl.toString())).use { c ->
            LinkedHashSet<String>().apply { while (c.moveToNext()) { add(c.s(0)); addAll(Also.unpack(c.getString(1))) } }.toList()
        }

    /** channel key -> guide channel, as the last guide update matched them (chepg, see [Schema]) */
    fun guideMatches(pl: Long): Map<String, String> =
        r.rawQuery("SELECT k,epg FROM chepg WHERE pl=?", arrayOf(pl.toString())).use { c -> HashMap<String, String>(c.count).apply { while (c.moveToNext()) put(c.getString(0), c.getString(1)) } }

    /** The categories of the films or series of a playlist and how many titles each has: a title counts in each of its own. */
    fun vodGroups(pl: Long, kind: Int): List<Pair<String, Int>> {
        val k = if (kind == Vod.SERIES) "kind IN (1,2)" else "kind=0"
        val sql = if (kind == Vod.SERIES)
            "SELECT grp, COUNT(DISTINCT CASE WHEN kind=2 THEN series ELSE id END) FROM vod WHERE pl=? AND $k GROUP BY grp ORDER BY MIN(id)"
        else "SELECT grp, COUNT(*) FROM vod WHERE pl=? AND $k GROUP BY grp ORDER BY MIN(id)"
        val out = LinkedHashMap<String, Int>()
        r.rawQuery(sql, arrayOf(pl.toString())).use { c -> while (c.moveToNext()) out[c.s(0)] = c.getInt(1) }
        r.rawQuery("SELECT grp, COUNT(*) FROM vodalso WHERE pl=? AND kind=${if (kind == Vod.SERIES) 1 else 0} GROUP BY grp", arrayOf(pl.toString())).use { c ->
            while (c.moveToNext()) out[c.s(0)] = (out[c.s(0)] ?: 0) + c.getInt(1)
        }
        return out.toList()
    }

    private val vodCols = "id,kind,name,img,grp,url,sid,ext,rating,year,series,season,episode,pl,also,added,genre,fk,tmdb"
    private fun Cursor.vod() = Vod(getLong(0), getInt(1), getString(2), getString(3), getString(4), getString(5), getString(6), getString(7), getString(8), getString(9), getString(10), getInt(11), getInt(12), Also.unpack(getString(14)))
        .also { it.pl = getLong(13); it.added = getLong(15); it.genre = getString(16); it.fk = getString(17); it.tmdb = getInt(18) }

    /** rows read per query of [vods]: well under the 2 MB a cursor window holds */
    private val VOD_PAGE = 1000

    /**
     * Movies, or series (Xtream series rows + one row per M3U series), of a group (null = all), by id.
     * One "ORDER BY id" over a whole kind planned as a sort of every row, and the cursor ran the statement again for
     * each 2 MB window it filled (some sixty sorts for 200,000 films): the rows are read group by group in pages
     * that follow the index (pl, kind, grp) in rowid order, nothing to sort, then put in id order here.
     * A group has the titles filed under it and those it is another category of (vodalso); all of them, each once.
     */
    fun vods(pl: Long, kind: Int, group: String?): List<Vod> {
        val k = if (kind == Vod.SERIES) 1 else 0
        val out = ArrayList<Vod>()
        val groups = if (group != null) listOf(group)
            else r.rawQuery("SELECT DISTINCT grp FROM vod WHERE pl=? AND kind=$k", arrayOf(pl.toString())).use { c -> buildList<String> { while (c.moveToNext()) c.getString(0)?.let { add(it) } } }
        for (g in groups) vodPages(pl, k, g, out)
        val filed = out.size
        if (group != null) {
            val sids = r.rawQuery("SELECT sid FROM vodalso WHERE pl=? AND kind=$k AND grp=?", arrayOf(pl.toString(), group)).use { c -> buildList<String> { while (c.moveToNext()) add(c.getString(0)) } }
            // "+kind": by the title's number (vod_sid), never by a pass over the whole kind (SQLite has no counts to choose by)
            // a title sent several times by the panel comes once
            val seen = HashSet<String>()
            for (chunk in sids.chunked(400)) r.rawQuery("SELECT $vodCols FROM vod WHERE pl=? AND +kind=$k AND sid IN (${chunk.joinToString(",") { "?" }}) ORDER BY +id", arrayOf(pl.toString()) + chunk).use { c ->
                while (c.moveToNext()) c.vod().let { if (seen.add(it.sid ?: "")) out += it }
            }
        }
        // the one row of each M3U series (its first episode), only where the playlist has such episodes
        if (kind == Vod.SERIES && r.rawQuery("SELECT 1 FROM vod WHERE pl=? AND kind=2 LIMIT 1", arrayOf(pl.toString())).use { it.moveToFirst() }) {
            val args = mutableListOf(pl.toString(), pl.toString())
            val g = if (group != null) { args += group; " AND grp=?" } else ""
            r.rawQuery("SELECT $vodCols FROM vod WHERE pl=? AND kind=2 AND id IN (SELECT MIN(id) FROM vod WHERE pl=? AND kind=2 GROUP BY series)$g ORDER BY id",
                args.toTypedArray()).use { c -> while (c.moveToNext()) out += c.vod() }
        }
        if (groups.size > 1 || out.size > filed || kind == Vod.SERIES) out.sortBy { it.id }
        return out
    }

    /**
     * Titles of category [group] filed around number [id], at most [n] on each side ([kind]: M3U series give one row each):
     * what the page of a title picks its similar titles from, without reading a category of tens of thousands.
     */
    fun vodsNear(pl: Long, kind: Int, group: String, id: Long, n: Int): List<Vod> {
        val out = ArrayList<Vod>()
        if (kind == Vod.EPISODE) {
            r.rawQuery("SELECT $vodCols, MIN(id) FROM vod WHERE pl=? AND kind=2 AND grp=? GROUP BY series LIMIT ${2 * n}", arrayOf(pl.toString(), group)).use { c -> while (c.moveToNext()) out += c.vod() }
            return out
        }
        for (side in listOf("id>? ORDER BY id", "id<? ORDER BY id DESC"))
            r.rawQuery("SELECT $vodCols FROM vod WHERE pl=? AND kind=$kind AND grp=? AND $side LIMIT $n", arrayOf(pl.toString(), group, id.toString())).use { c -> while (c.moveToNext()) out += c.vod() }
        return out
    }

    /** The rows of kind [k] in group [g], in id order, [VOD_PAGE] at a time from the last id read. */
    private fun vodPages(pl: Long, k: Int, g: String, out: MutableList<Vod>) {
        var last = Long.MIN_VALUE
        while (true) {
            var n = 0
            r.rawQuery("SELECT $vodCols FROM vod WHERE pl=? AND kind=$k AND grp=? AND id>? ORDER BY id LIMIT $VOD_PAGE", arrayOf(pl.toString(), g, last.toString())).use { c ->
                while (c.moveToNext()) { val v = c.vod(); out += v; last = v.id; n++ }
            }
            if (n < VOD_PAGE) return
        }
    }

    /**
     * The movies ([Vod.MOVIE]) or series ([Vod.SERIES], as [vods] gives them) whose [Vod.key] is one of [keys], by id:
     * a few known titles (History, new episodes) without reading the whole catalogue. The numbers are looked up by their
     * index; only what they do not explain is searched by address or name (M3U lists), row after row.
     */
    fun vodsByKeys(pl: Long, kind: Int, keys: Collection<String>): List<Vod> {
        val want = keys.toHashSet()
        val vals = want.mapNotNull { if (it.startsWith("v:")) it.substring(2) else null }
        if (vals.isEmpty()) return emptyList()
        val k = if (kind == Vod.SERIES) 1 else 0
        val m3u = kind == Vod.SERIES && r.rawQuery("SELECT 1 FROM vod WHERE pl=? AND kind=2 LIMIT 1", arrayOf(pl.toString())).use { it.moveToFirst() }
        val found = HashMap<Long, Vod>()
        fun read(sql: String, args: Array<String>) = r.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) { val v = c.vod(); if (v.key in want) found[v.id] = v }
        }
        // under SQLite's 999 arguments
        for (chunk in vals.chunked(400)) read("SELECT $vodCols FROM vod WHERE pl=? AND +kind=$k AND sid IN (${chunk.joinToString(",") { "?" }})", arrayOf(pl.toString()) + chunk)
        val had = found.values.mapTo(HashSet()) { it.key }
        for (chunk in vals.filter { "v:$it" !in had }.chunked(400)) {
            val q = chunk.joinToString(",") { "?" }
            val match = "sid IS NULL AND (url IN ($q) OR name IN ($q))"
            val v = chunk.toTypedArray()
            read("SELECT $vodCols FROM vod WHERE pl=? AND kind=$k AND $match", arrayOf(pl.toString()) + v + v)
            if (m3u) read("SELECT $vodCols FROM vod WHERE pl=? AND kind=2 AND id IN (SELECT MIN(id) FROM vod WHERE pl=? AND kind=2 GROUP BY series) AND $match",
                arrayOf(pl.toString(), pl.toString()) + v + v)
        }
        return found.values.sortedBy { it.id }
    }

    /** The films ([Vod.MOVIE]) or series (not those of an M3U list) called [keys] ([FilmName]), by the index of the names. */
    fun vodsNamed(pl: Long, kind: Int, keys: Collection<String>): List<Vod> = buildList {
        for (chunk in keys.distinct().chunked(400)) r.rawQuery("SELECT $vodCols FROM vod WHERE pl=? AND +kind=$kind AND fk IN (${chunk.joinToString(",") { "?" }}) ORDER BY +id", arrayOf(pl.toString()) + chunk).use { c ->
            while (c.moveToNext()) add(c.vod())
        }
    }

    /** The films or series the list gives these TMDB numbers, whatever they are called there. */
    fun vodsOfTmdb(pl: Long, kind: Int, ids: Collection<Int>): List<Vod> = buildList {
        for (chunk in ids.distinct().chunked(400)) r.rawQuery("SELECT $vodCols FROM vod WHERE pl=? AND +kind=$kind AND tmdb > 0 AND tmdb IN (${chunk.joinToString(",")}) ORDER BY +id", arrayOf(pl.toString())).use { c ->
            while (c.moveToNext()) add(c.vod())
        }
    }

    /** One row (its first episode) of each series of an M3U list; nothing to read elsewhere. */
    fun m3uSeries(pl: Long): List<Vod> =
        r.rawQuery("SELECT $vodCols FROM vod WHERE pl=? AND kind=2 AND id IN (SELECT MIN(id) FROM vod WHERE pl=? AND kind=2 GROUP BY series)", arrayOf(pl.toString(), pl.toString())).use { c ->
            buildList { while (c.moveToNext()) add(c.vod()) }
        }

    /** Gives the films and series of a list stored before version 13 their vod.fk; nothing to do afterwards. */
    fun nameTitles(pl: Long) {
        val db = w
        // read through first, written after: a cursor over rows that change under it may skip some
        val names = ArrayList<Pair<Long, String>>()
        for (k in 0..1) r.rawQuery("SELECT id,name,year FROM vod WHERE pl=? AND kind=$k AND fk IS NULL", arrayOf(pl.toString())).use { c ->
            while (c.moveToNext()) names += c.getLong(0) to FilmName.parse(c.s(1), c.getString(2)?.trim()?.take(4)?.toIntOrNull() ?: 0).key
        }
        if (names.isEmpty()) return
        db.compileStatement("UPDATE vod SET fk=? WHERE id=? AND fk IS NULL").use { up ->
            for (chunk in names.chunked(2000)) {
                db.beginTransactionNonExclusive()
                try { for ((id, k) in chunk) { up.bindString(1, k); up.bindLong(2, id); up.executeUpdateDelete() }; db.setTransactionSuccessful() } finally { db.endTransaction() }
            }
        }
    }

    fun m3uEpisodes(pl: Long, series: String): List<Vod> =
        r.rawQuery("SELECT $vodCols FROM vod WHERE pl=? AND kind=2 AND series=? ORDER BY season, episode, id", arrayOf(pl.toString(), series)).use { c ->
            buildList { while (c.moveToNext()) add(c.vod()) }
        }

    /** [signal]: cancels the search (OperationCanceledException) when the words typed change; same for the other searches. */
    fun searchVod(pl: Long, q: String, limit: Int = 60, signal: android.os.CancellationSignal? = null): List<Vod> =
        r.rawQuery("SELECT $vodCols FROM vod WHERE pl=? AND kind IN (0,1) AND name LIKE ? ORDER BY kind, name LIMIT $limit", arrayOf(pl.toString(), "%$q%"), signal).use { c ->
            buildList { while (c.moveToNext()) add(c.vod()) }
        } + r.rawQuery("SELECT $vodCols FROM vod WHERE pl=? AND kind=2 AND series LIKE ? GROUP BY series LIMIT 20", arrayOf(pl.toString(), "%$q%"), signal).use { c ->
            buildList { while (c.moveToNext()) add(c.vod()) }
        }

    /** [searchVod] with the reference's word matching ([SearchMatch]): TV layout search. */
    fun searchVodWords(pl: Long, terms: List<String>, limit: Int = 60, signal: android.os.CancellationSignal? = null): List<Vod> {
        val like = SearchMatch.like(terms)
        // movies and series each up to [limit]: many movies found must not leave the series out
        fun kind(k: Int) = r.rawQuery("SELECT $vodCols FROM vod WHERE pl=? AND kind=$k AND name LIKE ? ORDER BY name", arrayOf(pl.toString(), like), signal).use { c ->
            buildList { while (c.moveToNext() && size < limit) c.vod().let { if (SearchMatch.matches(it.name, terms)) add(it) } }
        }
        return kind(0) + kind(1) + r.rawQuery("SELECT $vodCols FROM vod WHERE pl=? AND kind=2 AND series LIKE ? GROUP BY series", arrayOf(pl.toString(), like), signal).use { c ->
            buildList { while (c.moveToNext() && size < 20) c.vod().let { if (SearchMatch.matches(it.series, terms)) add(it) } }
        }
    }

    /** [searchPrograms] with the reference's word matching ([SearchMatch]): TV layout search. */
    fun searchProgramsWords(pl: Long, terms: List<String>, from: Long, now: Long, limit: Int = 60, signal: android.os.CancellationSignal? = null): List<Pair<String, Program>> =
        // the programmes on air and to come first: a word found everywhere must not fill the list with past ones
        r.rawQuery("SELECT ch,start,stop,title FROM prog WHERE pl=$GUIDE_PL AND stop>? AND title LIKE ? ORDER BY stop<=?, start",
            arrayOf(pl.toString(), from.toString(), SearchMatch.like(terms), now.toString()), signal).use { c ->
            buildList { while (c.moveToNext() && size < limit) { val t = c.getString(3); if (SearchMatch.matches(t, terms)) add(c.getString(0) to Program(c.getLong(1), c.getLong(2), t)) } }
        }

    // ---- EPG

    /**
     * Writes a new guide of a playlist in batches into the guide slot it does not read ([stage]); [commit] makes it
     * the current one by flipping playlist.epg_slot, then drops the old one. Readers never see a half guide, the old
     * rows are never moved (rewriting every row and its index entries took the longest part of an update), and an
     * update that fails leaves the old guide as it was.
     */
    inner class EpgWriter(private val pl: Long,
                          /** kind, address and login of the playlist the update started with: the guide only goes to it ([commit]) */
                          private val expect: Triple<Int, String, String>? = null) : Xmltv.Sink {
        private val db = w
        /** the slot read now and the one written, as [begin] finds them (by default: slot 0 read) */
        private var cur = pl
        private var target = stage(pl)
        private val st = db.compileStatement("INSERT INTO prog(pl,ch,start,stop,title,descr,cat,ep,sp) VALUES(?,?,?,?,?,?,?,?,?)")
        var count = 0
        private val logoSt = db.compileStatement("INSERT OR IGNORE INTO chlogo(pl,ch,url) VALUES(?,?,?)")
        private val chSt = db.compileStatement("INSERT OR IGNORE INTO epgch(pl,ch,name,src) VALUES(?,?,?,?)")
        private val rows = Rows()

        /**
         * Finds the current slot and empties the other one: what lies there is what an update that was cut off left
         * (or, from versions before the slots, the aside of an update).
         */
        fun begin() {
            rows.clear()
            roomy(true)
            // the old guide of the update before may still be going ([commit]): it lies where this one writes
            dropping?.let { try { it.join() } catch (_: InterruptedException) {} }
            val slot = db.rawQuery("SELECT epg_slot FROM playlist WHERE id=?", arrayOf(pl.toString())).use { if (it.moveToFirst()) it.getInt(0) else 0 }
            cur = if (slot == 1) stage(pl) else pl
            target = if (slot == 1) pl else stage(pl)
            dropGuide(target)
        }

        /** a channel of source [src] (its first display name); a source listed first keeps it */
        override fun channel(ch: String, name: String, src: String) { rows.add(chSt, target, ch, name, src) }
        /** EPG logo of channel [ch]; the first source giving one keeps it */
        override fun logo(ch: String, url: String) { rows.add(logoSt, target, ch, url) }
        /** [cat]: what SportDetect.storedCategories keeps of the programme's categories */
        override fun add(ch: String, start: Long, stop: Long, title: String, desc: String?, cat: String?, ep: Int) {
            rows.add(st, target, ch, start, stop, title, desc, cat, ep, verdict(title, cat))
            count++
        }

        /**
         * The last programme row written so far. Rows of a later source get higher rowids: prog has no AUTOINCREMENT,
         * so a new row takes the largest rowid + 1, and nothing else deletes or writes programmes meanwhile (updates
         * run one at a time, and [begin] waited for the thread dropping the old guide).
         */
        override fun mark(): Long {
            rows.flush()
            return db.rawQuery("SELECT COALESCE(MAX(rowid),0) FROM prog", null).use { if (it.moveToFirst()) it.getLong(0) else 0L }
        }

        /** Takes back the programmes written after [mark] (a source that failed half-way). */
        override fun rollbackTo(mark: Long) {
            rows.clear()
            db.compileStatement("DELETE FROM prog WHERE pl=? AND rowid>?").use { d -> d.bindLong(1, target); d.bindLong(2, mark); d.executeUpdateDelete() }
        }

        // a guide gives the same titles day after day ("Journal", a series): each is judged once
        private val verdicts = HashMap<String, Int>()
        private fun verdict(title: String, cat: String?): Int {
            if (verdicts.size > 50_000) verdicts.clear()
            return verdicts.getOrPut(if (cat == null) title else title + '\u0000' + cat) { SportDetect.storedVerdict(title, cat) }
        }

        /**
         * The new guide takes the place of the old one. [keepMissing] (a source failed): the channels the new guide
         * has nothing for keep their old programmes, EPG channels and logos, instead of losing them to a hiccup.
         * [matches] (channel key -> guide channel, as this update found them) replace the playlist's ones, or are added
         * to them with [keepMissing] (the channels of the source that failed keep theirs).
         * [keepFrom]: most guides start today or now, while the past days are what Replay plays: what the old guide had
         * of a channel before the first programme of the new one, and that ended after this moment, is kept.
         * The swap is one short transaction (the copies, the matches, the flip); the old slot is emptied after it, in
         * small steps that let favourites and resume points through.
         */
        fun commit(matches: Map<String, String>, keepMissing: Boolean, keepFrom: Long) {
            rows.flush()
            var gone = false
            db.beginTransactionNonExclusive()
            try {
                // the playlist was deleted, or is another one now: this guide is for nobody
                if (expect != null && !SyncGuard.sameTarget(expect, playlistIdentity(pl))) throw SyncGuard.Gone()
                db.execSQL("INSERT INTO prog(pl,ch,start,stop,title,descr,cat,ep,sp) SELECT ?,o.ch,o.start,o.stop,o.title,o.descr,o.cat,o.ep,o.sp " +
                    "FROM (SELECT ch, MIN(start) AS first FROM prog WHERE pl=? GROUP BY ch) n CROSS JOIN prog o " +
                    "WHERE o.pl=? AND o.ch=n.ch AND o.start<n.first AND o.stop<=n.first AND o.stop>?", arrayOf<Any>(target, target, cur, keepFrom))
                if (!keepMissing) db.delete("chepg", "pl=?", arrayOf(pl.toString()))
                db.compileStatement("INSERT OR REPLACE INTO chepg(pl,k,epg) VALUES(?,?,?)").use { m ->
                    for ((k, e) in matches) { m.bindLong(1, pl); m.bindString(2, k); m.bindString(3, e); m.executeInsert() }
                }
                if (keepMissing) {
                    db.execSQL("INSERT INTO prog(pl,ch,start,stop,title,descr,cat,ep,sp) SELECT ?,ch,start,stop,title,descr,cat,ep,sp FROM prog WHERE pl=? " +
                        "AND ch NOT IN (SELECT DISTINCT ch FROM prog WHERE pl=?)", arrayOf<Any>(target, cur, target))
                    db.execSQL("INSERT OR IGNORE INTO chlogo(pl,ch,url) SELECT ?,ch,url FROM chlogo WHERE pl=?", arrayOf<Any>(target, cur))
                    db.execSQL("INSERT OR IGNORE INTO epgch(pl,ch,name,src) SELECT ?,ch,name,src FROM epgch WHERE pl=?", arrayOf<Any>(target, cur))
                }
                val flipped = db.compileStatement("UPDATE playlist SET epg_slot=? WHERE id=?").use { u ->
                    u.bindLong(1, if (target == pl) 0L else 1L); u.bindLong(2, pl); u.executeUpdateDelete()
                }
                // the playlist was deleted meanwhile: nothing reads this guide
                if (flipped == 0) { dropGuide(target); gone = true }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            close()
            if (gone) return
            countsChanged()
            // the old guide goes on a thread of its own: the update is done and shown, it does not wait for the cleaning.
            // The next update's begin() waits for it, and empties the slot itself if this fails or is cut off
            val old = cur
            dropping = Thread({
                try { dropGuide(old) } catch (e: Exception) { android.util.Log.w("Teluma", "EPG: old guide of playlist $pl left for the next update: $e") }
            }, "teluma-epg-drop").also { it.start() }
        }

        fun abort() {
            rows.clear()
            try { dropGuide(target) } catch (_: Throwable) {}
            close()
        }

        private fun close() { st.close(); logoSt.close(); chSt.close(); roomy(false) }

        /**
         * Every guide row under the id [id]: programmes [DROP_STEP] at a time, each step its own short transaction
         * (part of the caller's when there is one), so that other writes never wait for a whole guide to go.
         */
        private fun dropGuide(id: Long) {
            val a = arrayOf(id.toString())
            db.delete("chlogo", "pl=?", a)
            db.delete("epgch", "pl=?", a)
            db.compileStatement("DELETE FROM prog WHERE rowid IN (SELECT rowid FROM prog WHERE pl=? LIMIT $DROP_STEP)").use { d ->
                d.bindLong(1, id)
                while (d.executeUpdateDelete() > 0) {}
            }
        }
    }

    /** the thread emptying the slot of the guide an update just replaced (see [EpgWriter.commit]) */
    @Volatile private var dropping: Thread? = null

    /** programmes deleted per step when a guide slot is emptied */
    private val DROP_STEP = 20_000

    /** the longest a programme is taken to last when a window of the guide is read */
    private val LONGEST_MS = 48 * 3_600_000L

    /** EPG logos of a playlist: XMLTV channel id -> image address */
    fun epgLogos(pl: Long): Map<String, String> = r.rawQuery("SELECT ch,url FROM chlogo WHERE pl=$GUIDE_PL", arrayOf(pl.toString())).use { c ->
        HashMap<String, String>(c.count).apply { while (c.moveToNext()) put(c.getString(0), c.getString(1)) }
    }

    /**
     * The programmes of the given channel keys that overlap [from]..[to] (all of them by default), ordered: key -> list.
     * A window keeps the guide cache small: a day around the moment shown instead of every programme kept.
     */
    fun programs(pl: Long, keys: Collection<String>, from: Long = Long.MIN_VALUE, to: Long = Long.MAX_VALUE): Map<String, List<Program>> {
        val out = HashMap<String, MutableList<Program>>()
        val win = from != Long.MIN_VALUE || to != Long.MAX_VALUE
        for (chunk in keys.chunked(400)) {
            val q = chunk.joinToString(",") { "?" }
            // the start bounded on both sides keeps the index range short (a programme is not taken to last two days)
            val args = arrayOf(pl.toString()) + chunk.toTypedArray() +
                (if (win) arrayOf((if (from == Long.MIN_VALUE) from else from - LONGEST_MS).toString(), to.toString(), from.toString()) else emptyArray())
            r.rawQuery("SELECT ch,start,stop,title FROM prog WHERE pl=$GUIDE_PL AND ch IN ($q)" + (if (win) " AND start>? AND start<? AND stop>?" else "") + " ORDER BY ch,start", args).use { c ->
                while (c.moveToNext()) out.getOrPut(c.getString(0)) { ArrayList() }.add(Program(c.getLong(1), c.getLong(2), c.getString(3)))
            }
        }
        return out
    }

    /** the playlist's current guide holds at least one programme */
    fun hasProgrammes(pl: Long): Boolean =
        r.rawQuery("SELECT EXISTS(SELECT 1 FROM prog WHERE pl=$GUIDE_PL)", arrayOf(pl.toString())).use { it.moveToFirst() && it.getInt(0) == 1 }

    fun epgChannelCount(pl: Long): Int {
        val gen = synchronized(countCache) { epgCountCache[pl]?.let { return it }; countGen }
        // like the reference, every channel the guide sources describe (300 on the test source), with or without programmes
        val a = arrayOf(pl.toString())
        return maxOf(r.rawQuery("SELECT COUNT(*) FROM epgch WHERE pl=$GUIDE_PL", a).use { if (it.moveToFirst()) it.getInt(0) else 0 },
            r.rawQuery("SELECT COUNT(DISTINCT ch) FROM prog WHERE pl=$GUIDE_PL", a).use { if (it.moveToFirst()) it.getInt(0) else 0 })
            .also { synchronized(countCache) { if (gen == countGen) epgCountCache[pl] = it } }
    }

    /** The description of a programme and its season / episode ([Xmltv.packEp], 0 for none). */
    fun description(pl: Long, ch: String, start: Long): Pair<String?, Int> =
        r.rawQuery("SELECT descr, ep FROM prog WHERE pl=$GUIDE_PL AND ch=? AND start=? LIMIT 1", arrayOf(pl.toString(), ch, start.toString())).use { c ->
            if (c.moveToFirst()) c.getString(0) to (if (c.isNull(1)) 0 else c.getInt(1)) else null to 0
        }

    /** The sport a programme surely shows ([SportDetect.sportOf]), null for the others. */
    fun sportShown(pl: Long, ch: String, start: Long, title: String, channelName: String): String? =
        r.rawQuery("SELECT cat FROM prog WHERE pl=$GUIDE_PL AND ch=? AND start=? AND sp=${SportDetect.SP_YES} LIMIT 1", arrayOf(pl.toString(), ch, start.toString())).use { c ->
            if (c.moveToFirst()) SportDetect.sportOf(title, SportDetect.categoriesOf(c.getString(0)), channelName).takeIf { it != SportDetect.OTHER } else null
        }

    fun searchPrograms(pl: Long, q: String, from: Long, limit: Int = 60, signal: android.os.CancellationSignal? = null): List<Pair<String, Program>> =
        r.rawQuery("SELECT ch,start,stop,title FROM prog WHERE pl=$GUIDE_PL AND stop>? AND title LIKE ? ORDER BY start LIMIT $limit", arrayOf(pl.toString(), from.toString(), "%$q%"), signal).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0) to Program(c.getLong(1), c.getLong(2), c.getString(3))) }
        }

    /** A programme as the Sport section reads it: XMLTV channel id, times, title, stored categories and verdict (prog.sp). */
    class SportRow(val ch: String, val start: Long, val stop: Long, val title: String, val cat: String?, val sp: Int = SportDetect.SP_NO)

    /**
     * Makes the guide ready for Sport, once after the upgrade that brought prog.sp: the programmes stored before get
     * their verdict, then the indexes are made. Seconds over a big guide, on the caller's (worker) thread; nothing to do
     * afterwards (a new guide is stored with its verdicts).
     */
    fun prepareSport() {
        if (sportReady) return
        synchronized(this) {
            if (sportReady) return
            val db = w
            fun made(index: String) = db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='index' AND name=?", arrayOf(index)).use { it.moveToFirst() }
            if (!made("prog_sport")) {
                val t0 = System.nanoTime()
                // read through first, written after: a cursor over rows that change under it may skip some
                val marks = ArrayList<LongArray>()
                db.rawQuery("SELECT rowid,title,cat FROM prog WHERE sp IS NULL", null).use { c ->
                    while (c.moveToNext()) {
                        val v = SportDetect.storedVerdict(c.getString(1) ?: "", c.getString(2))
                        if (v != SportDetect.SP_NO) marks += longArrayOf(c.getLong(0), v.toLong())
                    }
                }
                // "sp IS NULL": a row an update stored meanwhile has its own verdict
                val up = db.compileStatement("UPDATE prog SET sp=? WHERE rowid=? AND sp IS NULL")
                for (chunk in marks.chunked(BATCH)) {
                    db.beginTransactionNonExclusive()
                    try { for ((id, v) in chunk) { up.bindLong(1, v); up.bindLong(2, id); up.executeUpdateDelete() }; db.setTransactionSuccessful() }
                    finally { db.endTransaction() }
                }
                up.close()
                val n = marks.size
                db.beginTransactionNonExclusive()
                try {
                    db.execSQL("UPDATE prog SET sp=0 WHERE sp IS NULL")
                    Schema.guideIndexes(db::execSQL)
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
                dataGen++
                android.util.Log.i("Teluma", "Sport: $n sport programmes of the stored guide marked in ${(System.nanoTime() - t0) / 1_000_000} ms")
            } else {
                if (com.thoxy.teluma.App.prefs.i("sport_rules", 1) != SportDetect.RULES) rejudgeSport(db)
                // a guide stored before version 12: the search's index takes the place of the one it had
                if (!made("prog_guide")) {
                    db.beginTransactionNonExclusive()
                    try { Schema.guideIndexes(db::execSQL); db.setTransactionSuccessful() } finally { db.endTransaction() }
                }
            }
            com.thoxy.teluma.App.prefs.setI("sport_rules", SportDetect.RULES)
            sportReady = true
        }
    }
    @Volatile private var sportReady = false

    /** The stored guide judged again by new rules ([SportDetect.RULES]): only the verdicts that change are written. */
    private fun rejudgeSport(db: SQLiteDatabase) {
        val t0 = System.nanoTime()
        val marks = ArrayList<LongArray>()
        val memo = HashMap<String, Int>()
        db.rawQuery("SELECT rowid,title,cat,sp FROM prog", null).use { c ->
            while (c.moveToNext()) {
                val title = c.getString(1) ?: ""
                val cat = c.getString(2)
                if (memo.size > 50_000) memo.clear()
                val v = memo.getOrPut(if (cat == null) title else title + '\u0000' + cat) { SportDetect.storedVerdict(title, cat) }
                if (c.isNull(3) || c.getInt(3) != v) marks += longArrayOf(c.getLong(0), v.toLong())
            }
        }
        val up = db.compileStatement("UPDATE prog SET sp=? WHERE rowid=?")
        for (chunk in marks.chunked(BATCH)) {
            db.beginTransactionNonExclusive()
            try { for ((id, v) in chunk) { up.bindLong(1, v); up.bindLong(2, id); up.executeUpdateDelete() }; db.setTransactionSuccessful() }
            finally { db.endTransaction() }
        }
        up.close()
        dataGen++
        android.util.Log.i("Teluma", "Sport: ${marks.size} verdicts of the stored guide changed by new rules in ${(System.nanoTime() - t0) / 1_000_000} ms")
    }

    /**
     * Programmes of playlist [pl] that start before [to] and end after [from] and may be sport (prog.sp above 0):
     * read from the index of the sport programmes alone.
     */
    fun sportRows(pl: Long, from: Long, to: Long): List<SportRow> {
        val out = ArrayList<SportRow>()
        r.rawQuery("SELECT ch,start,stop,title,cat,sp FROM prog WHERE pl=$GUIDE_PL AND sp>0 AND stop>? AND start<?", arrayOf(pl.toString(), from.toString(), to.toString())).use { c ->
            while (c.moveToNext()) out += SportRow(c.getString(0), c.getLong(1), c.getLong(2), c.getString(3), c.getString(4), c.getInt(5))
        }
        return out
    }

    /** Programmes of playlist [pl] starting in [startFrom, startTo], still on after [stopAfter], with a title LIKE one of [likes]. */
    fun programsLike(pl: Long, startFrom: Long, startTo: Long, stopAfter: Long, likes: List<String>): List<SportRow> {
        if (likes.isEmpty()) return emptyList()
        val out = ArrayList<SportRow>()
        for (chunk in likes.chunked(400)) {
            val args = arrayOf(pl.toString(), startFrom.toString(), startTo.toString(), stopAfter.toString()) + chunk
            r.rawQuery("SELECT ch,start,stop,title,cat FROM prog WHERE pl=$GUIDE_PL AND start>=? AND start<=? AND stop>? AND (" +
                chunk.joinToString(" OR ") { "title LIKE ?" } + ")", args).use { c ->
                while (c.moveToNext()) out += SportRow(c.getString(0), c.getLong(1), c.getLong(2), c.getString(3), c.getString(4))
            }
        }
        return out.distinctBy { it.ch to it.start }
    }

    // ---- favorites / recents / resume points

    private fun keys(table: String, pl: Long): HashSet<String> =
        r.rawQuery("SELECT k FROM $table WHERE pl=?", arrayOf(pl.toString())).use { c -> HashSet<String>().apply { while (c.moveToNext()) add(c.getString(0)) } }

    fun orderedKeys(table: String, pl: Long, limit: Int = 500): List<String> =
        r.rawQuery("SELECT k FROM $table WHERE pl=? ORDER BY at ${if (table == "fav") "ASC" else "DESC"} LIMIT $limit", arrayOf(pl.toString())).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }

    fun setFav(pl: Long, key: String, on: Boolean) {
        if (on) w.insertWithOnConflict("fav", null, ContentValues().apply { put("pl", pl); put("k", key); put("at", System.currentTimeMillis()) }, SQLiteDatabase.CONFLICT_REPLACE)
        else w.delete("fav", "pl=? AND k=?", arrayOf(pl.toString(), key))
    }

    /** [setFav] for each (playlist id, channel key) of [items], in one transaction (the guide's manager modes flip many). */
    fun setFavs(items: List<Pair<Long, String>>, on: Boolean) {
        if (items.isEmpty()) return
        val db = w
        db.beginTransactionNonExclusive()
        try { for ((pl, k) in items) setFav(pl, k, on); db.setTransactionSuccessful() } finally { db.endTransaction() }
    }

    fun touchRecent(pl: Long, key: String) {
        w.insertWithOnConflict("recent", null, ContentValues().apply { put("pl", pl); put("k", key); put("at", System.currentTimeMillis()) }, SQLiteDatabase.CONFLICT_REPLACE)
        w.execSQL("DELETE FROM recent WHERE pl=? AND k NOT IN (SELECT k FROM recent WHERE pl=? ORDER BY at DESC LIMIT 50)", arrayOf<Any>(pl, pl))
    }

    /** when each channel of the playlist's Recent was last watched, by key */
    fun recentTimes(pl: Long): Map<String, Long> =
        r.rawQuery("SELECT k,at FROM recent WHERE pl=?", arrayOf(pl.toString())).use { c -> HashMap<String, Long>().apply { while (c.moveToNext()) put(c.getString(0), c.getLong(1)) } }

    fun clearRecent(pl: Long) { w.delete("recent", "pl=?", arrayOf(pl.toString())) }

    fun saveProgress(pl: Long, p: Progress) {
        // kept whatever the position: the episode cards show it, Progress.resumable says when to offer "Resume"
        if (p.pos <= 0) return
        w.insertWithOnConflict("progress", null, ContentValues().apply {
            put("k", p.key); put("pl", pl); put("pos", p.pos); put("dur", p.dur); put("at", System.currentTimeMillis())
            put("title", p.title); put("img", p.img); put("url", p.url)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun progress(pl: Long, key: String): Progress? = progressAt(pl, key)?.first

    /** The resume points of playlists [pls], the latest first (all of them, or [limit]). */
    private fun progressOf(pls: Collection<Long>, limit: Int = -1): List<Progress> =
        r.rawQuery("SELECT k,pos,dur,title,img,url,pl FROM progress WHERE pl IN (${pls.joinToString(",")}) ORDER BY at DESC LIMIT $limit", null).use { c ->
            buildList { while (c.moveToNext()) add(Progress(c.getString(0), c.getLong(1), c.getLong(2), c.s(3), c.getString(4), c.s(5), c.getLong(6))) }
        }

    fun continueWatching(pl: Long): List<Progress> = progressOf(listOf(pl), 60)
    /** The same over several playlists: the latest of all of them. */
    fun continueWatching(pls: Collection<Long>): List<Progress> = progressOf(pls, 60)

    /** Every resume point of a playlist by key, the latest first (a series left long ago keeps its bars and its Resume). */
    fun progressMap(pl: Long): Map<String, Progress> = progressOf(listOf(pl)).associateBy { it.key }

    /** A resume point and when it was saved (ms), for merging with the one a Jellyfin server keeps. */
    fun progressAt(pl: Long, key: String): Pair<Progress, Long>? = r.rawQuery("SELECT k,pos,dur,title,img,url,at FROM progress WHERE pl=? AND k=?", arrayOf(pl.toString(), key)).use { c ->
        if (c.moveToFirst()) Progress(c.getString(0), c.getLong(1), c.getLong(2), c.s(3), c.getString(4), c.s(5), pl) to c.getLong(6) else null
    }

    /** A resume point taken from a Jellyfin server, dated as the server dates it. */
    fun putProgress(pl: Long, p: Progress, at: Long) {
        w.insertWithOnConflict("progress", null, ContentValues().apply {
            put("k", p.key); put("pl", pl); put("pos", p.pos); put("dur", p.dur); put("at", at)
            put("title", p.title); put("img", p.img); put("url", p.url)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /**
     * A resume point as stored (title, address as written, null included), with its playlist and date. [said]: its Jellyfin
     * server said it seen too, and nothing was written here since (every other write replaces the row, without it).
     */
    class ProgressRow(val pl: Long, val pos: Long, val dur: Long, val at: Long, val title: String?, val img: String?, val url: String?, val said: Boolean = false) {
        val watched get() = Progress("", pos, dur, "", null, "").watched
    }

    /** Every resume point of a playlist (or the one of [key]), by key: a Jellyfin library is merged against them without one query per item. */
    fun progressRows(pl: Long, key: String? = null): HashMap<String, ProgressRow> =
        r.rawQuery("SELECT k,pl,pos,dur,at,title,img,url,said FROM progress WHERE pl=?" + if (key == null) "" else " AND k=?", listOfNotNull(pl.toString(), key).toTypedArray()).use { c ->
            HashMap<String, ProgressRow>(c.count).apply {
                while (c.moveToNext()) put(c.getString(0), ProgressRow(c.getLong(1), c.getLong(2), c.getLong(3), c.getLong(4), c.getString(5), c.getString(6), c.getString(7), c.getInt(8) == 1))
            }
        }

    /**
     * A change worked out from [progressRows]: [p] written at [at] (null: the point deleted), if the row is still dated
     * [was] (null: absent). [said]: see [ProgressRow]; with [mark], the point stays as it is and only that is noted.
     */
    class ProgressChange(val pl: Long, val key: String, val p: Progress?, val at: Long, val was: Long?, val said: Boolean = false, val mark: Boolean = false)

    /**
     * [changes] in one transaction, in order. A row saved since it was read (a film played meanwhile) is newer than
     * what was decided from it: that change is left out.
     */
    fun applyProgress(changes: List<ProgressChange>) {
        if (changes.isEmpty()) return
        val db = w
        db.beginTransactionNonExclusive()
        try {
            for (ch in changes) {
                val now = db.rawQuery("SELECT at FROM progress WHERE pl=? AND k=?", arrayOf(ch.pl.toString(), ch.key)).use { if (it.moveToFirst()) it.getLong(0) else null }
                if (now != ch.was) continue
                val p = ch.p
                if (!ch.mark) { if (p == null) deleteProgress(ch.pl, ch.key) else putProgress(ch.pl, p, ch.at) }
                if (ch.said && (ch.mark || p != null)) db.execSQL("UPDATE progress SET said=1 WHERE pl=? AND k=?", arrayOf<Any>(ch.pl, ch.key))
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    /** Another user of the Jellyfin server signed in on [pl]: what the one before had seen says nothing of this one. */
    fun forgetSaid(pl: Long) { w.execSQL("UPDATE progress SET said=0 WHERE pl=?", arrayOf<Any>(pl)) }

    fun deleteProgress(pl: Long, key: String) { w.delete("progress", "pl=? AND k=?", arrayOf(pl.toString(), key)) }

    // ---- flags (hidden / locked)

    fun flags(pl: Long, kind: String): HashSet<String> =
        r.rawQuery("SELECT k FROM flag WHERE pl=? AND kind=?", arrayOf(pl.toString(), kind)).use { c -> HashSet<String>().apply { while (c.moveToNext()) add(c.getString(0)) } }

    /** XMLTV channel ids that have programmes (for "Assign EPG"). */
    class EpgChannel(val id: String, val name: String, val src: String)

    /** Every channel of the playlist's EPG sources, by name (channels known only by their programmes come last, by id). */
    fun epgChannelList(pl: Long): List<EpgChannel> {
        val out = r.rawQuery("SELECT ch,name,src FROM epgch WHERE pl=$GUIDE_PL ORDER BY name COLLATE NOCASE, ch", arrayOf(pl.toString())).use { c ->
            ArrayList<EpgChannel>().apply { while (c.moveToNext()) add(EpgChannel(c.getString(0), c.s(1), c.s(2))) }
        }
        val known = out.mapTo(HashSet()) { it.id }
        for (id in epgChannels(pl)) if (id !in known) out += EpgChannel(id, id, "")
        return out
    }

    fun epgChannels(pl: Long): List<String> =
        r.rawQuery("SELECT DISTINCT ch FROM prog WHERE pl=$GUIDE_PL ORDER BY ch", arrayOf(pl.toString())).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }

    fun setFlag(pl: Long, kind: String, k: String, on: Boolean) {
        if (on) w.insertWithOnConflict("flag", null, ContentValues().apply { put("pl", pl); put("kind", kind); put("k", k) }, SQLiteDatabase.CONFLICT_IGNORE)
        else w.delete("flag", "pl=? AND kind=? AND k=?", arrayOf(pl.toString(), kind, k))
    }

    /** [setFlag] for each (playlist id, flag key) of [items], in one transaction. */
    fun setFlags(items: List<Pair<Long, String>>, kind: String, on: Boolean) {
        if (items.isEmpty()) return
        val db = w
        db.beginTransactionNonExclusive()
        try { for ((pl, k) in items) setFlag(pl, kind, k, on); db.setTransactionSuccessful() } finally { db.endTransaction() }
    }

    // ---- my list

    class ListEntry(val k: String, val kind: Int, val title: String, val img: String?, val sub: String?, val data: String?,
                    /** the playlist it is kept under (0: not read from the database) */
                    val pl: Long = 0)

    fun myList(pl: Long): List<ListEntry> = myList(listOf(pl))
    /** The entries of several playlists together, the last added first. */
    fun myList(pls: Collection<Long>): List<ListEntry> = r.rawQuery("SELECT k,kind,title,img,sub,data,pl FROM mylist WHERE pl IN (${pls.joinToString(",")}) ORDER BY at DESC", null).use { c ->
        buildList { while (c.moveToNext()) add(ListEntry(c.getString(0), c.getInt(1), c.s(2), c.getString(3), c.getString(4), c.getString(5), c.getLong(6))) }
    }

    fun inMyList(pl: Long, k: String) = r.rawQuery("SELECT 1 FROM mylist WHERE pl=? AND k=?", arrayOf(pl.toString(), k)).use { it.moveToFirst() }

    fun setMyList(pl: Long, e: ListEntry, on: Boolean) {
        if (on) w.insertWithOnConflict("mylist", null, ContentValues().apply {
            put("pl", pl); put("k", e.k); put("kind", e.kind); put("title", e.title); put("img", e.img); put("sub", e.sub); put("data", e.data); put("at", System.currentTimeMillis())
        }, SQLiteDatabase.CONFLICT_REPLACE)
        else w.delete("mylist", "pl=? AND k=?", arrayOf(pl.toString(), e.k))
    }

    // ---- reminders

    class Reminder(val id: Long, val pl: Long, val ch: String, val chName: String, val title: String, val start: Long, val stop: Long)

    fun reminders(): List<Reminder> = r.rawQuery("SELECT id,pl,ch,chname,title,start,stop FROM reminder ORDER BY start", null).use { c ->
        buildList { while (c.moveToNext()) add(Reminder(c.getLong(0), c.getLong(1), c.s(2), c.s(3), c.s(4), c.getLong(5), c.getLong(6))) }
    }

    fun addReminder(pl: Long, ch: String, chName: String, title: String, start: Long, stop: Long): Long =
        w.insert("reminder", null, ContentValues().apply { put("pl", pl); put("ch", ch); put("chname", chName); put("title", title); put("start", start); put("stop", stop) })

    fun deleteReminder(id: Long) { w.delete("reminder", "id=?", arrayOf(id.toString())) }

    // ---- recordings

    class Recording(val id: Long, val pl: Long, val ch: String, val chName: String, val title: String, val start: Long, val stop: Long,
                    val url: String, val file: String?, val state: Int, val size: Long,
                    /** the rule that planned it ([RecRule]; 0: the user did), and its episode as the guide gave it (Xmltv.packEp) */
                    val rule: Long = 0, val ep: Int = 0,
                    /** what went wrong, for a failed or an incomplete one */
                    val why: String? = null,
                    /** taken from the channel's archive, after it was broadcast */
                    val archive: Boolean = false,
                    /** when it was asked for, 0: not known */
                    val made: Long = 0) {
        /** the files that make it, in the order they play (a stick that holds no more than 4 GB a file, a network storage that went away) */
        val files: List<String> get() = file?.split('\n')?.filter { it.isNotEmpty() }.orEmpty()
        /** there is something to watch: the whole of it, or what could be recorded */
        val playable get() = state == DONE || state == PARTIAL
        companion object { const val SCHEDULED = 0; const val RUNNING = 1; const val DONE = 2; const val FAILED = 3; const val PARTIAL = 4 }
    }

    fun recordings(): List<Recording> = r.rawQuery("SELECT id,pl,ch,chname,title,start,stop,url,file,state,size,rule,ep,why,arch,made FROM recording ORDER BY start DESC", null).use { c ->
        buildList { while (c.moveToNext()) add(Recording(c.getLong(0), c.getLong(1), c.s(2), c.s(3), c.s(4), c.getLong(5), c.getLong(6), c.s(7), c.getString(8), c.getInt(9), c.getLong(10), c.getLong(11), c.getInt(12), c.getString(13), c.getInt(14) == 1, c.getLong(15))) }
    }

    fun addRecording(pl: Long, ch: String, chName: String, title: String, start: Long, stop: Long, url: String, rule: Long = 0, ep: Int = 0, archive: Boolean = false): Long =
        w.insert("recording", null, ContentValues().apply {
            put("pl", pl); put("ch", ch); put("chname", chName); put("title", title); put("start", start); put("stop", stop); put("url", url); put("state", Recording.SCHEDULED)
            put("rule", rule); put("ep", ep); put("arch", if (archive) 1 else 0); put("made", System.currentTimeMillis())
        })

    /** [why]: what went wrong; forgotten when it runs or is whole */
    fun updateRecording(id: Long, state: Int, file: String? = null, size: Long = -1, stop: Long = -1, why: String? = null) {
        w.update("recording", ContentValues().apply {
            if (why != null) put("why", why) else if (state == Recording.RUNNING || state == Recording.DONE) putNull("why")
            put("state", state); if (file != null) put("file", file); if (size >= 0) put("size", size); if (stop > 0) put("stop", stop)
        }, "id=?", arrayOf(id.toString()))
    }

    fun moveRecording(id: Long, start: Long, stop: Long) {
        w.update("recording", ContentValues().apply { put("start", start); put("stop", stop) }, "id=?", arrayOf(id.toString()))
    }

    // ---- downloads (feature/Downloads)

    class Download(val id: Long, val pl: Long, /** the key of its resume point ([Vod.key], [Episode.key]) */ val k: String, /** [Vod.MOVIE] or [Vod.EPISODE] */ val kind: Int,
                   val title: String, /** the name and the key ([Vod.key]) of an episode's series */ val series: String?, val skey: String?, val season: Int, val episode: Int,
                   val img: String?, val year: String?, val durationSec: Int, val url: String, val file: String?, val state: Int, val got: Long,
                   /** bytes of the whole file, 0 while not known */ val total: Long, /** the file's version as its server names it */ val tag: String?, val why: String?, val at: Long) {
        val files: List<String> get() = file?.split('\n')?.filter { it.isNotEmpty() }.orEmpty()
        companion object { const val WAITING = 0; const val RUNNING = 1; const val DONE = 2; const val FAILED = 3; const val PAUSED = 4 }
    }

    /** in the order they were asked for */
    fun downloads(): List<Download> = r.rawQuery("SELECT id,pl,k,kind,title,series,skey,season,episode,img,year,dur,url,file,state,got,total,tag,why,at FROM download ORDER BY at, id", null).use { c ->
        buildList { while (c.moveToNext()) add(Download(c.getLong(0), c.getLong(1), c.s(2), c.getInt(3), c.s(4), c.getString(5), c.getString(6), c.getInt(7), c.getInt(8), c.getString(9), c.getString(10),
            c.getInt(11), c.s(12), c.getString(13), c.getInt(14), c.getLong(15), c.getLong(16), c.getString(17), c.getString(18), c.getLong(19))) }
    }

    /** its number and its state are given here */
    fun addDownload(d: Download): Long = w.insert("download", null, ContentValues().apply {
        put("pl", d.pl); put("k", d.k); put("kind", d.kind); put("title", d.title); put("series", d.series); put("skey", d.skey); put("season", d.season); put("episode", d.episode)
        put("img", d.img); put("year", d.year); put("dur", d.durationSec); put("url", d.url); put("state", Download.WAITING); put("at", d.at)
    })

    /** [why]: what went wrong, forgotten in any other state */
    fun updateDownload(id: Long, state: Int, got: Long = -1, why: String? = null) {
        w.update("download", ContentValues().apply { put("state", state); put("why", why); if (got >= 0) put("got", got) }, "id=?", arrayOf(id.toString()))
    }

    /** the files being written, the size of the whole and its version, as the server just said them */
    fun setDownloadFile(id: Long, files: List<String>) { w.update("download", ContentValues().apply { put("file", files.joinToString("\n")) }, "id=?", arrayOf(id.toString())) }
    fun setDownloadSource(id: Long, total: Long, tag: String?) { w.update("download", ContentValues().apply { put("total", total); put("tag", tag) }, "id=?", arrayOf(id.toString())) }

    private fun rekeyDownload(id: Long, k: String, url: String) { w.update("download", ContentValues().apply { put("k", k); put("url", url) }, "id=?", arrayOf(id.toString())) }

    /** Playlist [pl] is gone, or another account now has its number: the files stay, and belong to no title of a list any more. */
    fun orphanDownloads(pl: Long) { w.update("download", ContentValues().apply { put("pl", -1L) }, "pl=?", arrayOf(pl.toString())) }

    fun deleteDownload(id: Long) { w.delete("download", "id=?", arrayOf(id.toString())) }

    // ---- series to record (feature/SeriesRules)

    /** [skip]: moments of airings the user cancelled */
    class RecRule(val id: Long, val pl: Long, val ch: String, val chName: String, val title: String, val skip: List<Long> = emptyList())
    /** a programme of the guide with its episode (Xmltv.packEp) */
    class Airing(val start: Long, val stop: Long, val title: String, val ep: Int = 0)

    fun recRules(): List<RecRule> = r.rawQuery("SELECT id,pl,ch,chname,title,skip FROM recrule ORDER BY title,id", null).use { c ->
        buildList { while (c.moveToNext()) add(RecRule(c.getLong(0), c.getLong(1), c.s(2), c.s(3), c.s(4), c.s(5).split(' ').mapNotNull { it.toLongOrNull() })) }
    }

    fun addRecRule(pl: Long, ch: String, chName: String, title: String): Long =
        w.insert("recrule", null, ContentValues().apply { put("pl", pl); put("ch", ch); put("chname", chName); put("title", title); put("skip", "") })

    fun setRecRuleSkip(id: Long, skip: List<Long>) { w.update("recrule", ContentValues().apply { put("skip", skip.joinToString(" ")) }, "id=?", arrayOf(id.toString())) }

    fun deleteRecRule(id: Long) { w.delete("recrule", "id=?", arrayOf(id.toString())) }

    /** The programmes of guide channel [ch] that start after [from], in order. */
    fun airings(pl: Long, ch: String, from: Long): List<Airing> =
        r.rawQuery("SELECT start,stop,title,ep FROM prog WHERE pl=$GUIDE_PL AND ch=? AND start>? ORDER BY start", arrayOf(pl.toString(), ch, from.toString())).use { c ->
            buildList { while (c.moveToNext()) add(Airing(c.getLong(0), c.getLong(1), c.s(2), c.getInt(3))) }
        }

    // ---- backups (Settings > General)

    /** Every row of [table] as column -> value (Long, Double, String, ByteArray or null). */
    fun rows(table: String): List<Map<String, Any?>> = r.rawQuery("SELECT * FROM $table", null).use { c ->
        val out = ArrayList<Map<String, Any?>>()
        while (c.moveToNext()) out += (0 until c.columnCount).associate { i ->
            c.getColumnName(i) to when (c.getType(i)) {
                Cursor.FIELD_TYPE_INTEGER -> c.getLong(i); Cursor.FIELD_TYPE_FLOAT -> c.getDouble(i)
                Cursor.FIELD_TYPE_STRING -> c.getString(i); Cursor.FIELD_TYPE_BLOB -> c.getBlob(i); else -> null
            }
        }
        out
    }

    /**
     * A restored backup: each table of [tables] emptied and filled with its rows, and what is downloaded again from the
     * playlists and guides (channels, films and series, programmes, EPG channels and logos) dropped, in one transaction.
     * Columns this version does not know are left out.
     */
    fun lockInAll() = w.execSQL(Schema.LOCKS_IN_ALL)

    fun replaceAll(tables: Map<String, List<Map<String, Any?>>>) {
        w.beginTransaction()
        try {
            for (t in listOf("channel", "vod", "vodalso", "prog", "epgch", "chlogo", "chepg")) w.delete(t, null, null)
            for ((t, list) in tables) {
                val cols = w.rawQuery("SELECT * FROM $t LIMIT 0", null).use { it.columnNames.toSet() }
                w.delete(t, null, null)
                for (row in list) {
                    val cv = ContentValues()
                    for ((k, v) in row) if (k in cols) when (v) {
                        null -> cv.putNull(k); is Long -> cv.put(k, v); is Int -> cv.put(k, v); is Double -> cv.put(k, v)
                        is ByteArray -> cv.put(k, v); else -> cv.put(k, v.toString())
                    }
                    w.insert(t, null, cv)
                }
            }
            // nothing is downloaded yet: every playlist and guide is due
            w.execSQL("UPDATE playlist SET updated=0, epg_updated=0")
            // a backup made before each playlist kept its own rows
            try { refile(w) } catch (e: Exception) { android.util.Log.w("Teluma", "rows left under their playlist: $e") }
            w.setTransactionSuccessful()
        } finally { w.endTransaction() }
        countsChanged()
    }

    // ---- profiles (feature/Profiles)

    /**
     * What profile [from] has in its tables, and its settings [prefs] (file, key, value), is put aside; what [to] left
     * takes its place, all at once. The settings of [to] wait in the table until they are written ([profileWaiting]).
     */
    fun swapProfile(from: Int, to: Int, prefs: List<Triple<String, String, String>>) {
        w.beginTransaction()
        try {
            w.delete("parked", "prof=?", arrayOf(from.toString()))
            fun park(tbl: String, pl: Long, k: String, row: String) = w.insertWithOnConflict("parked", null, ContentValues().apply {
                put("prof", from); put("tbl", tbl); put("pl", pl); put("k", k); put("row", row) }, SQLiteDatabase.CONFLICT_REPLACE)
            for (t in com.thoxy.teluma.feature.Profiles.TABLES) {
                w.rawQuery("SELECT * FROM $t", null).use { c ->
                    val pl = c.getColumnIndexOrThrow("pl"); val k = c.getColumnIndexOrThrow("k")
                    while (c.moveToNext()) park(t, c.getLong(pl), c.s(k), org.json.JSONObject().apply {
                        for (i in 0 until c.columnCount) when (c.getType(i)) { Cursor.FIELD_TYPE_INTEGER -> put(c.getColumnName(i), c.getLong(i)); Cursor.FIELD_TYPE_STRING -> put(c.getColumnName(i), c.getString(i)) }
                    }.toString())
                }
                w.delete(t, null, null)
                val cols = w.rawQuery("SELECT * FROM $t LIMIT 0", null).use { it.columnNames.toSet() }
                w.rawQuery("SELECT row FROM parked WHERE prof=? AND tbl=?", arrayOf(to.toString(), t)).use { c ->
                    while (c.moveToNext()) { val o = org.json.JSONObject(c.s(0)); w.insertWithOnConflict(t, null, ContentValues().apply { for (n in o.keys()) if (n in cols) when (val v = o.get(n)) { is Number -> put(n, v.toLong()); else -> put(n, v.toString()) } }, SQLiteDatabase.CONFLICT_REPLACE) }
                }
                w.delete("parked", "prof=? AND tbl=?", arrayOf(to.toString(), t))
            }
            for ((f, k, v) in prefs) park("file:$f", com.thoxy.teluma.feature.Profiles.playlistOf(k), k, v)
            w.execSQL("DELETE FROM parked WHERE tbl='now'")
            w.execSQL("INSERT INTO parked(prof,tbl,pl,k,row) VALUES(?,'now',0,'',NULL)", arrayOf<Any>(to))
            w.setTransactionSuccessful()
        } finally { w.endTransaction() }
        countsChanged()
    }

    /** the profile whose settings still have to be written after [swapProfile], with them (file, key, value); null: none */
    fun profileWaiting(): Pair<Int, List<Triple<String, String, String>>>? {
        val id = r.rawQuery("SELECT prof FROM parked WHERE tbl='now'", null).use { if (it.moveToFirst()) it.getInt(0) else return null }
        return id to r.rawQuery("SELECT tbl,k,row FROM parked WHERE prof=? AND tbl LIKE 'file:%'", arrayOf(id.toString())).use { c ->
            buildList { while (c.moveToNext()) add(Triple(c.s(0).removePrefix("file:"), c.s(1), c.s(2))) } }
    }

    fun profileDone(id: Int) { w.execSQL("DELETE FROM parked WHERE prof=?", arrayOf<Any>(id)) }
    fun forgetProfile(id: Int) = profileDone(id)
    /** a backup without profiles was restored */
    fun forgetProfiles() { w.delete("parked", null, null) }

    fun deleteRecording(id: Long) { w.delete("recording", "id=?", arrayOf(id.toString())) }

    private fun Cursor.s(i: Int): String = getString(i) ?: ""
}
