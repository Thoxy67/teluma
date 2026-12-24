package com.thoxy.teluma.bridge

import com.thoxy.teluma.App
import com.thoxy.teluma.bridge.Bridge.arg
import com.thoxy.teluma.data.Custom
import com.thoxy.teluma.data.Playlist
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.feature.Backup
import com.thoxy.teluma.ui.MainActivity
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Configuration: playlists (every type), their updates, the guide (sources, programmes, matches), favourites, hidden
 * and locked items, groups, raw prefs, backups, and the whole config as one document (export / apply).
 */
object Manage {
    /** what the bridge's syncs ended with, per playlist */
    val lastSync = java.util.concurrent.ConcurrentHashMap<Long, Map<String, Any?>>()

    fun pl(r: Bridge.Req, key: String = "id"): Playlist {
        val all = Repo.playlists()
        val q = r.str(key) ?: r.str("pl") ?: return Repo.playlist ?: all.firstOrNull() ?: throw Bridge.Fail("no_playlist", "no playlist", "pl.add")
        return all.firstOrNull { it.id.toString() == q } ?: all.firstOrNull { it.name.equals(q, true) }
            ?: throw Bridge.Fail("not_found", "no playlist '$q'", "playlists: " + all.joinToString { "${it.id}:${it.name}" })
    }

    private fun reload(id: Long? = null) {
        val l = CountDownLatch(1)
        App.main.post { Repo.load(id ?: Repo.playlist?.id ?: App.prefs.playlistId) { l.countDown() } }
        l.await(10, TimeUnit.SECONDS)
    }

    /** a text from the computer kept as a file of the app: an M3U or XMLTV given inline gets a file:// address */
    fun inlineFile(name: String, text: String, ext: String): String {
        val dir = java.io.File(App.app.filesDir, "bridge").apply { mkdirs() }
        val f = java.io.File(dir, name.replace(Regex("[^\\w.-]"), "_") + ext)
        f.writeText(text)
        return android.net.Uri.fromFile(f).toString()
    }

    /** Updates [pl] (and its guide when [epg]) and waits for the end: ok, error, how long, what it brought. */
    fun syncWait(pl: Playlist, epg: Boolean, epgOnly: Boolean, timeoutMs: Long): Map<String, Any?> {
        val t0 = System.currentTimeMillis()
        val l = CountDownLatch(1)
        var err: Throwable? = null
        App.main.post {
            val done: (Throwable?) -> Unit = { e -> err = e; l.countDown() }
            if (epgOnly) Repo.syncEpgOnly(pl, onDone = done) else Repo.sync(pl, epg = epg, onDone = done)
        }
        if (!l.await(timeoutMs, TimeUnit.MILLISECONDS)) throw Bridge.Fail("timeout", "update of '${pl.name}' still running after $timeoutMs ms", "sync {wait:false} then wait {expr:'sync.busy == false'}")
        val fresh = Repo.playlists().firstOrNull { it.id == pl.id } ?: pl
        val (c, m, s) = App.db.counts(pl.id)
        val res = linkedMapOf<String, Any?>("ok" to (err == null), "err" to err?.let { (it.message ?: it.toString()) + (it.cause?.let { c2 -> " <- $c2" } ?: "") },
            "ms" to System.currentTimeMillis() - t0, "ch" to c, "movies" to m, "series" to s, "epgCh" to App.db.epgChannelCount(pl.id), "info" to fresh.info.ifEmpty { null },
            "warn" to try { Repo.accountWarning(fresh) } catch (_: Throwable) { null })
        lastSync[pl.id] = res
        Events.event("syncResult", linkedMapOf("pl" to pl.id) + res)
        return res
    }

    // ---- prefs: raw keys of the stores, typed

    private fun store(name: String?) = App.app.getSharedPreferences(name ?: "teluma", 0)

