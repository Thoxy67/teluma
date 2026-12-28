package com.thoxy.teluma.bridge

import android.util.Base64
import com.thoxy.teluma.App
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.player.Engine
import com.thoxy.teluma.player.Playing
import com.thoxy.teluma.ui.MainActivity
import com.thoxy.teluma.ui.Section
import com.thoxy.teluma.ui.SettingsMenu
import com.thoxy.teluma.bridge.Bridge.arg

/** The core commands: help, state, wait, see (tree, shot), act (keys, clicks, routes), playback, logs, traces. */
object Commands {
    private fun act(): MainActivity = MainActivity.current ?: throw Bridge.Fail("no_activity", "the app has no screen", "teluma launch (adb shell am start -n <pkg>/com.thoxy.teluma.ui.MainActivity)")

    /** what an action's answer compares, before and after */
    val ACT_FIELDS = listOf("screen", "playing.state", "playing.title")

    class Route(val help: String, val params: String = "", val go: (MainActivity, Bridge.Req) -> Unit)

    private fun section(id: Int, tv: (MainActivity) -> com.thoxy.teluma.ui.Screen?) = { a: MainActivity, _: Bridge.Req ->
        if (a.isTv) tv(a)?.let { a.push(it) } ?: Unit else a.openSection(id)
    }

    val routes = linkedMapOf(
        "home" to Route("the home screen (TV guide / touch TV section); closes panels") { a, _ -> a.closeAllPanels(); a.popToRoot() },
        "back" to Route("what Back does on the screen on top") { a, _ -> a.goBack() },
        "player" to Route("the full-screen player of what plays") { a, _ -> if (a.top?.isPlayer != true) a.push(a.player()) },
        "guide" to Route("TV: the EPG guide screen") { a, _ -> a.push(com.thoxy.teluma.ui.GuideScreen(a)) },
        "settings" to Route("Settings, optionally a page", "page=general|playlists|link|epg|sport|appearance|playback|remote|parental|advanced|about|cache|reminders|recordings") { a, r ->
            val page = r.str("page")
            val m = SettingsMenu(a)
            if (a.isTv || page != null) { if (a.isTv) m.open() else a.openSection(Section.SETTINGS) }
            else a.openSection(Section.SETTINGS)
            if (page != null) openSettingsPage(a, m, page)
        },
        "search" to Route("search", "q=text") { a, r -> section(Section.SEARCH) { com.thoxy.teluma.ui.SearchScreen(it) }(a, r) },
        "sport" to Route("the Sport section") { a, r -> section(Section.SPORT) { com.thoxy.teluma.ui.SportScreen(it) }(a, r) },
        "movies" to Route("films") { a, r -> section(Section.MOVIES) { com.thoxy.teluma.ui.VodScreen(it, com.thoxy.teluma.data.Vod.MOVIE) }(a, r) },
        "series" to Route("series") { a, r -> section(Section.SERIES) { com.thoxy.teluma.ui.VodScreen(it, com.thoxy.teluma.data.Vod.SERIES) }(a, r) },
        "recordings" to Route("recordings") { a, r -> section(Section.RECORDINGS) { com.thoxy.teluma.ui.RecordingsScreen(it) }(a, r) },
        "mylist" to Route("My list") { a, r -> section(Section.MYLIST) { com.thoxy.teluma.ui.MyListScreen(it) }(a, r) },
        "history" to Route("history") { a, r -> section(Section.HISTORY) { com.thoxy.teluma.ui.HistoryScreen(it) }(a, r) },
        "reminders" to Route("touch: reminders; TV: Settings > reminders") { a, r -> if (a.isTv) SettingsMenu(a).reminders() else a.openSection(Section.REMINDERS) },
        "multiview" to Route("multiview, starting with a channel", "ch=key") { a, r -> a.push(com.thoxy.teluma.ui.MultiviewScreen(a, r.str("ch")?.let { Repo.channel(it) })) },
        "wizard" to Route("the add-playlist wizard") { a, _ -> a.push(com.thoxy.teluma.ui.WizardScreen(a, first = false)) },
        "welcome" to Route("the welcome screen of a first start") { a, _ -> a.push(com.thoxy.teluma.ui.WelcomeScreen(a)) },
        "terms" to Route("the terms of use") { a, _ -> a.push(com.thoxy.teluma.ui.TermsScreen(a, firstStart = false)) },
        "phone_setup" to Route("TV: set up from a phone (QR)") { a, _ -> a.push(com.thoxy.teluma.ui.PhoneSetupScreen(a)) },
        "folder" to Route("local / network files", "logos=true") { a, r -> a.push(com.thoxy.teluma.ui.FolderScreen(a, r.bool("logos") == true)) },
        "remote" to Route("touch: the remote of a linked TV", "tv=device id") { a, r -> a.push(com.thoxy.teluma.ui.RemoteScreen(a, r.need("tv"))) },
        "channel" to Route("plays a channel full screen", "ch=key|name|number") { a, r -> val c = findChannel(r.need("ch")); a.playChannel(c, Repo.groupOf(c) ?: Repo.allGroup); if (a.top?.isPlayer != true) a.push(a.player()) },
        "schedule" to Route("touch: the schedule of a channel", "ch=key|name|number") { a, r -> val c = findChannel(r.need("ch")); a.push(com.thoxy.teluma.ui.ChannelSchedule(a, c, Repo.groupOf(c))) },
        "vod" to Route("the page of a film or series", "id=vod id | name=text") { a, r ->
            val v = findVod(r)
            a.push(if (v.kind == com.thoxy.teluma.data.Vod.MOVIE) com.thoxy.teluma.ui.MovieScreen(a, v) else com.thoxy.teluma.ui.SeriesScreen(a, v))
        },
    )

