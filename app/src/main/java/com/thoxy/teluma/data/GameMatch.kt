package com.thoxy.teluma.data

import com.thoxy.teluma.data.SportDetect.foundIn
import com.thoxy.teluma.data.SportDetect.fold

/**
 * Finds an ESPN game in the TV guide and in channel names, offline and in whole words. [SURE] ("showing it") needs
 * both sides named, or for a race or a tournament the competition and the event; [MAYBE] is one side with the
 * competition's name, or for a race or a tournament the competition alone. The time windows are the caller's.
 */
object GameMatch {
    const val SURE = 2
    const val MAYBE = 1

    /** Why a channel is given for a game, the surest first. */
    enum class Why {
        /** the guide names both sides */ BOTH_SIDES,
        /** the guide names the race or the tournament */ EVENT,
        /** the channel is named after the game */ CHANNEL_NAME,
        /** the viewer watches this competition there */ USUAL,
        /** the guide names one side and the competition */ ONE_SIDE,
        /** the guide names the competition alone */ COMPETITION,
        /** the feed says this broadcaster has it; no guide confirms it */ BROADCASTER,
    }

    /** The reason of what [programme] found ([seen]) for a game with or without sides. */
    fun why(game: Game, seen: Int): Why = when {
        game.home != null && game.away != null -> if (seen == SURE) Why.BOTH_SIDES else Why.ONE_SIDE
        else -> if (seen == SURE) Why.EVENT else Why.COMPETITION
    }

    /**
     * What depends on [game] alone, worked out once (and only when asked) for the many texts it is compared with: the
     * scores ask every minute for every channel and programme, which would otherwise fold the same names each time.
     */
    class Prepared(val game: Game, val league: League) {
        /** both sides' names folded, longest first, with true for the home side's ([named]); only for a game with two sides */
        internal val sides: List<Pair<String, Boolean>> by lazy(LazyThreadSafetyMode.NONE) {
            (names(game.home!!, league).map { fold(it) to true } + names(game.away!!, league).map { fold(it) to false }).sortedByDescending { it.first.length }
        }
        /** the game's own text ([elsewhere]) */
        internal val ownText: String by lazy(LazyThreadSafetyMode.NONE) { own(game, league) }
        /** the words of each side's names, home first ([another]) */
        internal val sideWords: Pair<List<String>, List<String>> by lazy(LazyThreadSafetyMode.NONE) {
            fun of(home: Boolean) = sides.filter { it.second == home }.flatMap { it.first.trim().split(' ') }.distinct()
            of(true) to of(false)
        }
    }

    /** How sure a programme called [title] is to show [game] of [league]: [SURE], [MAYBE], or 0 when it does not. */
    fun programme(game: Game, league: League, title: String): Int = programme(Prepared(game, league), fold(title), title)

    /** [programme] for a prepared game and a [title] already [fold]ed in [text] */
    fun programme(p: Prepared, text: String, title: String): Int {
        val game = p.game; val league = p.league
        if (elsewhere(text, p)) return 0
        val leagueWord = league.matchWords.foundIn(text)
        val home = game.home; val away = game.away
        val sure: Boolean
        var oneSide = false
        if (home != null && away != null) {
            val (h, a) = named(text, p.sides)
            sure = h && a
            // "Ligue 1 : PSG - Nantes" is not PSG - OM: the other side it names is another team
            oneSide = (h || a) && !(leagueWord && !sure && another(title, if (h) p.sideWords.second else p.sideWords.first, if (h) p.sideWords.first else p.sideWords.second))
        } else sure = leagueWord && eventWords(game, league).foundIn(text)
        return when {
            // the same two teams, but another of their competitions is named: that one's game, or a mistake of the guide
            sure -> if (!leagueWord && home != null && Leagues.find(text)?.let { it !== league && it.sport == league.sport } == true) MAYBE else SURE
            league.guesses && leagueWord && (oneSide || league.event) -> MAYBE
            else -> 0
        }
    }

    /**
     * [title] opposes a team known to be in the game (its words: [known]) to one that is not the [missing] side: none of
     * its words even begins like one of the missing side's ("Bayern München" for "Munich" does). Only between Latin
     * letters: a name in another alphabet tells nothing.
     */
    private fun another(title: String, missing: List<String>, known: List<String>): Boolean {
        val (a, b) = SportDetect.sides(title) ?: return false
        fun like(x: Set<String>, words: List<String>) = x.any { w -> words.any { it.length >= 3 && it.regionMatches(0, w, 0, 3) } }
        val other = when { like(a, known) && !like(b, known) -> b; like(b, known) && !like(a, known) -> a; else -> return false }
        return other.all { w -> w.all { it in 'a'..'z' || it.isDigit() } } && !like(other, missing)
    }

    /** True when a channel's own name names both sides, as providers' event channels do ("Ligue 1 05: PSG vs OM"). */
    fun channelNamesGame(game: Game, league: League, channelName: String): Boolean {
        if (game.home == null || game.away == null) return false
        return channelNamesGame(Prepared(game, league), fold(channelName))
    }

