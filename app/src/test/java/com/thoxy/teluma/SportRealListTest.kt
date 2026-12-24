package com.thoxy.teluma

import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Db
import com.thoxy.teluma.data.Json
import com.thoxy.teluma.data.SportDetect
import com.thoxy.teluma.data.Xmltv
import com.thoxy.teluma.data.Xtream
import com.thoxy.teluma.feature.SportGuide
import com.thoxy.teluma.feature.SportProg
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.TimeZone
import java.util.zip.GZIPInputStream

/**
 * Sport on a real Xtream list saved offline by tools/xtream_dump.py (live_categories, live_streams, xmltv and server,
 * gzipped): TELUMA_DUMP=<that folder>[:<another one>…]. Not part of the normal run. The list goes through the app's own steps: each
 * stream as [Xtream.syncLive] turns it into a channel, the guide through [Xmltv.parse] with the window of
 * Repo.syncEpg, every programme judged as Db.EpgWriter does ([SportDetect.storedVerdict]), then [SportGuide.build]
 * at the time of the dump. A short report goes to the output; samples to judge by hand go to TELUMA_STUDY
 * (default /mnt/ssd2/tmp-sport-study/run): detected titles, likely false positives and likely misses.
 */
class SportRealListTest {
    private class Prog(val ch: String, val start: Long, val stop: Long, val title: String, val cat: String?, val sp: Int)

    /** The guide kept in memory, judged as Db.EpgWriter judges it (once per title). */
    private class Sink : Xmltv.Sink {
        val progs = ArrayList<Prog>(300_000)
        val names = HashMap<String, String>()
        private val verdicts = HashMap<String, Int>()
        var judgeNs = 0L
        override fun channel(ch: String, name: String, src: String) { names.putIfAbsent(ch, name) }
        override fun logo(ch: String, url: String) {}
        override fun add(ch: String, start: Long, stop: Long, title: String, desc: String?, cat: String?, ep: Int) {
            val t0 = System.nanoTime()
            if (verdicts.size > 50_000) verdicts.clear()
            val sp = verdicts.getOrPut(if (cat == null) title else title + '\u0000' + cat) { SportDetect.storedVerdict(title, cat) }
            judgeNs += System.nanoTime() - t0
            progs += Prog(ch, start, stop, title, cat, sp)
        }
    }

    private fun gz(dir: File, name: String) = GZIPInputStream(File(dir, name).inputStream().buffered(1 shl 16), 1 shl 16)
    private fun ms(t0: Long) = (System.nanoTime() - t0) / 1_000_000

    /** a stream of get_live_streams as Xtream.each gives it: flat text values, the first of category_ids for category_id */
    private fun flat(o: Map<String, Any?>): Map<String, String?> {
        val m = HashMap<String, String?>()
        for ((k, v) in o) when (v) {
            is List<*> -> if (k == "category_ids") v.firstNotNullOfOrNull { Json.text(it) }?.let { if (m["category_id"] == null) m["category_id"] = it }
            is Map<*, *> -> {}
            null -> if (k !in m) m[k] = null
            else -> m[k] = Json.text(v)
        }
        return m
    }

    @Test fun realList() {
        // one dump or several, ':' between them; TELUMA_STUDY the same way (one folder per dump), else <TELUMA_STUDY>/<dump name>
        val dirs = System.getenv("TELUMA_DUMP")?.split(':')?.filter { it.isNotBlank() }?.map(::File)?.filter { File(it, "xmltv.xml.gz").isFile }.orEmpty()
        assumeTrue(dirs.isNotEmpty())
        val studies = (System.getenv("TELUMA_STUDY") ?: "/mnt/ssd2/tmp-sport-study/run").split(':').filter { it.isNotBlank() }
        for ((i, dir) in dirs.withIndex()) {
            val out = (if (studies.size == dirs.size) File(studies[i]) else if (dirs.size == 1) File(studies[0]) else File(studies[0], dir.name)).also { it.mkdirs() }
            println("== ${dir.name}")
            val server = Json.parse(gz(dir, "server.json.gz").reader().readText()) as Map<*, *>
            val now = (server["timestamp_now"] as Number).toLong() * 1000
            val saved = TimeZone.getDefault()
            TimeZone.setDefault(TimeZone.getTimeZone(server["timezone"] as? String ?: "UTC"))
            try { run(dir, out, now) } finally { TimeZone.setDefault(saved) }
        }
    }

