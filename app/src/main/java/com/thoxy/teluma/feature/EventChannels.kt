package com.thoxy.teluma.feature

import com.thoxy.teluma.App
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.League
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.data.SportDetect
import java.util.Calendar

/**
 * A game some channels are named after ("US| NBA 03: Cavaliers @ Bulls"): [title] its two sides as written there,
 * [channels] best first (favourites, then the list's order), [mine] when a followed team plays.
 */
class SportEvent(val title: String, val channels: List<Channel>, val sport: String, val league: League?, val mine: Boolean) {
    val channel get() = channels.first()
}

/**
 * The provider's event channels, in Sport: channels renamed for each game that no guide describes, so that nothing of
 * the guide's own rows ([SportGuide]) shows them. Only the name tells: no time is known, they are offered as they are.
 */
object EventChannels {
    private class Read(val at: Long, val channels: List<Channel>, val teams: String, val data: Int, val events: List<SportEvent>)
    private var last: Read? = null
    private var reading = false
    /** the last screen that asked: told when the reading under way ends */
    private var tell: (() -> Unit)? = null

    /** The events last read, for the screens to show (none once their channels are gone); [find] brings it up to date. On the main thread. */
    val list: List<SportEvent> get() = last?.takeIf { it.channels === Repo.channels }?.events.orEmpty()

    /** a channel without a programme now may get one later in the day */
    private const val KEEP = 15 * 60_000L

    /** Reads the events again when the channels, the guide or the followed teams changed; [done] on the main thread, only then. */
    fun find(done: () -> Unit) {
        val now = System.currentTimeMillis()
        val chans = Repo.channels
        val teams = SportPrefs.teams
        val key = teams.joinToString { it.stored }
        val data = App.db.dataGen
        val l = last
        if (l != null && l.channels === chans && l.teams == key && l.data == data && now - l.at in 0 until KEEP) return
        tell = done
        if (reading) return
        reading = true
        val main = Repo.playlist?.id ?: 0L
        App.io.execute {
            val found = try {
                of(chans, teams, now) { c -> guided(c, main, now) }
            } catch (_: Exception) { emptyList() }
            App.main.post {
                reading = false
                last = Read(now, chans, key, data, found)
                val to = tell ?: done
                // the channels changed while it read: again
                if (Repo.channels === chans) to() else find(to)
            }
        }
    }

    /** Those of [chans] the guide has a programme of, from now to the end of what Sport shows. */
    private fun guided(chans: List<Channel>, main: Long, now: Long): Set<Channel> {
        val out = HashSet<Channel>()
        for ((pl, l) in chans.filter { it.epg.isNotEmpty() }.groupBy { if (it.pl != 0L) it.pl else main }) {
            val has = App.db.programs(pl, l.mapTo(HashSet()) { it.epg }, now, SportGuide.windowEnd(now)).keys
            l.filterTo(out) { it.epg in has }
        }
        return out
    }

    /** The events of [chans]; [guided]: those of the channels given that have a guide. */
    internal fun of(chans: List<Channel>, teams: List<Team>, now: Long, guided: (List<Channel>) -> Set<Channel>): List<SportEvent> {
        val year = Calendar.getInstance().run { timeInMillis = now; get(Calendar.YEAR) }
        val named = chans.mapNotNull { c -> game(c.name, c.group, year)?.let { c to it } }
        if (named.isEmpty()) return emptyList()
        val out = guided(named.map { it.first })
        val best = compareBy<Pair<Channel, String>>({ !it.first.fav }, { it.first.num }, { it.first.id })
        // the same game on several channels is one card; the women's and the men's are two
        return named.filter { it.first !in out }.groupBy { (c, t) -> SportDetect.gameKey(t) + "|" + SportDetect.team(c.name) }.values.map { g ->
            val sorted = g.sortedWith(best)
            val (c, title) = sorted.first()
            val league = sorted.firstNotNullOfOrNull { SportDetect.leagueOf(it.first.name, emptyList()) }
            val sport = league?.sport ?: SportDetect.sportOf(title, emptyList(), "${c.name} ${c.group}")
            val folded = SportDetect.fold(title)
            SportEvent(title, sorted.map { it.first }.distinctBy { it.pl to it.key }, sport, league, teams.any { it.namedIn(folded, true, sport) })
        }.sortedWith(compareBy({ !it.mine }, { SportDetect.SPORTS.indexOf(it.sport) }, { it.league?.name ?: "" }, { it.title }))
    }

    /** "vs", "v", "@", "x" between two words; "at" is left out ("Live at Home") */
    private val AGAINST = Regex("\\s+(?:vs?\\.?|@|x|×)\\s+", RegexOption.IGNORE_CASE)
    /** what ends the label in front of a game ("NBA 03: ", "UK | ", "EVENT 5 - "), not the ":" of a time */
    private val LABEL_END = Regex(":(?!\\d)|(?<!\\d):|[|)\\]]|\\s[-–—•]\\s")
    /** what follows a game: another part, or its time */
    private val GAME_END = Regex("\\s*(?:[|(\\[]|\\s[-–—•]\\s|:\\s|\\s@?\\s*(?:\\d{1,2}[h:]\\d{2}|\\d{1,2}\\s?[ap]m\\b|\\d{1,2}[/.]\\d{1,2}\\b)).*$", RegexOption.IGNORE_CASE)
    private val TIME_AHEAD = Regex("^(?:\\d{1,2}[h:]\\d{2}(?:\\s?[ap]m)?\\s+)+", RegexOption.IGNORE_CASE)
    private val CHANNEL_WORD = Regex("\\bchannels?\\b", RegexOption.IGNORE_CASE)

    /**
     * The game a channel's name announces ("Cavaliers @ Bulls"), or null: two sides that are words (not the hour of
     * "NBA 1 @ 19:30"), on a channel its name or [group] says is of sport, that is neither a replay, a magazine nor a
     * place kept for later ("No event"), nor of a year before [year].
     */
    internal fun game(name: String, group: String?, year: Int): String? {
        // quick: nearly every name of a list stops here
        if (!SportDetect.isMatchup(name, sportsChannel = false)) return null
        val m = AGAINST.findAll(name).firstOrNull { at ->
            '@' !in at.value || name.getOrNull(at.range.last + 1)?.isDigit() != true || name.substring(at.range.last + 1).substringBefore(' ').any { it.isLetter() && it !in "hHaApPmM" }
        } ?: return null
        val left = name.substring(0, m.range.first).let { l -> l.substring(LABEL_END.findAll(l).lastOrNull()?.range?.last?.plus(1) ?: 0) }.trim().replace(TIME_AHEAD, "")
        val right = name.substring(m.range.last + 1).replace(GAME_END, "").trim()
        fun side(s: String) = s.count { it.isLetter() } >= 2
        // ("TBD vs TBD": a place kept for later)
        if (!side(left) || !side(right) || left.equals(right, true)) return null
        val title = left + " " + m.value.trim() + " " + right
        if (!SportDetect.isSportsChannel(name, group) && SportDetect.leagueOf(name, emptyList()) == null) return null
        if (SportDetect.verdict(name.replace(CHANNEL_WORD, " "), emptyList()) == SportDetect.Verdict.NO || SportDetect.ofThePast(name, year)) return null
        return title
    }
}
