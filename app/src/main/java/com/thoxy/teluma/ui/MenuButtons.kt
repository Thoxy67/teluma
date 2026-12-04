package com.thoxy.teluma.ui

import com.thoxy.teluma.App
import com.thoxy.teluma.R

/**
 * Buttons of the player's menu bar (Appearance > Player > Menu): which are shown ("mb_<key>") and in which order
 * ("mb_order", set with "Reorder buttons"). Keys unknown to a saved order (added later) come after it, in the default order.
 */
object MenuButtons {
    /** the reference's order; the last five are hidden until switched on */
    val DEFAULT = listOf("search", "channels", "recordings", "multiview", "pip", "video", "audio", "delay", "subs", "aspect",
        "sleep", "fav", "ch_opts", "settings", "history", "movies", "series", "mylist", "exit")
    private val HIDDEN = setOf("history", "movies", "series", "mylist", "exit")

    fun visible(k: String) = App.prefs.b("mb_$k", k !in HIDDEN)

    fun order(): List<String> {
        val saved = App.prefs.sv("mb_order").orEmpty().split(',').filter { it in DEFAULT }.distinct()
        return saved + DEFAULT.filter { it !in saved }
    }

    fun setOrder(keys: List<String>) = App.prefs.setSv("mb_order", keys.joinToString(","))

    /** label and icon of a button in the settings lists */
    fun label(k: String) = when (k) {
        "search" -> R.string.g_search; "channels" -> R.string.ctl_channels; "recordings" -> R.string.recordings
        "multiview" -> R.string.multiview; "pip" -> R.string.km_a_pip; "video" -> R.string.video_track; "audio" -> R.string.audio_track
        "delay" -> R.string.audio_delay; "subs" -> R.string.subtitles; "aspect" -> R.string.aspect; "sleep" -> R.string.sleep_timer
        "fav" -> R.string.t_fav_status; "ch_opts" -> R.string.t_channel_options; "settings" -> R.string.settings
        "history" -> R.string.history; "movies" -> R.string.movies; "series" -> R.string.series; "mylist" -> R.string.mylist
        else -> R.string.t_exit
    }

    fun icon(k: String) = when (k) {
        "search" -> R.drawable.ic_search; "channels" -> R.drawable.ic_list; "recordings" -> R.drawable.ic_dvr
        "multiview" -> R.drawable.ic_grid; "pip" -> R.drawable.ic_pip; "video" -> R.drawable.ic_videocam; "audio" -> R.drawable.ic_volume
        "delay" -> R.drawable.ic_offset; "subs" -> R.drawable.ic_cc; "aspect" -> R.drawable.ic_aspect; "sleep" -> R.drawable.ic_timer
        "fav" -> R.drawable.ic_star; "ch_opts" -> R.drawable.ic_ch_options; "settings" -> R.drawable.ic_settings
        "history" -> R.drawable.ic_history; "movies" -> R.drawable.ic_movie; "series" -> R.drawable.ic_series; "mylist" -> R.drawable.ic_bookmark
        else -> R.drawable.ic_back
    }
}
