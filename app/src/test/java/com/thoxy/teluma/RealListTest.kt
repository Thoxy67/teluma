package com.thoxy.teluma

import com.thoxy.teluma.data.Adult
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.FilmName
import com.thoxy.teluma.data.Json
import com.thoxy.teluma.data.LiveFallback
import com.thoxy.teluma.data.NameClean
import com.thoxy.teluma.data.SportDetect
import com.thoxy.teluma.data.Versions
import com.thoxy.teluma.data.Vod
import com.thoxy.teluma.data.VodFilter
import com.thoxy.teluma.data.Xmltv
import com.thoxy.teluma.data.Xtream
import com.thoxy.teluma.feature.EventChannels
import com.thoxy.teluma.feature.Similar
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.TimeZone
import java.util.zip.GZIPInputStream

/**
 * Teluma's parsers over real Xtream lists saved offline by tools/xtream_dump.py --vod (see tools/test_real_lists.sh):
 * TELUMA_DUMP=<folder>[:<another>...]. Not part of the normal run; it asks nothing of any server. What must hold for any
 * list is checked; what only a person can judge goes to TELUMA_REPORT: report.txt, and samples (*.tsv) per list.
 * Sport programmes have their own test over the same files ([SportRealListTest]).
 */
class RealListTest {
    private val report = StringBuilder()
    private val broken = ArrayList<String>()
    private fun say(s: String) { report.append(s).append('\n') }
    /** a rule every list must keep: said, and the test fails at the end, after the whole report */
    private fun must(ok: Boolean, what: String) { if (!ok) { broken += what; say("  !! $what") } }
    private fun pct(n: Int, of: Int) = if (of == 0) "-" else "${n * 100 / of} %"

    private fun gz(dir: File, name: String) = GZIPInputStream(File(dir, "$name.gz").inputStream().buffered(1 shl 16), 1 shl 16).reader()
    private fun has(dir: File, name: String) = File(dir, "$name.gz").isFile

    /** each object of an array, as Xtream.each gives it: flat texts, category_ids joined */
    private fun each(dir: File, name: String, f: (Map<String, String?>) -> Unit): Boolean {
        if (!has(dir, name)) return false
        // one at a time: a list of 100,000 films never sits in memory as a whole
        gz(dir, name).use { r -> Json.parse(r) { path, o ->
            if (path.isNotEmpty() || o !is Map<*, *>) return@parse false
            val m = HashMap<String, String?>()
            for ((k, v) in o) when (v) {
                is List<*> -> if (k == "category_ids") Xtream.putField(m, "category_ids", v.mapNotNull { Json.text(it) }.joinToString(","))
                is Map<*, *> -> {}
                else -> Xtream.putField(m, k as String, Json.text(v))
            }
            f(m)
            true
        } }
        return true
    }

    private fun categories(dir: File, name: String) = LinkedHashMap<String, String>().also { out ->
        each(dir, name) { m -> m["category_id"]?.let { out[it] = m["category_name"] ?: it } }
    }

    private class Lists(val name: String, val out: File) {
        val chans = ArrayList<Channel>(); val films = ArrayList<Vod>(); val series = ArrayList<Vod>()
    }

    private fun <T> time(what: String, f: () -> T): T { val t = System.nanoTime(); return f().also { say("  ($what: ${(System.nanoTime() - t) / 1_000_000} ms)") } }

    @Test fun realLists() {
        val dirs = System.getenv("TELUMA_DUMP")?.split(':')?.filter { it.isNotBlank() }?.map(::File)?.filter { has(it, "live_streams.json") }.orEmpty()
        assumeTrue(dirs.isNotEmpty())
        val root = File(System.getenv("TELUMA_REPORT") ?: "build/real-lists").also { it.mkdirs() }
        val all = ArrayList<Lists>()
        try {
            for ((i, dir) in dirs.withIndex()) {
                say("================ ${dir.name}")
                val l = Lists(dir.name, File(root, dir.name).also { it.mkdirs() }); all += l
                live(dir, l, i + 1L); guide(dir, l); alike(l); events(dir, l)
                titles(dir, l, i + 1L, Vod.MOVIE); titles(dir, l, i + 1L, Vod.SERIES); details(dir, l)
            }
            if (all.size > 1) across(all, root)
        } catch (t: Throwable) {
            say("!! stopped by $t"); throw t
        } finally {
            say(if (broken.isEmpty()) "\nEvery rule holds." else "\n${broken.size} rules broken:\n" + broken.joinToString("\n") { "- $it" })
            File(root, "report.txt").writeText(report.toString()); println(report)
        }
        assertTrue(broken.joinToString("; "), broken.isEmpty())
    }

