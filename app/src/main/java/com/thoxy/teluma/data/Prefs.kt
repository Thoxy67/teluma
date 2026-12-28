package com.thoxy.teluma.data

import android.content.Context

class Prefs(ctx: Context) {
    private val p = ctx.settings("teluma")
    /**
     * What changes at every zap (the last channel and group, the programmes watched), in a file of its own: Android writes
     * a whole file again for each change of it, and the settings of many playlists are a big one.
     */
    private val zap = ctx.settings(ZAP)
    private fun int(k: String, d: Int) = p.getInt(k, d)
    private fun put(k: String, v: Int) = p.edit().putInt(k, v).apply()
    private fun bool(k: String, d: Boolean) = p.getBoolean(k, d)
    private fun put(k: String, v: Boolean) = p.edit().putBoolean(k, v).apply()

    init {
        migrateLimits(p)
        takeZap()
        // the PIN was kept in clear before: hashed once
        p.getString("pin", null)?.let { old -> val v = Pin.stored(old); if (v != old) p.edit().putString("pin", v).apply() }
    }

    /** What [zap] holds, out of the settings where it was before (an update of the app, or an older backup restored). */
    fun takeZap() = moveZap(p, zap)

    companion object {
        const val ZAP = "teluma_zap"
        private val ZAP_KEYS = setOf("last_channel", "last_channel_pl", "last_group", "last_group_pl")
        private const val OLD_HISTORY = "ap_history_"

        /** The keys of [ZAP] still in [from] go to [to]: written there before they are removed here; what [to] has stays. */
        @android.annotation.SuppressLint("ApplySharedPref")
        internal fun moveZap(from: android.content.SharedPreferences, to: android.content.SharedPreferences) {
            val old = from.all.filterKeys { it in ZAP_KEYS || it.startsWith(OLD_HISTORY) }
            if (old.isEmpty()) return
            val e = to.edit()
            for ((k, v) in old) {
                val n = k.removePrefix("ap_")
                if (!to.contains(n)) when (v) { is Long -> e.putLong(n, v); is String -> e.putString(n, v) }
            }
            if (!e.commit()) return
            from.edit().apply { for (k in old.keys) remove(k) }.apply()
        }

        /**
         * 1.3: a connection limit set by hand was `max_conn_user` with 0 for "none set"; it is `conn_user` now, where 0
         * is "no limit" (chosen by the user) and none set is -1 / absent. What a provider said (`max_conn`) was 0 when it
         * said nothing: removed, it is "not known" now. Done once.
         */
        /**
         * [key] is a setting of playlist [id]: "<key>_<id>" (the exact id after the last "_": "ua_12" is not playlist 2's)
         * or "fmt_<id>_<channel>" (written "ap_fmt_..." by [setSv]), or its history. The guide validators
         * ("cg_<hash>_<length>") end with a length, not an id: never.
         */
        fun belongsTo(key: String, id: Long): Boolean {
            if (key.startsWith("ap_fmt_${id}_") || key == "ap_history_$id") return true
            if (key.startsWith("cg_") || key.startsWith("ap_") || key.startsWith("src_")) return false
            if (key.startsWith("fmt_${id}_")) return true
            if (key.startsWith("fmt_")) return false
            val i = key.lastIndexOf('_')
            return i > 0 && key.substring(i + 1) == id.toString()
        }

        internal fun migrateLimits(p: android.content.SharedPreferences) {
            if (p.getBoolean("conn_v2", false)) return
            val e = p.edit()
            for ((k, v) in p.all) {
                if (k.startsWith("max_conn_user_")) {
                    val n = (v as? Int) ?: 0
                    if (n > 0) e.putInt("conn_user_" + k.removePrefix("max_conn_user_"), n)
                    e.remove(k)
                } else if (k.startsWith("max_conn_") && ((v as? Int) ?: 0) <= 0) e.remove(k)
            }
            e.putBoolean("conn_v2", true).apply()
        }
    }