    private fun openSettingsPage(a: MainActivity, m: SettingsMenu, page: String) {
        val name = when (page) { "link" -> "__link"; else -> page }
        if (name == "__link") { com.thoxy.teluma.ui.LinkSettings(a).open(); return }
        if (name == "sport") { com.thoxy.teluma.ui.SportSettings(a).open(); return }
        val meth = SettingsMenu::class.java.declaredMethods.firstOrNull { it.name == name && it.parameterCount == 0 }
            ?: throw Bridge.Fail("bad_args", "no settings page '$page'", routes["settings"]!!.params)
        meth.isAccessible = true; meth.invoke(m)
    }

    fun findChannel(q: String): Channel {
        Repo.channel(q)?.let { return it }
        val all = Repo.allGroup?.channels?.ifEmpty { null } ?: Repo.channels
        q.toIntOrNull()?.let { n -> all.getOrNull(n - 1)?.let { return it } }
        return all.firstOrNull { it.name.equals(q, true) } ?: all.firstOrNull { it.name.contains(q, true) }
            ?: throw Bridge.Fail("not_found", "no channel '$q' among ${all.size}", "query channels: pl.channels {q:...}")
    }

    fun findVod(r: Bridge.Req): com.thoxy.teluma.data.Vod {
        val pl = Repo.playlist?.id ?: throw Bridge.Fail("no_playlist", "no playlist")
        r.long("id")?.let { id -> Repo.active.keys.plus(pl).forEach { p -> App.db.searchVod(p, "", 100000).firstOrNull { it.id == id }?.let { return it } } }
        val q = r.str("name") ?: r.need("id")
        return Repo.active.keys.plus(pl).firstNotNullOfOrNull { App.db.searchVod(it, q, 5).firstOrNull() } ?: throw Bridge.Fail("not_found", "no film or series '$q'")
    }

    /** Runs [f] (an action), waits for the interface to settle, and gives what changed. */
    fun action(r: Bridge.Req, f: () -> Unit): Map<String, Any?> {
        val t0 = System.nanoTime()
        val before = Bridge.snapshot(ACT_FIELDS, r)
        f()
        val settle = if (r.bool("settle") == false) 0 else Ui.settle(r.long("maxMs") ?: 2000, r.long("quietMs") ?: 120)
        val after = Bridge.snapshot(ACT_FIELDS, r)
        return linkedMapOf("ms" to Bridge.ms(t0), "settleMs" to settle, "changed" to Bridge.diff(before, after), "focus" to Bridge.pick(after["screen"], "focus"))
    }

