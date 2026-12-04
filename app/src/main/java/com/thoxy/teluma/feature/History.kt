package com.thoxy.teluma.feature

import com.thoxy.teluma.App
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Program
import com.thoxy.teluma.data.Repo

/** Watched programmes (Player > History), per playlist, oldest first. Kept in the preferences: a few hundred short lines. */
object History {
    class Entry(val ch: String, val chName: String, val logo: String?, val title: String, val start: Long, val stop: Long, val at: Long)

    private const val SEP = '\u0001'
    private var loadedFor = -1L
    private var list = ArrayList<Entry>()
    private var curKey: String? = null
    private var since = 0L

    private fun key() = "history_" + (Repo.playlist?.id ?: 0)

    private fun load() {
        val id = Repo.playlist?.id ?: 0
        if (id == loadedFor) return
        loadedFor = id
        list = ArrayList()
        val keep = System.currentTimeMillis() - App.prefs.i("hist_days", 7) * 86_400_000L
        App.prefs.sv(key())?.split('\n')?.forEach { line ->
            val f = line.split(SEP)
            if (f.size >= 7) (f[6].toLongOrNull() ?: 0).let { at -> if (at >= keep) list += Entry(f[0], f[1], f[2].ifEmpty { null }, f[3], f[4].toLongOrNull() ?: 0, f[5].toLongOrNull() ?: 0, at) }
        }
    }

    private fun save() = App.prefs.setSv(key(), list.takeLast(300).joinToString("\n") { e ->
        listOf(e.ch, e.chName, e.logo ?: "", e.title.replace('\n', ' '), e.start, e.stop, e.at).joinToString(SEP.toString())
    }.ifEmpty { null })

    fun all(): List<Entry> { load(); return list }

    fun remove(e: Entry) { load(); list.remove(e); save() }

    fun clear() { load(); list.clear(); save() }

    private var curCh: Channel? = null
    private var curProg: Program? = null
    private var last = 0L

    /**
     * Called while something plays ([c] / [p] null: nothing plays any more). As on the reference, a programme enters the
     * history when it is left (another channel or programme, or the end of playback) after it was on screen for the
     * delay of Settings > Appearance > Player > History (10 s by default), with the time it started to be watched;
     * the programme being watched is not there yet. Watching it again moves it to the end.
     */
    fun tick(c: Channel?, p: Program?) {
        val now = System.currentTimeMillis()
        val k = if (c != null && p != null) c.key + SEP + p.start else null
        if (k == curKey) { if (k != null) last = now; return }
        val pc = curCh; val pp = curProg
        if (pc != null && pp != null && last - since >= App.prefs.i("hist_delay", 10) * 1000L) {
            load()
            list.removeAll { it.ch == pc.key && it.start == pp.start }
            list += Entry(pc.key, pc.name, pc.logo, pp.title, pp.start, pp.stop, since)
            save()
        }
        curKey = k; curCh = c; curProg = p; since = now; last = now
    }
}