    /** sets one raw pref; [type] b i l f s set, else the type of the value already there, else of [v] */
    fun setPref(storeName: String?, k: String, v: Any?, type: String?) {
        val p = store(storeName)
        val e = p.edit()
        if (v == null) { e.remove(k).commit(); return }
        val t = type ?: when (p.all[k]) { is Boolean -> "b"; is Int -> "i"; is Long -> "l"; is Float -> "f"; is Set<*> -> "set"; is String -> "s"; else -> when (v) { is Boolean -> "b"; is Long -> if (v in Int.MIN_VALUE..Int.MAX_VALUE) "i" else "l"; is Double -> "f"; is List<*> -> "set"; else -> "s" } }
        fun num() = (v as? Number) ?: v.toString().toDoubleOrNull() ?: throw Bridge.Fail("bad_value", "'$k' takes a number, not '$v'")
        when (t) {
            "b" -> e.putBoolean(k, when (v) { is Boolean -> v; is Number -> v.toInt() != 0; else -> v.toString().let { it == "true" || it == "1" || it == "on" } })
            "i" -> e.putInt(k, num().toInt())
            "l" -> e.putLong(k, num().toLong())
            "f" -> e.putFloat(k, num().toFloat())
            "set" -> e.putStringSet(k, (v as? List<*>)?.map { it.toString() }?.toSet() ?: v.toString().split(',').toSet())
            "s" -> e.putString(k, v.toString())
            else -> throw Bridge.Fail("bad_value", "type is one of b i l f s set, not '$t'")
        }
        e.commit()
    }

    /** the live side of a change: the lists, panels and player see it as after a change in Settings */
    fun applyLive(keys: Collection<String>) {
        App.main.post {
            val a = MainActivity.current ?: return@post
            when {
                keys.any { it in setOf("layout", "lang", "text_size", "hl_color", "bg_theme", "sel_color") } -> {
                    if ("lang" in keys) { if (com.thoxy.teluma.util.Lang.set(a, App.prefs.language)) a.recreate() }
                    else a.restartUi()
                }
                keys.any { it == "engine" || it == "mpv_hw" || it.startsWith("sw_") || it == "tunneling" || it == "passthrough" || it == "surround" } -> a.resetEngine()
            }
            Repo.reload { a.refreshPanels() }
        }
    }

    /** The device's secrets as they are now, whatever they are called where they show: what the network's answers never hold ([Mask.all]). */
    private fun secrets(): List<String> {
        val out = ArrayList<String>()
        for (p in Repo.playlists()) {
            out += p.pass
            // a portal's options and a server's sign-in are several values packed in one
            out += p.pass.split(Regex("[^A-Za-z0-9]+")).filter { it.length >= 8 }
            if (p.type != Playlist.TYPE_JELLYFIN) out += p.user
            com.thoxy.teluma.feature.link.Slots.credentials(p.url, p.user, p.pass)?.let { out += it.first; out += it.second }
        }
        for (s in com.thoxy.teluma.feature.NetStorage.all()) { out += s.password; out += s.user }
        for (name in listOf("teluma", "teluma_custom")) for ((k, v) in store(name).all) if (v is String && Mask.isSecretKey(k)) out += v
        out += com.thoxy.teluma.data.Secrets.text("link_code")
        com.thoxy.teluma.feature.link.Link.code?.let { out += com.thoxy.teluma.feature.link.Link.display(it) }
        return out
    }