    fun register() {
        Bridge.command("ping", "answers at once (the bridge is up)") { _ -> linkedMapOf("pong" to true) }
        Bridge.command("help", "every command and state field; with name: one of them in detail", arg("name", "string", "a command or a field")) { r -> Bridge.help(r.str("name")) }
        Bridge.command("schema", "machine-readable: commands with args, routes with params, state fields, keys") { _ ->
            linkedMapOf(
                "commands" to Bridge.commands.values.map { c -> linkedMapOf("name" to c.name, "help" to c.help, "args" to c.args.map { linkedMapOf("name" to it.name, "type" to it.type, "help" to it.help, "required" to it.required.takeIf { b -> b }) }) },
                "routes" to routes.map { (k, v) -> linkedMapOf("route" to k, "help" to v.help, "params" to v.params.ifEmpty { null }) },
                "fields" to Bridge.providers.values.associate { it.name to it.help },
                "keys" to Ui.KEYS.keys.toList(),
            )
        }
        Bridge.command("state", "the app's state: default fields, or some ('playing,screen', 'playing.stats.buf', 'all'); since=cursor gives only what changed",
            arg("fields", "list", "fields or dotted paths; 'all'"), arg("since", "int", "cursor of an earlier state answer"), arg("reveal", "bool", "secrets in clear (adb path only)")) { r ->
            Bridge.state(r.list("fields"), r.long("since"), r)
        }
        Bridge.command("wait", "waits until an expression over state paths holds: 'playing.state == READY && playing.pos > 2000' (== != > >= < <= ~ !~ exists, && ||)",
            arg("expr", "string", "the condition", true), arg("timeout", "ms", "default 10000"), arg("poll", "ms", "default 50")) { r ->
            Bridge.waitFor(r.need("expr"), r.long("timeout") ?: 10_000, r, r.long("poll") ?: 50)
        }
        Bridge.command("tree", "what is on screen: actionable elements and the focused one (ids for click/focus); full=true nests every visible view",
            arg("full", "bool", "every view, nested"), arg("rows", "int", "list rows around the focused one (default 8)"), arg("window", "int", "only that window (0 = activity)"), arg("grep", "regex", "only nodes matching")) { r ->
            Ui.main { Ui.tree(r.bool("full") == true, r.int("rows") ?: 8, r.int("window"), r.str("grep")) }
        }
        Bridge.command("find", "elements whose text matches (exact first): their ids, roles, bounds", arg("text", "string", "text to look for", true)) { r ->
            Ui.main { val n = Ui.find(r.need("text")); linkedMapOf("id" to (if (n.row >= 0) "${n.id}#${n.row}" else n.id), "r" to Ui.role(n.view), "t" to (if (n.row >= 0 && n.view is com.thoxy.teluma.ui.ListPane) Ui.rowText(n.view, n.row) else Ui.label(n.view)), "b" to Ui.bounds(n.view)) }
        }
        Bridge.command("act", "one or more user actions, then waits for the interface to settle and returns what changed. " +
            "Steps run in this order when several are given: go, click, longclick, focus, a touch gesture (tap, press, swipe, fling, drag), text, key/keys, back.",
            arg("key", "string|list", "keys: up down left right ok back menu info guide play_pause ch_up 0-9 ... ('down*3' repeats)"),
            arg("long", "bool", "the key (or click) is held"), arg("click", "selector", "id (w0.1.2, w0.3#5 for a list row), text, or @focus"),
            arg("longclick", "selector", "long press on an element"), arg("focus", "selector", "moves the focus there"), arg("text", "string", "typed into the focused input"),
            arg("go", "route", "a screen: home back player guide settings search sport movies series recordings mylist history reminders multiview wizard welcome terms phone_setup folder remote channel schedule vod"),
            arg("params", "object", "route parameters (page, ch, id, q...)"),
            arg("tap", "point", "a finger's tap: a selector, 'x,y' px, or '0.5,0.8' (fractions of the screen)"), arg("press", "point", "a long press there, held ms (default 800)"),
            arg("swipe", "point", "a swipe from there to 'to' or in 'dir' (up down left right) by 'dist' (px or fraction, default 0.4), over ms (default 300)"),
            arg("fling", "point", "a fast swipe (ms default 80): lists keep moving"), arg("drag", "point", "held 'hold' ms (default 600), then moved to 'to'/'dir' over ms (default 700)"),
            arg("to", "point", "where a swipe/fling/drag ends"), arg("dir", "string", "up down left right"), arg("dist", "number", "px, or a fraction of the screen"),
            arg("ms", "ms", "the gesture's duration, or how long a [long] key is held"), arg("hold", "ms", "a drag's hold before it moves"),
            arg("settle", "bool", "false: return at once"), arg("maxMs", "ms", "settle at most (default 2000)")) { r ->
            action(r) { runSteps(r) }
        }
        Bridge.command("routes", "the screens act.go opens, with their parameters") { _ -> routes.mapValues { (_, v) -> v.help + if (v.params.isEmpty()) "" else "  (${v.params})" } }
        Bridge.command("shot", "screenshot of the app's window (dialogs included; video only with video=true), JPEG base64, 480 px wide by default",
            arg("w", "int", "width px (default 480)"), arg("q", "int", "JPEG quality (default 70)"), arg("png", "bool", "PNG instead"), arg("video", "bool", "copy the video picture in")) { r ->
            val bmp = Ui.shot(r.int("w") ?: 480, r.bool("video") == true)
            val o = java.io.ByteArrayOutputStream()
            val png = r.bool("png") == true
            bmp.compress(if (png) android.graphics.Bitmap.CompressFormat.PNG else android.graphics.Bitmap.CompressFormat.JPEG, r.int("q") ?: 70, o)
            linkedMapOf("w" to bmp.width, "h" to bmp.height, "fmt" to if (png) "png" else "jpeg", "b64" to Base64.encodeToString(o.toByteArray(), Base64.NO_WRAP))
        }
        Bridge.command("logs", "the app's logs and the bridge's events (tags ev.play ev.screen ev.sync ev.item ...) after a cursor; waits up to wait ms for one",
            arg("since", "int", "cursor (0: what is kept)"), arg("tags", "list", "tags, 'Teluma*' prefixes"), arg("level", "char", "V D I W E"), arg("grep", "regex", "text filter"),
            arg("n", "int", "the last n (default 100)"), arg("wait", "ms", "long poll"), arg("abs", "bool", "absolute times (else ms from the first)")) { r ->
            val (cur, ev) = Events.since(r.long("since") ?: 0, Events.Filter(r.list("tags"), r.str("level")?.firstOrNull(), r.str("grep")), r.int("n") ?: 100, r.long("wait") ?: 0)
            val t0 = if (r.bool("abs") == true) null else ev.firstOrNull()?.t
            linkedMapOf("cursor" to cur, "t0" to t0, "events" to ev.map { Events.json(it, t0) })
        }
        Bridge.command("trace.start", "starts capturing a scenario's events (zap, link, sync, bridge events)", arg("tags", "list", "tags (default TelumaZap,TelumaLink,Teluma,ev.*)")) { r ->
            Events.traceStart(r.list("tags")); linkedMapOf("from" to Events.traceFrom)
        }
        Bridge.command("trace.stop", "the events since trace.start, the channel changes laid out (zaps: marks in ms)") { _ -> Events.traceStop() }
        Bridge.command("batch", "several commands in one call, in order", arg("cmds", "list", "[{cmd, args}...]", true), arg("stop", "bool", "stop at the first failure")) { r ->
            @Suppress("UNCHECKED_CAST") Bridge.batch(r.args["cmds"] as? List<Any?> ?: throw Bridge.Fail("bad_args", "cmds is a list"), r.trusted, r.bool("stop") == true)
        }
        Bridge.command("bridge.network", "the network mode: on (token, port, minutes) or off; adb only", arg("on", "bool", "on or off", true), arg("minutes", "int", "default 30"), arg("port", "int", "default 8765")) { r ->
            if (!r.trusted) throw Bridge.Fail("refused", "only over adb")
            val on = r.bool("on") == true
            val tok = BridgeServer.network(on, r.int("minutes") ?: 30, r.int("port") ?: BridgeServer.NET_PORT)
            if (tok != null) App.main.post {
                android.widget.Toast.makeText(App.app, "Teluma bridge: network on, port ${BridgeServer.netPort}, token ${tok.take(8)}…", android.widget.Toast.LENGTH_LONG).show()
            }
            linkedMapOf("on" to on, "port" to BridgeServer.netPort.takeIf { on }, "token" to tok, "ip" to Perf.ips())
        }

        // ---- playback
        Bridge.command("play", "plays a channel (key, name or number), a film/series (vod id/name) or an address; returns once it starts loading (wait for READY)",
            arg("ch", "string", "channel key, name or list number"), arg("url", "string", "an address"), arg("vod", "string", "film id or name"),
            arg("engine", "string", "exo|mpv for this play"), arg("full", "bool", "full-screen player (default true)"), arg("title", "string", "title of a url")) { r ->
            action(r) {
                Ui.main {
                    val a = act()
                    val eng = r.str("engine")?.let { if (it.startsWith("m")) Engine.MPV else Engine.EXO }
                    if (eng != null) a.nextEngine = eng
                    when {
                        r.has("ch") -> { val c = findChannel(r.need("ch")); a.playChannel(c, Repo.groupOf(c) ?: Repo.allGroup) }
                        r.has("url") -> a.play(Playing(Playing.LIVE, r.str("title") ?: "bridge", r.need("url")))
                        r.has("vod") -> { val v = findVod(Bridge.Req("play", mapOf("name" to r.str("vod"), "id" to r.str("vod")), r.trusted))
                            a.play(Playing(Playing.VOD, v.name, v.url ?: throw Bridge.Fail("not_found", "no address for this title (a series: pick an episode)"), resumeKey = "bridge:${v.id}")) }
                        else -> throw Bridge.Fail("bad_args", "play needs ch, url or vod")
                    }
                    if (r.bool("full") != false && a.top?.isPlayer != true) a.push(a.player())
                }
            }
        }
        Bridge.command("catchup", "plays a channel's archive: the programme on air 'ago' minutes back (default 60), from its start or 'into' ms into it",
            arg("ch", "string", "channel key, name or number", true), arg("ago", "int", "minutes back (default 60)"), arg("into", "int", "ms into the programme")) { r ->
            action(r) {
                Ui.main {
                    val a = act(); val c = findChannel(r.need("ch"))
                    val at = System.currentTimeMillis() - (r.long("ago") ?: 60) * 60_000L
                    val prog = com.thoxy.teluma.data.Epg.of(c, at)?.let { com.thoxy.teluma.data.Epg.find(it, at) } ?: throw Bridge.Fail("not_found", "no programme of ${c.name} at that time (guide not loaded yet?)", "epg.programs ch=${c.key}")
                    if (!a.playCatchup(c, prog, Repo.groupOf(c), r.long("into") ?: 0)) throw Bridge.Fail("no_archive", "${c.name} has no archive address")
                    if (a.top?.isPlayer != true) a.push(a.player())
                }
            }
        }
        Bridge.command("rec", "records a channel now (Recorder.recordNow, as the menu's Record), stops one (stop=id), or lists them",
            arg("ch", "string", "channel to record now"), arg("ago", "int", "minutes: its programme of then instead, from the archive"), arg("stop", "int", "a recording id to stop ('all': every running one)")) { r ->
            r.str("ch")?.let { q -> val l = java.util.concurrent.CountDownLatch(1); Ui.main {
                val c = findChannel(q); val at = r.long("ago")?.let { System.currentTimeMillis() - it * 60_000L }
                if (at == null) com.thoxy.teluma.feature.Recorder.recordNow(act(), c, null) { l.countDown() }
                else com.thoxy.teluma.feature.Recorder.recordPast(act(), c, com.thoxy.teluma.data.Epg.of(c, at)?.let { com.thoxy.teluma.data.Epg.find(it, at) }
                    ?: throw Bridge.Fail("not_found", "no programme of ${c.name} at that time", "epg.programs ch=${c.key}")) { l.countDown() }
            }; l.await(5, java.util.concurrent.TimeUnit.SECONDS) }
            r.str("stop")?.let { s -> val all = App.db.recordings(); (if (s == "all") all.map { it.id } else listOf(s.toLong())).forEach { com.thoxy.teluma.feature.Recorder.stop(it) } }
            linkedMapOf("recordings" to App.db.recordings().take(10).map { x -> linkedMapOf("id" to x.id, "ch" to x.chName, "title" to x.title, "archive" to x.archive, "why" to x.why, "progress" to com.thoxy.teluma.feature.Recorder.progress(x, System.currentTimeMillis()), "state" to x.state, "running" to com.thoxy.teluma.feature.Recorder.isRunning(x.id), "size" to x.size) })
        }
        Bridge.command("mv.add", "adds a channel to the multiview screen on top (as its add tile does)", arg("ch", "string", "channel key, name or number", true)) { r ->
            action(r) {
                Ui.main {
                    val mv = act().top as? com.thoxy.teluma.ui.MultiviewScreen ?: throw Bridge.Fail("bad_state", "the multiview screen is not on top", "act go=multiview")
                    mv.javaClass.getDeclaredMethod("add", com.thoxy.teluma.data.Channel::class.java).apply { isAccessible = true }.invoke(mv, findChannel(r.need("ch")))
                }
            }
        }
        Bridge.command("stop", "stops playback (and leaves the full-screen player)") { r -> action(r) { Ui.main { val a = act(); if (a.top?.isPlayer == true) a.pop(); a.stopPlayback() } } }
        Bridge.command("pause", "pause / resume", arg("on", "bool", "true pause, false resume (default toggles)")) { r ->
            Ui.main { val e = act().engine ?: throw Bridge.Fail("idle", "nothing plays"); val p = r.bool("on") ?: e.isPlaying; if (p) e.pause() else e.resume(); linkedMapOf("paused" to p) }
        }
        Bridge.command("seek", "moves in what plays", arg("ms", "int", "to this position"), arg("by", "int", "by this many ms (+/-)")) { r ->
            Ui.main { val e = act().engine ?: throw Bridge.Fail("idle", "nothing plays"); val to = r.long("ms") ?: (e.position + (r.long("by") ?: 0)); e.seekTo(to.coerceAtLeast(0)); linkedMapOf("to" to to) }
        }
        Bridge.command("engine", "the playback engine: sets the setting and reopens what plays with it", arg("name", "string", "exo|mpv", true)) { r ->
            Ui.main {
                val want = if (r.need("name").startsWith("m")) Engine.MPV else Engine.EXO
                App.prefs.engine = want
                val a = act()
                if (a.engine != null && (a.engine!!.name == "mpv") != (want == Engine.MPV)) a.switchEngine()
                linkedMapOf("engine" to if (want == Engine.MPV) "mpv" else "ExoPlayer")
            }
        }
        Bridge.command("tracks", "the audio, subtitle and video tracks of what plays") { _ ->
            Ui.main {
                val e = act().engine ?: throw Bridge.Fail("idle", "nothing plays")
                mapOf("video" to Engine.TRACK_VIDEO, "audio" to Engine.TRACK_AUDIO, "text" to Engine.TRACK_TEXT).mapValues { (_, t) ->
                    e.tracks(t).map { linkedMapOf("id" to it.id, "lang" to it.language, "title" to it.title, "codec" to it.codec, "sel" to (Ui.fieldOf(it, "selected") as? Boolean)?.takeIf { s -> s }) }
                }
            }
        }
        Bridge.command("track", "selects a track as the player's menu does", arg("type", "string", "audio|text|video", true), arg("id", "string", "track id (none: subtitles off)")) { r ->
            Ui.main {
                val a = act(); val e = a.engine ?: throw Bridge.Fail("idle", "nothing plays")
                val type = when (r.need("type")) { "audio" -> Engine.TRACK_AUDIO; "video" -> Engine.TRACK_VIDEO; else -> Engine.TRACK_TEXT }
                val t = r.str("id")?.let { id -> e.tracks(type).firstOrNull { it.id == id } ?: throw Bridge.Fail("not_found", "no track $id", "tracks lists them") }
                a.chooseTrack(type, t); linkedMapOf("type" to type, "id" to t?.id)
            }
        }
    }