    private fun File.tsv(name: String, lines: Collection<String>) = File(this, name).printWriter().use { w -> lines.forEach(w::println) }

    // ---- channels and their groups
    private fun live(dir: File, l: Lists, pl: Long) {
        val cats = categories(dir, "live_categories.json")
        var sent = 0; var lost = 0; val nums = HashSet<Int>()
        time("channels") {
            each(dir, "live_streams.json") { m ->
                sent++
                val r = Xtream.liveRow(m, cats, l.chans.size + 1, nums) ?: return@each
                if (!m["category_id"].isNullOrBlank() && Xtream.categoryOf(m, cats) == null) lost++
                l.chans += Channel(l.chans.size + 1L, r.num, r.name, r.logo, r.group, "http://$pl/live/${r.sid}.ts", r.epg?.lowercase()?.trim() ?: "", r.catchup, r.catchupDays,
                    null, r.sid, "x:${r.sid}", null, also = r.also).also { it.pl = pl }
            }
        }
        val c = l.chans
        say("LIVE: $sent sent, ${c.size} channels, ${cats.size} groups; with a logo ${pct(c.count { it.logo != null }, c.size)}, a guide id ${pct(c.count { it.epg.isNotEmpty() }, c.size)}, an archive ${pct(c.count { it.hasCatchup }, c.size)}, in several groups ${c.count { it.also.isNotEmpty() }}")
        must(c.isNotEmpty(), "${l.name}: no channel read")
        must(c.size == sent, "${l.name}: ${sent - c.size} streams without a number left out")
        must(lost * 20 <= c.size, "${l.name}: $lost channels name a group the panel does not list")
        must(c.map { it.num }.toHashSet().size == c.size, "${l.name}: two channels under one number")
        val twice = c.groupBy { it.key }.count { it.value.size > 1 }
        if (twice > 0) say("  $twice channels sent more than once")
        val adult = c.map { it.group }.distinct().filter(Adult::isAdult)
        say("  adult groups (${adult.size}): ${adult.take(12)}")
        l.out.tsv("groups.tsv", c.groupBy { it.group }.map { (g, v) -> "${v.size}\t${if (Adult.isAdult(g)) "ADULT" else ""}\t$g\t${NameClean.group(g)}" })
        val empty = c.filter { NameClean.clean(it.name).isBlank() && it.name.any(Char::isLetterOrDigit) }
        must(empty.isEmpty(), "${l.name}: ${empty.size} names cleaned to nothing, such as ${empty.take(3).map { it.name }}")
        l.out.tsv("names.tsv", c.distinctBy { it.name }.map { "${it.name}\t${NameClean.clean(it.name)}\t${NameClean.matchKey(it.name)}\t${it.group}" })
    }

