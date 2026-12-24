package com.thoxy.teluma.bridge

import android.os.Build
import android.os.SystemClock
import com.thoxy.teluma.App
import com.thoxy.teluma.data.Playlist
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.ui.MainActivity

/** The state fields of what exists on main: app, screen, playing, playlists, sync, epg, prefs, perf, device, bridge. */
object Providers {
    fun typeName(t: Int) = when (t) { Playlist.TYPE_XTREAM -> "xtream"; Playlist.TYPE_STALKER -> "stalker"; Playlist.TYPE_JELLYFIN -> "jellyfin"; else -> "m3u" }
    fun typeOf(s: String) = when (s.lowercase()) { "xtream", "xc" -> Playlist.TYPE_XTREAM; "stalker", "mac", "portal" -> Playlist.TYPE_STALKER; "jellyfin" -> Playlist.TYPE_JELLYFIN; "m3u" -> Playlist.TYPE_M3U
        else -> throw Bridge.Fail("bad_args", "unknown playlist type '$s'", "m3u, xtream, stalker, jellyfin") }

    private val startedAt = SystemClock.elapsedRealtime()

    /** Since how long, in seconds (0 = never). */
    fun age(ms: Long): Long? = if (ms <= 0) null else (System.currentTimeMillis() - ms) / 1000

    fun playlistJson(pl: Playlist, reveal: Boolean, counts: Boolean = true): Map<String, Any?> {
        val on = Repo.active.keys
        val m = linkedMapOf<String, Any?>(
            "id" to pl.id, "name" to pl.name, "type" to typeName(pl.type), "url" to Mask.url(pl.url, reveal),
            "user" to (if (pl.type == Playlist.TYPE_XTREAM && !reveal) Mask.hide(pl.user) else pl.user.ifEmpty { null }),
            "pass" to (if (reveal) pl.pass else Mask.hide(pl.pass))?.ifEmpty { null },
            "on" to (pl.id in on || pl.id == App.prefs.playlistId), "primary" to (pl.id == App.prefs.playlistId).takeIf { it },
            "live" to pl.withLive, "vod" to pl.withVod, "updatedAgo" to age(pl.updated), "epgAgo" to age(pl.epgUpdated),
            "info" to pl.info.ifEmpty { null }, "warn" to try { Repo.accountWarning(pl) } catch (_: Throwable) { null },
            "limit" to com.thoxy.teluma.data.Connections.limit(pl), "limitByHand" to com.thoxy.teluma.data.Connections.hand(pl), "limitSaid" to com.thoxy.teluma.data.Connections.said(pl), "limitAssumed" to com.thoxy.teluma.data.Connections.assumed(pl).takeIf { it },
            "epg" to pl.epgSources().map { Mask.url(it, reveal) }.takeIf { it.isNotEmpty() },
        )
        if (counts) { val (c, mv, s) = App.db.counts(pl.id); m["n"] = linkedMapOf("ch" to c, "movies" to mv, "series" to s, "epgCh" to App.db.epgChannelCount(pl.id)) }
        Manage.lastSync[pl.id]?.let { m["lastSync"] = it }
        return m
    }

