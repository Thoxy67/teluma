package com.thoxy.teluma.bridge

import com.thoxy.teluma.App
import com.thoxy.teluma.bridge.Bridge.arg
import com.thoxy.teluma.ui.MainActivity
import java.lang.reflect.Modifier

/**
 * Developer depth (debug only): the fields of the app's singletons by path, a few registered internal calls, the
 * database (schema, read-only SQL), the app's files, the players' internals (mpv properties, ExoPlayer's tracks and
 * formats), threads with their stacks.
 */
object Inspect {
    /** the roots `inspect` starts from; features add theirs with [root] */
    val roots = linkedMapOf<String, () -> Any?>(
        "App" to { App.app }, "Repo" to { com.thoxy.teluma.data.Repo }, "Prefs" to { App.prefs }, "Epg" to { com.thoxy.teluma.data.Epg },
        "Activity" to { MainActivity.current }, "Top" to { MainActivity.current?.top }, "Engine" to { MainActivity.current?.engine },
        "Playback" to { MainActivity.current?.let { fieldOf(it, "playback") } }, "Watch" to { Watch }, "Events" to { Events },
        "Images" to { App.images }, "Db" to { App.db },
    )

    fun root(name: String, get: () -> Any?) { roots[name] = get }

    /** registered internal calls (no arbitrary code: only these) */
    val calls = linkedMapOf<String, Pair<String, (Bridge.Req) -> Any?>>()
    fun call(name: String, help: String, f: (Bridge.Req) -> Any?) { calls[name] = help to f }

    fun fieldOf(o: Any, name: String): Any? {
        var c: Class<*>? = o.javaClass
        while (c != null) {
            try { return c.getDeclaredField(name).apply { isAccessible = true }.get(o) } catch (_: NoSuchFieldException) {}
            c = c.superclass
        }
        // a Kotlin property without a backing field: its getter
        val g = "get" + name.replaceFirstChar { it.uppercase() }
        return try { o.javaClass.methods.firstOrNull { (it.name == g || it.name == name || it.name == "is" + name.replaceFirstChar { c2 -> c2.uppercase() }) && it.parameterCount == 0 }?.invoke(o) }
        catch (_: Throwable) { throw Bridge.Fail("not_found", "no field '$name' in ${o.javaClass.simpleName}") }
            ?: if (o.javaClass.methods.any { it.name == g }) null else throw Bridge.Fail("not_found", "no field '$name' in ${o.javaClass.simpleName}", "inspect the parent to list its fields")
    }

    /** "Repo.groups.0.name", "Link.peers": map keys, list indexes and fields */
    fun walk(path: String): Any? {
        val parts = path.split('.')
        var cur: Any? = (roots[parts[0]] ?: throw Bridge.Fail("not_found", "no root '${parts[0]}'", "roots: " + roots.keys.joinToString(",")))()
        for (p in parts.drop(1)) {
            cur = when (val c = cur) {
                null -> return null
                is Map<*, *> -> c[p] ?: c.entries.firstOrNull { it.key.toString() == p }?.value
                is List<*> -> p.toIntOrNull()?.let { c.getOrNull(it) } ?: if (p == "size") c.size else throw Bridge.Fail("bad_args", "'$p' is not an index")
                is Array<*> -> p.toIntOrNull()?.let { c.getOrNull(it) }
                is Collection<*> -> p.toIntOrNull()?.let { c.elementAtOrNull(it) }
                else -> fieldOf(c, p)
            }
        }
        return cur
    }