    var playlistId: Long
        get() = p.getLong("playlist", -1)
        set(v) = p.edit().putLong("playlist", v).apply()
    /** playlists switched on together, besides [playlistId] (ids, comma separated) */
    var enabledPlaylists: Set<Long>
        get() = (p.getString("pl_enabled", "") ?: "").split(',').mapNotNull { it.toLongOrNull() }.toSet()
        set(v) = p.edit().putString("pl_enabled", v.joinToString(",")).apply()
    /** Settings > Playlists > sorting: 0 by name, 1 by hand ([playlistOrder]) */
    var playlistSort get() = int("pl_sort", 0); set(v) = put("pl_sort", v)
    var playlistOrder: List<Long>
        get() = (p.getString("pl_order", "") ?: "").split(',').mapNotNull { it.toLongOrNull() }
        set(v) = p.edit().putString("pl_order", v.joinToString(",")).apply()
    /** sections of the lists of groups folded by the user (playlist ids) */
    var foldedPlaylists: Set<Long>
        get() = (p.getString("pl_folded", "") ?: "").split(',').mapNotNull { it.toLongOrNull() }.toSet()
        set(v) = p.edit().putString("pl_folded", v.joinToString(",")).apply()
    var lastChannel: String
        get() = zap.getString("last_channel", "") ?: ""
        set(v) = zap.edit().putString("last_channel", v).apply()
    /** playlist of [lastChannel] (two playlists can have a channel of that key); 0 = not known */
    var lastChannelPl: Long
        get() = zap.getLong("last_channel_pl", 0L)
        set(v) = zap.edit().putLong("last_channel_pl", v).apply()
    var lastGroup: String
        get() = zap.getString("last_group", "") ?: ""
        set(v) = zap.edit().putString("last_group", v).apply()
    /** playlist of [lastGroup] (several playlists can have a group of that name); 0 = not known */
    var lastGroupPl: Long
        get() = zap.getLong("last_group_pl", 0L)
        set(v) = zap.edit().putLong("last_group_pl", v).apply()
    /** the programmes watched of playlist [id], as feature/History writes them (null: none) */
    fun history(id: Long): String? = zap.getString("history_$id", null)
    fun setHistory(id: Long, v: String?) = zap.edit().apply { if (v == null) remove("history_$id") else putString("history_$id", v) }.apply()
    var userAgent: String
        get() = p.getString("ua", "") ?: ""
        set(v) = p.edit().putString("ua", v).apply()
    var xtreamFormat: String
        get() = p.getString("xt_format", "ts") ?: "ts"
        set(v) = p.edit().putString("xt_format", v).apply()
    /** ETag and Last-Modified of the last complete download of [key] (a playlist or guide address and its settings) */
    fun validators(key: String): Pair<String?, String?> {
        val v = p.getString("cg_" + key.hashCode().toString(16) + "_" + key.length, null) ?: return null to null
        return v.substringBefore('\n').ifEmpty { null } to v.substringAfter('\n', "").ifEmpty { null }
    }
    fun setValidators(key: String, etag: String?, lastModified: String?) {
        val k = "cg_" + key.hashCode().toString(16) + "_" + key.length
        p.edit().apply { if (etag == null && lastModified == null) remove(k) else putString(k, (etag ?: "") + "\n" + (lastModified ?: "")) }.apply()
    }

    /** Xtream live format of one playlist ("ts" / "m3u8"); [xtreamFormat] for playlists added before it was kept per playlist */
    fun xtFormat(id: Long): String = plStr(id, "xt_format").ifBlank { xtreamFormat }
    fun setXtFormat(id: Long, f: String) = plPut(id, "xt_format", f)
    /** stream formats the Xtream account allows (user_info.allowed_output_formats), empty = not said */
    fun xtAllowed(id: Long): List<String> = plStr(id, "xt_allowed").split(',').map { it.trim() }.filter { it.isNotEmpty() }
    /** time zone of the Xtream panel (server_info), the device's when it is not known */
    fun xtZone(id: Long): java.util.TimeZone = plStr(id, "xt_tz").ifBlank { null }?.let { java.util.TimeZone.getTimeZone(it) } ?: java.util.TimeZone.getDefault()

    /** the terms of use of the first start were accepted */
    /** Version of the terms of use shown at first launch: bump it when terms_text changes in a meaningful way,
     *  and the terms are shown again to be accepted. */
    val TERMS_VERSION = 3
    var termsAccepted get() = int("terms_v", 0) >= TERMS_VERSION; set(v) = put("terms_v", if (v) TERMS_VERSION else 0)

