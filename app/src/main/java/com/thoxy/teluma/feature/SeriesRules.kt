package com.thoxy.teluma.feature

import com.thoxy.teluma.App
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Custom
import com.thoxy.teluma.data.Db
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.data.Xmltv
import java.text.Normalizer

/**
 * Recording a series (Teluma addition): a rule is a title on a channel, and each of its coming airings in the guide is
 * planned as a recording like any other. Looked at again after every guide update: an airing that moved is planned at its
 * new time, one that is gone from the guide is not recorded, and one the user cancelled stays cancelled.
 */
object SeriesRules {
    /** the rules, for the menus (read once, then kept up to date); an airing's rule is [ruleFor] */
    @Volatile var all: List<Db.RecRule> = emptyList(); private set

    fun load() { all = App.db.recRules() }

    fun ruleFor(c: Channel, title: String): Db.RecRule? {
        val l = all
        if (l.isEmpty()) return null
        val pl = Repo.playlistOf(c)?.id
        val t = key(title)
        return l.firstOrNull { it.pl == pl && it.ch == c.key && key(it.title) == t }
    }

    /** Records every coming airing of [title] on [c]; [done] runs on the UI thread with how many are planned. */
    fun add(c: Channel, title: String, done: (Int) -> Unit) {
        val pl = (Repo.playlistOf(c) ?: return).id
        App.io.execute {
            val n = synchronized(this) {
                val r = App.db.recRules().firstOrNull { it.pl == pl && it.ch == c.key && key(it.title) == key(title) }?.id ?: App.db.addRecRule(pl, c.key, c.name, title)
                planAll()
                App.db.recordings().count { it.rule == r && it.state == Db.Recording.SCHEDULED }
            }
            App.main.post { done(n) }
        }
    }

    /** Forgets [rule] and what it planned; what is recorded, or being recorded, stays. */
    fun remove(rule: Db.RecRule, done: () -> Unit) {
        App.io.execute {
            synchronized(this) {
                App.db.deleteRecRule(rule.id)
                val now = System.currentTimeMillis()
                for (r in App.db.recordings()) if (r.rule == rule.id && r.state == Db.Recording.SCHEDULED && r.start > now) cancel(r)
                load()
            }
            Recorder.notifyChanged()
            App.main.post(done)
        }
    }

    /** The user cancelled [r], which a rule had planned: the next update does not plan it again. */
    fun skipped(r: Db.Recording) {
        if (r.rule == 0L || r.state != Db.Recording.SCHEDULED) return
        if (r.rule == TeamGames.RULE) { TeamGames.skip(r); return }
        synchronized(this) {
            val rule = App.db.recRules().firstOrNull { it.id == r.rule } ?: return
            val now = System.currentTimeMillis()
            App.db.setRecRuleSkip(rule.id, rule.skip.filter { it > now } + (r.start + r.stop) / 2)
        }
    }

    /** Plans what the guide holds now (after a guide update). */
    fun plan() {
        App.io.execute {
            try { synchronized(this) { planAll() } } catch (e: Exception) { android.util.Log.w("Teluma", "series not planned: $e") }
        }
    }

    private fun cancel(r: Db.Recording) {
        AlarmReceiver.cancel(App.app, AlarmReceiver.ACTION_RECORD, r.id)
        App.db.deleteRecording(r.id)
    }

    private fun planAll() {
        load()
        if (all.isEmpty()) return
        val now = System.currentTimeMillis()
        val before = App.prefs.recordBefore * 60_000L; val after = App.prefs.recordAfter * 60_000L
        var changed = false
        for ((pl, rules) in all.groupBy { it.pl }) {
            val matched = App.db.guideMatches(pl)
            val own = Custom.overrides(pl)
            for (rule in rules) {
                val c = App.db.channel(pl, rule.ch) ?: continue
                // its guide channel and its shift, as the lists have them (Repo.applyCustom)
                val guide = own.epg[c.key]?.let { if (it == Repo.NO_GUIDE) "" else it } ?: matched[c.key] ?: c.epg
                if (guide.isEmpty()) continue
                val groups = own.groups[c.key]?.let { listOf(it) } ?: c.groups
                val shift = 60_000L * ((own.epgOffsets[c.key] ?: 0).takeIf { it != 0 } ?: groups.firstNotNullOfOrNull { own.groupEpgOffsets[it] }?.takeIf { it != 0 } ?: c.opts?.shiftMin ?: 0)
                val airings = App.db.airings(pl, guide, now - shift - DAY).map { if (shift == 0L) it else Db.Airing(it.start + shift, it.stop + shift, it.title, it.ep) }
                // read again for each rule: the one before may have planned the same hours
                val ch = change(rule, airings, App.db.recordings().filter { it.pl == pl && it.ch == rule.ch }, now, before, after)
                for (r in ch.drop) cancel(r)
                for ((r, a) in ch.move) {
                    App.db.moveRecording(r.id, a.start - before, a.stop + after)
                    AlarmReceiver.set(App.app, AlarmReceiver.ACTION_RECORD, r.id, a.start - before)
                }
                for (a in ch.add) {
                    val id = App.db.addRecording(pl, c.key, own.names[c.key] ?: rule.chName, a.title, a.start - before, a.stop + after, Repo.liveUrl(c), rule.id, a.ep)
                    AlarmReceiver.set(App.app, AlarmReceiver.ACTION_RECORD, id, a.start - before)
                }
                if (ch.add.isNotEmpty() || ch.move.isNotEmpty() || ch.drop.isNotEmpty()) changed = true
            }
        }
        if (changed) Recorder.notifyChanged()
    }

