package com.thoxy.teluma.feature

import com.thoxy.teluma.App
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Program
import com.thoxy.teluma.data.Repo

/** Watched programmes (Player > History), per playlist, oldest first. Kept in the preferences: a few hundred short lines. */
object History {
    class Entry(val ch: String, val chName: String, val logo: String?, val title: String, val start: Long, val stop: Long, val at: Long,
                /** playlist of the channel, 0 for what was watched before it was kept */
                val pl: Long = 0) {
        /** the channel, while its playlist is on */
        val channel get() = Repo.channel(pl, ch)
    }

    private const val SEP = '\u0001'
    private var loadedFor = -1L
    private var list = ArrayList<Entry>()
    private var curKey: String? = null
    private var since = 0L

    /** the playlist on screen (an update may run before the lists are read) */
    private fun id() = Repo.playlist?.id ?: App.prefs.playlistId

    /** The channels of playlist [pl] an update renamed. */
    internal fun rekey(pl: Long, n: com.thoxy.teluma.data.Refile.Renames) {
        if (n.channels.isEmpty()) return
        App.main.post {
            load()
            val l = list.map { e ->
                val to = if (e.pl == pl || e.pl == 0L && id() == pl) n.channels[e.ch] else null
                if (to == null) e else Entry(to, e.chName, e.logo, e.title, e.start, e.stop, e.at, pl)
            }
            if (l != list) { list = ArrayList(l); save() }
        }
    }

    private fun load() {
        val id = id()
        if (id == loadedFor) return
        loadedFor = id
        list = ArrayList()
        val keep = System.currentTimeMillis() - App.prefs.i("hist_days", 7) * 86_400_000L
        App.prefs.history(id)?.split('\n')?.forEach { line ->
            val f = line.split(SEP)
            if (f.size >= 7) (f[6].toLongOrNull() ?: 0).let { at -> if (at >= keep) list += Entry(f[0], f[1], f[2].ifEmpty { null }, f[3], f[4].toLongOrNull() ?: 0, f[5].toLongOrNull() ?: 0, at, f.getOrNull(7)?.toLongOrNull() ?: 0) }
        }
    }

    private fun save() = App.prefs.setHistory(id(), list.takeLast(300).joinToString("\n") { e ->
        listOf(e.ch, e.chName, e.logo ?: "", e.title.replace('\n', ' '), e.start, e.stop, e.at, e.pl).joinToString(SEP.toString())
    }.ifEmpty { null })

    fun all(): List<Entry> { load(); return list }

    /** another profile's is read next */
    fun forget() { loadedFor = -1; list = ArrayList(); curKey = null }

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
        WatchTime.tick(c?.takeIf { !Incognito.hides(vod = false) }, now)
        // incognito: what was on screen before it was switched on still enters, what plays now does not
        if (c != null && Incognito.hides(vod = false)) { if (curKey != null) tick(null, null); return }
        val k = if (c != null && p != null) c.pl.toString() + SEP + c.key + SEP + p.start else null
        if (k == curKey) { if (k != null) last = now; return }
        val pc = curCh; val pp = curProg
        if (pc != null && pp != null && last - since >= App.prefs.i("hist_delay", 10) * 1000L) {
            load()
            list.removeAll { it.ch == pc.key && (it.pl == pc.pl || it.pl == 0L) && it.start == pp.start }
            list += Entry(pc.key, pc.name, pc.logo, pp.title, pp.start, pp.stop, since, pc.pl)
            save()
        }
        curKey = k; curCh = c; curProg = p; since = now; last = now
    }
}
