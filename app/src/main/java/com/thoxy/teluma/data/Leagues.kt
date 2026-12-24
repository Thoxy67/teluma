package com.thoxy.teluma.data

/**
 * A competition. [id] is its ESPN scoreboard path ("soccer/fra.1") when [espn], else a name of this app's own.
 * [words] name it in TV guides (folded with [SportDetect.fold]), [notWords] name look-alikes that rule a programme out.
 * [event] competitions have no teams (a race, a tournament, a fight card); [lateMin] is how long after the start a
 * programme showing it may begin; without [guesses] the guide only ever gives "showing it", never "maybe".
 * [defaultIn]: the countries where its scores are on by default (empty: nowhere, null: everywhere).
 */
class League(
    val id: String,
    val name: String,
    val sport: String,
    val words: List<String>,
    val espn: Boolean = true,
    val event: Boolean = false,
    val lateMin: Int = 45,
    val notWords: List<String> = emptyList(),
    val guesses: Boolean = true,
    val defaultIn: Set<String>? = emptySet(),
    /** words that say a programme may show it, but are too wide to name it ("tennis" for the ATP) */
    val matchOnly: List<String> = emptyList(),
) {
    internal val folded = words.map(SportDetect::fold)
    /** what [GameMatch] looks for: [words] and [matchOnly] */
    internal val matchWords = (words + matchOnly).map(SportDetect::fold)
    internal val foldedNot = notWords.map(SportDetect::fold)
}

/** The competitions Sport knows: those with ESPN scores (Settings > Sport > Leagues) and others guides name often. */
object Leagues {
    private val FR = setOf("FR", "BE", "CH", "LU", "MC")
    private val UK = setOf("GB", "IE")

    private fun soccer(code: String, name: String, defaultIn: Set<String>?, vararg words: String) =
        League("soccer/$code", name, SportDetect.FOOTBALL, words.toList(), defaultIn = defaultIn)

    private fun rugby(code: String, name: String, defaultIn: Set<String>?, vararg words: String) =
        League("rugby/$code", name, SportDetect.RUGBY, words.toList(), lateMin = 30, defaultIn = defaultIn)

    private fun own(id: String, name: String, sport: String, vararg words: String) = League(id, name, sport, words.toList(), espn = false)

