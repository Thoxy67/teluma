package com.thoxy.teluma.ui

import android.view.KeyEvent
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.util.Rtl

/**
 * Settings > Remote control > TV guide / Player: which action each remote key does.
 * Keys, actions, their order and the defaults are those of the reference app (5.4).
 * The chosen action is stored per screen in the prefs ("ap_km_g_<KEY>" / "ap_km_p_<KEY>").
 */
object Keymap {
    enum class Key(val label: Int, val long: Boolean = false, vararg val codes: Int) {
        OK(R.string.km_k_ok, false, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER),
        LONG_OK(R.string.km_k_long_ok, true),
        BACK(R.string.km_k_back, false, KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE),
        LONG_BACK(R.string.km_k_long_back, true),
        LEFT(R.string.km_k_left, false, KeyEvent.KEYCODE_DPAD_LEFT),
        LONG_LEFT(R.string.km_k_long_left, true),
        RIGHT(R.string.km_k_right, false, KeyEvent.KEYCODE_DPAD_RIGHT),
        LONG_RIGHT(R.string.km_k_long_right, true),
        UP(R.string.km_k_up, false, KeyEvent.KEYCODE_DPAD_UP),
        LONG_UP(R.string.km_k_long_up, true),
        DOWN(R.string.km_k_down, false, KeyEvent.KEYCODE_DPAD_DOWN),
        LONG_DOWN(R.string.km_k_long_down, true),
        CH_UP(R.string.km_k_ch_up, false, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP),
        CH_DOWN(R.string.km_k_ch_down, false, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN),
        VOL_UP(R.string.km_k_vol_up, false, KeyEvent.KEYCODE_VOLUME_UP),
        VOL_DOWN(R.string.km_k_vol_down, false, KeyEvent.KEYCODE_VOLUME_DOWN),
        MUTE(R.string.km_k_mute, false, KeyEvent.KEYCODE_VOLUME_MUTE),
        MENU(R.string.km_k_menu, false, KeyEvent.KEYCODE_MENU),
        LONG_MENU(R.string.km_k_long_menu, true),
        PLAY(R.string.km_k_play, false, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE),
        LONG_PLAY(R.string.km_k_long_play, true),
        STOP(R.string.km_k_stop, false, KeyEvent.KEYCODE_MEDIA_STOP),
        RW(R.string.km_k_rw, false, KeyEvent.KEYCODE_MEDIA_REWIND),
        FF(R.string.km_k_ff, false, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD),
        RECORD(R.string.km_k_record, false, KeyEvent.KEYCODE_MEDIA_RECORD),
        BACKSPACE(R.string.km_k_backspace, false, KeyEvent.KEYCODE_DEL),
        INFO(R.string.km_k_info, false, KeyEvent.KEYCODE_INFO),
        GUIDE(R.string.km_k_guide, false, KeyEvent.KEYCODE_GUIDE),
        RED(R.string.km_k_red, false, KeyEvent.KEYCODE_PROG_RED),
        GREEN(R.string.km_k_green, false, KeyEvent.KEYCODE_PROG_GREEN),
        YELLOW(R.string.km_k_yellow, false, KeyEvent.KEYCODE_PROG_YELLOW),
        BLUE(R.string.km_k_blue, false, KeyEvent.KEYCODE_PROG_BLUE);

        /** the name of the key to press: in a right-to-left interface [LEFT] is the way to the start, the remote's Right (util/Rtl.kt) */
        val shown: Int get() = if (!Rtl.on) label else when (this) { LEFT -> RIGHT.label; LONG_LEFT -> LONG_RIGHT.label; RIGHT -> LEFT.label; LONG_RIGHT -> LONG_LEFT.label; else -> label }

        /** the long-press variant of this key, if the screen maps one */
        val longKey: Key? get() = when (this) { OK -> LONG_OK; BACK -> LONG_BACK; LEFT -> LONG_LEFT; RIGHT -> LONG_RIGHT; UP -> LONG_UP; DOWN -> LONG_DOWN; MENU -> LONG_MENU; PLAY -> LONG_PLAY; else -> null }
    }

