package com.thoxy.teluma.data

import com.thoxy.teluma.App
import com.thoxy.teluma.R

/** App state: current playlist, its channels and groups, sync jobs and the EPG cache. */
object Repo {
    /**
     * Series in M3U lists: the reference shows every episode of an M3U list as a movie (no Series section), so the
     * episodes the parser recognises are stored as movies while this is false.
     */
    const val M3U_SERIES = false
    var playlist: Playlist? = null; private set
    var channels: List<Channel> = emptyList(); private set
    /** hidden channels included (the "Manage visibility" mode of the guide shows them) */
    var allChannels: List<Channel> = emptyList(); private set
    var groups: List<Group> = emptyList(); private set
    private var byKey: Map<String, Channel> = emptyMap()
    /**
     * Hidden from the lists, locked behind the parental PIN: "<playlist id>/g:<group>" and "<playlist id>/c:<channel key>"
     * (two playlists may use the same names and keys). Asked with [isHidden], [hasLock].
     */
    var hidden: Set<String> = emptySet(); private set
    var locked: Set<String> = emptySet(); private set
    private fun flag(pl: Long, key: String) = "$pl/$key"
    fun isHidden(c: Channel) = flag(plOf(c), "c:" + c.key) in hidden
    /** the channel itself has a lock (its group may have one too: [lockedRaw]), whether the lock is on or not */
    fun hasLock(c: Channel) = flag(plOf(c), "c:" + c.key) in locked
    fun hasLock(g: Group) = g.special == 0 && flag(if (g.pl > 0) g.pl else playlist?.id ?: -1, "g:" + g.key) in locked
    /** PIN entered once in this session */
    var unlocked = false

    /** PIN given while "until switching to not blocked channel" is chosen: cleared when a channel that is not locked plays */
    var unlockedSwitch = false
    private val pinOn get() = App.prefs.parental && App.prefs.pin.isNotEmpty()
    /** locked in the playlist, whatever was unlocked in this session: by itself, or by any of the groups it is in */
    fun lockedRaw(c: Channel) = pinOn && locked.isNotEmpty() && (hasLock(c) || c.anyGroup { flag(plOf(c), "g:$it") in locked })
    fun isLocked(c: Channel) = !unlocked && !unlockedSwitch && lockedRaw(c)
    fun isLocked(g: Group) = !unlocked && !unlockedSwitch && pinOn && hasLock(g)

    /** favourites, flags and recents are written one after the other: two quick changes end as the last one says */
    private val writes: java.util.concurrent.ExecutorService = java.util.concurrent.Executors.newSingleThreadExecutor()

    /** [f] once every change waiting is written, and before those asked after it */
    fun inOrder(f: () -> Unit) = writes.execute(f)

    fun setFlag(kind: String, key: String, on: Boolean, plId: Long = playlist?.id ?: -1) {
        val pl = playlist ?: return
        if (kind == "lock") { setLock(key, on, plId); return }
        writes.execute { App.db.setFlag(plId, kind, key, on); App.main.post { load(pl.id) } }
    }

    /**
     * A lock only feeds [locked] (no list or group depends on it): the set changes at once and the listeners are told,
     * without reading every list again.
     */
    private fun setLock(key: String, on: Boolean, plId: Long) {
        setFlagNow("lock", key, on, plId)
        listeners.toList().forEach { it() }
    }

    /** Same without rebuilding the lists (the manager modes of the guide flip many of them): [reload] when done. */
    fun setFlagNow(kind: String, key: String, on: Boolean, plId: Long = playlist?.id ?: -1) {
        val f = flag(plId, key)
        if (kind == "hide") hidden = if (on) hidden + f else hidden - f else locked = if (on) locked + f else locked - f
        writes.execute { App.db.setFlag(plId, kind, key, on) }
    }

    /**
     * [setFlagNow] for many (playlist id, "c:<channel key>" / "g:<group>") at once: one change of the set in memory,
     * one transaction.
     */
    fun setFlagsNow(kind: String, items: List<Pair<Long, String>>, on: Boolean) {
        if (items.isEmpty()) return
        val keys = items.map { flag(it.first, it.second) }
        if (kind == "hide") hidden = if (on) hidden + keys else hidden - keys.toSet() else locked = if (on) locked + keys else locked - keys.toSet()
        writes.execute { App.db.setFlags(items, kind, on) }
    }

    /** [setFavNow] for many channels at once, written in one transaction. */
    fun setFavsNow(list: List<Channel>, on: Boolean) {
        val items = ArrayList<Pair<Long, String>>()
        for (c in list) {
            if (c.fav == on) continue
            c.fav = on
            items += plOf(c) to c.key
        }
        if (items.isNotEmpty()) writes.execute { App.db.setFavs(items, on) }
    }

    /** Favourite state without rebuilding the lists; [reload] when done. */
    fun setFavNow(c: Channel, on: Boolean) {
        if (c.fav == on) return
        c.fav = on
        val pl = plOf(c)
        writes.execute { App.db.setFav(pl, c.key, on) }
    }

    /** Rebuilds channels and groups from the database and what the user customised. */
    fun reload(done: (() -> Unit)? = null) { playlist?.let { load(it.id, done) } }

    /** External player for this channel: its own option, else the option of the group it is played from, else of its group; null = the global setting. */
    fun externalFor(c: Channel, from: Group?): Boolean? {
        val pl = plOf(c)
        return Custom.external(pl, "c:" + c.key) ?: from?.let { Custom.external(pl, "g:" + it.key) } ?: c.groups.firstNotNullOfOrNull { Custom.external(pl, "g:$it") }
    }