    fun register() {
        Bridge.provide("app", "package, version, pid, layout (tv/phone), in front, uptime", default = true) {
            val a = MainActivity.current
            val ctx = App.app
            val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            linkedMapOf("pkg" to ctx.packageName, "ver" to info.versionName, "pid" to android.os.Process.myPid(),
                "layout" to (a?.let { if (it.isTv) "tv" else if (it.isPhone) "phone" else "tablet" }), "front" to a?.isResumedNow,
                "started" to a?.isStartedNow, "up" to (SystemClock.elapsedRealtime() - startedAt) / 1000)
        }
        Bridge.provide("screen", "screen on top, the stack under it, panels (side menus) over it, windows, focused element", default = true) {
            val a = MainActivity.current ?: return@provide mapOf("none" to "no activity")
            val panels = Ui.panels(a)
            val f = Ui.roots().lastOrNull { it.hasWindowFocus() }?.findFocus() ?: a.currentFocus
            linkedMapOf(
                "top" to a.top?.javaClass?.simpleName, "stack" to Ui.stack(a).map { it.javaClass.simpleName },
                "panels" to panels.filter { it.owner === a.top }.map { Ui.panelTitle(it) }.takeIf { it.isNotEmpty() },
                "windows" to Ui.roots().size, "pip" to a.isInPictureInPictureMode.takeIf { it },
                "focus" to f?.let { v -> linkedMapOf("id" to Ui.idOf(v), "r" to Ui.role(v), "t" to (if (v is com.thoxy.teluma.ui.ListPane) panels.firstOrNull { Ui.panelList(it) === v }
                    ?.let { Ui.panelItems(it).getOrNull(v.focus)?.label } ?: Ui.rowText(v, v.focus) else Ui.label(v)), "row" to (v as? com.thoxy.teluma.ui.ListPane)?.focus) },
            )
        }
        Bridge.provide("playing", "what plays: state IDLE|LOADING|READY|BUFFERING|PAUSED|ERROR, channel, engine, pos, ttff, rebuffers, stats (buf ms, kbps, drop, w, h)", default = true) { r ->
            Watch.playing(r.reveal)
        }
        Bridge.provide("sync", "updates: busy, the status line, each playlist's last bridge-run sync result", default = true) {
            linkedMapOf("busy" to Repo.busy, "status" to Repo.status, "last" to Manage.lastSync.takeIf { it.isNotEmpty() }?.mapKeys { it.key.toString() })
        }
        Bridge.provide("playlists", "every playlist: id, type, masked url, on/primary, counts, last update, limits, EPG sources", main = false) { r ->
            Repo.sortPlaylists(Repo.playlists()).map { playlistJson(it, r.reveal) }
        }
        Bridge.provide("lists", "what the lists show now: current playlist, groups with their channel counts, channel total") {
            linkedMapOf("pl" to Repo.playlist?.id, "multi" to Repo.multi.takeIf { it }, "channels" to Repo.channels.size,
                "groups" to Repo.groups.map { g -> "${g.name}:${g.channels.size}" }.take(80), "hidden" to Repo.hidden.size.takeIf { it > 0 }, "locked" to Repo.locked.size.takeIf { it > 0 })
        }
        Bridge.provide("epg", "guide per playlist: sources, channels with programmes, last update", main = false) { r ->
            Repo.playlists().filter { !it.isJellyfin }.map { pl ->
                linkedMapOf("pl" to pl.id, "sources" to pl.epgSources().map { Mask.url(it, r.reveal) }, "channels" to App.db.epgChannelCount(pl.id), "updatedAgo" to age(pl.epgUpdated))
            }
        }
        Bridge.provide("prefs", "every stored setting (raw keys of the 'teluma' store; secrets masked)", main = false) { r ->
            App.app.getSharedPreferences("teluma", 0).all.toSortedMap().mapValues { (k, v) -> Mask.pref(k, if (v is Set<*>) v.toList() else v, r.reveal) }
        }
        Bridge.provide("perf", "frames and jank of the current screen, memory, threads", main = false) { Perf.summary() }
        Bridge.provide("device", "model, Android, ABIs, display modes, HDR, network", main = false) { Perf.device() }
        Bridge.provide("bridge", "the bridge itself: network mode, its port and time left, event cursor", main = false) { r ->
            linkedMapOf("events" to Events.cursor, "net" to (BridgeServer.netPort.takeIf { it > 0 }?.let { p ->
                linkedMapOf("port" to p, "leftS" to (BridgeServer.netUntil - System.currentTimeMillis()) / 1000, "token" to if (r.trusted) BridgeServer.netToken else "***")
            }), "trace" to Events.traceFrom)
        }
    }
}