    /** the steps of an `act` (see its help for the order) */
    private fun runSteps(r: Bridge.Req) {
        r.str("go")?.let { g ->
            val route = routes[g] ?: throw Bridge.Fail("bad_args", "no route '$g'", "routes: " + routes.keys.joinToString(","))
            val params = r.map("params") ?: r.args
            Ui.main { route.go(act(), Bridge.Req("go", params, r.trusted)) }
        }
        r.str("click")?.let { s -> Ui.main { Ui.click(Ui.find(s), r.bool("long") == true) } }
        r.str("longclick")?.let { s -> Ui.main { Ui.click(Ui.find(s), true) } }
        r.str("focus")?.let { s -> Ui.main { Ui.focus(Ui.find(s)) } }
        Gestures.run(r)?.let { Events.event("gesture", it) }
        Ui.pendingKey?.let { Ui.pendingKey = null; Ui.press(it) }
        r.str("text")?.let { Ui.typeText(it) }
        val keys = r.list("key") ?: r.list("keys")
        keys?.forEach { k ->
            val n = k.substringAfter('*', "1").toIntOrNull() ?: 1
            val code = Ui.keyCode(k.substringBefore('*'))
            repeat(n) { Ui.press(code, r.bool("long") == true && r.str("click") == null, (r.int("ms") ?: 0).toLong()) }
        }
        if (r.bool("back") == true) Ui.press(android.view.KeyEvent.KEYCODE_BACK)
    }
}