    /** The channels of a group with the hidden ones (for "Manage visibility"). */
    fun withHidden(g: Group): List<Channel> {
        val shown = g.channels
        val extra = when (g.special) {
            Group.ALL -> allChannels.filter { (g.pl <= 0 || it.pl == g.pl) && isHidden(it) && it.anyGroup { n -> flag(plOf(it), "g:$n") !in hidden } }
            0 -> allChannels.filter { (g.pl <= 0 || it.pl == g.pl) && it.anyGroup { n -> n == g.key } && isHidden(it) }
            else -> emptyList()
        }
        if (extra.isEmpty()) return shown
        val pos = java.util.IdentityHashMap<Channel, Int>(allChannels.size).also { m -> allChannels.forEachIndexed { i, c -> m[c] = i } }
        val there = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Channel, Boolean>()).apply { addAll(shown) }
        return (shown + extra.filter { it !in there }).sortedBy { pos[it] ?: Int.MAX_VALUE }
    }

    /** All groups of the playlist, hidden ones included (for the management screens). */
    var allGroupNames: List<String> = emptyList(); private set

    /** Called on the UI thread when channels/groups changed. */
    val listeners = ArrayList<() -> Unit>()
    /** Sync status line for the UI (null = idle). */
    @Volatile var status: String? = null; private set
    val statusListeners = ArrayList<() -> Unit>()
    @Volatile var busy = false; private set

    /** The "All channels" category (the first group when it is switched off). */
    val allGroup: Group? get() = groups.firstOrNull { it.special == Group.ALL } ?: groups.firstOrNull { !it.isHeader }

    fun playlists() = App.db.playlists()

    fun channel(key: String) = byKey[key]
    /** id of the playlist a channel's data is kept under */
    private fun plOf(c: Channel) = if (c.pl != 0L) c.pl else playlist?.id ?: -1

    /** The playlists that are on, in the order of Settings > Playlists > sorting (by name, or by hand). */
    fun activePlaylists(all: List<Playlist> = App.db.playlists(), primary: Long = App.prefs.playlistId): List<Playlist> {
        val on = App.prefs.enabledPlaylists + primary
        val l = all.filter { it.id in on }.ifEmpty { listOfNotNull(all.firstOrNull { it.id == primary } ?: all.firstOrNull()) }
        return sortPlaylists(l)
    }

    fun sortPlaylists(l: List<Playlist>): List<Playlist> =
        if (App.prefs.playlistSort == 1) App.prefs.playlistOrder.withIndex().associate { it.value to it.index }.let { pos -> l.sortedBy { pos[it.id] ?: Int.MAX_VALUE } }
        else l.sortedBy { it.name.lowercase() }

    /** Several playlists are on: the lists of groups are split by playlist under their headings. */
    var multi = false; private set
    /** the playlists that are on, by id */
    var active: Map<Long, Playlist> = emptyMap(); private set
    private var byPlKey: Map<String, Channel> = emptyMap()

    /**
     * The channel of playlist [pl] with that key (the same key may exist in two playlists). Another playlist's one stands
     * in when [pl] has none: what was stored before [pl] was kept with it says 0 or the main playlist.
     */
    fun channel(pl: Long, key: String): Channel? = byPlKey["$pl/$key"] ?: byKey[key]
    /** The last live channel watched. */
    val lastChannel: Channel? get() = App.prefs.lastChannel.takeIf { it.isNotEmpty() }?.let { channel(App.prefs.lastChannelPl, it) }
    fun playlistOf(c: Channel): Playlist? = active[c.pl] ?: playlist
    /** "<playlist>  •  <group>" while several playlists are on (top line of the player, lists, descriptions) */
    fun groupLabel(g: Group?): String {
        val name = g?.name ?: return ""
        if (!multi) return name
        val pl = if (g.pl == Group.ALL_PLAYLISTS) App.app.getString(R.string.g_all_playlists) else active[g.pl]?.name ?: return name
        return "$pl  •  $name"
    }
    /** The groups the lists show: without Recent, and without the groups of the sections the user folded. */
    fun shownGroups(): List<Group> {
        val folded = if (multi) App.prefs.foldedPlaylists else emptySet()
        return groups.filter { it.special != Group.RECENT && (it.isHeader || it.pl !in folded) }
    }

    /** OK on the heading of a playlist folds or unfolds its section. */
    fun toggleFold(header: Group) {
        val f = App.prefs.foldedPlaylists
        App.prefs.foldedPlaylists = if (header.pl in f) f - header.pl else f + header.pl
    }

    fun isFolded(header: Group) = header.pl in App.prefs.foldedPlaylists

    /** The group a channel is filed under in its own playlist, or the first of its other ones when that one is hidden. */
    fun groupOf(c: Channel): Group? {
        val g = groups; val m = multi
        // a walk of every group per channel cost seconds where thousands of channels are looked up at once (Sport)
        val idx = groupIndex?.takeIf { it.first === g && it.second == m }?.third
            ?: HashMap<String, Group>().also { map -> for (x in g) if (x.special == 0) map.putIfAbsent(if (m) "${x.pl}|${x.key}" else x.key, x) }
                .also { groupIndex = Triple(g, m, it) }
        return c.groups.firstNotNullOfOrNull { idx[if (m) "${c.pl}|$it" else it] }
    }
    @Volatile private var groupIndex: Triple<List<Group>, Boolean, Map<String, Group>>? = null

    /**
     * Once per process, before the first lists are read (no assistant can be open yet): the playlists an assistant
     * was still adding when the app was killed go, the user never accepted them.
     */
    private val unfinishedDropped by lazy {
        for (id in App.prefs.unfinishedPlaylists) runCatching { App.db.deletePlaylist(id); App.prefs.markUnfinished(id, false) }
        true
    }

    /** Loads the playlist from the database (background) and notifies listeners. */
    fun load(id: Long, done: (() -> Unit)? = null) {
        // what was changed before is read back: the writes waiting go first
        val written = writes.submit(Runnable {})
        App.io.execute {
            try { written.get() } catch (_: java.util.concurrent.ExecutionException) {}
            unfinishedDropped
            // an update may have moved the keys of downloaded titles
            runCatching { com.thoxy.teluma.feature.Downloads.load() }
            val lists = App.db.playlists()
            Servers.load(lists)
            profileSettled
            val pl0 = lists.firstOrNull { it.id == id } ?: lists.firstOrNull()
            val act = if (pl0 != null) activePlaylists(lists, pl0.id) else emptyList()
            // most Jellyfin accounts bring no channels: the TV lists are those of the playlists that do, one of them the current one
            val tv = tvOf(act)
            val pl = if (pl0 != null && !pl0.hasTv && tv.firstOrNull()?.hasTv == true) tv.first() else pl0
            if (pl0 != null && pl !== pl0) App.prefs.enabledPlaylists = App.prefs.enabledPlaylists + pl0.id
            val p = App.prefs
            kept.keys.retainAll(tv.mapTo(HashSet()) { it.id })
            val parts = tv.map { one(it) }
            val multiOn = tv.size > 1
            val g = ArrayList<Group>()
            if (!multiOn) parts.firstOrNull()?.let { g += it.groups } ?: g.addAll(buildGroups(-1, emptyList(), emptyList(), emptySet(), emptyList(), emptyList(), emptyList(), 1))
            else {
                val s = App.app
                if (p.b("cat_all_pl", true)) {
                    g += Group(s.getString(R.string.g_all_playlists), emptyList(), Group.HEADER, "*pl", pl = Group.ALL_PLAYLISTS)
                    if (p.b("cat_fav", true)) g += Group(s.getString(R.string.g_favorites), parts.flatMap { pt -> pt.groups.firstOrNull { it.special == Group.FAV }?.channels ?: emptyList() }, Group.FAV, Group.KEY_FAV, pl = Group.ALL_PLAYLISTS)
                    // "Group channels by playlists": the channels of one playlist after the other, else all of them by number
                    if (p.b("cat_all", true)) g += Group(s.getString(R.string.g_all_channels), parts.flatMap { pt -> pt.groups.firstOrNull { it.special == Group.ALL }?.channels ?: pt.list }
                        .let { l -> if (p.b("pl_group_all", true)) l else l.sortedBy { it.num } }, Group.ALL, Group.KEY_ALL, pl = Group.ALL_PLAYLISTS)
                }
                // the last watched first, whatever the playlist
                val watched = parts.flatMapIndexed { i, pt ->
                    val at = App.db.recentTimes(tv[i].id)
                    pt.groups.firstOrNull { it.special == Group.RECENT }?.channels.orEmpty().map { it to (at[it.key] ?: 0L) }
                }.sortedByDescending { it.second }.map { it.first }
                g += Group(s.getString(R.string.recent), watched.take(p.i("recent_count", 10)), Group.RECENT, Group.KEY_RECENT, pl = Group.ALL_PLAYLISTS)
                for ((i, pt) in parts.withIndex()) {
                    g += Group(tv[i].name, emptyList(), Group.HEADER, "*pl${tv[i].id}", pl = tv[i].id)
                    g += pt.groups.filter { it.special != Group.RECENT }
                }
            }
            val list = parts.flatMap { it.list }
            val all = parts.flatMap { it.all }
            // worked out here: tens of thousands of channels hashed on the UI thread made it stutter
            val hid = HashSet<String>(); val lck = HashSet<String>()
            for ((i, pt) in parts.withIndex()) { pt.hid.mapTo(hid) { flag(tv[i].id, it) }; pt.lck.mapTo(lck) { flag(tv[i].id, it) } }
            val names = parts.flatMap { it.names }.distinct()
            val keyMap = HashMap<String, Channel>().also { m -> for (c in list) m.putIfAbsent(c.key, c) }
            val plKeyMap = list.associateBy { "${it.pl}/${it.key}" }
            App.main.post {
                playlist = pl
                tvIds = tv.map { it.id }
                multi = multiOn
                active = act.associateBy { it.id }
                hidden = hid; locked = lck
                allGroupNames = names
                channels = list
                allChannels = all
                byKey = keyMap
                byPlKey = plKeyMap
                groups = g
                Epg.clear()
                if (pl != null) App.prefs.playlistId = pl.id
                listeners.toList().forEach { it() }
                done?.invoke()
            }
        }
    }

    /** a change of profile the app was closed in the middle of (once per run) */
    private val profileSettled by lazy { try { com.thoxy.teluma.feature.Profiles.finish() } catch (e: Exception) { android.util.Log.w("Teluma", "profile: $e") } }

    private fun tvOf(act: List<Playlist>) = act.filter { it.hasTv }.ifEmpty { act.take(1) }
    /** the playlists whose channels the lists hold (see [load]) */
    private var tvIds: List<Long> = emptyList()

    /**
     * After a Jellyfin account was read while [cur], an IPTV playlist, is on screen: the account brought no new channel,
     * so the lists stay; only what [load] takes of the playlist rows ([playlist], [active]) is taken again from [lists],
     * and the listeners are told. False when that would not give what [load] gives (another set of TV playlists).
     */
    private fun refreshPlaylists(cur: Playlist, lists: List<Playlist>): Boolean {
        if (cur.isJellyfin) return false
        val row = lists.firstOrNull { it.id == cur.id } ?: return false
        val act = activePlaylists(lists, row.id)
        if (tvOf(act).map { it.id } != tvIds) return false
        playlist = row
        active = act.associateBy { it.id }
        listeners.toList().forEach { it() }
        return true
    }

    private class Part(val list: List<Channel>, val all: List<Channel>, val hid: Set<String>, val lck: Set<String>, val names: List<String>, val groups: List<Group>)

    /** The channels and guide logos of a playlist as the database holds them ([Db.dataGen] when they were read). */
    private class Rows(val gen: Int, val channels: List<Channel>, val logos: Map<String, String>)
    /**
     * Kept from one load to the next: a group hidden, a sort or a name changed read every channel of every playlist
     * again. The channels shown are copies ([Channel.fresh]) that share their texts. Given up when memory runs short.
     */
    private val kept = java.util.concurrent.ConcurrentHashMap<Long, java.lang.ref.SoftReference<Rows>>()

    private fun rowsOf(pl: Long): Rows {
        // taken before the rows: an update that ends meanwhile makes them old at once
        val gen = App.db.dataGen
        kept[pl]?.get()?.let { if (it.gen == gen) return it }
        return Rows(gen, App.db.channels(pl), App.db.epgLogos(pl)).also { kept[pl] = java.lang.ref.SoftReference(it) }
    }

    /** Channels and groups of one playlist, with what the user customised. */
    private fun one(pl: Playlist): Part {
        val rows = rowsOf(pl.id)
        val favs = App.db.favKeys(pl.id)
        val all = rows.channels.map { r -> r.fresh().also { it.fav = it.key in favs } }
            .let { l -> if (App.prefs.b("hide_titles", false)) l.filterNot { NameClean.isTitle(it.origName) } else l }
        val hid = App.db.flags(pl.id, "hide")
        val lck = App.db.flags(pl.id, "lock")
        val created = Custom.createdGroups(pl.id)
        applyCustom(pl.id, all)
        Logos.resolve(pl.id, all, rows.logos)
        val names = groupNames(all, created)
        // in several groups, it goes with the last of them that is hidden
        val gone = if (!Adult.hidden) hid else hid + names.filter { Adult.isAdult(it) }.map { "g:$it" }
        val list = if (gone.isEmpty()) all else all.filter { c -> "c:" + c.key !in gone && c.anyGroup { "g:$it" !in gone } }
        applyCatchupSettings(pl, list)
        val recent = App.db.orderedKeys("recent", pl.id)
        val favOrder = App.db.orderedKeys("fav", pl.id)
        val g = buildGroups(pl.id, list, if (gone === hid) all else all.filter { c -> c.anyGroup { !Adult.isAdult(it) } }, gone, created, favOrder, recent, App.prefs.plInt(pl.id, "gsort0", 1)).map { x ->
            Group(x.name, x.channels, x.special, x.key, x.created, pl = pl.id)
        }
        return Part(list, all, hid, lck, names, g)
    }

    /** The groups of [all] and those the user made, hidden ones included: those the channels are filed under first, in the playlist's order. */
    fun groupNames(all: List<Channel>, created: List<String>): List<String> =
        LinkedHashSet<String>().apply { for (c in all) add(c.group); for (c in all) addAll(c.also); addAll(created) }.toList()

    /** Playlist > Replay: type (none / auto / Xtream / Flussonic) and duration override. */
    private fun applyCatchupSettings(pl: Playlist, list: List<Channel>) {
        val type = App.prefs.plInt(pl.id, "cu_type", if (pl.type == Playlist.TYPE_XTREAM) 2 else 1)
        val days = App.prefs.plInt(pl.id, "cu_days", 0)
        for (c in list) {
            when (type) {
                0 -> { c.catchup = null; c.catchupDays = 0 }
                2 -> if (c.catchupDays > 0 || days > 0) c.catchup = if (pl.type == Playlist.TYPE_XTREAM) "xc" else c.catchup ?: "auto"
                3 -> if (c.catchupDays > 0 || days > 0) c.catchup = "flussonic"
            }
            if (type != 0 && days > 0 && c.catchup != null) c.catchupDays = days
        }
    }

    /** Channel options of the guide: name, group it was moved to, EPG channel chosen by hand. */
    private fun applyCustom(pl: Long, all: List<Channel>) {
        val trim = App.prefs.b("name_editor", false)
        val pre = if (trim) App.prefs.sv("name_prefixes").orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() } else emptyList()
        val suf = if (trim) App.prefs.sv("name_suffixes").orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() } else emptyList()
        // Appearance > TV guide > Clean channel names (Teluma addition): shown names only, keys and guide matching keep the playlist's
        val clean = App.prefs.b("clean_names", false)
        // the options of the whole playlist read at once (Custom.overrides), most kinds empty
        val o = Custom.overrides(pl)
        val names = o.names.takeIf { it.isNotEmpty() }; val groups = o.groups.takeIf { it.isNotEmpty() }; val epgs = o.epg.takeIf { it.isNotEmpty() }
        val offs = o.epgOffsets.takeIf { it.isNotEmpty() }; val groupOffs = o.groupEpgOffsets.takeIf { it.isNotEmpty() }
        for (c in all) {
            val own = names?.get(c.key)
            val base = if (clean) NameClean.clean(c.origName) else c.origName
            c.name = own ?: if (pre.isEmpty() && suf.isEmpty()) base else trimName(base, pre, suf)
            groups?.get(c.key)?.let { c.group = it; c.also = emptyList() }
            epgs?.get(c.key)?.let { c.epg = if (it == NO_GUIDE) "" else it }
            // channel options, else group options, else the playlist's tvg-shift
            c.epgOffset = (offs?.get(c.key) ?: 0).let { if (it != 0) it else groupOffs?.let { o -> c.groups.firstNotNullOfOrNull { g -> o[g] } } ?: 0 }
                .let { if (it != 0) it else c.opts?.shiftMin ?: 0 }
        }
    }

    /** Assign EPG > Unassign: what the channel's guide override says when the user wants none (not even a match by name) */
    const val NO_GUIDE = "-"

    /** Channel name editor: the prefixes and suffixes listed in the settings are cut off the names. */
    fun trimName(name: String, prefixes: List<String>, suffixes: List<String>): String {
        var n = name.trim()
        prefixes.firstOrNull { n.startsWith(it, ignoreCase = true) && n.length > it.length }?.let { n = n.substring(it.length).trim() }
        suffixes.firstOrNull { n.endsWith(it, ignoreCase = true) && n.length > it.length }?.let { n = n.substring(0, n.length - it.length).trim() }
        return n.ifEmpty { name }
    }

    /** Channels of one group in the order its options ask for (default: Appearance > TV guide > channel sorting). */
    private fun sortFor(pl: Long, key: String, inPlaylistOrder: List<Channel>): List<Channel> {
        val global = App.prefs.i("ch_sort", 0)
        return when (Custom.groupSort(pl, key)) {
            Custom.SORT_PLAYLIST -> inPlaylistOrder
            Custom.SORT_NAME -> byName(inPlaylistOrder)
            Custom.SORT_MANUAL -> {
                val pos = Custom.groupOrder(pl, key).withIndex().associate { it.value to it.index }
                if (pos.isEmpty()) inPlaylistOrder else inPlaylistOrder.sortedBy { pos[it.key] ?: Int.MAX_VALUE }
            }
            else -> when (global) {
                1 -> byName(inPlaylistOrder); 2 -> inPlaylistOrder.sortedBy { it.num }
                3 -> com.thoxy.teluma.feature.WatchTime.of(pl).let { t -> if (t.isEmpty()) inPlaylistOrder else inPlaylistOrder.sortedByDescending { t[it.key] ?: 0L } }
                else -> inPlaylistOrder
            }
        }
    }

    /** By lower-case name, stable; each name lowered once, not at every comparison. */
    private fun byName(l: List<Channel>): List<Channel> = l.map { it.name.lowercase() to it }.sortedBy { it.first }.map { it.second }

    private fun buildGroups(pl: Long, list: List<Channel>, all: List<Channel>, hid: Set<String>, created: List<String>, favOrder: List<String>, recent: List<String>, sort: Int = 0): List<Group> {
        val keyed = list.associateBy { it.key }
        val out = ArrayList<Group>()
        val p = App.prefs
        val s = App.app
        // the two categories first, favourites on top (order of the reference guide)
        if (p.b("cat_fav", true)) out += Group(s.getString(R.string.g_favorites), sortFor(pl, Group.KEY_FAV, favOrder.mapNotNull { keyed[it] }), Group.FAV, Group.KEY_FAV)
        if (p.b("cat_all", true)) {
            // group options of "All channels": the channels of hidden groups too
            val base = if (Custom.bool(pl, "all_hidden", false)) all.filter { "c:" + it.key !in hid } else list
            out += Group(s.getString(R.string.g_all_channels), sortFor(pl, Group.KEY_ALL, base), Group.ALL, Group.KEY_ALL)
        }
        out += Group(s.getString(R.string.recent), recent.mapNotNull { keyed[it] }.take(p.i("recent_count", 10)), Group.RECENT, Group.KEY_RECENT)
        val map = LinkedHashMap<String, MutableList<Channel>>()
        // the groups in the order of the channels filed under them, then those that only have channels of others
        for (c in list) if (c.also.isEmpty() || "g:${c.group}" !in hid) map.getOrPut(c.group) { ArrayList() }
        // a channel is in each of its groups, once (some panels send it several times, one for each)
        val there = HashSet<String>()
        for (c in list) if (c.also.isNotEmpty()) there += c.group + "\n" + c.key
        for (c in list) {
            map[c.group]?.add(c)
            for (g in c.also) if ("g:$g" !in hid && there.add(g + "\n" + c.key)) map.getOrPut(g) { ArrayList() }.add(c)
        }
        for (g in created) if ("g:$g" !in hid) map.getOrPut(g) { ArrayList() }
        val entries = when (sort) {
            2 -> map.entries.sortedBy { (Custom.groupName(pl, it.key) ?: it.key).lowercase() }
            // by hand: the saved order first, groups it does not know yet after it, as the playlist has them (stable sort)
            3 -> Custom.groupsOrder(pl).withIndex().associate { it.value to it.index }.let { pos -> map.entries.sortedBy { pos[it.key] ?: Int.MAX_VALUE } }
            else -> map.entries.toList()
        }
        for ((k, own) in entries) {
            // channels copied into the group come after its own
            val extra = Custom.groupExtra(pl, k).mapNotNull { keyed[it] }.filter { it !in own }
            var chans: List<Channel> = if (extra.isEmpty()) own else own + extra
            if (Custom.groupFavOnly(pl, k)) chans = chans.filter { it.fav }
            out += Group(Custom.groupName(pl, k) ?: if (p.b("clean_groups", false)) NameClean.group(k) else k, sortFor(pl, k, chans), 0, k, k in created)
        }
        return out
    }

    fun toggleFav(c: Channel) {
        c.fav = !c.fav
        val pl = plOf(c)
        val on = c.fav
        writes.execute { App.db.setFav(pl, c.key, on) }
        // the favourites of its playlist and those of "All playlists"
        groups = groups.map { g ->
            if (g.special != Group.FAV || (multi && g.pl != c.pl && g.pl != Group.ALL_PLAYLISTS)) g
            else Group(g.name, g.channels.toMutableList().also { l -> if (c.fav) l += c else l.remove(c) }, Group.FAV, g.key, pl = g.pl)
        }
        listeners.toList().forEach { it() }
    }

    fun markRecent(c: Channel) {
        val pl = plOf(c)
        writes.execute { App.db.touchRecent(pl, c.key) }
        val rec = groups.firstOrNull { it.special == Group.RECENT } ?: return
        val l = ArrayList<Channel>(rec.channels.size + 1)
        l += c; rec.channels.filterTo(l) { it !== c }
        groups = groups.map { if (it === rec) Group(it.name, l.take(App.prefs.i("recent_count", 10)), Group.RECENT, it.key, pl = it.pl) else it }
        com.thoxy.teluma.feature.HomeRows.schedule()
    }

    /** Player > "Clear": forgets the recently watched channels. */
    fun clearRecent() {
        val ids = if (multi) active.keys.toList() else listOfNotNull(playlist?.id)
        writes.execute { ids.forEach { App.db.clearRecent(it) } }
        groups = groups.map { if (it.special == Group.RECENT) Group(it.name, emptyList(), Group.RECENT, it.key, pl = it.pl) else it }
        com.thoxy.teluma.feature.HomeRows.schedule()
    }

    /** The number shown for a channel: its place in the list it is shown in (the reference counts 1…N in every group). */
    fun number(c: Channel, g: Group?): Int {
        val l = g?.channels?.takeIf { it.isNotEmpty() } ?: allGroup?.channels ?: channels
        val i = l.indexOfFirst { it === c || (it.key == c.key && it.pl == c.pl) }
        return if (i >= 0) i + 1 else (allGroup?.channels ?: channels).indexOfFirst { it === c || (it.key == c.key && it.pl == c.pl) } + 1
    }

    private fun setStatus(s: String?) {
        status = s
        App.main.post { statusListeners.toList().forEach { it() } }
    }

    /** An update asked for: its playlist, what it does, who is told at its end. */
    private class Req(val pl: Playlist, val guideOnly: Boolean, val epg: Boolean, val reload: Boolean, val done: List<(Throwable?) -> Unit>, val force: Boolean = false,
                      /** a trial playlist of the same account, whose lists are taken instead of downloaded (0: none) */
                      val from: Long = 0)

    /** the updates, one at a time; asked while one runs, they wait their turn ([SyncQueue]) */
    private val queue = SyncQueue<Req> { a, b -> Req(b.pl, a.guideOnly && b.guideOnly, a.epg || b.epg, a.reload || b.reload, a.done + b.done, a.force || b.force, if (b.from != 0L) b.from else a.from) }

    private fun enqueue(r: Req) {
        if (queue.offer("${r.pl.id}/${if (r.guideOnly) "g" else "p"}", r)) start(r)
    }

    private fun start(r: Req) {
        busy = true
        val end = { e: Throwable? ->
            r.done.forEach { it(e) }
            com.thoxy.teluma.feature.Journal.add("update", (if (r.guideOnly) "guide" else "playlist") + " of playlist ${r.pl.id} (type ${r.pl.type}): " + (e?.let { "${it.cause ?: it}" } ?: "done"))
            // the series to record: their airings as the guide has them now
            if (e == null) { com.thoxy.teluma.feature.SeriesRules.plan(); com.thoxy.teluma.feature.TeamGames.look() }
            // the next one waiting, if any
            val next = queue.done()
            if (next == null) busy = false else start(next.second)
        }
        // what is asked for a playlist deleted meanwhile is answered at once
        if (r.guideOnly) runEpgOnly(r.pl, r.force, end) else runSync(r.pl, r.epg, r.reload, r.from, end)
    }

    /**
     * Downloads the playlist (channels + VOD) then its EPG. Runs in the background, after the update running if one is.
     * [reload]: the lists in memory are read again afterwards (false for a refresh in the background, nothing shown).
     * [from]: a playlist just downloaded to try the same account: its lists are moved here, nothing is downloaded twice.
     */
    fun sync(pl: Playlist, epg: Boolean = true, reload: Boolean = true, from: Long = 0, onDone: ((Throwable?) -> Unit)? = null) {
        if (pl.isJellyfin) { syncJellyfin(pl, guide = epg, onDone = onDone); return }
        enqueue(Req(pl, false, epg, reload, listOfNotNull(onDone), from = from))
    }

    /**
     * An update of [pl] on this thread: its requests go with the playlist's user agent, and it gives way to the
     * interface and the player (reading a big list takes a whole core of a slow box). One step above Android's
     * "background" level, whose threads share a twentieth of the processor: the update would last for ever.
     */
    private fun <T> quietly(pl: Playlist, f: () -> T): T {
        val before = android.os.Process.getThreadPriority(android.os.Process.myTid())
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND + android.os.Process.THREAD_PRIORITY_MORE_FAVORABLE)
        // the thread goes back to the pool, where a zap may be the next to use it
        try { return com.thoxy.teluma.util.Http.syncing(com.thoxy.teluma.util.Http.uaFor(pl)) { f() } } finally { android.os.Process.setThreadPriority(before) }
    }

    private fun runSync(pl: Playlist, epg: Boolean, reload: Boolean, from: Long, onDone: (Throwable?) -> Unit) {
        App.sync.execute {
            var err: Throwable? = null
            // the lists were read again after the playlist step, and the guide step changed nothing they show
            var reloaded = false
            var guideChanged = false
            try {
                // every request of this update goes with this playlist's user agent, whatever playlist is on screen
                quietly(pl) {
                    Servers.refresh(pl)
                    if (from == 0L || !takeFrom(pl, from)) syncPlaylist(pl)
                    StreamLogin.learn(pl)
                    if (reload) { App.main.post { if (shown(pl.id)) load(playlist?.id ?: pl.id) }; reloaded = true }
                    if (epg) guideChanged = syncEpg(pl)
                    Unit
                }
            } catch (t: Throwable) {
                err = t
            } finally {
                setStatus(null)
                val again = err != null || !reloaded || guideChanged
                App.main.post {
                    // a job in the background, with no list loaded, loads none: it would make its playlist the primary one
                    if (again && (if (playlist == null) reload else shown(pl.id))) load(playlist?.id ?: pl.id)
                    onDone(err)
                }
            }
        }
    }

    /** the lists on screen show playlist [id] (the primary one, or one switched on beside it) */
    private fun shown(id: Long) = playlist == null || playlist?.id == id || id in active.keys

    /** Jellyfin servers being read: each one on its own, never behind (nor blocking) a playlist or guide update. */
    private val jellyfinBusy = java.util.Collections.synchronizedSet(HashSet<Long>())

    /**
     * Reads a Jellyfin server's library again, at once, whatever else is updating; nothing on the status line. The guide
     * of its live TV, when it has some, comes after, in the queue of the guides: asked for ([guide]), due (at a [start] of
     * the app too when the settings say so), or its channels are new.
     */
    fun syncJellyfin(pl: Playlist, guide: Boolean = false, start: Boolean = false, onDone: ((Throwable?) -> Unit)? = null) {
        if (!jellyfinBusy.add(pl.id)) { onDone?.invoke(null); return }
        App.sync.execute {
            var err: Throwable? = null
            val before = App.prefs.plStr(pl.id, "jf_tvsig")
            try {
                quietly(pl) { syncPlaylist(pl) }
            } catch (t: Throwable) {
                err = t
                android.util.Log.w("Teluma", "Jellyfin ${pl.id}: $t")
            } finally {
                jellyfinBusy.remove(pl.id)
                // every account is read at every start: the channel lists (tens of thousands of rows) are not read again
                // for it, unless it is the playlist on screen
                val lists = try { App.db.playlists() } catch (_: Throwable) { null }
                val newTv = App.prefs.plStr(pl.id, "jf_tvsig") != before
                val row = lists?.firstOrNull { it.id == pl.id }?.takeIf { it.hasTv && err == null }
                val now = System.currentTimeMillis()
                val due = row != null && (guide || newTv || SyncGuard.plan(now, now, row.epgUpdated, 1, App.prefs.epgHours, false, start && App.prefs.epgOnStart, false, true).second)
                App.main.post {
                    val cur = playlist
                    if (cur == null || cur.id == pl.id || lists == null || newTv || !refreshPlaylists(cur, lists)) cur?.let { load(it.id) } ?: load(pl.id)
                    if (due) syncEpgOnly(row!!) { e -> onDone?.invoke(if (guide) e else null) } else onDone?.invoke(err)
                }
            }
        }
    }

    /**
     * The guide alone. [force]: asked by the user (a button): downloaded whatever the server says of its file (a
     * "not modified" would answer a press with nothing).
     */
    fun syncEpgOnly(pl: Playlist, force: Boolean = false, onDone: ((Throwable?) -> Unit)? = null) = enqueue(Req(pl, true, true, true, listOfNotNull(onDone), force))

    private fun runEpgOnly(pl: Playlist, force: Boolean, onDone: (Throwable?) -> Unit) {
        App.sync.execute {
            var err: Throwable? = null
            var changed = false
            try { changed = quietly(pl) { syncEpg(pl, force) } } catch (t: Throwable) { err = t } finally {
                setStatus(null)
                // a guide the server says has not changed: the lists stay as they are
                val again = err != null || changed
                App.main.post { if (again && shown(pl.id) && playlist != null) load(playlist!!.id); onDone(err) }
            }
        }
    }

    /** The user's sentence for a download that could not be used; [t] is what went wrong. */
    private fun syncError(t: Throwable): Throwable = when {
        t is Xtream.BadAnswer && t.kind == Xtream.BadAnswer.AUTH -> IllegalStateException(App.app.getString(R.string.err_login), t)
        t is Xtream.BadAnswer -> IllegalStateException(App.app.getString(R.string.err_server_data), t)
        t is M3u.NotPlaylist || t is EmptyList -> IllegalStateException(App.app.getString(R.string.err_playlist_processing), t)
        else -> t
    }

    /**
     * What the account line of an Xtream / Stalker playlist warns of: ended, ending within a few days, or a status
     * other than Active. Null when all is well or nothing is known.
     */
    fun accountWarning(pl: Playlist, now: Long = System.currentTimeMillis()): String? {
        if (pl.type != Playlist.TYPE_XTREAM && pl.type != Playlist.TYPE_STALKER) return null
        val a = Account.of(pl.info, pl.type == Playlist.TYPE_XTREAM, now)
        val s = App.app
        return when (a.kind) {
            Account.EXPIRED -> a.expiry?.let { s.getString(R.string.acc_expired, Account.shown(it)) } ?: s.getString(R.string.acc_status, a.status ?: "Expired")
            Account.SOON -> a.expiry?.let { s.getString(R.string.acc_expires, Account.shown(it)) }
            Account.INACTIVE -> s.getString(R.string.acc_status, a.status ?: "")
            else -> null
        }
    }

    /** The download brought no channel while the playlist had some: nothing was replaced. */
    private class EmptyList : java.io.IOException("the update brought no channel: the last list is kept")

    /**
     * The lists of playlist [from] become those of [pl], the same account ([sync]); false when they cannot (not the same
     * account, a section missing that [pl] has): [pl] is then downloaded.
     */
    private fun takeFrom(pl: Playlist, from: Long): Boolean {
        val t = App.db.playlists().firstOrNull { it.id == from } ?: return false
        if (pl.isJellyfin || t.type != pl.type || t.url != pl.url || t.user != pl.user || t.pass != pl.pass || t.opts != pl.opts) return false
        val new = App.db.counts(from); val old = App.db.counts(pl.id)
        if (pl.withLive && !SyncGuard.mayReplace(new.first, old.first)) return false
        if (pl.withVod && !(SyncGuard.mayReplace(new.second, old.second) && SyncGuard.mayReplace(new.third, old.third))) return false
        // a portal's club too big for one download: the categories that came, the others at the next updates
        val next = App.prefs.plStr(from, "st_vod_at")
        val part = if (next.isEmpty()) null else PartialVod(next, emptyMap(), listOf(Vod.MOVIE, Vod.SERIES).associateWith { k -> App.db.vodGroups(from, k).mapTo(HashSet()) { it.first } })
        val w = App.db.Writer(pl.id, Triple(pl.type, pl.url, pl.user))
        try {
            w.begin()
            w.take(from)
            w.commit(live = pl.withLive, movies = pl.withVod, series = pl.withVod, dropLive = !pl.withLive, dropVod = !pl.withVod, part = part)
        } catch (e: Throwable) { w.abort(); throw e }
        App.prefs.takeLearnt(from, pl.id)
        if (pl.type == Playlist.TYPE_M3U) App.prefs.validators(m3uKey(t)).let { (etag, lastMod) -> App.prefs.setValidators(m3uKey(pl), etag, lastMod) }
        lockFromPlaylist(pl, App.prefs.plStr(from, "pl_locked").split('\n').filter { it.isNotEmpty() })
        pl.info = t.info
        pl.epgAuto = if (App.prefs.plBool(pl.id, "no_auto_epg", false)) "" else t.epgAuto
        pl.updated = t.updated
        if (!App.db.playlistSynced(pl)) throw SyncGuard.Gone()
        hideNewGroups(pl)
        return true
    }

    /** the name the validators of an M3U download are kept under */
    private fun m3uKey(pl: Playlist) = "m3u|${pl.id}|${pl.url}|${pl.opts}"

    private fun syncPlaylist(pl: Playlist) {
        val s = App.app
        if (!pl.isJellyfin) setStatus(s.getString(R.string.updating_playlist, pl.name))
        // the rows only go to the playlist this update started with (deleted or changed meanwhile: nothing is kept)
        val w = App.db.Writer(pl.id, Triple(pl.type, pl.url, pl.user))
        val x = pl.xtream
        val st = pl.stalker
        val (oldLive, oldMovies, oldSeries) = App.db.counts(pl.id)
        // a section may replace the old one (see [SyncGuard.mayReplace]): not with nothing, nor with a list cut to a
        // fraction (unless the next update brings the same: the provider's list did shrink)
        fun may(part: String, fresh: Int, old: Int): Boolean {
            val k = "refused_$part"
            val ok = SyncGuard.mayReplace(fresh, old, App.prefs.plInt(pl.id, k, -1))
            App.prefs.plPut(pl.id, k, if (ok) -1 else fresh)
            if (!ok) android.util.Log.w("Teluma", "playlist ${pl.id}: $part $fresh after $old, kept the old one")
            return ok
        }
        // live channels may replace the old ones; else the whole update stops, the old list kept
        fun liveOk() { if (pl.withLive && !may("live", w.channels, oldLive)) throw EmptyList() }
        // the account line was read in this update: an expired or blocked account explains a failure better than the failure
        var accountRead = false
        try {
            if (st != null) {
                try { pl.info = st.login() } catch (f: Stalker.Failure) { throw IllegalStateException(stalkerError(f)) }
                accountRead = true
                w.begin()
                if (pl.withLive) StalkerSync.live(st, w)
                liveOk()
                setStatus(s.getString(R.string.updating_vod, w.channels))
                // a portal may have no video club: what it had stays when this part fails
                var part: PartialVod? = null
                val vod = pl.withVod && try { part = StalkerSync.vod(st, w, App.prefs.plStr(pl.id, "st_vod_at")); true } catch (t: Throwable) { android.util.Log.w("Teluma", "Stalker VOD: $t"); false }
                // a club too big for one update: the categories read take their place, the others stay for the next ones
                w.commit(live = pl.withLive, movies = vod && (part != null || may("movies", w.movies, oldMovies)), series = vod && (part != null || may("series", w.series, oldSeries)),
                    dropLive = !pl.withLive, dropVod = !pl.withVod, part = part)
                if (vod) App.prefs.plPut(pl.id, "st_vod_at", part?.next ?: "")
            } else if (pl.isJellyfin) {
                w.begin()
                val got = JellyfinSync.sync(pl, w)
                pl.info = got.info
                // libraries that answer with nothing (a server starting up, its disks away) do not empty the catalogue; the
                // user leaving out every library of a kind does
                w.commit(live = got.fresh, movies = App.prefs.plStr(pl.id, "vcats0").isEmpty() || may("movies", w.movies, oldMovies),
                    series = App.prefs.plStr(pl.id, "vcats1").isEmpty() || may("series", w.series, oldSeries), dropLive = got.channels == 0 && oldLive > 0)
                if (got.channels >= 0) { App.prefs.plPut(pl.id, "jf_tv", got.channels); App.prefs.plPut(pl.id, "jf_tvsig", got.sig) }
            } else if (x != null) {
                pl.info = x.login()
                accountRead = true
                // what the panel said of itself: archive addresses in its time zone, the live format it allows
                App.prefs.plPut(pl.id, "xt_tz", x.serverZoneId ?: "")
                App.prefs.plPut(pl.id, "xt_allowed", x.allowedFormats.joinToString(","))
                x.zone = App.prefs.xtZone(pl.id)
                x.format = Xtream.pickFormat(App.prefs.xtFormat(pl.id), x.allowedFormats)
                w.begin()
                if (pl.withLive) x.syncLive(w, App.db.channelGroups(pl.id).size)
                liveOk()
                setStatus(s.getString(R.string.updating_vod, w.channels))
                // VOD is optional on some panels, and its calls fail more often (big answers): a part that fails
                // keeps what was there before, the parts that came complete are taken
                var movies = false; var series = false
                if (pl.withVod) {
                    movies = try { x.syncMovies(w, App.db.vodGroups(pl.id, Vod.MOVIE).size); true } catch (t: Throwable) { android.util.Log.w("Teluma", "Xtream movies: $t"); false }
                    series = try { x.syncSeries(w, App.db.vodGroups(pl.id, Vod.SERIES).size); true } catch (t: Throwable) { android.util.Log.w("Teluma", "Xtream series: $t"); false }
                    if (movies) App.prefs.plPut(pl.id, "vcats0", x.movieCats.joinToString("\n"))
                    if (series) App.prefs.plPut(pl.id, "vcats1", x.seriesCats.joinToString("\n"))
                }
                w.commit(live = pl.withLive, movies = movies && may("movies", w.movies, oldMovies), series = series && may("series", w.series, oldSeries),
                    dropLive = !pl.withLive, dropVod = !pl.withVod)
                // multiview screens and recordings stop at this number (data/Connections); an answer without it keeps
                // the one known
                Connections.store(pl.id, x.maxConnections)
                pl.epgAuto = x.epgUrl
            } else {
                // asked conditionally: a list the server says has not changed is neither downloaded nor written again
                val vkey = m3uKey(pl)
                val had = oldLive + oldMovies + oldSeries > 0
                val (etag, lastMod) = if (had) App.prefs.validators(vkey) else null to null
                var got: Pair<com.thoxy.teluma.util.Http.Fetched, M3u.Result>? = null
                // the films came whole (only the panel's answer may bring the channels without them)
                var films = true
                try {
                    val f = com.thoxy.teluma.util.Http.ifChanged(pl.url, etag, lastMod)
                    val body = f.body
                    if (body == null) {
                        android.util.Log.i("Teluma", "playlist ${pl.id}: not modified")
                        App.prefs.plPut(pl.id, "get_fail", 0)
                        m3uLimit(pl)
                        pl.updated = System.currentTimeMillis()
                        App.db.playlistSynced(pl)
                        return
                    }
                    w.begin()
                    // a VOD playlist (no TV channels) keeps every entry as a movie
                    w.vodOnly = !pl.withLive && pl.withVod
                    w.skipVod = !pl.withVod
                    w.skipLive = !pl.withLive && !w.vodOnly
                    w.episodesAsMovies = !M3U_SERIES
                    // relative addresses are read against where the list was served from (after its redirects: LIST-11)
                    val r = body.use { M3u.parse(it, w, pl.url, pl.name, landed = f.url) }
                    if (!w.skipLive) liveOk()
                    // nothing at all in a list that had something: an empty or foreign answer; or a list that ends on an
                    // entry without its address (cut short by the server)
                    if (w.channels + w.vods == 0 && had) throw EmptyList()
                    if (r.cut && had) throw EmptyList()
                    // numbers on some channels only: the playlist order stays the file's
                    if (r.chnoPartial && !w.skipLive) w.fileOrder()
                    got = f to r
                    App.prefs.plPut(pl.id, "get_fail", 0)
                } catch (t: Exception) {
                    films = fromPanel(pl, w, had) ?: throw t
                    android.util.Log.w("Teluma", "playlist ${pl.id}: its address fails ($t), read from the panel")
                    liveOk()
                }
                val moviesOk = pl.withVod && films && may("movies", w.movies, oldMovies)
                val seriesOk = pl.withVod && may("series", w.series, oldSeries)
                w.commit(live = pl.withLive, movies = moviesOk, series = seriesOk, dropLive = !pl.withLive, dropVod = !pl.withVod)
                val ownGuide = App.prefs.plBool(pl.id, "no_auto_epg", false)
                if (got != null) {
                    val (f, r) = got
                    // a part refused: the same file must be read again next time (no "not modified")
                    if (moviesOk == pl.withVod && seriesOk == pl.withVod) App.prefs.setValidators(vkey, f.etag, f.lastModified)
                    // the assistant's guide step decides the guide of the playlists it adds (the address offered there is url-tvg)
                    pl.epgAuto = if (ownGuide) "" else r.epgUrl
                    App.prefs.plPut(pl.id, "url_tvg", r.epgUrl)
                    lockFromPlaylist(pl, r.locked)
                    pl.info = s.getString(R.string.count_info, r.channels, r.vods)
                    m3uLimit(pl)
                } else {
                    // the list is read whole once it answers again; its guide address stays (a new playlist takes the panel's)
                    App.prefs.setValidators(vkey, null, null)
                    if (pl.epgAuto.isEmpty() && !ownGuide) pl.epgAuto = XtreamDetect.parse(pl.url)?.let { Xtream(it.server, it.user, it.pass).epgUrl }.orEmpty()
                    pl.info = s.getString(R.string.count_info, w.channels, w.vods)
                }
            }
        } catch (t: Throwable) {
            w.abort()
            if (t is SyncGuard.Gone) throw t
            if (accountRead) accountWarning(pl)?.let { throw IllegalStateException(it, t) }
            throw if (t is Stalker.Failure) IllegalStateException(stalkerError(t)) else syncError(t)
        }
        pl.updated = System.currentTimeMillis()
        if (!App.db.playlistSynced(pl)) throw SyncGuard.Gone()
        hideNewGroups(pl)
    }

    /**
     * The address of an M3U list fails: when it names an Xtream account that its panel still accepts, the panel's own
     * lists are written instead for this update, as the M3U list would give them ([PanelList]). Only the second time in a
     * row for a list there is already (a provider restarting is not worth it). Null: not done; else whether the films came too.
     */
    private fun fromPanel(pl: Playlist, w: Db.Writer, had: Boolean): Boolean? {
        if (!pl.withLive) return null
        val fails = App.prefs.plInt(pl.id, "get_fail", 0) + 1
        App.prefs.plPut(pl.id, "get_fail", fails)
        if (had && fails < 2) return null
        val a = XtreamDetect.parse(pl.url) ?: return null
        val login = XtreamDetect.login(pl.url) ?: return null
        val x = Xtream(a.server, a.user, a.pass, format = a.output ?: "ts")
        try {
            w.begin()
            w.skipLive = false; w.skipVod = !pl.withVod
            val rows = ArrayList<Xtream.LiveRow>()
            x.live(App.db.channelGroups(pl.id).size) { rows += it }
            for ((i, r) in PanelList.channels(rows, App.db.channels(pl.id), x::liveUrl).withIndex()) {
                val l = r.live; val k = r.known
                w.channel(i + 1, l.name, l.logo, l.group, r.url, l.epg, k?.catchup ?: l.catchup, k?.catchupDays?.takeIf { it > 0 } ?: l.catchupDays, k?.catchupSrc,
                    null, r.key, k?.opts?.encode(), k?.tvgName ?: l.name)
            }
        } catch (e: Exception) { android.util.Log.w("Teluma", "playlist ${pl.id}: the panel fails too: $e"); return null }
        learnt(pl, login)
        if (!pl.withVod) return true
        return try {
            val sample = App.db.filmSample(pl.id)
            x.syncMovies(w, App.db.vodGroups(pl.id, Vod.MOVIE).size) { sid, ext -> PanelList.film(sample, sid, ext) ?: x.movieUrl(sid, ext) }
            w.keepEpisodes()
            true
        } catch (e: Exception) { android.util.Log.w("Teluma", "playlist ${pl.id}: the panel's films: $e"); false }
    }

    /** What the login answer of an account says of it: how many streams it may play at once, the time zone of its archive. */
    private fun learnt(pl: Playlist, login: String?) {
        Connections.store(pl.id, login?.let { XtreamDetect.limitOf(it) })
        login?.let { XtreamDetect.zoneOf(it) }?.let { App.prefs.plPut(pl.id, "xt_tz", it) }
    }

    /**
     * An M3U address of an Xtream account (get.php?username=…, /playlist/U/P): the account's connection limit, and the
     * time zone its archive addresses are written in, are asked of its panel (at most once a day; silent when it fails:
     * what was known stays).
     */
    private fun m3uLimit(pl: Playlist) {
        val now = System.currentTimeMillis()
        val at = App.prefs.plStr(pl.id, "mc_at").toLongOrNull() ?: 0L
        if (now - at in 0 until 86_400_000L) return
        App.prefs.plPut(pl.id, "mc_at", now.toString())
        learnt(pl, XtreamDetect.login(pl.url) ?: StreamLogin.ask(pl))
    }

    /**
     * Channels the playlist puts behind the parental lock (parent-code, censored): locked the first time they are
     * seen, so that the user can still unlock them for good.
     */
    private fun lockFromPlaylist(pl: Playlist, keys: List<String>) {
        if (keys.isEmpty()) return
        val done = App.prefs.plStr(pl.id, "pl_locked").split('\n').toHashSet()
        val fresh = keys.filter { it !in done }
        for (k in fresh) App.db.setFlag(pl.id, "lock", "c:$k", true)
        if (fresh.isNotEmpty()) App.prefs.plPut(pl.id, "pl_locked", (done.filter { it.isNotEmpty() } + fresh).joinToString("\n"))
    }

    /**
     * Manage groups > "show newly added groups": with the switch off, the groups a refresh brings start hidden.
     * The groups seen at the previous refresh are kept per playlist and kind (0 TV, 1 movies, 2 series).
     */
    private fun hideNewGroups(pl: Playlist) {
        for (kind in 0..2) {
            val prefix = when (kind) { 0 -> "g:"; 1 -> "vg0:"; else -> "vg1:" }
            val names = if (kind == 0) App.db.channelGroups(pl.id)
            else App.db.vodGroups(pl.id, if (kind == 1) Vod.MOVIE else Vod.SERIES).map { it.first }
            val known = App.prefs.plStr(pl.id, "known_groups$kind")
            if (known.isNotEmpty() && !App.prefs.plBool(pl.id, "new_groups$kind", true)) {
                val seen = known.split('\n').toHashSet()
                names.filter { it !in seen }.forEach { App.db.setFlag(pl.id, "hide", prefix + it, true) }
            }
            // every group ever seen (bounded): one that is missing from a single update is not "new" when it comes back
            App.prefs.plPut(pl.id, "known_groups$kind", (known.split('\n').filter { it.isNotEmpty() } + names).distinct().takeLast(5000).joinToString("\n"))
        }
    }

    /** The reference's sentence for a playlist that cannot be read, followed by what the portal says when it says something. */
    private fun stalkerError(f: Stalker.Failure): String = when (f.code) {
        Stalker.Failure.AUTH -> App.app.getString(R.string.err_login)
        Stalker.Failure.LINK -> App.app.getString(R.string.err_server_data)
        else -> App.app.getString(R.string.err_playlist_processing)
    } + (f.detail?.let { "\n$it" } ?: "")

    /** Returns whether the guide (or what the lists read of it: EPG logos and ids) changed; false when the source has not. */
    private fun syncEpg(pl: Playlist, force: Boolean = false): Boolean {
        val sources = pl.epgSources()
        val portal = pl.stalker
        val jellyfin = pl.isJellyfin && pl.hasTv
        // an Xtream panel's own guide fills the channels its XMLTV left empty (only beside a source: none means no guide)
        val panel = pl.xtream?.takeIf { sources.isNotEmpty() && pl.withLive }
        // no source left: nothing of the old ones is kept
        if (sources.isEmpty() && portal == null && !jellyfin) { App.db.clearEpg(pl.id); return true }
        // a clock years behind (no network time yet) would keep the wrong days: the guide waits until the date is right
        if (!SyncGuard.clockPlausible(System.currentTimeMillis())) throw SyncGuard.ClockWrong()
        // the EPG channels chosen by hand (Assign EPG) are fetched too; only what matching needs is read
        val chosen = Custom.overrides(pl.id).epg
        // a channel the user said has no guide (Assign EPG > Unassign) is not matched again
        val chans = App.db.channelsForEpg(pl.id).filter { chosen[it.key] != NO_GUIDE }.onEach { c -> chosen[c.key]?.let { c.epg = it } }
        val st = Xmltv.State(chans)
        val now = System.currentTimeMillis()
        val back = maxOf(App.prefs.epgPastDays, chans.maxOfOrNull { it.catchupDays } ?: 0).coerceIn(1, 14) * 86_400_000L
        val ahead = App.prefs.epgDays * 86_400_000L
        // one XMLTV source (the usual case, often a big file): asked conditionally. Unchanged, with the same channels
        // and settings, it would give the same guide: nothing is downloaded or written again. An Xtream panel's too,
        // as long as its own guide had nothing to add (no validators are kept else)
        var single: com.thoxy.teluma.util.Http.Fetched? = null
        var vkey: String? = null
        if (sources.size == 1 && portal == null && !jellyfin) {
            var sig = 0
            for (c in chans) sig += (c.epg + '\u0001' + c.name + '\u0001' + c.tvgName).hashCode()
            vkey = SyncGuard.epgValidatorKey(pl.id, sources[0], App.prefs.epgPastDays, App.prefs.epgDays, App.prefs.srcOffset(sources[0]),
                App.prefs.epgDescriptions, chans.size, sig, App.db.hasProgrammes(pl.id))
            // a file whose later days were left out last time: once the window moved past them, it is read again
            val cutTo = App.prefs.text("cgto_" + vkey.hashCode()).toLongOrNull() ?: 0L
            val (etag, lastMod) = if (force || !SyncGuard.mayAskConditionally(now, ahead, cutTo)) null to null else App.prefs.validators(vkey)
            val f = com.thoxy.teluma.util.Http.ifChanged(sources[0], etag, lastMod)
            if (f.body == null) {
                android.util.Log.i("Teluma", "EPG ${SyncGuard.logName(sources[0])}: not modified")
                pl.epgUpdated = System.currentTimeMillis()
                App.db.guideSynced(pl)
                return false
            }
            single = f
        }
        // the rows only go to the playlist this update started with, as the lists do
        val w = App.db.EpgWriter(pl.id, Triple(pl.type, pl.url, pl.user))
        // the panel's own guide filled channels, or was to: it changes while the file does not
        var panelUsed = false
        var ok = 0
        var failed = 0
        var lastErr: Throwable? = null
        var cut = false
        try {
            w.begin()
            for ((i, src) in sources.withIndex()) {
                setStatus(App.app.getString(R.string.updating_epg, i + 1, sources.size + if (portal != null || jellyfin) 1 else 0))
                try {
                    val off = App.prefs.srcOffset(src)
                    val t0 = android.os.SystemClock.elapsedRealtime()
                    // Assign EPG names a source by its host, as the reference does
                    val host = runCatching { java.net.URI(src).host }.getOrNull() ?: src
                    // a source that fails (half-way, or unusable) takes back its rows and matches: its channels keep their old guide
                    val r = Xmltv.source(st, w) {
                        val r = (single?.body ?: com.thoxy.teluma.util.Http.stream(src)).use { Xmltv.parse(it, st, w, now - back, now + ahead, off * 60_000L, host) }
                        android.util.Log.i("Teluma", "EPG ${SyncGuard.logName(src)}: ${r.channels} channels, ${r.programmes} programmes, ${r.kept} kept, " +
                            "${android.os.SystemClock.elapsedRealtime() - t0} ms")
                        // an empty body, an error page or a guide without a single programme is no guide: the old one stays
                        if (!Xmltv.usable(r)) throw Xmltv.Empty()
                        r
                    }
                    ok++
                    // cut short by the server: its programmes are taken, but its channels keep what they had beyond them,
                    // and the file is asked for again next time (no "not modified" on a broken copy)
                    if (!r.complete) { failed++; android.util.Log.w("Teluma", "EPG ${SyncGuard.logName(src)}: cut short") }
                    if (r.cutAhead) cut = true
                } catch (t: Throwable) {
                    lastErr = t; failed++
                    android.util.Log.w("Teluma", "EPG ${SyncGuard.logName(src)}: $t")
                }
            }
            if (portal != null) {
                // the portal's own guide, for the channels no XMLTV source served
                setStatus(App.app.getString(R.string.updating_epg, sources.size + 1, sources.size + 1))
                try { StalkerSync.epg(portal, chans, st, w, now - back, now + ahead, now, App.prefs.epgDescriptions); ok++ } catch (t: Throwable) { lastErr = t; failed++ }
            }
            if (jellyfin) {
                setStatus(App.app.getString(R.string.updating_epg, sources.size + 1, sources.size + 1))
                try { JellyfinSync.epg(pl, chans, st, w, now - 3_600_000L, now + ahead, App.prefs.epgDescriptions); ok++ } catch (t: Throwable) { lastErr = JellyfinSync.friendly(t); failed++ }
            }
            if (panel != null) {
                try {
                    // asked from a few threads at once: each takes this update's user agent; no retry (a channel that
                    // does not answer stops the fill, it is not asked three times over)
                    val ua = com.thoxy.teluma.util.Http.ua()
                    val n = XtreamEpg.fill({ sid, full -> com.thoxy.teluma.util.Http.syncing(ua, retries = 0) { panel.channelEpg(sid, full) } }, chans, st, w, now - back, now + ahead, App.prefs.epgDescriptions)
                    android.util.Log.i("Teluma", "EPG of the Xtream panel: $n programmes")
                    if (n > 0) { ok++; panelUsed = true }
                } catch (t: Throwable) { panelUsed = true; android.util.Log.w("Teluma", "EPG of the Xtream panel: $t") }
            }
            if (ok == 0) throw lastErr ?: IllegalStateException("EPG")
            // a source that failed this time: its channels keep the programmes they had
            w.commit(st.updates, keepMissing = failed > 0, keepFrom = now - back)
            if (failed == 0) vkey?.let {
                App.prefs.setValidators(it, single?.etag?.takeIf { !panelUsed }, single?.lastModified?.takeIf { !panelUsed })
                App.prefs.setText("cgto_" + it.hashCode(), if (cut) (now + ahead).toString() else "")
            }
        } catch (t: Throwable) { w.abort(); throw t }
        pl.epgUpdated = System.currentTimeMillis()
        App.db.guideSynced(pl)
        return true
    }

    /**
     * Refreshes what is out of date (on app start): every playlist that is on, the one on screen first, each one's list
     * and guide as [SyncGuard.plan] says (they wait their turn in the queue).
     */
    fun autoSync() {
        // the Jellyfin servers that are on are read again at every start, at once, beside the playlist updates
        App.io.execute { activePlaylists().filter { it.isJellyfin }.forEach { jf -> App.main.post { syncJellyfin(jf, start = true) } } }
        // once the lists had time to load and the start is over
        App.main.postDelayed({ com.thoxy.teluma.feature.TraktImport.runDaily() }, 90_000)
        syncDue(5)
    }

    /**
     * A box that has not got the time from the network yet would find everything out of date, then again once its clock
     * is right: it is waited for a few minutes ([tries]), no more (some never get it, their lists still have to come).
     */
    private fun syncDue(tries: Int) {
        val now = System.currentTimeMillis()
        if (tries > 0 && !SyncGuard.clockPlausible(now)) { App.main.postDelayed({ syncDue(tries - 1) }, 60_000); return }
        val lists = (listOfNotNull(playlist) + activePlaylists()).distinctBy { it.id }.filter { !it.isJellyfin }
        for (pl in lists) {
            val (list, guide) = SyncGuard.plan(now, pl.updated, pl.epgUpdated, App.prefs.plHours(pl.id), App.prefs.epgHours, App.prefs.plOnStart(pl.id),
                App.prefs.epgOnStart, App.prefs.epgOnPlaylist, pl.epgSources().isNotEmpty() || pl.type == Playlist.TYPE_STALKER)
            if (list) sync(pl, epg = guide) else if (guide) syncEpgOnly(pl)
        }
    }

    // ---- URLs

    /** Live URL; udp:// and rtp:// multicast go through the UDP proxy (udpxy) when one is set. */
    fun liveUrl(c: Channel): String {
        val proxy = App.prefs.udpProxy.trim()
        val u = c.url
        if (proxy.isNotEmpty() && (u.startsWith("udp://") || u.startsWith("rtp://"))) {
            val addr = u.substringAfter("://").removePrefix("@")
            return "http://$proxy/${u.substringBefore("://")}/$addr"
        }
        // an Xtream channel that only played in the other format (.ts / .m3u8) the last time
        formatOf(c)?.let { return LiveFallback.withFormat(u, it) }
        return u
    }

    private fun formatKey(c: Channel) = "fmt_${plOf(c)}_${c.key}"
    /** The format ("ts" / "m3u8") an Xtream channel played in after its own failed; null = the playlist's. */
    fun formatOf(c: Channel): String? = App.prefs.sv(formatKey(c))
    /** Remembers the format [c] plays in; the playlist's own one forgets it. */
    fun rememberFormat(c: Channel, fmt: String) =
        App.prefs.setSv(formatKey(c), fmt.takeIf { it != LiveFallback.xtreamFormat(c.url) })

    /** True when the address is asked from the provider at the moment it is played (Stalker portal links). */
    fun isDeferred(url: String) = Stalker.isLink(url) || Jellyfin.isUrl(url)
    /** The address given for [url] is good for one opening: on an error a new one is asked. */
    fun singleUse(url: String) = Stalker.isLink(url) || Jellyfin.isLive(url)

    /**
     * The address to hand to a player, on the calling thread (network for a deferred one). [owner]: who plays it, as
     * [playing] will be told (a Jellyfin server keeps a live channel open for it until then).
     */
    fun resolveNow(url: String, pl: Playlist? = playlist, startMs: Long = 0, owner: Any = Stalker.PLAYER): String {
        if (Jellyfin.isUrl(url)) return JellyfinSync.resolve(url, startMs, owner)
        if (!Stalker.isLink(url)) return url
        val st = pl?.stalker ?: throw IllegalStateException(App.app.getString(R.string.err_server_data))
        return try { st.resolve(url) } catch (f: Stalker.Failure) { throw IllegalStateException(stalkerError(f)) }
    }

    /** The Stalker playlist a portal link belongs to: the one on screen, else one that is on. */
    private fun stalkerPlaylist() = playlist?.takeIf { it.stalker != null } ?: active.values.firstOrNull { it.stalker != null }

    /** What plays now ([url], null for nothing; [pl] its playlist when known): a portal stream keeps its box marked as on (Stalker watchdog). */
    fun playing(url: String?, pl: Playlist? = null) = playing(Stalker.PLAYER, url, pl)

    /** Same for another [owner] that plays on its own (a multiview tile, a recording); null [url] when it stops. */
    fun playing(owner: Any, url: String?, pl: Playlist?) {
        JellyfinSync.playing(owner, url)
        Stalker.watch(if (url != null && Stalker.isLink(url)) (pl?.takeIf { it.stalker != null } ?: stalkerPlaylist())?.stalker else null, owner)
    }

    /**
     * Same in the background; [done] runs on the UI thread with the address, or with the error. [pl]: the playlist the
     * link comes from when it is known (with two portals on, the other one would answer for another box).
     */
    fun resolve(url: String, startMs: Long = 0, pl: Playlist? = null, owner: Any = Stalker.PLAYER, done: (String?, Throwable?) -> Unit) {
        if (!isDeferred(url)) { done(url, null); return }
        // a portal link belongs to its own Stalker playlist; not known, the one that is on
        val pl = pl?.takeIf { it.stalker != null || Jellyfin.isUrl(url) } ?: stalkerPlaylist() ?: playlist
        App.sync.execute {
            val r = try { Result.success(resolveNow(url, pl, startMs, owner)) } catch (t: Throwable) { Result.failure(t) }
            App.main.post { done(r.getOrNull(), r.exceptionOrNull()) }
        }
    }

    /**
     * Movie (kind 0) or series categories with their counts, hidden ones left out: in the order of the server
     * (Xtream), else of the playlist; by name when Settings > playlist > group sorting says so.
     */
    fun vodCategories(pl: Playlist, kind: Int): List<Pair<String, Int>> {
        val k = if (kind == Vod.MOVIE) 0 else 1
        val hidden = App.db.flags(pl.id, "hide")
        val order = App.prefs.plStr(pl.id, "vcats$k").split('\n').withIndex().associate { it.value to it.index }
        val g = App.db.vodGroups(pl.id, kind).filter { "vg$k:" + it.first !in hidden && !Adult.hides(it.first) }
        return when (App.prefs.plInt(pl.id, if (k == 0) "gsort1" else "gsort2", 1)) {
            2 -> g.sortedBy { it.first.lowercase() }
            // by hand (Manage groups > Reorder groups), categories it does not know yet after it
            3 -> Custom.groupsOrder(pl.id, k + 1).withIndex().associate { it.value to it.index }.let { pos -> g.sortedBy { pos[it.first] ?: Int.MAX_VALUE } }
            else -> g.sortedBy { order[it.first] ?: Int.MAX_VALUE }   // stable: unknown categories keep the playlist order
        }
    }

    fun playlistOf(v: Vod): Playlist? = active[v.pl] ?: playlist
    /** id of the playlist what is kept of a title (resume point, My list, history) is filed under: its own */
    fun plOf(v: Vod): Long = if (v.pl != 0L) v.pl else playlist?.id ?: -1

    /**
     * The playlist a film's, an episode's or a catch-up's stream address [url] belongs to: the one on the same server
     * with the same login (its /user/pass/ path, or username=); null when none is clearly it (then no account is
     * counted: another list is never held to the limit of the one in use). Jellyfin: null (no limit there).
     */
    fun playlistForStream(url: String): Playlist? {
        if (Jellyfin.isUrl(url)) return null
        return active.values.firstOrNull { pl -> pl.type != Playlist.TYPE_JELLYFIN && com.thoxy.teluma.feature.link.Slots.streamOf(pl.url, pl.user, url, pl.pass) }
    }

    fun vodInfo(v: Vod): VodInfo? {
        if (Jellyfin.isUrl(v.url)) return JellyfinSync.vodInfo(v)
        val pl = playlistOf(v) ?: return null
        pl.stalker?.let { return it.vodInfo(v) }
        return if (v.sid != null) pl.xtream?.vodInfo(v.sid) else null
    }

    /** Seasons of an Xtream or Stalker series; null for M3U series, whose episodes are rows of the playlist. */
    fun seriesInfo(v: Vod): SeriesInfo? {
        if (Jellyfin.isUrl(v.url)) return if (v.kind == Vod.SERIES) JellyfinSync.seriesInfo(v) else null
        val pl = playlistOf(v) ?: return null
        if (v.kind != Vod.SERIES || v.sid == null) return null
        pl.stalker?.let { return it.seriesInfo(v) }
        return pl.xtream?.seriesInfo(v.sid)
    }

    /** The resume point a Jellyfin server keeps for this movie, merged into the local one (network; nothing for other sources). */
    fun pullProgress(v: Vod) { if (Jellyfin.isUrl(v.url)) JellyfinSync.pullProgress(v) }

    /** Archive URL of a past programme, or null when the channel has no catch-up. */
    fun catchupUrl(c: Channel, p: Program): String? = catchupUrls(c, p).firstOrNull()

    /** The same for a playlist that may not be on screen (a recording started by the system). */
    fun archiveUrls(pl: Playlist, c: Channel, p: Program): List<String> {
        val own = channel(pl.id, c.key)?.takeIf { it.pl == pl.id } ?: c.also { applyCatchupSettings(pl, listOf(it)) }
        return Catchup.urls(own, p, System.currentTimeMillis(), App.prefs.plInt(pl.id, "cu_offset", 0), pl.xtream, App.prefs.xtZone(pl.id) ?: java.util.TimeZone.getDefault())
    }

    /** Every plausible archive URL of a past programme, best first (empty when the channel has no catch-up). */
    fun catchupUrls(c: Channel, p: Program): List<String> =
        playlistOf(c).let { pl ->
            // an M3U list of an Xtream panel: the zone its account told at the last update, if it is one
            Catchup.urls(c, p, System.currentTimeMillis(), App.prefs.plInt(pl?.id ?: 0, "cu_offset", 0), pl?.xtream, pl?.let { App.prefs.xtZone(it.id) } ?: java.util.TimeZone.getDefault())
        }
}