    // ---- what is planned, without Android

    class Change(val add: List<Db.Airing>, val move: List<Pair<Db.Recording, Db.Airing>>, val drop: List<Db.Recording>)

    /**
     * What makes the recordings [recs] of the rule's channel hold its coming airings of [guide], once each: an airing
     * already in a recording (made by hand too) is not planned again, nor an episode that is planned or was recorded whole.
     */
    fun change(rule: Db.RecRule, guide: List<Db.Airing>, recs: List<Db.Recording>, now: Long, before: Long, after: Long): Change {
        val title = key(rule.title)
        val want = guide.filter { a -> a.start > now && key(a.title) == title && rule.skip.none { it >= a.start && it < a.stop } }.sortedBy { it.start }
        fun holds(r: Db.Recording, a: Db.Airing) = minOf(r.stop, a.stop) - maxOf(r.start, a.start) > (a.stop - a.start) / 2
        val move = ArrayList<Pair<Db.Recording, Db.Airing>>()
        val drop = ArrayList<Db.Recording>()
        for (r in recs) if (r.rule == rule.id && r.state == Db.Recording.SCHEDULED && r.start > now) {
            val a = want.firstOrNull { holds(r, it) }
            if (a != null) { if (r.start != a.start - before || r.stop != a.stop + after) move += r to a }
            // only when the guide says what airs then: one that came empty or shorter this time cancels nothing
            else if (((r.start + r.stop) / 2).let { m -> guide.any { m >= it.start && m < it.stop } }) drop += r
        }
        val kept = recs.filter { it !in drop }
        val episodes = kept.filter { whole(it.ep) && it.state in HAVE && key(it.title) == title }.mapTo(HashSet()) { it.ep }
        val add = ArrayList<Db.Airing>()
        for (a in want) {
            if (add.size >= MAX) break
            if (kept.any { it.state in HAVE && holds(it, a) } || add.any { it.start < a.stop && it.stop > a.start }) continue
            if (whole(a.ep) && !episodes.add(a.ep)) continue
            add += a
        }
        return Change(add, move, drop)
    }

    /** an episode number that names one episode: with its season */
    private fun whole(ep: Int) = Xmltv.season(ep) > 0 && Xmltv.episode(ep) > 0

    /**
     * What two airings of a series have in common in their titles: without case, accents and signs, what is in brackets at
     * the end, and the episode with what follows it ("The Show S02E05 - The end (R)" and "THE SHOW" are one series).
     */
    fun key(title: String): String {
        // small raised letters are marks (new, live), not the title
        var s = title.filter { it !in '\u1D2C'..'\u1D6A' && it !in '\u02B0'..'\u02B8' }.lowercase()
        while (true) { val t = s.replace(BRACKETS, ""); if (t == s || t.isBlank()) break; s = t }
        s.replace(EPISODE, "").let { if (it.isNotBlank()) s = it }
        val k = Normalizer.normalize(s, Normalizer.Form.NFKD).replace(MARKS, "").replace(SIGNS, " ").trim()
        return k.ifEmpty { title.trim() }
    }

    private val BRACKETS = Regex("\\s*[(\\[][^()\\[\\]]{0,20}[)\\]]\\s*$")
    private val EPISODE = Regex("(?<=[^\\p{L}\\p{N}])(s\\d{1,2}\\s*[.:-]?\\s*(e|ep)\\.?\\s*\\d{1,4}|\\d{1,2}x\\d{2,3}|(season|saison|staffel|temporada|stagione|sezon)\\s*\\d{1,3}|" +
        "(episode|épisode|ep\\.?|folge|episodio|episódio|odcinek|aflevering|avsnitt|afsnit|jakso)\\s*\\d{1,4})(?![\\p{L}\\p{N}]).*$")
    private val MARKS = Regex("\\p{M}+")
    private val SIGNS = Regex("[^\\p{L}\\p{N}]+")
    private val HAVE = setOf(Db.Recording.SCHEDULED, Db.Recording.RUNNING, Db.Recording.DONE)
    private const val DAY = 86_400_000L
    /** airings planned at once for one rule: a title that fills a channel does not fill the database */
    private const val MAX = 100
}