    /** [channelNamesGame] for a prepared game and a channel name already [fold]ed */
    fun channelNamesGame(p: Prepared, text: String): Boolean {
        if (p.game.home == null || p.game.away == null) return false
        return !elsewhere(text, p) && named(text, p.sides).let { (h, a) -> h && a }
    }

    /**
     * LIKE patterns for a first, wide search of the guide: the longest word of each side's names and, for events, the
     * competition's words. Letters that guides may write with an accent match any letter ("fran_a_s" finds "Français"):
     * [programme] decides afterwards.
     */
    fun terms(game: Game, league: League): List<String> {
        val sides = listOfNotNull(game.home, game.away)
        val texts = sides.flatMap { names(it, league, search = true) } + if (league.event || sides.size < 2) league.words + league.matchOnly else emptyList()
        return texts.mapNotNull { t -> fold(t).trim().split(' ').filter { it.length >= 3 }.maxByOrNull { it.length } }
            .map { w -> "%" + w.map { if (it in ACCENTED) '_' else it }.joinToString("") + "%" }.distinct()
    }

    private const val ACCENTED = "aceinouy"

    /**
     * Whether [title] matches one of the [terms] the way SQLite's `title LIKE term` does: "%word%" patterns,
     * '_' any one character, ASCII letters in either case (what [terms] makes, checked without a query).
     */
    fun likeAny(title: String, terms: List<String>): Boolean = terms.any { likes(title, it) }

    private fun likes(title: String, term: String): Boolean {
        val core = term.removePrefix("%").removeSuffix("%")
        if (core.isEmpty()) return true
        val last = title.length - core.length
        var i = 0
        while (i <= last) {
            var j = 0
            while (j < core.length) {
                val p = core[j]; val c = title[i + j]
                if (p != '_' && p != c && !(p.code < 128 && c.code < 128 && p.lowercaseChar() == c.lowercaseChar())) break
                j++
            }
            if (j == core.length) return true
            i++
        }
        return false
    }

    private val REPLAY = SportDetect.words("highlights", "replay", "classic", "classics", "rewind", "review", "recap", "best of", "magazine",
        "encore", "repeat", "condensed", "extended", "goals", "match of the day", "resume", "resumes", "rediffusion", "temps forts",
        "le meilleur", "retour sur", "avant match", "apres match", "debrief", "differe", "delayed", "re air", "rerun", "differita", "wiederholung", "diferido", "repeticion",
        "repeticao", "reposicao", "resumen", "resumo", "late football club", "telefoot", "canal football club")
    private val LIVE = SportDetect.words("live", "direct", "en direct")
    /** Each sport's own names: a programme naming only another sport is another game ("Basket : Monaco - Paris"). */
    private val SPORT_NAMES = mapOf(
        "soccer" to SportDetect.words("football", "soccer", "foot", "futbol", "fussball", "calcio", "futebol", "voetbal", "ligue 1", "premier league"),
        "rugby" to SportDetect.words("rugby", "top 14", "pro d 2", "xv"),
        "basketball" to SportDetect.words("basketball", "basket", "baloncesto", "nba", "euroleague", "euroligue"),
        "hockey" to SportDetect.words("hockey", "nhl"),
        "football" to SportDetect.words("football americain", "american football", "nfl"),
        "baseball" to SportDetect.words("baseball", "beisbol", "mlb"),
        "handball" to SportDetect.words("handball", "hand", "balonmano"),
        "volleyball" to SportDetect.words("volley", "volleyball"),
    )
    /** Not part of an event's own name ("Etihad Airways Abu Dhabi Grand Prix" -> "abu", "dhabi"). */
    private val GENERIC = setOf("grand", "prix", "airways", "open", "final", "finals", "masters", "championship", "championships", "tour",
        "cup", "world", "series", "international", "presented", "fight", "night", "race", "course", "qualifying", "practice")
    private val CLUB = setOf("fc", "afc", "cf", "sc", "ac", "as", "ssc", "cd", "ud", "vfb", "vfl", "fk", "sk", "rc", "ogc", "losc", "stade", "olympique")
    /** Guides' own names of clubs the feed spells otherwise (French guides first). */
    private val ALIASES: Map<String, List<String>> = mapOf(
        "paris saint germain" to listOf("psg", "paris sg", "paris saint germain"),
        "marseille" to listOf("om", "olympique de marseille"),
        "lyon" to listOf("ol", "olympique lyonnais"),
        "as monaco" to listOf("monaco"),
        "lille" to listOf("losc"),
        "stade rennais" to listOf("rennes"),
        "rc lens" to listOf("lens"),
        "ogc nice" to listOf("nice"),
        "stade brestois" to listOf("brest"),
        "aj auxerre" to listOf("auxerre"),
        "manchester united" to listOf("man united", "man utd"),
        "manchester city" to listOf("man city"),
        "tottenham hotspur" to listOf("tottenham", "spurs"),
        "wolverhampton wanderers" to listOf("wolves"),
        "nottingham forest" to listOf("nottm forest", "nott m forest"),
        "brighton hove albion" to listOf("brighton"),
        "west ham united" to listOf("west ham"),
        "newcastle united" to listOf("newcastle"),
        "leeds united" to listOf("leeds"),
        "internazionale" to listOf("inter", "inter milan", "inter milano"),
        "ac milan" to listOf("milan ac"),
        "bayern munich" to listOf("bayern munchen", "bayern"),
        "borussia dortmund" to listOf("dortmund", "bvb"),
        "atletico madrid" to listOf("atletico", "atleti"),
        "barcelona" to listOf("barca", "fc barcelone", "barcelone"),
        "stade toulousain" to listOf("toulouse"),
        "stade francais paris" to listOf("stade francais"),
        "montpellier herault" to listOf("montpellier"),
        "clermont auvergne" to listOf("clermont", "asm clermont"),
        "castres olympique" to listOf("castres"),
        "racing 92" to listOf("racing 92", "racing"),
        "section paloise" to listOf("pau"),
        "aviron bayonnais" to listOf("bayonne"),
        "usa perpignan" to listOf("perpignan"),
    ).mapKeys { fold(it.key).trim() }