    /** Actions; [sub] = grey second line in the list of choices. */
    enum class Act(val label: Int, val sub: Int = 0) {
        IGNORE(R.string.km_a_ignore),
        // guide
        WATCH(R.string.km_a_watch), WATCH_START(R.string.km_a_watch_start), EXTERNAL(R.string.km_a_external),
        MENU(R.string.km_a_menu), GROUPS(R.string.km_a_groups), DESC(R.string.km_a_desc),
        PREV_PROGS(R.string.km_a_prev_progs), NEXT_PROGS(R.string.km_a_next_progs), PAGE_UP(R.string.km_a_page_up), PAGE_DOWN(R.string.km_a_page_down),
        SEARCH(R.string.km_a_search), SETTINGS(R.string.km_a_settings), CH_OPTIONS(R.string.km_a_ch_options), GROUP_OPTIONS(R.string.km_a_group_options),
        MOVIES(R.string.km_a_movies), SERIES(R.string.km_a_series), RECORDINGS(R.string.km_a_recordings), CUSTOM_REC(R.string.km_a_custom_rec),
        MYLIST(R.string.km_a_mylist), FAV(R.string.km_a_fav), FAV_MANAGE(R.string.km_a_fav_manage), LOCK_MANAGE(R.string.km_a_lock_manage),
        VIS_MANAGE(R.string.km_a_vis_manage), REORDER(R.string.km_a_reorder), COPY(R.string.km_a_copy),
        TO_PLAYER(R.string.km_a_to_player), TO_NOW(R.string.km_a_to_now), BACK(R.string.km_a_back), EXIT(R.string.km_a_exit),
        // player
        GUIDE_OV(R.string.km_a_guide_ov), GUIDE_GROUPS_OV(R.string.km_a_guide_groups_ov), GUIDE_PV(R.string.km_a_guide_pv), GUIDE_GROUPS_PV(R.string.km_a_guide_groups_pv),
        LIST_OV(R.string.km_a_list_ov), LIST_GROUPS_OV(R.string.km_a_list_groups_ov), LIST_PV(R.string.km_a_list_pv), LIST_GROUPS_PV(R.string.km_a_list_groups_pv),
        INFO_CTRL(R.string.km_a_info_ctrl), INFO(R.string.km_a_info), CTRL(R.string.km_a_ctrl),
        NEXT_CH(R.string.km_a_next_ch), PREV_CH(R.string.km_a_prev_ch), RECENT_CH(R.string.km_a_recent_ch),
        INFO_NEXT(R.string.km_a_info_next, R.string.km_a_press_ok), INFO_PREV(R.string.km_a_info_prev, R.string.km_a_press_ok),
        VOL_UP(R.string.km_a_vol_up), VOL_DOWN(R.string.km_a_vol_down), MUTE(R.string.km_a_mute),
        PLAY_PAUSE(R.string.km_a_play_pause), STOP(R.string.km_a_stop), RESTART(R.string.km_a_restart), LIVE(R.string.km_a_live),
        HISTORY(R.string.km_a_history), REC(R.string.km_a_rec), MULTIVIEW(R.string.km_a_multiview), PIP(R.string.km_a_pip),
        VIDEO_TRACKS(R.string.km_a_video_tracks), AUDIO_TRACKS(R.string.km_a_audio_tracks), AUDIO_OFFSET(R.string.km_a_audio_offset),
        SUBTITLES(R.string.km_a_subtitles), DISPLAY(R.string.km_a_display), SLEEP(R.string.km_a_sleep),
        NEXT_GROUP(R.string.km_a_next_group), PREV_GROUP(R.string.km_a_prev_group), NEXT_DAY(R.string.km_a_next_day), PREV_DAY(R.string.km_a_prev_day),
        SHIFT_BACK(R.string.km_a_shift_back), SHIFT_FWD(R.string.km_a_shift_fwd),
        // Teluma additions
        STATS(R.string.p_stats), INCOGNITO(R.string.t_incognito), SOURCES(R.string.p_sources), SCREEN_OFF(R.string.p_screen_off),
    }

    class Scope(val id: String, val keys: List<Pair<Key, Act>>, val okActs: List<Act>, val allActs: List<Act>) {
        fun default(k: Key) = keys.first { it.first == k }.second
        fun has(k: Key) = keys.any { it.first == k }
        /** OK and long OK offer a shorter list (no zapping / volume / scrolling) */
        fun choices(k: Key) = if (k == Key.OK || k == Key.LONG_OK) okActs else allActs
        operator fun get(k: Key): Act =
            App.prefs.sv("km_${id}_${k.name}")?.let { n -> Act.entries.firstOrNull { it.name == n } } ?: default(k)
        fun set(k: Key, a: Act) = App.prefs.setSv("km_${id}_${k.name}", if (a == default(k)) null else a.name)
        fun reset() { keys.forEach { App.prefs.setSv("km_${id}_${it.first.name}", null) }; App.prefs.setSv("km_${id}_x", null) }