    /** a value as JSON, [depth] levels of objects deep, collections cut at [max] */
    fun dump(v: Any?, depth: Int, max: Int, reveal: Boolean, key: String = ""): Any? = when {
        v == null -> null
        !reveal && key.isNotEmpty() && Mask.isSecretKey(key) && v is String -> Mask.hide(v)
        v is String -> if (reveal) v else if (v.startsWith("http")) Mask.url(v) else v.take(400)
        v is Number || v is Boolean || v is Char -> v
        v is Enum<*> -> v.name
        v is Map<*, *> -> if (depth < 0) "Map(${v.size})" else linkedMapOf<String, Any?>("_size" to v.size).also { m -> v.entries.take(max).forEach { (k, x) -> m[k.toString()] = dump(x, depth - 1, max, reveal, k.toString()) } }
        v is Collection<*> -> if (depth < 0) "${v.javaClass.simpleName}(${v.size})" else v.take(max).map { dump(it, depth - 1, max, reveal) } + (if (v.size > max) listOf("…${v.size - max} more") else emptyList())
        v is Array<*> -> dump(v.toList(), depth, max, reveal)
        v is ByteArray -> "bytes(${v.size})"
        v is IntArray -> v.take(max).toList()
        v is LongArray -> v.take(max).toList()
        v is java.lang.ref.Reference<*> -> dump(v.get(), depth, max, reveal)
        v is android.view.View || v is android.content.Context || v is Function<*> || v is Thread -> v.javaClass.simpleName.ifEmpty { v.javaClass.name }
        v.javaClass.name.startsWith("java.") || v.javaClass.name.startsWith("android.") || v.javaClass.name.startsWith("kotlin.") -> v.toString().take(200)
        depth < 0 -> v.javaClass.simpleName.ifEmpty { v.javaClass.name.substringAfterLast('.') }
        else -> {
            val m = linkedMapOf<String, Any?>("_class" to v.javaClass.name.removePrefix("com.thoxy.teluma."))
            // a Kotlin object keeps its properties in static fields
            val isObject = v.javaClass.declaredFields.any { it.name == "INSTANCE" && Modifier.isStatic(it.modifiers) }
            var c: Class<*>? = v.javaClass
            while (c != null && c != Any::class.java) {
                for (f in c.declaredFields) {
                    if (f.name == "INSTANCE" || f.name.contains('$') || m.containsKey(f.name)) continue
                    if (Modifier.isStatic(f.modifiers) && (!isObject || c != v.javaClass)) continue
                    m[f.name] = try { f.isAccessible = true; dump(f.get(v), depth - 1, max, reveal, f.name) } catch (t: Throwable) { "?" }
                }
                c = c.superclass
            }
            m
        }
    }

    private fun db() = App.db.readableDatabase

