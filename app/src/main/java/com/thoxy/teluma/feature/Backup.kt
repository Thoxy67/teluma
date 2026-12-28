package com.thoxy.teluma.feature

import android.content.Context
import android.content.SharedPreferences
import com.thoxy.teluma.App
import com.thoxy.teluma.data.Db
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.feature.link.Link
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Settings > General > Backup / Restore, like the reference: the backup holds the app's data and settings (playlists,
 * favourites, history, watching progress, My list, reminders, hidden and locked items, what was changed on channels and
 * groups, every setting); restoring replaces all of it, then the playlists and guides are downloaded again.
 * Not kept: what is downloaded again anyway (channels, films, programmes), recordings (files of this device) and the
 * self-updater's state. The file is JSON, named like the reference's (app name, date and time, version code).
 */
object Backup {
    /** extension of the backup files: the restore picker lists only these */
    const val EXT = ".json"
    private const val FORMAT = 1
    private val TABLES = listOf("playlist", "fav", "recent", "progress", "mylist", "reminder", "recrule", "flag", "parked")
    private val PREFS = listOf("teluma", "teluma_custom", com.thoxy.teluma.data.Prefs.ZAP)

    /** settings of the link that are the user's, not the device's */
    private val LINK_SETTINGS = setOf("link_nostr", "link_iroh_way", "link_relays", "link_allow_zap")

    /**
     * What belongs to this device and never travels in a backup: who it is in its group (its id, its keys, the group's
     * code, the rights it gave) and the key the TV's debugging trusts. Two devices restored with one id would each
     * take the other's streams for its own, and the account's limit would not hold between them.
     */
    fun deviceBound(key: String): Boolean {
        // Prefs.sv and the like store under "ap_<name>"
        val k = key.removePrefix("ap_")
        return k.startsWith("adb_") || k in DEVICE || k.startsWith("link_") && k !in LINK_SETTINGS
    }

    /** the phone's chosen TV, the day of the last cleaning, the count of wrong PINs */
    private val DEVICE = setOf("remote_target", "cache_hk_day", "pin_fails", "pin_block", "tshift_dir", "bk_dir", "bk_last", "bk_err", "incognito")

    /** e.g. Teluma_backup_20261202_204224_v12.json */
    fun fileName(ctx: Context): String {
        val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        val code = com.thoxy.teluma.util.Compat.versionCode(info)
        return "Teluma_backup_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date()) + "_v" + code + EXT
    }

    /** The backup as JSON text. Reads the database: not for the UI thread. */
    fun write(ctx: Context): String {
        val o = JSONObject().put("app", ctx.packageName).put("format", FORMAT)
        val prefs = JSONObject()
        for (name in PREFS) prefs.put(name, prefsJson(ctx.getSharedPreferences(name, Context.MODE_PRIVATE)))
        o.put("prefs", prefs)
        val tables = JSONObject()
        for (t in TABLES) tables.put(t, JSONArray().apply {
            for (row in App.db.rows(t)) put(JSONObject().apply { for ((k, v) in row) if (v !is ByteArray) put(k, v ?: JSONObject.NULL) })
        })
        o.put("tables", tables)
        o.put("db", com.thoxy.teluma.data.Schema.VERSION)
        return o.toString()
    }