    // ---- the guide: by its id, then by name
    private fun guide(dir: File, l: Lists) {
        if (!has(dir, "xmltv.xml")) { say("GUIDE: none saved"); return }
        val server = gz(dir, "server.json").use { Json.parse(it) } as Map<*, *>
        val now = (Json.text(server["timestamp_now"])?.toLongOrNull() ?: (File(dir, "xmltv.xml.gz").lastModified() / 1000)) * 1000
        for (k in listOf("jdk.xml.maxGeneralEntitySizeLimit", "jdk.xml.totalEntitySizeLimit", "jdk.xml.entityExpansionLimit")) System.setProperty(k, "0")
        val names = HashMap<String, String>(); val has = HashMap<String, Int>(); var overlap = 0; var backwards = 0; val nowOn = HashSet<String>()
        val sink = object : Xmltv.Sink {
            override fun channel(ch: String, name: String, src: String) { names.putIfAbsent(ch, name) }
            override fun logo(ch: String, url: String) {}
            override fun add(ch: String, start: Long, stop: Long, title: String, desc: String?, cat: String?, ep: Int) {
                has[ch] = (has[ch] ?: 0) + 1
                if (stop <= start) backwards++
                if (now in start until stop && !nowOn.add(ch)) overlap++
            }
        }
        val before = l.chans.associate { it.key to it.epg }
        val st = Xmltv.State(l.chans)
        val s = try {
            time("guide") { GZIPInputStream(File(dir, "xmltv.xml.gz").inputStream().buffered(1 shl 16), 1 shl 16).use { Xmltv.parse(it, st, sink, now - 7 * DAY, now + 7 * DAY, 0, "dump", keepDesc = false, parser = StaxPull(), lang = "fr") } }
        } catch (e: javax.xml.stream.XMLStreamException) {
            // Android's own parser is told to be lenient; the JDK's, which stands in for it here, is not
            say("GUIDE: not read by the test's strict XML reader (${e.message?.take(120)}): to be tried on a device"); return
        }
        for (c in l.chans) st.updates[c.key]?.let { c.epg = it }
        val ids = l.chans.count { before[it.key]!!.isNotEmpty() && before[it.key] == it.epg && it.epg in has }
        val byName = l.chans.filter { before[it.key] != it.epg }
        val without = l.chans.count { it.epg !in has }
        say("GUIDE: ${s.channels} channels, ${s.programmes} programmes, ${s.kept} kept (7 days either side), complete ${s.complete}, unreadable dates ${s.badTime}")
        say("  channels with programmes: $ids by their id, ${byName.count { it.epg in has }} by their name; without: $without (${pct(without, l.chans.size)}); on now: ${nowOn.size}, overlapping now: $overlap")
        must(s.badTime * 20 <= s.programmes, "${l.name}: ${s.badTime} programmes with an unreadable date")
        must(backwards == 0, "${l.name}: $backwards programmes end before they start")
        must(s.programmes == 0 || Xmltv.usable(s), "${l.name}: the guide is judged unusable")
        l.out.tsv("guide_by_name.tsv", byName.map { "${it.name}\t${names[it.epg]}\t${it.epg}\t${has[it.epg] ?: 0}\twas: ${before[it.key]}" })
        l.out.tsv("guide_none.tsv", l.chans.filter { it.epg !in has }.map { "${it.name}\t${it.group}\t${it.epg}" })
    }

    // ---- the same channel under several entries (another quality, another group)
    private fun alike(l: Lists) {
        val c = l.chans
        val byKey = time("names of ${c.size} channels") { c.filter { NameClean.matchKey(it.origName).length >= 2 }.groupBy { NameClean.matchKey(it.origName) } }
        val sample = every(c, 300)
        val found = time("other sources of ${sample.size} channels") { sample.associateWith { LiveFallback.sources(it, c) } }
        say("SIMILAR CHANNELS: ${byKey.count { it.value.size > 1 }} channels under several entries; of a sample of ${sample.size}, ${found.count { it.value.isNotEmpty() }} have another source")
        // one guide id for channels that are called otherwise: they would stand in for each other
        val odd = c.filter { it.epg.isNotEmpty() }.groupBy { it.epg }.filter { (_, v) -> v.map { NameClean.matchKey(it.origName) }.distinct().size > 1 }
        say("  guide ids shared by channels of different names: ${odd.size} (same_id.tsv)")
        l.out.tsv("same_id.tsv", odd.entries.sortedByDescending { it.value.size }.map { (id, v) -> "$id\t${v.map { it.origName }.distinct().take(12).joinToString(" | ")}" })
        l.out.tsv("same_name.tsv", byKey.entries.filter { it.value.size > 1 }.sortedByDescending { it.value.size }.map { (k, v) -> "$k\t${v.size}\t${v.map { it.origName }.distinct().take(12).joinToString(" | ")}" })
        must(found.all { (a, b) -> b.none { it.key == a.key } }, "${l.name}: a channel is its own other source")
    }

    // ---- games in the names of channels
    private fun events(dir: File, l: Lists) {
        val now = (Json.text((gz(dir, "server.json").use { Json.parse(it) } as Map<*, *>)["timestamp_now"])?.toLongOrNull() ?: 0) * 1000
        val e = time("events") { EventChannels.of(l.chans, emptyList(), now) { emptySet() } }
        val sport = l.chans.filter { SportDetect.isSportsChannel(it.name, it.group) }
        say("SPORT: ${sport.size} sports channels, ${e.size} games in the names of channels")
        l.out.tsv("events.tsv", e.map { "${it.sport}\t${it.league?.name ?: "-"}\t${it.title}\t${it.channels.joinToString(" | ") { c -> c.name }}" })
        l.out.tsv("sports_channels.tsv", sport.map { "${it.name}\t${it.group}" })
    }