    private fun run(dir: File, out: File, now: Long) {
        val report = StringBuilder()
        fun say(s: String) { report.append(s).append('\n'); println(s) }

        // ---- channels, as Xtream.syncLive and Db.Writer make them
        var t0 = System.nanoTime()
        val cats = LinkedHashMap<String, String>()
        for (c in Json.parse(gz(dir, "live_categories.json.gz").reader().readText()) as List<*>) {
            @Suppress("UNCHECKED_CAST") val m = flat(c as Map<String, Any?>)
            m["category_id"]?.let { cats[it] = m["category_name"] ?: it }
        }
        val nums = HashSet<Int>()
        val chans = ArrayList<Channel>()
        var n = 0
        for (s in Json.parse(gz(dir, "live_streams.json.gz").reader().readText()) as List<*>) {
            @Suppress("UNCHECKED_CAST") val r = Xtream.liveRow(flat(s as Map<String, Any?>), cats, n + 1, nums) ?: continue
            n++
            chans += Channel(n.toLong(), r.num, r.name, r.logo, r.group, "x/${r.sid}", r.epg?.lowercase()?.trim() ?: "", r.catchup, r.catchupDays,
                null, r.sid, "x:${r.sid}", null).also { it.pl = 1 }
        }
        val loadMs = ms(t0)

        // ---- the guide, with Repo.syncEpg's window (default settings: 7 days back and ahead, no offset)
        t0 = System.nanoTime()
        val st = Xmltv.State(chans)
        val sink = Sink()
        val back = maxOf(7, chans.maxOfOrNull { it.catchupDays } ?: 0).coerceIn(1, 14) * 86_400_000L
        // a 95 MB guide passes the JDK's default limits of the StAX reader the tests stand in for Android's parser with
        for (k in listOf("jdk.xml.maxGeneralEntitySizeLimit", "jdk.xml.totalEntitySizeLimit", "jdk.xml.entityExpansionLimit")) System.setProperty(k, "0")
        val stats = gz(dir, "xmltv.xml.gz").use { Xmltv.parse(it, st, sink, now - back, now + 7 * 86_400_000L, 0, "dump", keepDesc = false, parser = StaxPull()) }
        val parseMs = ms(t0)
        // channels the guide matched by name (App.db.setChannelEpg)
        for (c in chans) st.updates[c.key]?.let { c.epg = it }
        val sportRows = sink.progs.filter { it.sp > 0 }

        // ---- the Sport page at the time of the dump
        t0 = System.nanoTime()
        val byPl = mapOf(1L to chans.filter { it.epg.isNotEmpty() })
        val groupName = chans.associateWith { it.group }
        val rows = sportRows.map { Db.SportRow(it.ch, it.start, it.stop, it.title, it.cat, it.sp) }
        val cards = SportGuide.build(byPl, groupName, emptyList(), now) { _, from, to -> rows.filter { it.stop > from && it.start < to } }
        val buildMs = ms(t0)

        val live = cards.count { it.p.isNow(now) }
        say("channels ${chans.size} (${chans.count { it.epg.isNotEmpty() }} with a guide, ${st.updates.size} matched by name) in $loadMs ms")
        say("guide: ${stats.programmes} programmes, ${stats.kept} kept, parse $parseMs ms (verdicts ${sink.judgeNs / 1_000_000} ms of it)")
        say("sport verdicts: ${sportRows.count { it.sp == SportDetect.SP_YES }} yes, ${sportRows.count { it.sp == SportDetect.SP_ON_SPORTS_CHANNEL }} on sports channels, " +
            "${sportRows.count { it.sp == SportDetect.SP_ON_SPORTS_NAME }} on channels named so " +
            "(${sportRows.map { it.title }.distinct().size} titles)")
        say("page: ${cards.size} cards ($live live, ${cards.size - live} upcoming), ${cards.sumOf { it.channels.size }} channels, build $buildMs ms")
        say("cards by competition: " + cards.groupingBy { it.league?.name ?: "-" }.eachCount().entries.sortedByDescending { it.value }.take(25).joinToString { "${it.key} ${it.value}" })
        say("cards by sport: " + cards.groupingBy { it.sport }.eachCount().entries.sortedByDescending { it.value }.joinToString { "${it.key} ${it.value}" })
        say("cards by group: " + cards.groupingBy { it.channel.group }.eachCount().entries.sortedByDescending { it.value }.take(30).joinToString { "${it.key} ${it.value}" })
        // the same game on several cards (other start minute or another way of writing it)
        val keyDupes = cards.groupBy { SportDetect.gameKey(it.p.title) }.values.filter { l -> l.size > 1 && l.any { a -> l.any { b -> a !== b && a.p.start < b.p.stop && b.p.start < a.p.stop } } }
        say("game keys on several overlapping cards: ${keyDupes.size}; channels per card: max ${cards.maxOfOrNull { it.channels.size }}, " +
            "cards with 1 channel ${cards.count { it.channels.size == 1 }}")

        // ---- samples to judge
        val chByEpg = chans.groupBy { it.epg }
        fun where(p: Prog) = chByEpg[p.ch].orEmpty().firstOrNull()?.let { "${it.name}\t${it.group}" } ?: "${sink.names[p.ch]}\t?"
        File(out, "cards.tsv").printWriter().use { w ->
            for (c in cards) w.println("${if (c.p.isNow(now)) "LIVE" else "next"}\t${(c.p.start - now) / 60_000}\t${c.sport}\t${c.league?.name ?: "-"}\t${c.p.title}\t${c.channels.size}\t${c.channels.take(4).joinToString(" | ") { it.name }}")
        }
        // every detected title once, with how often and where
        fun tsv(name: String, l: List<Prog>, limit: Int = 4000) = File(out, name).printWriter().use { w ->
            for ((t, ps) in l.groupBy { it.title }.entries.sortedByDescending { it.value.size }.take(limit))
                w.println("${ps.size}\t${ps.first().sp}\t${SportDetect.sportOf(t, SportDetect.categoriesOf(ps.first().cat))}\t$t\t${where(ps.first())}")
        }
        tsv("detected.tsv", sportRows)
        // likely misses: on a channel named as a sports one, or a title shaped like a game or naming a competition
        val sportsName = Regex("(?i)sport|bein|canal\\+ ?(foot|sport)|rmc|eurosport|dazn|sky ?sport|espn|arena|supersport|tsn|ziggo|ssc|alkass|ad sport|dubai sport|polsat|eleven|sportklub|nova sport|match|setanta|tnt sport|premier sport|viaplay|fox sport|nba|nfl|nhl|mlb|ufc|wwe|golf|tennis|racing|motor|euroleague|handball|lnb|fff")
        val chSports = HashMap<String, Boolean>()
        fun onSportsName(p: Prog) = chSports.getOrPut(p.ch) { chByEpg[p.ch].orEmpty().any { sportsName.containsMatchIn(it.name) } }
        val gameShape = Regex("(?i)\\S\\s+(vs?\\.?|x|-|–|@)\\s+\\S|\\b(ligue|league|liga|serie a|bundesliga|cup|coupe|copa|nba|nfl|nhl|ufc|atp|wta|grand prix|f1|moto ?gp|euroleague|super lig|süper lig|eredivisie|primeira|premiership)\\b")
        val missed = sink.progs.filter { it.sp == SportDetect.SP_NO && it.stop > now - 86_400_000L && it.start < now + 2 * 86_400_000L && (onSportsName(it) || gameShape.containsMatchIn(it.title)) }
        tsv("missed_sportsname.tsv", missed.filter { onSportsName(it) })
        tsv("missed_gameshape.tsv", missed.filter { !onSportsName(it) && gameShape.containsMatchIn(it.title) })
        // likely false positives: sport verdicts on channels whose name says nothing of sport
        tsv("fp_candidates.tsv", sportRows.filter { it.stop > now - 86_400_000L && it.start < now + 2 * 86_400_000L && !onSportsName(it) })
        val sportsCh = chans.filter { SportDetect.isSportsChannel(it.name, it.group) }
        val withProgs = sink.progs.mapTo(HashSet()) { it.ch }
        say("sports channels ${sportsCh.size}, ${sportsCh.count { it.epg !in withProgs }} of them without any programme")
        say("samples in $out")
        File(out, "report.txt").writeText(report.toString())
    }
}