    /** Replaces the data and settings with the backup's. Throws on a file that is not a backup of this app. */
    // commit: the settings are on disk before the app restarts with them
    @android.annotation.SuppressLint("ApplySharedPref")
    fun read(ctx: Context, json: String) {
        val o = JSONObject(json)
        require(o.optString("app") == ctx.packageName && o.has("tables"))
        val tables = o.getJSONObject("tables")
        val rows = TABLES.filter { tables.has(it) }.associateWith { t ->
            val a = tables.getJSONArray(t)
            (0 until a.length()).map { i -> a.getJSONObject(i).let { r -> r.keys().asSequence().associateWith { k -> r.get(k).takeIf { it != JSONObject.NULL } } } }
        }
        // the alarms of what is replaced go with it; a planned recording stays only while its playlist is the same account
        val before = App.db.playlists().associateBy { it.id }
        val reminded = App.db.reminders()
        if ("parked" !in rows) App.db.forgetProfiles()
        App.db.replaceAll(rows)
        // made before a lock belonged to its playlist: nothing it locked opens
        if (o.optInt("db") < 12) App.db.lockInAll()
        reminded.forEach { AlarmReceiver.cancel(ctx, AlarmReceiver.ACTION_REMIND, it.id) }
        val after = App.db.playlists().associateBy { it.id }
        for (r in App.db.recordings()) if (r.state == Db.Recording.SCHEDULED) {
            val a = before[r.pl]; val b = after[r.pl]
            // (what a series rule had planned is planned again by the restored rules, with the new guide)
            if (r.rule == 0L && a != null && b != null && a.type == b.type && a.url == b.url && a.user == b.user) continue
            AlarmReceiver.cancel(ctx, AlarmReceiver.ACTION_RECORD, r.id)
            App.db.deleteRecording(r.id)
        }
        // a download stays, and is no title's any more when its playlist's number is another account's now
        for (id in before.keys) { val a = before[id]; val b = after[id]; if (a == null || b == null || a.type != b.type || a.url != b.url || a.user != b.user) App.db.orphanDownloads(id) }
        Downloads.load()
        // a backup from before the rules leaves those there were: only for the playlists that are still there
        for (rule in App.db.recRules()) if (rule.pl !in after) App.db.deleteRecRule(rule.id)
        SeriesRules.load()
        val prefs = o.optJSONObject("prefs") ?: JSONObject()
        for (name in PREFS) {
            val p = ctx.getSharedPreferences(name, Context.MODE_PRIVATE)
            val ed = p.edit()
            // this device stays who it is; what an older backup says of another one is left out
            for (k in p.all.keys) if (!deviceBound(k)) ed.remove(k)
            prefs.optJSONArray(name)?.let { a -> for (i in 0 until a.length()) a.getJSONArray(i).let { e -> if (!deviceBound(e.getString(0))) put(ed, e) } }
            ed.commit()
        }
        // an older backup has the last channel and the history among the settings
        App.prefs.takeZap()
        // the terms were accepted on this device
        App.prefs.termsAccepted = true
        // the app goes on without starting again: what it holds in memory follows the restored settings
        val app = ctx.applicationContext
        Reminders.scheduleAll(app)
        App.main.post {
            Repo.unlocked = false; Repo.unlockedSwitch = false
            if (Link.enabled) Link.setWays(Link.nostrOn, Link.irohOn)
        }
    }

    /** [key, type, value] for each setting (b boolean, i int, l long, f float, s string, set string set) */
    private fun prefsJson(p: SharedPreferences) = JSONArray().apply {
        for ((k, v) in p.all) if (!deviceBound(k)) when (v) {
            is Boolean -> put(JSONArray().put(k).put("b").put(v))
            is Int -> put(JSONArray().put(k).put("i").put(v))
            is Long -> put(JSONArray().put(k).put("l").put(v))
            is Float -> put(JSONArray().put(k).put("f").put(v.toDouble()))
            is String -> put(JSONArray().put(k).put("s").put(v))
            is Set<*> -> put(JSONArray().put(k).put("set").put(JSONArray(v.map { it.toString() })))
        }
    }

    private fun put(ed: SharedPreferences.Editor, e: JSONArray) {
        val k = e.getString(0)
        when (e.getString(1)) {
            "b" -> ed.putBoolean(k, e.getBoolean(2))
            "i" -> ed.putInt(k, e.getInt(2))
            "l" -> ed.putLong(k, e.getLong(2))
            "f" -> ed.putFloat(k, e.getDouble(2).toFloat())
            // an older backup has the PIN in clear
            "s" -> ed.putString(k, e.getString(2).let { if (k == "pin") com.thoxy.teluma.data.Pin.stored(it) else it })
            "set" -> e.getJSONArray(2).let { a -> ed.putStringSet(k, (0 until a.length()).map { a.getString(it) }.toSet()) }
        }
    }
}