    // ---- films and series: names, years, versions, filters
    private fun titles(dir: File, l: Lists, pl: Long, kind: Int) {
        val film = kind == Vod.MOVIE
        val what = if (film) "FILMS" else "SERIES"
        val cats = categories(dir, if (film) "vod_categories.json" else "series_categories.json")
        val into = if (film) l.films else l.series
        var sent = 0; var lost = 0
        val there = time(what) {
            each(dir, if (film) "vod_streams.json" else "series.json") { m ->
                sent++
                val sid = m[if (film) "stream_id" else "series_id"] ?: return@each
                val at = Xtream.categoriesOf(m, cats)
                if (!m["category_id"].isNullOrBlank() && at.isEmpty()) lost++
                into += Vod(into.size + 1L, kind, m["name"]?.trim() ?: sid, m[if (film) "stream_icon" else "cover"]?.ifBlank { null }, at.firstOrNull() ?: "—", if (film) "http://$pl/movie/$sid" else null, sid,
                    m["container_extension"], m["rating"]?.takeIf { it != "0" && it.isNotBlank() },
                    if (film) m["year"]?.ifBlank { null } ?: m["releasedate"]?.take(4) else m["releaseDate"]?.ifBlank { null }?.take(4) ?: m["year"], null, 0, 0, at.drop(1))
                    .also { it.pl = pl; it.genre = m["genre"]?.trim()?.ifEmpty { null }; it.tmdb = (m["tmdb_id"]?.ifBlank { null } ?: m["tmdb"])?.trim()?.toIntOrNull() ?: 0; it.added = (m[if (film) "added" else "last_modified"])?.trim()?.toLongOrNull() ?: 0 }
            }
        }
        if (!there || into.isEmpty()) { say("$what: none"); return }
        val parts = time("names") { into.associateWith { FilmName.parse(it.name, it.year?.take(4)?.toIntOrNull() ?: 0) } }
        val year = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)
        say("$what: $sent sent, ${into.size} read, ${cats.size} categories; a picture ${pct(into.count { it.img != null }, into.size)}, a rating ${pct(into.count { VodFilter.ratingOf(it) > 0 }, into.size)}, a genre ${pct(into.count { it.genre != null }, into.size)}, a year ${pct(into.count { Versions.yearOf(it) > 0 }, into.size)}, a date added ${pct(into.count { it.added > 0 }, into.size)}")
        must(into.size == sent, "${l.name} $what: ${sent - into.size} without a number left out")
        must(lost * 20 <= into.size, "${l.name} $what: $lost name a category the panel does not list")
        val nothing = into.filter { parts[it]!!.key.isEmpty() && it.name.any(Char::isLetterOrDigit) }
        must(nothing.isEmpty(), "${l.name} $what: ${nothing.size} names read as nothing, such as ${nothing.take(3).map { it.name }}")
        must(into.none { Versions.yearOf(it) > year + 5 }, "${l.name} $what: a year still to come, such as ${into.firstOrNull { Versions.yearOf(it) > year + 5 }?.name}")
        say("  adult categories: ${into.map { it.group }.distinct().filter(Adult::isAdult).take(10)}")
        say("  tags: " + parts.values.flatMap { it.tags }.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.take(25).joinToString { "${it.key} ${it.value}" })
        val name = if (film) "films" else "series"
        // a tag left in the name keeps a version apart from the others
        val left = into.filter { v -> LEFT.containsMatchIn(parts[v]!!.key) }
        say("  names with a quality or language word left in them: ${left.size}")
        l.out.tsv("${name}_left.tsv", left.map { "${it.name}\t${parts[it]!!.key}" })
        l.out.tsv("${name}_names.tsv", every(into, 3000).map { v -> parts[v]!!.let { "${v.name}\t${it.key}\t${it.year}\t${it.tags}\t${it.edition ?: ""}\t${v.year ?: ""}\t${v.group}" } })