    val ALL: List<League> = listOf(
        soccer("fra.1", "Ligue 1", FR, "ligue 1", "ligue 1 mcdonald s", "ligue 1 uber eats", "чемпионат франции"),
        // the other confederations' and sports' Champions Leagues are competitions of their own (below)
        League("soccer/uefa.champions", "Champions League", SportDetect.FOOTBALL, listOf("champions league", "ligue des champions", "ucl",
            "liga de campeones", "liga dos campeoes", "liga dei campioni", "liga campionilor", "liga e kampioneve", "liga prvaka", "liga mistrzow",
            "sampiyonlar ligi", "лига чемпионов", "лига на шампионите", "ліга чемпіонів"), defaultIn = null,
            notWords = listOf("global champions", "basketball champions", "volleyball", "women s champions", "азии", "азії", "ehf", "cev",
                "afc", "caf", "handball", "handbal", "volley", "volejboll", "pallavolo")),
        soccer("uefa.europa", "Europa League", FR + UK + setOf("ES", "IT", "DE", "PT", "NL"), "europa league", "ligue europa", "liga europa",
            "uefa europa", "avrupa ligi", "лига европы", "лига европа", "ліга європи"),
        soccer("uefa.europa.conf", "Conference League", FR, "conference league", "ligue europa conference"),
        soccer("fra.2", "Ligue 2", emptySet(), "ligue 2", "ligue 2 bkt"),
        soccer("fra.coupe_de_france", "Coupe de France", FR, "coupe de france"),
        League("soccer/eng.1", "Premier League", SportDetect.FOOTBALL, listOf("premier league", "epl", "чемпионат англии"), defaultIn = null,
            notWords = listOf("darts", "indian premier league", "ipl", "russian premier league", "ukrainian premier league", "egyptian",
                "netball", "snooker", "hockey", "kazakhstan", "bangladesh", "lebanese", "nigeria", "nigerian", "premier league of")),
        soccer("esp.1", "LaLiga", setOf("ES"), "laliga", "la liga", "liga espagnole", "чемпионат испании", "ла лига"),
        League("soccer/ita.1", "Serie A", SportDetect.FOOTBALL, listOf("serie a", "чемпионат италии"), defaultIn = setOf("IT"),
            matchOnly = listOf("calcio"),
            notWords = listOf("brasileirao", "brasileiro", "brasil", "brazil", "femminile", "serie a1", "serie a2")),
        League("soccer/ger.1", "Bundesliga", SportDetect.FOOTBALL, listOf("bundesliga", "чемпионат германии", "бундеслига"), defaultIn = setOf("DE", "AT", "CH"),
            notWords = listOf("2 bundesliga", "admiral bundesliga", "osterreich", "austria", "frauen", "handball", "basketball", "hockey")),
        soccer("por.1", "Liga Portugal", setOf("PT"), "liga portugal", "primeira liga", "liga portuguesa", "чемпионат португалии"),
        soccer("ned.1", "Eredivisie", setOf("NL"), "eredivisie", "чемпионат нидерландов"),
        soccer("eng.fa", "FA Cup", UK, "fa cup"),
        soccer("usa.1", "MLS", setOf("US", "CA"), "mls"),
        rugby("270559", "Top 14", FR, "top 14"),
        rugby("180659", "Six Nations", FR + UK + setOf("IT"), "six nations", "6 nations", "tournoi des six nations", "tournoi des 6 nations"),
        rugby("267979", "Premiership Rugby", UK, "premiership rugby", "gallagher prem", "prem rugby"),
        rugby("270557", "United Rugby Championship", setOf("IE", "GB", "ZA", "IT"), "united rugby championship", "urc"),
        rugby("242041", "Super Rugby", setOf("NZ", "AU"), "super rugby"),
        rugby("244293", "Rugby Championship", setOf("NZ", "AU", "ZA", "AR"), "rugby championship"),
        rugby("289234", "Test matches", FR + UK, "test match", "tournee d automne", "autumn nations", "xv de france"),
        rugby("164205", "Rugby World Cup", null, "coupe du monde de rugby", "rugby world cup"),
        League("racing/f1", "Formula 1", SportDetect.MOTOR, listOf("formule 1", "formula 1", "formula one", "f1"), event = true, matchOnly = listOf("grand prix"),
            notWords = listOf("motogp", "moto gp", "moto2", "moto3", "indycar", "formule 2", "formula 2", "formule 3", "formula 3",
                "formule e", "formula e", "f2", "f3", "f1 academy", "f1h2o", "powerboat"), defaultIn = null),
        League("tennis/atp", "ATP", SportDetect.TENNIS, listOf("atp"), event = true, notWords = listOf("wta"), defaultIn = null, matchOnly = listOf("tennis")),
        League("tennis/wta", "WTA", SportDetect.TENNIS, listOf("wta"), event = true, notWords = listOf("atp"), defaultIn = FR, matchOnly = listOf("tennis")),
        League("basketball/nba", "NBA", SportDetect.BASKETBALL, listOf("nba"), defaultIn = null),
        League("hockey/nhl", "NHL", SportDetect.HOCKEY, listOf("nhl"), defaultIn = setOf("US", "CA")),
        League("football/nfl", "NFL", SportDetect.AMERICAN_FOOTBALL, listOf("nfl"), defaultIn = setOf("US", "CA")),
        League("baseball/mlb", "MLB", SportDetect.BASEBALL, listOf("mlb"), defaultIn = setOf("US", "CA")),
        League("mma/ufc", "UFC", SportDetect.COMBAT, listOf("ufc"), event = true, lateMin = 300, defaultIn = emptySet()),
        // named in guides, no scores
        own("euroleague", "EuroLeague", SportDetect.BASKETBALL, "euroleague", "euroligue"),
        own("betclic_elite", "Betclic Élite", SportDetect.BASKETBALL, "betclic elite"),
        own("pro_d2", "Pro D2", SportDetect.RUGBY, "pro d2"),
        League("champions_cup", "Champions Cup", SportDetect.RUGBY, listOf("champions cup"), espn = false, notWords = listOf("world champions cup")),
        own("motogp", "MotoGP", SportDetect.MOTOR, "motogp", "moto gp"),
        own("starligue", "Liqui Moly StarLigue", SportDetect.HANDBALL, "starligue"),
        own("tour_de_france", "Tour de France", SportDetect.CYCLING, "tour de france"),
        own("roland_garros", "Roland-Garros", SportDetect.TENNIS, "roland garros"),
        own("wimbledon", "Wimbledon", SportDetect.TENNIS, "wimbledon"),
        own("afc_champions", "AFC Champions League", SportDetect.FOOTBALL, "afc champions league", "afc champions league elite",
            "afc champions league two", "лига чемпионов азии", "ліга чемпіонів азії"),
        own("caf_champions", "CAF Champions League", SportDetect.FOOTBALL, "caf champions league"),
        own("coppa_italia", "Coppa Italia", SportDetect.FOOTBALL, "coppa italia", "taca de italia", "copa de italia", "copa italia", "кубок италии"),
        own("copa_del_rey", "Copa del Rey", SportDetect.FOOTBALL, "copa del rey", "taca do rei", "coupe du roi", "кубок испании"),
        own("dfb_pokal", "DFB-Pokal", SportDetect.FOOTBALL, "dfb pokal", "coupe d allemagne", "copa de alemania", "taca da alemanha", "кубок германии"),
        own("super_lig", "Süper Lig", SportDetect.FOOTBALL, "super lig", "turkish super league", "turkish super lig", "championnat de turquie", "чемпионат турции", "liga turca"),
        own("saudi_pro", "Saudi Pro League", SportDetect.FOOTBALL, "saudi pro league", "roshn saudi league", "liga arabia saudita", "liga saudi"),
        own("ehf_champions", "EHF Champions League", SportDetect.HANDBALL, "ehf champions league", "ehf men s champions league", "ehf women s champions league"),
        own("cev_champions", "CEV Champions League", SportDetect.VOLLEYBALL, "cev champions league"),
        own("bcl", "Basketball Champions League", SportDetect.BASKETBALL, "basketball champions league"),
        own("khl", "KHL", SportDetect.HOCKEY, "khl", "кхл"),
        own("efl", "EFL", SportDetect.FOOTBALL, "efl", "efl championship", "sky bet championship", "carabao cup", "efl cup"),
    )