    fun register() {
        Bridge.command("inspect", "reads the app's internals by path from a root (Repo, Prefs, Epg, App, Activity, Top, Engine, Playback, Link, Party, RelayHub, Watch...): fields, map keys, list indexes",
            arg("path", "string", "e.g. Repo.groups.0, Link.peers, Top (none: the roots)"), arg("depth", "int", "object levels (default 1)"), arg("max", "int", "items per collection (default 20)"), arg("reveal", "bool", "adb only")) { r ->
            val p = r.str("path") ?: return@command linkedMapOf("roots" to roots.keys, "calls" to calls.mapValues { it.value.first })
            Ui.main { dump(walk(p), r.int("depth") ?: 1, r.int("max") ?: 20, r.reveal) }
        }
        Bridge.command("invoke", "runs one of the registered internal calls (debug helpers; no arbitrary code)", arg("name", "string", "a call (inspect lists them)", true), arg("args", "object", "its arguments")) { r ->
            val c = calls[r.need("name")] ?: throw Bridge.Fail("not_found", "no call '${r.str("name")}'", "calls: " + calls.keys.joinToString(","))
            c.second(Bridge.Req(r.need("name"), r.map("args") ?: emptyMap(), r.trusted))
        }
        Bridge.command("db.schema", "the database's tables, their columns and row counts") { _ ->
            val d = db()
            d.rawQuery("SELECT name, sql FROM sqlite_master WHERE type='table' ORDER BY name", null).use { c ->
                buildList { while (c.moveToNext()) add(c.getString(0) to c.getString(1)) }
            }.associate { (n, sql) ->
                n to linkedMapOf("rows" to d.rawQuery("SELECT COUNT(*) FROM \"$n\"", null).use { if (it.moveToFirst()) it.getLong(0) else 0 }, "sql" to sql)
            }
        }
        Bridge.command("db.query", "read-only SQL (SELECT / PRAGMA / EXPLAIN / WITH) with a row limit; the playlist table's pass is masked unless reveal",
            arg("sql", "string", "the query", true), arg("args", "list", "bound values"), arg("n", "int", "row limit (default 50)"), arg("reveal", "bool", "adb only")) { r ->
            val sql = r.need("sql").trim()
            if (!Regex("^(SELECT|PRAGMA|EXPLAIN|WITH)\\b", RegexOption.IGNORE_CASE).containsMatchIn(sql) || Regex(";\\s*\\S").containsMatchIn(sql) ||
                Regex("\\b(INSERT|UPDATE|DELETE|DROP|ALTER|CREATE|REPLACE|ATTACH|VACUUM)\\b", RegexOption.IGNORE_CASE).containsMatchIn(sql.removePrefix("EXPLAIN")))
                throw Bridge.Fail("refused", "read-only queries only", "SELECT ...")
            val n = r.int("n") ?: 50
            db().rawQuery(sql, r.list("args")?.toTypedArray()).use { c ->
                val cols = c.columnNames.toList()
                val rows = ArrayList<List<Any?>>()
                while (rows.size < n && c.moveToNext()) rows += cols.indices.map { i ->
                    when (c.getType(i)) {
                        android.database.Cursor.FIELD_TYPE_NULL -> null
                        android.database.Cursor.FIELD_TYPE_INTEGER -> c.getLong(i)
                        android.database.Cursor.FIELD_TYPE_FLOAT -> c.getDouble(i)
                        android.database.Cursor.FIELD_TYPE_BLOB -> "blob(${c.getBlob(i).size})"
                        else -> c.getString(i).let { s -> if (!r.reveal && (Mask.isSecretKey(cols[i]))) Mask.hide(s) else if (!r.reveal && cols[i] == "url") Mask.url(s) else s }
                    }
                }
                linkedMapOf("cols" to cols, "n" to rows.size, "more" to (!c.isAfterLast && c.count > rows.size).takeIf { it }, "rows" to rows)
            }
        }
        Bridge.command("files", "the app's files and caches: list a directory (sizes), or read a text file (head)", arg("path", "string", "relative to the data dir (files, cache, databases, shared_prefs...); none: the top"),
            arg("read", "bool", "read the file"), arg("bytes", "int", "how much (default 4000)")) { r ->
            val base = App.app.dataDir.canonicalFile
            val f = java.io.File(base, r.str("path") ?: "").canonicalFile
            if (!f.path.startsWith(base.path)) throw Bridge.Fail("refused", "outside the app's data")
            if (f.name == "teluma.xml" && !r.reveal && r.bool("read") == true) throw Bridge.Fail("refused", "the prefs file holds secrets", "pref.get / options.list, or reveal over adb")
            if (r.bool("read") == true) {
                if (!f.isFile) throw Bridge.Fail("not_found", "no file ${r.str("path")}")
                val n = r.int("bytes") ?: 4000
                linkedMapOf("size" to f.length(), "text" to f.inputStream().use { String(it.readNBytes(n), Charsets.UTF_8) })
            } else {
                fun size(x: java.io.File): Long = if (x.isFile) x.length() else x.listFiles()?.sumOf { size(it) } ?: 0
                linkedMapOf("dir" to f.path.removePrefix(base.path).ifEmpty { "/" }, "total" to size(f),
                    "entries" to (f.listFiles() ?: emptyArray()).sortedBy { it.name }.take(200).map { listOf(it.name + if (it.isDirectory) "/" else "", size(it), it.lastModified()) })
            }
        }
        Bridge.command("mpv", "mpv's properties (when mpv plays): get some, or set one", arg("get", "list", "property names (e.g. hwdec-current, demuxer-cache-state, track-list/count)"), arg("set", "object", "{name: value}")) { r ->
            Ui.main {
                val e = MainActivity.current?.engine?.takeIf { it.name == "mpv" } ?: throw Bridge.Fail("idle", "mpv is not playing", "engine {name:mpv} then play")
                val mpv = fieldOf(e, "mpv") ?: throw Bridge.Fail("error", "no mpv handle")
                r.map("set")?.forEach { (k, v) -> mpv.javaClass.getMethod("setPropertyString", String::class.java, String::class.java).invoke(mpv, k, v.toString()) }
                (r.list("get") ?: emptyList()).associateWith { k -> try { mpv.javaClass.getMethod("getPropertyString", String::class.java).invoke(mpv, k) } catch (t: Throwable) { "error: ${t.cause ?: t}" } }
            }
        }
        Bridge.command("exo", "ExoPlayer's internals when it plays: state, formats, track groups, bandwidth estimate, decoder counters, the last error with its causes") { _ ->
            Ui.main {
                val e = MainActivity.current?.engine?.takeIf { it.name != "mpv" } ?: throw Bridge.Fail("idle", "ExoPlayer is not playing")
                val p = fieldOf(e, "player") as androidx.media3.exoplayer.ExoPlayer
                fun fmt(f: androidx.media3.common.Format?) = f?.let { linkedMapOf("mime" to it.sampleMimeType, "codecs" to it.codecs, "kbps" to it.bitrate.takeIf { b -> b > 0 }?.div(1000), "w" to it.width.takeIf { w -> w > 0 }, "h" to it.height.takeIf { h -> h > 0 }, "fps" to it.frameRate.takeIf { x -> x > 0 }, "ch" to it.channelCount.takeIf { c -> c > 0 }, "lang" to it.language) }
                val err = p.playerError
                linkedMapOf("state" to p.playbackState, "playWhenReady" to p.playWhenReady, "pos" to p.currentPosition, "buffered" to p.bufferedPosition, "bufMs" to p.totalBufferedDuration,
                    "live" to p.isCurrentMediaItemLive, "liveOffset" to p.currentLiveOffset.takeIf { it >= 0 }, "video" to fmt(p.videoFormat), "audio" to fmt(p.audioFormat),
                    "dropped" to p.videoDecoderCounters?.droppedBufferCount, "rendered" to p.videoDecoderCounters?.renderedOutputBufferCount,
                    "groups" to p.currentTracks.groups.map { g -> (0 until g.length).map { i -> listOf(g.type, g.isTrackSelected(i), g.getTrackFormat(i).sampleMimeType, g.getTrackFormat(i).language, g.getTrackFormat(i).bitrate) } },
                    "error" to err?.let { generateSequence(it as Throwable) { t -> t.cause }.take(6).map { t -> t.javaClass.simpleName + ": " + (t.message ?: "") }.toList() + listOf("code=" + it.errorCodeName) })
            }
        }
        Bridge.command("threads", "the process's threads: by name group, or with stacks", arg("stacks", "bool", "stack traces"), arg("grep", "string", "only threads whose name contains it")) { r ->
            val all = Thread.getAllStackTraces().filterKeys { t -> r.str("grep")?.let { t.name.contains(it, true) } ?: true }
            if (r.bool("stacks") == true) all.entries.take(80).associate { (t, s) -> "${t.name}#${idOf(t)} ${t.state}" to s.take(12).map { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" } }
            else linkedMapOf("n" to all.size, "groups" to all.keys.groupingBy { it.name.replace(Regex("\\d+"), "#") }.eachCount().toList().sortedByDescending { it.second }.toMap())
        }
        Bridge.command("crashes", "uncaught exceptions of this process since it started (with stacks), and the app's error-level logs", arg("n", "int", "default 10")) { r ->
            linkedMapOf("crashes" to Perf.crashes.takeLast(r.int("n") ?: 10), "errors" to Events.since(0, Events.Filter(null, 'E', null), r.int("n") ?: 10, 0).second.map { Events.json(it, null) })
        }
        call("images.clear", "empties the image memory cache") { App.images.clearMemory(); "ok" }
        call("epg.clear", "forgets the guide kept in memory") { App.main.post { com.thoxy.teluma.data.Epg.clear() }; "ok" }
        call("repo.reload", "reads the lists again from the database") { App.main.post { com.thoxy.teluma.data.Repo.reload() }; "ok" }
        call("gc", "runs the garbage collector and gives the heap after") { System.gc(); Runtime.getRuntime().let { linkedMapOf("used" to (it.totalMemory() - it.freeMemory()) / 1024, "max" to it.maxMemory() / 1024) } }
        call("ui.restart", "rebuilds the interface (as after a layout change)") { App.main.post { MainActivity.current?.restartUi() }; "ok" }
        call("panels.refresh", "rebuilds the open settings panels") { App.main.post { MainActivity.current?.refreshPanels() }; "ok" }
    }
}

@Suppress("DEPRECATION") // before Android 16
private fun idOf(t: Thread): Long = if (android.os.Build.VERSION.SDK_INT >= 36) t.threadId() else t.id