    /** 0 = ExoPlayer, 1 = mpv */
    var engine get() = int("engine", 0); set(v) = put("engine", v)
    var mpvHw get() = bool("mpv_hw", true); set(v) = put("mpv_hw", v)
    var exoFallback get() = bool("exo_fallback", true); set(v) = put("exo_fallback", v)
    /** 0 fit, 1 fill (crop), 2 stretch, 3 16:9, 4 4:3 */
    var aspect get() = int("aspect", 0); set(v) = put("aspect", v)
    /** seconds of buffer ahead */
    var buffer get() = int("buffer", 30); set(v) = put("buffer", v)
    /** media buffered before playback starts */
    var prebufferMs get() = int("prebuffer", 1500); set(v) = put("prebuffer", v)
    /**
     * media buffered again before resuming after a stall: 3 s, as the reference. Measured (screenrecord) on the mock's
     * stream that stops 6 s every 10 s: the picture comes back 3.0-3.3 s after the data does in the reference,
     * 3.1-3.3 s here with ExoPlayer at 3 s (1.0-1.3 s at 1 s, which only makes the next stall come sooner)
     */
    var rebufferMs get() = int("rebuffer", 3000); set(v) = put("rebuffer", v)
    var showNumbers get() = bool("numbers", true); set(v) = put("numbers", v)
    var autoplay get() = bool("autoplay", true); set(v) = put("autoplay", v)
    var epgDays get() = int("epg_days", 7); set(v) = put("epg_days", v)
    var epgOffsetMin get() = int("epg_offset", 0); set(v) = put("epg_offset", v)
    var playlistHours get() = int("pl_hours", 24); set(v) = put("pl_hours", v)
    var epgHours get() = int("epg_hours", 24); set(v) = put("epg_hours", v)
    /** parental control PIN ("" = off), as [Pin] keeps it: given in digits, never read back in digits ([pinIs]) */
    var pin: String
        get() = p.getString("pin", "") ?: ""
        set(v) = p.edit().putString("pin", Pin.stored(v)).apply()
    /** Whether [typed] is the parental PIN: the one place that compares it. */
    fun pinIs(typed: String) = Pin.matches(pin, typed)
    /** switch the display refresh rate to the video frame rate */
    var afr get() = bool("afr", false); set(v) = put("afr", v)
    /** reminder: minutes before the programme */
    var remindBefore get() = int("remind_before", 0); set(v) = put("remind_before", v)
    /** recordings: extra minutes after the programme end */
    var recordAfter get() = int("record_after", 0); set(v) = put("record_after", v)
    /** recordings: minutes before the programme start */
    var recordBefore get() = int("record_before", 0); set(v) = put("record_before", v)
    private fun str(k: String, d: String = "") = p.getString(k, d) ?: d
    private fun put(k: String, v: String) = p.edit().putString(k, v).apply()
    /** a stored text of a feature of its own (linked devices), by its full key */
    fun text(k: String): String = str(k)
    fun setText(k: String, v: String) = put(k, v)