    fun register() {
        Bridge.secrets = ::secrets
        Bridge.command("pref.get", "raw prefs: one key, or those starting with prefix (store 'teluma' by default; 'teluma_custom' holds channel/group options)",
            arg("key", "string", "a key"), arg("prefix", "string", "keys starting with it"), arg("store", "string", "teluma|teluma_custom"), arg("reveal", "bool", "secrets in clear (adb only)")) { r ->
            // the other stores hold the network storage's passwords and this device's keys
            if (!r.trusted && r.str("store") !in setOf(null, "teluma", "teluma_custom")) throw Bridge.Fail("adb_only", "that store is only read over adb")
            val all = store(r.str("store")).all
            val k = r.str("key")
            if (k != null) linkedMapOf("key" to k, "v" to Mask.pref(k, all[k].let { if (it is Set<*>) it.toList() else it }, r.reveal), "set" to all.containsKey(k))
            else all.filterKeys { it.startsWith(r.str("prefix") ?: "") }.toSortedMap().mapValues { (kk, v) -> Mask.pref(kk, if (v is Set<*>) v.toList() else v, r.reveal) }
        }
        Bridge.command("pref.set", "sets raw prefs and applies them live (lists reloaded, engine reset, UI rebuilt for layout/theme/language). values: {key: value|null}",
            arg("values", "object", "{key: value}; null removes", true), arg("type", "string", "b i l f s set (default: the type there)"), arg("store", "string", "teluma|teluma_custom")) { r ->
            val vals = r.map("values") ?: throw Bridge.Fail("bad_args", "values is an object")
            for ((k, v) in vals) setPref(r.str("store"), k, v, r.str("type"))
            applyLive(vals.keys)
            linkedMapOf("set" to vals.keys)
        }

        // ---- playlists
        Bridge.command("pl.list", "the playlists (= state field playlists)", arg("reveal", "bool", "secrets in clear (adb only)")) { r -> Repo.sortPlaylists(Repo.playlists()).map { Providers.playlistJson(it, r.reveal) } }
        Bridge.command("pl.add", "adds a playlist of any type (directly; the wizard command drives the real wizard), turns it on, and syncs it (wait=true: until done)",
            arg("type", "string", "m3u (url or text), xtream (url=server, user, pass), stalker (url=portal, user=MAC, pass=packed options), jellyfin (url, user, pass=packed account)"),
            arg("name", "string", "name (default: from the url)"), arg("url", "string", "address (http, file://, content://)"), arg("text", "string", "M3U given inline (kept as a file of the app)"),
            arg("user", "string", ""), arg("pass", "string", ""), arg("epg", "string", "extra XMLTV addresses (spaces)"), arg("live", "bool", "channels (default true)"), arg("vod", "bool", "films/series (default true)"),
            arg("primary", "bool", "make it the current playlist (default true)"), arg("sync", "bool", "update it now (default true)"), arg("wait", "bool", "wait for the update (default true)"),
            arg("limit", "int", "simultaneous connections set by hand (0 no limit)"), arg("timeout", "ms", "default 180000")) { r ->
            val type = Providers.typeOf(r.str("type") ?: "m3u")
            val name = r.str("name") ?: r.str("url")?.substringAfterLast('/')?.substringBefore('?')?.ifEmpty { null } ?: "bridge"
            val url = r.str("url") ?: r.str("text")?.let { inlineFile(name, it, ".m3u") } ?: throw Bridge.Fail("bad_args", "pl.add needs url or text")
            val opts = (if (r.bool("live") != false) Playlist.OPT_LIVE else 0) or (if (r.bool("vod") != false) Playlist.OPT_VOD else 0)
            val id = App.db.addPlaylist(name, type, url, r.str("user") ?: "", r.str("pass") ?: "", r.str("epg") ?: "", opts)
            r.int("limit")?.let { com.thoxy.teluma.data.Connections.setHand(id, it.takeIf { n -> n >= 0 }) }
            App.prefs.enabledPlaylists = App.prefs.enabledPlaylists + id
            if (r.bool("primary") != false || Repo.playlist == null) App.prefs.playlistId = id
            reload(if (r.bool("primary") != false) id else null)
            val pl = Repo.playlists().first { it.id == id }
            val res = linkedMapOf<String, Any?>("id" to id)
            if (r.bool("sync") != false) {
                if (r.bool("wait") != false) res["sync"] = syncWait(pl, epg = true, epgOnly = false, timeoutMs = r.long("timeout") ?: 180_000)
                else App.main.post { Repo.sync(pl) }
            }
            App.main.post { MainActivity.current?.let { a -> if (a.top is com.thoxy.teluma.ui.WelcomeScreen || a.top is com.thoxy.teluma.ui.TermsScreen) { App.prefs.termsAccepted = true; a.restartUi() } } }
            res
        }
        Bridge.command("pl.edit", "changes a playlist: name, url, user, pass, live/vod, epg (its own XMLTV addresses), limit, and per-playlist prefs {hours, on_start, xt_format, cu_type, cu_days, ...}",
            arg("id", "string", "id or name", true), arg("name", "string", ""), arg("url", "string", ""), arg("user", "string", ""), arg("pass", "string", ""),
            arg("live", "bool", ""), arg("vod", "bool", ""), arg("epg", "string", "its XMLTV addresses (replaces)"), arg("limit", "int", "simultaneous connections set by hand: 0 no limit, -1 removes"), arg("prefs", "object", "per-playlist prefs: key -> value (stored as <key>_<id>)")) { r ->
            val pl = pl(r)
            if (r.has("name") || r.has("epg")) { r.str("name")?.let { pl.name = it }; r.str("epg")?.let { pl.epg = it }; App.db.setPlaylistUser(pl) }
            if (r.has("url") || r.has("user") || r.has("pass") || r.has("live") || r.has("vod")) {
                val opts = (if (r.bool("live") ?: pl.withLive) Playlist.OPT_LIVE else 0) or (if (r.bool("vod") ?: pl.withVod) Playlist.OPT_VOD else 0)
                App.db.updatePlaylistLogin(pl.id, r.str("url") ?: pl.url, r.str("user") ?: pl.user, r.str("pass") ?: pl.pass, opts)
            }
            r.int("limit")?.let { com.thoxy.teluma.data.Connections.setHand(pl.id, it.takeIf { n -> n >= 0 }) }
            r.map("prefs")?.forEach { (k, v) -> setPref(null, "${k}_${pl.id}", v, null) }
            reload()
            Providers.playlistJson(Repo.playlists().first { it.id == pl.id }, r.reveal)
        }
        Bridge.command("pl.remove", "deletes a playlist and its data (refused on the released package)", arg("id", "string", "id or name", true)) { r ->
            BridgeMain.destructiveAllowed()
            val pl = pl(r)
            App.db.deletePlaylist(pl.id)
            App.prefs.enabledPlaylists = App.prefs.enabledPlaylists - pl.id
            val left = Repo.playlists()
            if (App.prefs.playlistId == pl.id) App.prefs.playlistId = left.firstOrNull()?.id ?: -1
            reload(left.firstOrNull()?.id ?: -1)
            if (left.isEmpty()) App.main.post { MainActivity.current?.restartUi() }
            linkedMapOf("removed" to pl.id, "left" to left.size)
        }
        Bridge.command("pl.select", "the playlists that are on, the primary one, the order (by hand)",
            arg("primary", "string", "id or name"), arg("on", "list", "ids turned on"), arg("off", "list", "ids turned off"), arg("order", "list", "ids in the order wanted (sorting by hand)")) { r ->
            val all = Repo.playlists()
            fun id(x: String) = (all.firstOrNull { it.id.toString() == x } ?: all.firstOrNull { it.name.equals(x, true) })?.id ?: throw Bridge.Fail("not_found", "no playlist '$x'")
            r.list("on")?.let { l -> App.prefs.enabledPlaylists = App.prefs.enabledPlaylists + l.map(::id) }
            r.list("off")?.let { l -> App.prefs.enabledPlaylists = App.prefs.enabledPlaylists - l.map(::id).toSet() }
            r.list("order")?.let { l -> App.prefs.playlistSort = 1; App.prefs.playlistOrder = l.map(::id) }
            r.str("primary")?.let { App.prefs.playlistId = id(it) }
            reload(App.prefs.playlistId)
            linkedMapOf("primary" to App.prefs.playlistId, "on" to Repo.active.keys)
        }
        Bridge.command("sync", "updates a playlist (and its guide) or only its guide, waiting for the result by default",
            arg("id", "string", "id or name (default: the current one)"), arg("epg", "bool", "the guide too (default true)"), arg("epgOnly", "bool", "only the guide"),
            arg("wait", "bool", "default true"), arg("timeout", "ms", "default 180000"), arg("all", "bool", "every playlist that is on, one after the other")) { r ->
            val lists = if (r.bool("all") == true) Repo.activePlaylists() else listOf(pl(r))
            if (r.bool("wait") == false) { App.main.post { lists.firstOrNull()?.let { if (r.bool("epgOnly") == true) Repo.syncEpgOnly(it) else Repo.sync(it, epg = r.bool("epg") != false) } }; mapOf("started" to lists.map { it.id }) }
            else lists.associate { it.id.toString() to syncWait(it, r.bool("epg") != false, r.bool("epgOnly") == true, r.long("timeout") ?: 180_000) }
        }

        // ---- what a playlist holds
        Bridge.command("pl.channels", "channels of the lists (or of one playlist): filter by text and group; compact rows [num, key, name, group, epg id, flags]",
            arg("q", "string", "name contains"), arg("group", "string", "group name"), arg("id", "string", "playlist id or name (default: the lists shown)"), arg("n", "int", "limit (default 50)"), arg("from", "int", "skip")) { r ->
            val list: List<com.thoxy.teluma.data.Channel> = if (r.has("id") || r.has("pl")) { val p = pl(r); Repo.channels.filter { it.pl == p.id }.ifEmpty { App.db.channels(p.id) } }
                else Ui.main { Repo.allGroup?.channels?.ifEmpty { null } ?: Repo.channels }
            val g = r.str("group")
            val f = list.withIndex().filter { (_, c) -> (r.str("q")?.let { c.name.contains(it, true) } ?: true) && (g == null || c.group.equals(g, true)) }
            linkedMapOf("total" to list.size, "match" to f.size, "cols" to "num,key,name,group,epg,flags",
                "rows" to f.drop(r.int("from") ?: 0).take(r.int("n") ?: 50).map { (i, c) ->
                    listOf(i + 1, c.key, c.name, c.group, c.epg.ifEmpty { null }, listOfNotNull("fav".takeIf { c.fav }, "cu".takeIf { c.catchup != null }, "lock".takeIf { Repo.lockedRaw(c) }).joinToString(",").ifEmpty { null })
                })
        }
        Bridge.command("pl.groups", "the groups of the lists, with their counts and keys") { _ ->
            Ui.main { Repo.groups.map { g -> listOfNotNull(g.name, g.channels.size, g.key, if (g.isHeader) "header" else if (g.special != 0) "special" else null) } }
        }
        Bridge.command("pl.vod", "films / series of a playlist: filter by text", arg("q", "string", "text"), arg("id", "string", "playlist"), arg("n", "int", "default 30")) { r ->
            val p = pl(r)
            App.db.searchVod(p.id, r.str("q") ?: "", r.int("n") ?: 30).map { v -> listOfNotNull(v.id, if (v.kind == com.thoxy.teluma.data.Vod.MOVIE) "movie" else "series", v.name, v.group) }
        }
        Bridge.command("fav", "favourite on/off for channels", arg("ch", "list", "keys/names", true), arg("on", "bool", "default true")) { r ->
            Ui.main { val cs = r.list("ch")!!.map { Commands.findChannel(it) }; Repo.setFavsNow(cs, r.bool("on") != false); cs.map { it.key } }
        }
        Bridge.command("flag", "hides or locks channels ('c:<key>') or groups ('g:<group>') as the guide's options do", arg("kind", "string", "hide|lock", true), arg("items", "list", "c:key / g:group", true), arg("on", "bool", "default true")) { r ->
            val kind = r.need("kind"); val on = r.bool("on") != false
            Ui.main { for (it in r.list("items")!!) Repo.setFlagNow(kind, it, on) }
            reload(); linkedMapOf("hidden" to Repo.hidden.size, "locked" to Repo.locked.size)
        }
        Bridge.command("groups.order", "orders the groups of a playlist by hand", arg("keys", "list", "group keys in order", true), arg("id", "string", "playlist")) { r ->
            val p = pl(r); Custom.setGroupsOrder(p.id, 0, r.list("keys")!!); App.prefs.plPut(p.id, "gsort0", 3); reload(); Ui.main { Repo.groups.map { it.name } }
        }
        Bridge.command("parental", "parental control: on/off, PIN, what it guards (settings, playlists, epg...), locks",
            arg("on", "bool", ""), arg("pin", "string", "4 digits ('' removes)"), arg("guard", "object", "{settings, playlists, epg, channelOpts, groupOpts, onlyChannels: bool}"), arg("unlocked", "bool", "this session unlocked")) { r ->
            val p = App.prefs
            r.bool("on")?.let { p.parental = it }
            r.str("pin")?.let { p.pin = it }
            r.map("guard")?.forEach { (k, v) ->
                val b = v == true || v == "true"
                when (k) { "settings" -> p.pinSettings = b; "playlists" -> p.pinPlaylists = b; "epg" -> p.pinEpg = b; "channelOpts" -> p.pinChannelOpts = b; "groupOpts" -> p.pinGroupOpts = b; "onlyChannels" -> p.pinOnlyChannels = b
                    else -> throw Bridge.Fail("bad_args", "no guard '$k'") }
            }
            r.bool("unlocked")?.let { Repo.unlocked = it }
            reload()
            linkedMapOf("on" to p.parental, "pin" to Mask.hide(p.pin), "settings" to p.pinSettings, "playlists" to p.pinPlaylists, "epg" to p.pinEpg, "locked" to Repo.locked.size, "unlocked" to Repo.unlocked)
        }

        // ---- the guide
        Bridge.command("epg.sources", "the guide sources: of a playlist (its own + assigned) or all of them; add / remove / set (url or inline XMLTV text)",
            arg("id", "string", "playlist"), arg("add", "string", "an XMLTV address to assign"), arg("text", "string", "XMLTV given inline (kept as a file)"), arg("remove", "string", "an address to unassign"), arg("set", "list", "the assigned addresses (replaces)")) { r ->
            val p = pl(r)
            var l = p.userSources()
            r.str("text")?.let { l = l + inlineFile("epg_${p.id}_${System.currentTimeMillis() % 100000}", it, ".xml") }
            r.str("add")?.let { l = l + it }
            r.str("remove")?.let { x -> l = l.filter { it != x } }
            r.list("set")?.let { l = it }
            if (l != p.userSources()) { p.epg = l.distinct().joinToString(" "); App.db.setPlaylistUser(p); App.prefs.epgPool = App.prefs.epgPool + l; reload() }
            val fresh = Repo.playlists().first { it.id == p.id }
            linkedMapOf("pl" to p.id, "assigned" to fresh.userSources().map { Mask.url(it, r.reveal) }, "auto" to fresh.autoSources().map { Mask.url(it, r.reveal) }, "used" to fresh.epgSources().map { Mask.url(it, r.reveal) },
                "pool" to App.prefs.epgPool.map { Mask.url(it, r.reveal) })
        }
        Bridge.command("epg.programs", "the programmes of a channel in a time window (default: now -1 h .. +6 h); times in epoch ms and local HH:mm",
            arg("ch", "string", "channel key, name or number", true), arg("from", "int", "epoch ms"), arg("to", "int", "epoch ms"), arg("hours", "int", "window length from 'from' (default 7)")) { r ->
            val c = Ui.main { Commands.findChannel(r.need("ch")) }
            val now = System.currentTimeMillis()
            val from = r.long("from") ?: (now - 3_600_000); val to = r.long("to") ?: (from + (r.long("hours") ?: 7) * 3_600_000)
            val pl = if (c.pl != 0L) c.pl else Repo.playlist?.id ?: 0
            val fmt = java.text.SimpleDateFormat("EEE HH:mm", java.util.Locale.ROOT)
            val progs = if (c.epg.isEmpty()) emptyList() else App.db.programs(pl, listOf(c.epg), from, to)[c.epg].orEmpty()
            linkedMapOf("ch" to c.key, "epg" to c.epg.ifEmpty { null }, "offsetMin" to c.epgOffset.takeIf { it != 0 }, "n" to progs.size,
                "rows" to progs.map { listOf(it.start, it.stop, fmt.format(java.util.Date(it.start)) + "-" + fmt.format(java.util.Date(it.stop)).substringAfter(' '), it.title) })
        }
        Bridge.command("epg.match", "how each channel finds its guide: manual (assigned by hand), id (its guide id has programmes), missing (an id without programmes), none",
            arg("q", "string", "name contains"), arg("status", "string", "only that status"), arg("n", "int", "default 50")) { r ->
            val list = Ui.main { Repo.channels.toList() }
            val have = HashMap<Long, Set<String>>()
            fun has(pl: Long, id: String) = id in have.getOrPut(pl) { App.db.epgChannels(pl).toHashSet() }
            val rows = list.filter { r.str("q")?.let { q -> it.name.contains(q, true) } ?: true }.map { c ->
                val pl = if (c.pl != 0L) c.pl else Repo.playlist?.id ?: 0
                val st = when { Custom.channelEpg(pl, c.key) != null -> "manual"; c.epg.isEmpty() -> "none"; has(pl, c.epg) -> "id"; else -> "missing" }
                listOf(c.key, c.name, c.epg.ifEmpty { null }, st)
            }.filter { r.str("status")?.let { s -> it[3] == s } ?: true }
            linkedMapOf("counts" to rows.groupingBy { it[3] as String }.eachCount(), "cols" to "key,name,epg,status", "rows" to rows.take(r.int("n") ?: 50))
        }
        Bridge.command("epg.assign", "gives a channel a guide id by hand (null/'' removes it), as the channel's options do", arg("ch", "string", "channel", true), arg("epg", "string", "XMLTV channel id; empty removes")) { r ->
            val c = Ui.main { Commands.findChannel(r.need("ch")) }
            val pl = if (c.pl != 0L) c.pl else Repo.playlist?.id ?: 0
            Custom.put(pl, "ce:${c.key}", r.str("epg")?.lowercase()?.ifEmpty { null })
            reload(); App.main.post { com.thoxy.teluma.data.Epg.clear() }
            linkedMapOf("ch" to c.key, "epg" to Custom.channelEpg(pl, c.key))
        }
        Bridge.command("epg.clear", "empties the guide of a playlist (programmes) and the guide cache in memory", arg("id", "string", "playlist")) { r ->
            BridgeMain.destructiveAllowed()
            val p = pl(r); App.db.clearEpg(p.id); App.main.post { com.thoxy.teluma.data.Epg.clear() }; reload(); linkedMapOf("cleared" to p.id)
        }

        // ---- backup and the whole config
        Bridge.command("backup.export", "the app's backup (Settings > Backup) as JSON; secrets masked unless reveal", arg("reveal", "bool", "adb only")) { r ->
            val o = Json.parse(Backup.write(App.app)) as Map<*, *>
            if (r.reveal) o else maskBackup(o)
        }
        Bridge.command("backup.import", "restores a backup JSON (replaces everything; refused on the released package)", arg("json", "object|string", "the backup", true)) { r ->
            BridgeMain.destructiveAllowed()
            val text = r.args["json"].let { if (it is String) it else Json.write(it) }
            Backup.read(App.app, text)
            reload(App.prefs.playlistId); App.main.post { MainActivity.current?.restartUi() }
            linkedMapOf("restored" to true, "playlists" to Repo.playlists().size)
        }
        Bridge.command("config.export", "the whole config as one document: prefs (both stores), playlists, guide sources, linked devices; secrets masked unless reveal", arg("reveal", "bool", "adb only")) { r ->
            linkedMapOf(
                "pkg" to App.app.packageName,
                "prefs" to store("teluma").all.toSortedMap().mapValues { (k, v) -> Mask.pref(k, if (v is Set<*>) v.toList() else v, r.reveal) },
                "custom" to store("teluma_custom").all.toSortedMap().mapValues { (k, v) -> Mask.pref(k, if (v is Set<*>) v.toList() else v, r.reveal) },
                "playlists" to Repo.sortPlaylists(Repo.playlists()).map { linkedMapOf("type" to Providers.typeName(it.type), "name" to it.name, "url" to Mask.url(it.url, r.reveal),
                    "user" to (if (r.reveal || it.type != Playlist.TYPE_XTREAM) it.user else Mask.hide(it.user)), "pass" to (if (r.reveal) it.pass else Mask.hide(it.pass)),
                    "epg" to it.epg.ifEmpty { null }, "live" to it.withLive, "vod" to it.withVod, "id" to it.id) },
                "options" to Options.values(r.reveal),
            )
        }
        Bridge.command("config.apply", "puts the app in a given state in one call: {reset, prefs:{k:v}, custom:{k:v}, options:{key:v}, playlists:[pl.add args], sync}. reset wipes playlists and prefs first (refused on the released package)",
            arg("config", "object", "the profile", true)) { r -> apply(r.map("config") ?: throw Bridge.Fail("bad_args", "config is an object"), r) }
    }

