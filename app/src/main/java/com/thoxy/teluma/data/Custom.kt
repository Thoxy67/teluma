package com.thoxy.teluma.data

import android.content.Context
import android.content.SharedPreferences
import com.thoxy.teluma.App

/**
 * What the user changed on top of a playlist, from the channel and group options of the TV guide:
 * names, decoders, external player, EPG time shift and EPG channel per channel; name, sorting, manual order,
 * "favourites only" per group; the groups he created and the channels he copied or moved into a group.
 * Kept apart from the playlist rows, which are replaced at every refresh. Keys are "<playlist id>|<what>:<item>".
 */
object Custom {
    private val p: SharedPreferences by lazy { App.app.getSharedPreferences("teluma_custom", Context.MODE_PRIVATE) }

    /** decoders of the channel being played (null = the global setting), set when playback starts */
    @Volatile var nowSwAudio: Boolean? = null
    @Volatile var nowSwVideo: Boolean? = null

    const val SORT_DEFAULT = -1
    const val SORT_PLAYLIST = 0
    const val SORT_NAME = 1
    const val SORT_MANUAL = 2

    private fun k(pl: Long, key: String) = "$pl|$key"

    fun str(pl: Long, key: String): String? = p.getString(k(pl, key), null)
    fun int(pl: Long, key: String, def: Int): Int = p.getInt(k(pl, key), def)
    fun bool(pl: Long, key: String, def: Boolean): Boolean = p.getBoolean(k(pl, key), def)
    fun list(pl: Long, key: String): List<String> = str(pl, key)?.split('\n')?.filter { it.isNotEmpty() } ?: emptyList()

    /** null removes the value */
    fun put(pl: Long, key: String, v: Any?) {
        val e = p.edit(); val kk = k(pl, key)
        when (v) {
            null -> e.remove(kk)
            is Int -> e.putInt(kk, v)
            is Boolean -> e.putBoolean(kk, v)
            is List<*> -> if (v.isEmpty()) e.remove(kk) else e.putString(kk, v.joinToString("\n"))
            else -> e.putString(kk, v.toString())
        }
        e.apply()
    }

    fun deletePlaylist(pl: Long) {
        val e = p.edit()
        for (key in p.all.keys) if (key.startsWith("$pl|")) e.remove(key)
        e.apply()
    }

    // ---- channels ("…:<channel key>")
    fun channelName(pl: Long, ch: String) = str(pl, "cn:$ch")
    /** null = as in Settings > Playback, else software (true) or hardware (false) */
    fun swAudio(pl: Long, ch: String): Boolean? = if (p.contains(k(pl, "ad:$ch"))) bool(pl, "ad:$ch", false) else null
    fun swVideo(pl: Long, ch: String): Boolean? = if (p.contains(k(pl, "vd:$ch"))) bool(pl, "vd:$ch", false) else null
    /** minutes added to the programme times of the channel */
    fun channelEpgOffset(pl: Long, ch: String) = int(pl, "eo:$ch", 0)
    /** XMLTV channel chosen with "Assign EPG" */
    fun channelEpg(pl: Long, ch: String) = str(pl, "ce:$ch")
    /** group the channel was moved to */
    fun channelGroup(pl: Long, ch: String) = str(pl, "cg:$ch")

    /**
     * The channel options of playlist [pl] read the way a whole list needs them: names ("cn"), groups moved to ("cg"),
     * EPG channels ("ce"), EPG shifts ("eo") by channel key, EPG shifts of groups ("ge") by group key. One walk of the
     * stored options instead of five lookups per channel (100,000 for a list of 20,000, nearly all for nothing).
     */
    class Overrides(val names: Map<String, String>, val groups: Map<String, String>, val epg: Map<String, String>,
                    val epgOffsets: Map<String, Int>, val groupEpgOffsets: Map<String, Int>)

    fun overrides(pl: Long): Overrides {
        val pre = "$pl|"
        val names = HashMap<String, String>(); val groups = HashMap<String, String>(); val epg = HashMap<String, String>()
        val eo = HashMap<String, Int>(); val ge = HashMap<String, Int>()
        for ((key, v) in p.all) {
            // "<pl>|xx:<item>"
            if (!key.startsWith(pre) || key.length < pre.length + 3 || key[pre.length + 2] != ':') continue
            val item = key.substring(pre.length + 3)
            when (key.substring(pre.length, pre.length + 2)) {
                "cn" -> (v as? String)?.let { names[item] = it }
                "cg" -> (v as? String)?.let { groups[item] = it }
                "ce" -> (v as? String)?.let { epg[item] = it }
                "eo" -> (v as? Int)?.let { eo[item] = it }
                "ge" -> (v as? Int)?.let { ge[item] = it }
            }
        }
        return Overrides(names, groups, epg, eo, ge)
    }

    // ---- groups ("…:<group key>"; the key of the two categories is "*all" / "*fav")
    fun groupName(pl: Long, g: String) = str(pl, "gn:$g")
    fun groupSort(pl: Long, g: String) = int(pl, "gs:$g", SORT_DEFAULT)
    fun groupOrder(pl: Long, g: String) = list(pl, "go:$g")
    fun groupFavOnly(pl: Long, g: String) = bool(pl, "gf:$g", false)
    fun groupEpgOffset(pl: Long, g: String) = int(pl, "ge:$g", 0)
    /** channels copied into the group, on top of those that belong to it */
    fun groupExtra(pl: Long, g: String) = list(pl, "gx:$g")
    /** keys of the groups in the order set by hand (group sorting "manually" of the playlist): TV (kind 0), movies (1), series (2) */
    fun groupsOrder(pl: Long, kind: Int = 0) = list(pl, groupsOrderKey(kind))
    fun setGroupsOrder(pl: Long, kind: Int, keys: List<String>) = put(pl, groupsOrderKey(kind), keys)
    private fun groupsOrderKey(kind: Int) = if (kind == 0) "gorder" else "gorder$kind"
    /** groups created by the user, in creation order */
    fun createdGroups(pl: Long) = list(pl, "groups")

    /** external player for a channel ("x:c:<key>") or a group ("x:g:<key>"): null = as in Settings > Playback */
    fun external(pl: Long, item: String): Boolean? = if (p.contains(k(pl, "x:$item"))) bool(pl, "x:$item", false) else null
}