    // ---- General
    var bootStart get() = bool("boot_start", false); set(v) = put("boot_start", v)
    var wakeStart get() = bool("wake_start", false); set(v) = put("wake_start", v)
    /** TV layout: Home while a video plays full screen shrinks it to picture-in-picture */
    var pipHome get() = bool("pip_home", false); set(v) = put("pip_home", v)
    var exitConfirm get() = bool("exit_confirm", false); set(v) = put("exit_confirm", v)
    var udpProxy get() = str("udp_proxy"); set(v) = put("udp_proxy", v)
    // ---- Playlists / EPG
    var updateOnStart get() = bool("pl_on_start", false); set(v) = put("pl_on_start", v)
    /** update interval (hours) and update-at-start of one playlist; the former global values are the defaults */
    fun plHours(id: Long) = plInt(id, "hours", playlistHours)
    fun plOnStart(id: Long) = plBool(id, "on_start", updateOnStart)
    var epgOnStart get() = bool("epg_on_start", false); set(v) = put("epg_on_start", v)
    var epgOnPlaylist get() = bool("epg_on_playlist", false); set(v) = put("epg_on_playlist", v)
    var epgPastDays get() = int("epg_past", 7); set(v) = put("epg_past", v)
    var epgDescriptions get() = bool("epg_desc", true); set(v) = put("epg_desc", v)
    // ---- Appearance
    /** "" = system, else a language tag of util.Lang.ALL (util.Lang reads and writes it) */
    var language get() = str("lang"); set(v) = put("lang", v)
    /** 0 small, 1 medium, 2 large */
    var textSize get() = int("text_size", 1); set(v) = put("text_size", v)
    /** Appearance > Theme colours: indices of the reference colour list (util.T), defaults Dark and Blue */
    var accent get() = int("hl_color", com.thoxy.teluma.util.T.HL_DEFAULT); set(v) = put("hl_color", v)
    /**
     * Phones and tablets, Appearance > Colours: 0 Material You, 1 the theme colours. Not chosen yet: Material You, unless
     * theme colours were picked before the choice existed (they keep their look).
     */
    var touchColors get() = int("touch_colors", if (bgColor != com.thoxy.teluma.util.T.BG_DEFAULT || accent != com.thoxy.teluma.util.T.HL_DEFAULT || i("sel_color", 0) != 0) 1 else 0); set(v) = put("touch_colors", v)
    var bgColor get() = int("bg_theme", com.thoxy.teluma.util.T.BG_DEFAULT); set(v) = put("bg_theme", v)
    /** Appearance > Screen margins, % of each side left empty, for a TV that cuts the edges off */
    var uiMargin get() = int("ui_margin", 0).coerceIn(0, 10); set(v) = put("ui_margin", v)
    var uiAlpha get() = int("ui_alpha", 50); set(v) = put("ui_alpha", v)
    var showLogos get() = bool("show_logos", true); set(v) = put("show_logos", v)
    var groupCounts get() = bool("group_counts", true); set(v) = put("group_counts", v)
    var infoBarSec get() = i("panel_sec", 5); set(v) = setI("panel_sec", v)
    // ---- Playback
    /** 0 small, 1 medium, 2 large, 3 very large (preset for the three buffer values) */
    var bufferPreset get() = int("buffer_preset", 1); set(v) = put("buffer_preset", v)
    var swVideo get() = bool("sw_video", false); set(v) = put("sw_video", v)
    var swAudio get() = bool("sw_audio", false); set(v) = put("sw_audio", v)
    var surround get() = bool("surround", false); set(v) = put("surround", v)
    var passthrough get() = bool("passthrough", false); set(v) = put("passthrough", v)
    var tunneling get() = bool("tunneling", false); set(v) = put("tunneling", v)
    var externalPlayer get() = bool("external", false); set(v) = put("external", v)
    var seekBackSec get() = int("seek_back", 60); set(v) = put("seek_back", v)
    var seekFwdSec get() = int("seek_fwd", 60); set(v) = put("seek_fwd", v)
    // ---- Remote control (catch-up moves; defaults keep live rewind on, as asked)
    var rwFfCatchup get() = bool("rc_rwff", true); set(v) = put("rc_rwff", v)
    var rwLive get() = bool("rc_rw_live", false); set(v) = put("rc_rw_live", v)
    var leftRightCatchup get() = bool("rc_lr", false); set(v) = put("rc_lr", v)
    var leftLive get() = bool("rc_left_live", false); set(v) = put("rc_left_live", v)
    var upDownCatchup get() = bool("rc_ud", false); set(v) = put("rc_ud", v)
    var downLive get() = bool("rc_down_live", false); set(v) = put("rc_down_live", v)
    // ---- Parental controls
    var parental get() = bool("parental", false); set(v) = put("parental", v)
    /** PIN not asked again after unlocking: 0 always ask, 1 until a channel that is not locked is selected, 2 until the app starts again */
    var pinKeep get() = int("pin_keep2", 0); set(v) = put("pin_keep2", v)
    /** 0 picker (four wheels), 1 keyboard */
    var pinMethod get() = int("pin_method", 0); set(v) = put("pin_method", v)
    var pinOnlyChannels get() = bool("pin_only_ch", false); set(v) = put("pin_only_ch", v)
    var pinSettings get() = bool("pin_settings", false); set(v) = put("pin_settings", v)
    var pinPlaylists get() = bool("pin_playlists", false); set(v) = put("pin_playlists", v)
    var pinEpg get() = bool("pin_epg", false); set(v) = put("pin_epg", v)
    var pinChannelOpts get() = bool("pin_ch_opts", false); set(v) = put("pin_ch_opts", v)
    var pinGroupOpts get() = bool("pin_grp_opts", false); set(v) = put("pin_grp_opts", v)
    // ---- Other (advanced settings)
    var searchFavFirst get() = bool("search_fav", true); set(v) = put("search_fav", v)
    var searchHistory get() = bool("search_hist", true); set(v) = put("search_hist", v)
    var searchPastNoCatchup get() = bool("search_past", false); set(v) = put("search_past", v)
    var searchVoice get() = bool("search_voice", true); set(v) = put("search_voice", v)
    var searchStay get() = bool("search_stay", false); set(v) = put("search_stay", v)
    /** past searches, the latest first */
    var searchPast: List<String>
        get() = str("search_list").split('\n').filter { it.isNotBlank() }
        set(v) = put("search_list", v.take(20).joinToString("\n"))
    /** what the reminder popup does when its time is up: 0 watch, 1 watch later, 2 dismiss */
    var reminderAction get() = int("rem_action2", 0); set(v) = put("rem_action2", v)
    /** seconds, 0 = the popup stays */
    var reminderTimeout get() = int("rem_timeout2", 10); set(v) = put("rem_timeout2", v)
    var reminderWake get() = bool("rem_wake", false); set(v) = put("rem_wake", v)
    /** recordings folder chosen in the settings ("" = the folder of the app) */
    var recDir get() = str("rec_dir"); set(v) = put("rec_dir", v)
    var vodResume get() = bool("vod_resume", true); set(v) = put("vod_resume", v)
    var vodNextEpisode get() = bool("vod_next", true); set(v) = put("vod_next", v)