        /** the keys the viewer added by pressing them, digits too: key code to action, in the order they were added */
        fun added(): Map<Int, Act> = parseAdded(App.prefs.sv("km_${id}_x"))
        fun add(code: Int, a: Act?) = App.prefs.setSv("km_${id}_x",
            (added() - code + (if (a == null) emptyMap() else mapOf(code to a))).entries.joinToString(",") { "${it.key}:${it.value.name}" }.ifEmpty { null })
        /** what an added key does; its keys are looked at before the usual ones */
        fun extra(code: Int): Act? = App.prefs.sv("km_${id}_x")?.let { parseAdded(it)[code] }
        /** the mapped key for a key code (short press) */
        fun keyOf(code: Int): Key? = Key.entries.firstOrNull { !it.long && code in it.codes && has(it) }
    }

    internal fun parseAdded(s: String?): Map<Int, Act> = s?.split(',').orEmpty().mapNotNull { e ->
        val a = Act.entries.firstOrNull { it.name == e.substringAfter(':') } ?: return@mapNotNull null
        e.substringBefore(':').toIntOrNull()?.let { it to a }
    }.toMap()

    /** "Button 9", "TV input": what Android calls the key */
    fun keyName(code: Int): String = KeyEvent.keyCodeToString(code).removePrefix("KEYCODE_").lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() }

    // Teluma: "Return to current programmes" comes right after the guide's own actions, not at the end of the list
    private val guideBase = listOf(Act.IGNORE, Act.WATCH, Act.WATCH_START, Act.EXTERNAL, Act.MENU, Act.GROUPS, Act.DESC, Act.TO_NOW)
    private val guideTail = listOf(Act.SEARCH, Act.SETTINGS, Act.CH_OPTIONS, Act.GROUP_OPTIONS, Act.MOVIES, Act.SERIES, Act.RECORDINGS,
        Act.CUSTOM_REC, Act.MYLIST, Act.FAV, Act.FAV_MANAGE, Act.LOCK_MANAGE, Act.VIS_MANAGE, Act.REORDER, Act.COPY,
        Act.NEXT_GROUP, Act.PREV_GROUP, Act.NEXT_DAY, Act.PREV_DAY, Act.HISTORY, Act.INCOGNITO, Act.TO_PLAYER, Act.BACK, Act.EXIT)

    val guide = Scope("g", listOf(
        Key.OK to Act.WATCH, Key.LONG_OK to Act.MENU, Key.BACK to Act.BACK, Key.LONG_BACK to Act.TO_PLAYER,
        Key.LEFT to Act.GROUPS, Key.RIGHT to Act.NEXT_PROGS, Key.CH_UP to Act.PAGE_UP, Key.CH_DOWN to Act.PAGE_DOWN,
        Key.MENU to Act.MENU, Key.LONG_MENU to Act.SEARCH, Key.PLAY to Act.DESC, Key.LONG_PLAY to Act.EXTERNAL,
        Key.STOP to Act.FAV, Key.RW to Act.PAGE_UP, Key.FF to Act.PAGE_DOWN, Key.RECORD to Act.RECORDINGS,
        Key.BACKSPACE to Act.TO_PLAYER, Key.INFO to Act.DESC, Key.GUIDE to Act.GROUPS,
        Key.RED to Act.FAV, Key.GREEN to Act.CH_OPTIONS, Key.YELLOW to Act.GROUP_OPTIONS, Key.BLUE to Act.SETTINGS,
    ), guideBase + guideTail, guideBase + listOf(Act.PREV_PROGS, Act.NEXT_PROGS, Act.PAGE_UP, Act.PAGE_DOWN) + guideTail)

    private val playerHead = listOf(Act.IGNORE, Act.GUIDE_OV, Act.GUIDE_GROUPS_OV, Act.GUIDE_PV, Act.GUIDE_GROUPS_PV,
        Act.LIST_OV, Act.LIST_GROUPS_OV, Act.LIST_PV, Act.LIST_GROUPS_PV, Act.DESC, Act.INFO_CTRL, Act.INFO, Act.CTRL, Act.MENU)
    private val playerTail = listOf(Act.PLAY_PAUSE, Act.STOP, Act.RESTART, Act.LIVE, Act.SEARCH, Act.HISTORY, Act.MOVIES, Act.SERIES,
        Act.RECORDINGS, Act.MYLIST, Act.REC, Act.MULTIVIEW, Act.PIP, Act.VIDEO_TRACKS, Act.AUDIO_TRACKS, Act.AUDIO_OFFSET,
        Act.SUBTITLES, Act.DISPLAY, Act.SLEEP, Act.FAV, Act.CH_OPTIONS, Act.SOURCES, Act.NEXT_GROUP, Act.PREV_GROUP, Act.SHIFT_BACK, Act.SHIFT_FWD,
        Act.STATS, Act.SCREEN_OFF, Act.INCOGNITO, Act.SETTINGS, Act.BACK, Act.EXIT)

    val player = Scope("p", listOf(
        Key.OK to Act.INFO_CTRL, Key.LONG_OK to Act.MENU, Key.BACK to Act.BACK, Key.LONG_BACK to Act.STOP,
        Key.LEFT to Act.LIST_OV, Key.LONG_LEFT to Act.LIST_PV, Key.RIGHT to Act.RECENT_CH, Key.LONG_RIGHT to Act.DESC,
        Key.UP to Act.NEXT_CH, Key.LONG_UP to Act.HISTORY, Key.DOWN to Act.PREV_CH, Key.LONG_DOWN to Act.SEARCH,
        Key.CH_UP to Act.INFO_NEXT, Key.CH_DOWN to Act.INFO_PREV, Key.VOL_UP to Act.VOL_UP, Key.VOL_DOWN to Act.VOL_DOWN,
        Key.MUTE to Act.MUTE, Key.MENU to Act.MENU, Key.LONG_MENU to Act.GUIDE_OV, Key.PLAY to Act.PLAY_PAUSE,
        Key.LONG_PLAY to Act.LIVE, Key.STOP to Act.STOP, Key.RW to Act.INFO_PREV, Key.FF to Act.INFO_NEXT,
        Key.RECORD to Act.REC, Key.BACKSPACE to Act.GUIDE_GROUPS_OV, Key.INFO to Act.INFO, Key.GUIDE to Act.GUIDE_OV,
        Key.RED to Act.GUIDE_OV, Key.GREEN to Act.GUIDE_GROUPS_OV, Key.YELLOW to Act.CTRL, Key.BLUE to Act.SETTINGS,
    ), playerHead + Act.RECENT_CH + playerTail,
        playerHead + listOf(Act.NEXT_CH, Act.PREV_CH, Act.RECENT_CH, Act.INFO_NEXT, Act.INFO_PREV, Act.VOL_UP, Act.VOL_DOWN, Act.MUTE) + playerTail)

    /**
     * Short / long press of one key: with a long variant mapped, the short action waits for key up
     * and the long one fires once the key is held (system long-press timeout). Without one, the short action runs on key down.
     */
    class Presser(private val scope: Scope, private val run: (Act, KeyEvent) -> Unit) {
        private var pending: Key? = null
        private var fired = false

        fun down(key: Key, e: KeyEvent): Boolean {
            val long = key.longKey?.takeIf { scope.has(it) }
            if (long == null) { run(scope[key], e); return true }
            if (e.repeatCount == 0) { pending = key; fired = false; return true }
            val held = e.isLongPress || e.eventTime - e.downTime >= android.view.ViewConfiguration.getLongPressTimeout()
            if (pending == key && !fired && held) { fired = true; run(scope[long], e) }
            return true
        }

        fun up(key: Key, e: KeyEvent): Boolean {
            if (pending != key) return false
            pending = null
            if (!fired && !e.isCanceled) {
                // some systems keep the repeats of a held key (Back) for themselves: judge by the press duration
                val long = key.longKey?.takeIf { scope.has(it) }
                if (long != null && e.eventTime - e.downTime >= android.view.ViewConfiguration.getLongPressTimeout()) run(scope[long], e)
                else run(scope[key], e)
            }
            fired = false
            return true
        }

        fun cancel() { pending = null; fired = false }
    }
}
