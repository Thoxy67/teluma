package com.thoxy.teluma.feature

import com.thoxy.teluma.App
import com.thoxy.teluma.data.Prefs

/**
 * Profiles (Teluma addition): each person has their own resume points, history, My list, favourite channels and past
 * searches; playlists, recordings and settings are shared. The one in use has its things where the app always kept
 * them; those of the others are put aside in the table "parked", and the two change places at a switch ([Db.swapProfile]).
 */
object Profiles {
    class Profile(val id: Int, val name: String, /** the parental PIN is asked to enter it */ val pin: Boolean = false)

    /** what is each one's own: the tables, and the settings whose name starts so */
    val TABLES = listOf("progress", "mylist", "fav", "recent")
    private val OWN = listOf("vhist0_", "vhist1_", "ap_wt_", "ap_neweps|")
    private val OWN_WHOLE = setOf("search_list")
    private val OWN_ZAP = listOf("history_", "last_")

    internal fun own(file: String, key: String) =
        if (file == Prefs.ZAP) OWN_ZAP.any { key.startsWith(it) } else key in OWN_WHOLE || OWN.any { key.startsWith(it) }

    var current: Int get() = App.prefs.i("profile", 0); private set(v) = App.prefs.setI("profile", v)
    /** "Who is watching?" when the app starts */
    var ask: Boolean get() = App.prefs.b("profile_ask", false); set(v) = App.prefs.setB("profile_ask", v)

    internal fun decode(s: String?, first: String): List<Profile> {
        val l = s.orEmpty().split('\n').mapNotNull { r -> r.split(SEP).takeIf { it.size == 3 }?.let { f -> f[0].toIntOrNull()?.let { Profile(it, f[1], f[2] == "1") } } }
        return if (l.any { it.id == 0 }) l else listOf(Profile(0, first)) + l
    }
    internal fun encode(l: List<Profile>) = l.joinToString("\n") { listOf(it.id, it.name.replace('\n', ' ').replace(SEP, ' '), if (it.pin) 1 else 0).joinToString(SEP.toString()) }
    private const val SEP = '\u0001'

    var all: List<Profile>
        get() = decode(App.prefs.sv("profiles"), App.app.getString(com.thoxy.teluma.R.string.pf_first))
        private set(v) = App.prefs.setSv("profiles", encode(v))
    val several get() = all.size > 1
    val name: String get() = all.firstOrNull { it.id == current }?.name ?: all.first().name

    fun add(name: String): Profile = Profile((all.maxOf { it.id } + 1), name.take(40)).also { all = all + it }
    fun change(p: Profile, name: String = p.name, pin: Boolean = p.pin) { all = all.map { if (it.id == p.id) Profile(p.id, name.take(40), pin) else it } }

    /** The profile and all it kept go; not the one in use, nor the first. */
    fun delete(p: Profile, done: () -> Unit) {
        if (p.id == 0 || p.id == current) return
        all = all.filter { it.id != p.id }
        App.io.execute { App.db.forgetProfile(p.id); App.main.post(done) }
    }

    /** the playlist a setting belongs to (it goes with it), 0 when it is none's */
    internal fun playlistOf(key: String): Long = if ('|' in key) 0 else key.substringAfterLast('_', "").toLongOrNull() ?: 0

    private fun file(name: String) = App.app.getSharedPreferences(name, android.content.Context.MODE_PRIVATE)
    private val FILES = listOf("teluma", Prefs.ZAP)

    /** [to] takes the place of the one in use; the player was stopped and its position kept. [done] on the UI thread. */
    fun switch(to: Int, done: () -> Unit) {
        val from = current
        if (to == from || all.none { it.id == to }) { done(); return }
        History.tick(null, null)
        com.thoxy.teluma.data.Repo.inOrder {
            val kept = FILES.flatMap { f -> file(f).all.filterKeys { own(f, it) }.mapNotNull { (k, v) -> v?.let { Triple(f, k, typed(it)) } } }
            App.db.swapProfile(from, to, kept)
            finish()
            App.main.post { History.forget(); com.thoxy.teluma.data.Repo.unlocked = false; com.thoxy.teluma.data.Repo.unlockedSwitch = false; done() }
        }
    }

    /**
     * The settings of the profile the tables are those of take their place: the end of a switch, done again at the start
     * when the app was closed in the middle of one.
     */
    @android.annotation.SuppressLint("ApplySharedPref")
    fun finish() {
        val (id, prefs) = App.db.profileWaiting() ?: return
        for (f in FILES) file(f).let { p ->
            val e = p.edit()
            for (k in p.all.keys) if (own(f, k)) e.remove(k)
            for ((file, k, v) in prefs) if (file == f) when (v.firstOrNull()) {
                'i' -> e.putInt(k, v.substring(1).toInt()); 'l' -> e.putLong(k, v.substring(1).toLong())
                'b' -> e.putBoolean(k, v == "btrue"); 's' -> e.putString(k, v.substring(1))
            }
            if (f == "teluma") e.putInt("ap_profile", id)
            e.commit()
        }
        App.db.profileDone(id)
    }

    internal fun typed(v: Any): String = when (v) { is Int -> "i$v"; is Long -> "l$v"; is Boolean -> "b$v"; else -> "s$v" }
}