    // ---- generic flags / numbers for the many appearance options ("ap_<key>")
    fun b(k: String, d: Boolean) = p.getBoolean("ap_$k", d)
    fun setB(k: String, v: Boolean) = p.edit().putBoolean("ap_$k", v).apply()
    fun i(k: String, d: Int) = p.getInt("ap_$k", d)
    fun setI(k: String, v: Int) = p.edit().putInt("ap_$k", v).apply()
    fun sv(k: String): String? = p.getString("ap_$k", null)
    /** null removes the value (back to the default) */
    fun setSv(k: String, v: String?) = p.edit().apply { if (v == null) remove("ap_$k") else putString("ap_$k", v) }.apply()

    // ---- per EPG source values (keyed by the URL)
    private fun srcKey(url: String) = Integer.toHexString(url.hashCode())
    fun srcOffset(url: String) = p.getInt("src_off_" + srcKey(url), 0)
    fun setSrcOffset(url: String, v: Int) = p.edit().putInt("src_off_" + srcKey(url), v).apply()
    fun srcName(url: String) = p.getString("src_name_" + srcKey(url), "") ?: ""
    fun setSrcName(url: String, v: String) = p.edit().putString("src_name_" + srcKey(url), v).apply()
    fun srcDefault(url: String, d: Boolean) = p.getBoolean("src_def_" + srcKey(url), d)
    /** [share] false for the source a provider gives with its playlist: it holds that account, other playlists never get it */
    fun setSrcDefault(url: String, v: Boolean, share: Boolean = true) {
        p.edit().putBoolean("src_def_" + srcKey(url), v).apply()
        if (share) defaultSources = if (v) (defaultSources + url).distinct() else defaultSources - url
    }
    /** every EPG source added by hand, assigned to a playlist or not (Settings > EPG > EPG sources lists them all) */
    var epgPool: List<String>
        get() = str("epg_pool").split('\n').filter { it.isNotBlank() }
        set(v) = put("epg_pool", v.distinct().joinToString("\n"))
    /** EPG sources marked "default source" (the M3U assistant's "Use default source") */
    var defaultSources: List<String>
        get() = str("def_sources").split('\n').filter { it.isNotBlank() }
        set(v) = put("def_sources", v.joinToString("\n"))

    /** the last playlist id given ([Db.addPlaylist]): ids are never given twice */
    var plSeq: Long
        get() = p.getLong("pl_seq", 0L)
        set(v) = p.edit().putLong("pl_seq", v).apply()

    /** playlists the assistant downloaded and the user has not accepted yet: removed at the next start ([Repo.load]) */
    val unfinishedPlaylists: Set<Long> get() = str("pl_unfinished").split(',').mapNotNull { it.toLongOrNull() }.toSet()
    @Synchronized fun markUnfinished(id: Long, on: Boolean) =
        put("pl_unfinished", (if (on) unfinishedPlaylists + id else unfinishedPlaylists - id).joinToString(","))

    /** Every setting of a deleted playlist ("<key>_<id>", "fmt_<id>_<channel>"), and its place in the lists of playlists. */
    fun forgetPlaylist(id: Long) {
        val e = p.edit()
        for (k in p.all.keys) if (belongsTo(k, id)) e.remove(k)
        setHistory(id, null)
        e.putString("pl_order", playlistOrder.filter { it != id }.joinToString(","))
        e.putString("pl_folded", foldedPlaylists.filter { it != id }.joinToString(","))
        e.putString("pl_enabled", enabledPlaylists.filter { it != id }.joinToString(","))
        e.apply()
    }