    /** A replay, a magazine, another competition or sport, or a women's or youth game when [game] is not one. */
    private fun elsewhere(text: String, p: Prepared): Boolean {
        val game = p.game; val league = p.league
        if (REPLAY.foundIn(text) && !LIVE.foundIn(text)) return true
        if (league.foldedNot.foundIn(text)) return true
        // a women's league: the men of the same clubs play too, so the programme must say which
        val women = SportDetect.WOMEN.foundIn(text)
        if (league.women && league.sport == SportDetect.FOOTBALL && !women && !league.matchWords.foundIn(text)) return true
        if (!league.event && ((women && !league.women && !SportDetect.WOMEN.foundIn(p.ownText)) ||
                (SportDetect.YOUTH.foundIn(text) && !SportDetect.YOUTH.foundIn(p.ownText)))) return true
        val sport = SPORT_NAMES[game.league.substringBefore('/')] ?: return false
        return !sport.foundIn(text) && SPORT_NAMES.values.any { it.foundIn(text) }
    }

    private fun own(game: Game, league: League) =
        fold((listOf(game.title) + listOfNotNull(game.home, game.away).flatMap { names(it, league) }).joinToString(" "))

    /**
     * Which sides [text] names, from [sides] ([Prepared.sides]: folded, longest first). Longer names first, blanked out
     * once found: "Paris" is not found inside "Paris Saint-Germain".
     */
    private fun named(text: String, sides: List<Pair<String, Boolean>>): Pair<Boolean, Boolean> {
        var rest = text
        var h = false; var a = false
        for ((name, isHome) in sides) {
            if (name !in rest) continue
            rest = rest.replace(name, " ")
            if (isHome) h = true else a = true
        }
        return h to a
    }

    /**
     * A side's names: the feed's, the same without club letters ("AFC Bournemouth" -> "Bournemouth"), and the
     * guides' own names ([ALIASES]); 3 letters at least, but for an alias ("OM", "OL", "PSG"). [search]: a country's in
     * fewer languages, each being one more pattern the whole guide is compared with.
     */
    fun names(side: Side, league: League?, search: Boolean = false): List<String> {
        val feed = (listOf(side.name, side.short) + if (league?.guesses == false) emptyList() else side.names).distinct()
        val bare = feed.map { n -> n.split(' ').dropWhile { fold(it).trim() in CLUB }.dropLastWhile { fold(it).trim() in CLUB }.joinToString(" ") }
        val all = (feed + bare + if (league?.nations == true) Nations.names(side.name, search) else emptyList()).distinct().filter { fold(it).count(Char::isLetter) >= 3 }
        return (all + all.flatMap { ALIASES[fold(it).trim()].orEmpty() }).distinct()
    }

    private val QUALITY = setOf("hd", "fhd", "uhd", "sd", "4", "k", "8", "hevc", "h", "265", "raw", "us", "usa", "uk", "ca", "fr", "tv", "channel", "network", "ott", "vip", "backup", "east", "west")

    /** A channel is the broadcaster [network] the feed names: the same words but for the country and the quality ("US| ESPN 2 FHD"). */
    fun isBroadcaster(network: Set<String>, foldedChannel: String): Boolean {
        if (network.isEmpty() || network.none { w -> foldedChannel.contains(" $w ") }) return false
        return foldedChannel.trim().split(' ').filterTo(HashSet()) { it !in QUALITY } == network
    }

    /** [isBroadcaster]'s words of a network; empty for one that would be found everywhere */
    fun networkWords(network: String): Set<String> = fold(network).trim().split(' ').filterTo(HashSet()) { it !in QUALITY }.takeIf { s -> s.any { it.length >= 3 } }.orEmpty()

    /** The 4+ letter words of a race's or a tournament's own name, without the session (" · Race"), generic words and the league's. */
    private fun eventWords(game: Game, league: League): List<String> {
        val leagueWords = league.matchWords.flatMap { it.trim().split(' ') }.toSet()
        return fold(game.title.substringBefore(" · ")).trim().split(' ')
            .filter { it.length >= 4 && it.all(Char::isLetter) && it !in GENERIC && it !in leagueWords }
            .map { " $it " }
    }

}