    @Suppress("UNCHECKED_CAST")
    private fun maskBackup(o: Map<*, *>): Map<*, *> {
        val tables = (o["tables"] as? Map<String, Any?>)?.toMutableMap() ?: return o
        tables["playlist"] = (tables["playlist"] as? List<Map<String, Any?>>)?.map { row -> row.toMutableMap().also { m -> m["pass"] = Mask.hide(m["pass"] as? String); m["url"] = Mask.url(m["url"] as? String) } }
        val prefs = (o["prefs"] as? Map<String, Any?>)?.mapValues { (_, a) -> (a as? List<List<Any?>>)?.map { e -> if (e.size == 3 && e[0] is String && Mask.isSecretKey(e[0] as String) && e[2] is String) listOf(e[0], e[1], Mask.hide(e[2] as String)) else e } }
        return o.toMutableMap().also { it["tables"] = tables; it["prefs"] = prefs }
    }

    /** config.apply: the profile's parts in order (reset, prefs, options, playlists, sync) */
    @Suppress("UNCHECKED_CAST")
    fun apply(cfg: Map<String, Any?>, r: Bridge.Req): Map<String, Any?> {
        val out = linkedMapOf<String, Any?>()
        if (cfg["reset"] == true) {
            BridgeMain.destructiveAllowed()
            for (p in Repo.playlists()) App.db.deletePlaylist(p.id)
            val keep = store("teluma").all.filterKeys { it == "terms_v" || it == "link_id" }
            store("teluma").edit().clear().commit(); store("teluma_custom").edit().clear().commit()
            for ((k, v) in keep) setPref(null, k, v, null)
            // (kept in a file of their own, Secrets)
            App.main.post { com.thoxy.teluma.feature.link.Link.leave() }
            out["reset"] = true
        }
        (cfg["prefs"] as? Map<String, Any?>)?.let { m -> for ((k, v) in m) setPref(null, k, v, null); out["prefs"] = m.size }
        (cfg["custom"] as? Map<String, Any?>)?.let { m -> for ((k, v) in m) setPref("teluma_custom", k, v, null); out["custom"] = m.size }
        (cfg["options"] as? Map<String, Any?>)?.let { m -> out["options"] = Options.set(m, r) }
        if (cfg["terms"] != false) App.prefs.termsAccepted = true
        (cfg["playlists"] as? List<Map<String, Any?>>)?.let { l ->
            out["playlists"] = l.map { a -> Bridge.call(Bridge.Req("pl.add", a + mapOf("sync" to (a["sync"] ?: cfg["sync"] ?: true)), r.trusted)) }
        }
        reload(App.prefs.playlistId)
        App.main.post { MainActivity.current?.restartUi() }
        out["state"] = Bridge.snapshot(listOf("app", "screen", "sync"), r)
        return out
    }
}