    /**
     * Playlist [id] now names another account or server: what the one before told of itself goes (its connection limit
     * above all: the new account may allow less). [otherLogin]: the limit set by hand was for the other login, it goes
     * too; one stream is assumed until the new account says its own.
     */
    fun forgetAccount(id: Long, otherLogin: Boolean) {
        val e = p.edit()
        for (k in listOf("max_conn", "mc_at", "xt_tz", "xt_allowed", "acct_h", "srv_st", "srv_at")) e.remove("${k}_$id")
        if (otherLogin) e.remove("conn_user_$id")
        for (k in p.all.keys) if (k.startsWith("ap_fmt_${id}_")) e.remove(k)
        e.apply()
    }

    /** What the download of playlist [from] learnt of its account, for playlist [to] that takes its lists ([Repo.sync]). */
    fun takeLearnt(from: Long, to: Long) {
        val all = p.all
        val e = p.edit()
        for (k in listOf("max_conn", "mc_at", "xt_tz", "xt_allowed", "acct_h", "srv_st", "vcats0", "vcats1", "url_tvg", "st_vod_at")) when (val v = all["${k}_$from"]) {
            is Int -> e.putInt("${k}_$to", v)
            is String -> e.putString("${k}_$to", v)
        }
        e.apply()
    }

    /** The channels and groups of playlist [id] that an update renamed: the last ones watched, the locks taken from the list, the formats. */
    internal fun rekey(id: Long, n: Refile.Renames) {
        val e = p.edit()
        if (lastChannelPl == id || lastChannelPl == 0L && playlistId == id) n.channels[lastChannel]?.let { lastChannel = it }
        if (lastGroupPl == id || lastGroupPl == 0L && playlistId == id) n.groups[lastGroup]?.let { lastGroup = it }
        plStr(id, "pl_locked").takeIf { it.isNotEmpty() }?.let { s -> e.putString("pl_locked_$id", s.split('\n').joinToString("\n") { n.channels[it] ?: it }) }
        // a group under a new name is no new group (they may start hidden)
        plStr(id, "known_groups0").takeIf { it.isNotEmpty() && n.groups.isNotEmpty() }?.let { s -> e.putString("known_groups0_$id", (s.split('\n') + n.groups.values).distinct().joinToString("\n")) }
        val pre = "ap_fmt_${id}_"
        for ((k, v) in p.all) if (k.startsWith(pre)) n.channels[k.substring(pre.length)]?.let { e.remove(k); if (v is String) e.putString(pre + it, v) }
        e.apply()
    }

    /** The films and series watched ("vhist0" / "vhist1", keys of Vod.key) whose key changed: [key] gives the new one, null for the same. */
    fun rekeyVodHistory(id: Long, lists: List<String> = listOf("vhist0", "vhist1"), key: (String) -> String?) {
        for (k in lists) {
            val old = plStr(id, k)
            if (old.isEmpty()) continue
            val new = old.split('\n').map { key(it) ?: it }.distinct().joinToString("\n")
            if (new != old) plPut(id, k, new)
        }
    }

    /**
     * What is kept under a hash of an address and its settings (download validators, "cut to" marks) is never asked for
     * again once either changes: past [max] of them all go, and each file is downloaded once more.
     */
    fun trimHashes(max: Int = 60) {
        val keys = p.all.keys.filter { it.startsWith("cg_") || it.startsWith("cgto_") }
        if (keys.size <= max) return
        val e = p.edit()
        for (k in keys) e.remove(k)
        e.apply()
    }

    // ---- per-playlist values ("<key>_<playlist id>")
    fun plInt(id: Long, k: String, d: Int) = p.getInt("${k}_$id", d)
    fun plStr(id: Long, k: String) = p.getString("${k}_$id", "") ?: ""
    fun plBool(id: Long, k: String, d: Boolean) = p.getBoolean("${k}_$id", d)
    fun plPut(id: Long, k: String, v: Any) {
        val e = p.edit(); val key = "${k}_$id"
        when (v) { is Int -> e.putInt(key, v); is Boolean -> e.putBoolean(key, v); else -> e.putString(key, v.toString()) }
        e.apply()
    }

    /** 0 auto, 1 TV, 2 mobile */
    var layout get() = int("layout", 0); set(v) = put("layout", v)
}