        if (film) {
            val g = time("one card per film") { Versions.group(into) }
            val n = g.others.values.sumOf { it.size }
            say("  VERSIONS: ${into.size} titles, ${g.films.size} films, ${g.others.size} with several versions (up to ${(g.others.values.maxOfOrNull { it.size } ?: 0) + 1})")
            must(g.films.size + n == into.size, "${l.name}: grouping loses ${into.size - g.films.size - n} titles")
            val by = g.films.associateBy { it.key }
            must(g.others.all { (k, o) -> by[k]?.let { f -> o.all { it.filmKey == f.filmKey } } == true }, "${l.name}: versions of different names under one film")
            l.out.tsv("versions.tsv", g.others.entries.sortedByDescending { it.value.size }.map { (k, o) -> (listOf(by[k]!!) + o).let { v -> "${v.size}\t${v.joinToString(" | ") { "${it.name} {${it.year ?: ""}}" }}\t${Versions.labels(v, { null }, "-").joinToString(" / ")}" } })
        }
        val f = time("filters") { VodFilter.facets(into, year) }
        say("  FILTERS: ${f.genres.size} genres ${f.genres.take(15)}, years ${f.years.map { if (it.first == it.last) "${it.first}" else "$it" }}, ratings ${f.ratings}")
        for (filter in f.genres.map { VodFilter(genre = it) } + f.years.map { VodFilter(from = it.first, to = it.last) } + f.ratings.map { VodFilter(rating = it) })
            must(filter.apply(into).isNotEmpty(), "${l.name} $what: a filter that is offered finds nothing (${filter.encode()})")
        val near = every(into, 100).map { v -> v to Similar.pick(v, into.asSequence().filter { it.group == v.group && it.id != v.id }.take(300).toList()) }
        must(near.all { (v, s) -> s.none { it.key == v.key } && s.map { it.filmKey }.let { k -> !film || k.size == k.distinct().size && v.filmKey !in k } }, "${l.name} $what: a title twice among the similar ones")
        l.out.tsv("${name}_similar.tsv", near.map { (v, s) -> "${v.name}\t${s.take(8).joinToString(" | ") { it.name }}" })
    }

    // ---- the pages of a few titles, the panel's guide of a few channels
    private fun details(dir: File, l: Lists) {
        if (!has(dir, "details.json")) return
        val d = gz(dir, "details.json").use { Json.parse(it) } as Map<*, *>
        fun answers(k: String) = (d[k] as? List<*>).orEmpty().mapNotNull { (it as? Map<*, *>)?.get("answer") }
        val series = answers("series").map { a -> Xtream.episodes(Json.write(a).toString()) { id, ext -> "http://x/$id.${ext ?: "mp4"}" } }
        say("PAGES: ${answers("films").size} films, ${series.size} series (seasons and episodes: ${series.map { s -> "${s.size}/${s.values.sumOf { it.size }}" }})")
        must(series.none { s -> s.values.flatten().any { it.title.isBlank() || it.title == "null" || it.url.endsWith(".null") } }, "${l.name}: an episode without a name or a container")
        val epg = answers("guides").map { Xtream.parseEpg(Json.write(it).toString()) }
        say("  guide of a channel: ${epg.map { it?.size }} programmes, such as ${epg.firstNotNullOfOrNull { it?.firstOrNull() }?.title}")
        must(epg.filterNotNull().flatten().none { it.stop <= it.start }, "${l.name}: a programme of the panel's guide ends before it starts")
    }

    // ---- a channel, a film in the other list
    private fun across(all: List<Lists>, root: File) {
        say("================ between the lists")
        val a = all[0]
        for (b in all.drop(1)) {
            val sample = every(a.chans, 400)
            val hit = time("same channel") { sample.map { it to LiveFallback.sameChannel(it, b.chans) } }
            say("${a.name} -> ${b.name}: ${hit.count { it.second != null }} of ${sample.size} channels have a stand-in")
            root.tsv("stand_in_${b.name}.tsv", hit.map { (c, o) -> "${c.name}\t${o?.name ?: "-"}\t${c.group}\t${o?.group ?: ""}\t${c.epg}\t${o?.epg ?: ""}" })
        }
        val films = all.flatMap { it.films }
        if (films.isEmpty()) return
        // (their numbers may be the same in two lists: by name, not by key)
        val g = time("films of every list") { films.groupBy { it.filmKey }.values.flatMap { Versions.apart(it) } }
        val both = g.filter { l -> l.distinctBy { it.pl }.size > 1 }
        say("films: ${films.size} titles, ${g.size} films, ${both.size} of them in several lists")
        root.tsv("films_in_both.tsv", every(both, 2000).map { l -> l.joinToString(" | ") { "${it.pl}: ${it.name} {${it.year ?: ""}}" } })
    }

    /** [n] of [l] at most, spread over it */
    private fun <T> every(l: List<T>, n: Int): List<T> = if (l.size <= n) l else List(n) { l[(it.toLong() * l.size / n).toInt()] }

    private companion object {
        const val DAY = 86_400_000L
        val LEFT = Regex("(2160p|1080p|720p|x26[45]|h26[45]|hevc|uhd|fhd|vostfr|truefrench|multisub|webrip|bluray|bdrip|hdrip|web-?dl)")
    }
}