    private val BY_ID = ALL.associateBy { it.id }

    fun byId(id: String): League? = BY_ID[id]

    /** The leagues with scores, in the order of Settings > Sport > Leagues. */
    val withScores get() = ALL.filter { it.espn }

    /** Ids of the leagues on by default for [country] (an ISO code, "" when unknown). */
    fun defaults(country: String): Set<String> = withScores.filter { it.defaultIn == null || country in it.defaultIn }.mapTo(LinkedHashSet()) { it.id }

    /**
     * The competition [folded] text names, the most precise first (a Grand Slam before "tennis", "Ligue 1" before
     * nothing): the longest matching word wins. Null when none is named.
     */
    fun find(folded: String): League? {
        // only the leagues one of whose words starts with a word of the text can be named in it (a guide import asks
        // for every title): checked in the order of ALL, as a walk of them all would
        var picked: BooleanArray? = null
        var i = 0
        while (i < folded.length) {
            val j = folded.indexOf(' ', i).let { if (it < 0) folded.length else it }
            if (j > i) BY_FIRST[folded.substring(i, j)]?.let { ls -> val p = picked ?: BooleanArray(ALL.size).also { picked = it }; for (x in ls) p[x] = true }
            i = j + 1
        }
        val p = picked ?: return null
        var best: League? = null
        var len = 0
        for ((k, l) in ALL.withIndex()) if (p[k]) for (w in l.folded) if (w.length > len && folded.contains(w) && l.foldedNot.none { folded.contains(it) }) { best = l; len = w.length }
        return best
    }

    /** the first word of each folded word of a league ("ligue" of " ligue 1 ") -> indexes in [ALL] */
    private val BY_FIRST: Map<String, IntArray> = HashMap<String, MutableSet<Int>>().apply {
        for ((k, l) in ALL.withIndex()) for (w in l.folded) w.trim().substringBefore(' ').takeIf { it.isNotEmpty() }?.let { getOrPut(it) { LinkedHashSet() } += k }
    }.mapValues { it.value.toIntArray() }

    /**
     * Where a club followed from a game of [leagueId] plays: its country's competitions and Europe's. All those of its
     * [family] when that game does not tell its country (a Champions League one, a team typed in the settings).
     */
    fun of(family: String, leagueId: String): List<League> {
        val all = withScores.filter { family(it.id) == family }
        val country = leagueId.substringAfter("soccer/", "").substringBefore('.').takeIf { it.length == 3 } ?: return all
        return all.filter { it.id.startsWith("soccer/$country.") || it.id.startsWith("soccer/uefa.") }
    }

    /** What a followed team is keyed on: ESPN keeps a club's id in every football competition, so "soccer" covers them all. */
    fun family(leagueId: String): String = leagueId.substringBefore('/').let { if (it == "soccer" || it == "rugby") it else leagueId }
}
