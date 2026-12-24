package com.thoxy.teluma.data

/**
 * A competition. [id] is its ESPN scoreboard path ("soccer/fra.1") when [espn], else a name of this app's own.
 * [words] name it in TV guides (folded with [SportDetect.fold]), [notWords] name look-alikes that rule a programme out.
 * [event] competitions have no teams (a race, a tournament, a fight card); [lateMin] is how long after the start a
 * programme showing it may begin; without [guesses] the guide only ever gives "showing it", never "maybe".
 * [defaultIn]: the countries where its scores are on by default (empty: nowhere, null: everywhere).
 * [nations]: its teams are countries, which guides write in their own language ([Nations]). [women]: a women's
 * competition (its football clubs have a men's team of the same name); [table]: ESPN has a table of it.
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
    val nations: Boolean = false,
    val women: Boolean = false,
    val table: Boolean = false,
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
    /** other sports' world cups, women's and youth ones: not the football of the men's national teams */
    private val OTHER_CUPS = listOf("rugby", "handball", "basket", "basketball", "volleyball", "hockey", "ski", "biathlon", "cricket", "women s", "feminine", "feminin", "femenino",
        "frauen", "u 17", "u 19", "u 20", "u 21", "beach", "futsal", "club world cup", "clubs")

    private val NONE = emptySet<String>()

    private fun soccer(code: String, name: String, defaultIn: Set<String>?, vararg words: String, not: List<String> = emptyList(),
                       nations: Boolean = false, women: Boolean = false, table: Boolean = true) =
        League("soccer/$code", name, SportDetect.FOOTBALL, words.toList(), defaultIn = defaultIn, notWords = not, nations = nations, women = women, table = table)

    /** a cup played by knock-out: no table */
    private fun cup(code: String, name: String, defaultIn: Set<String>?, vararg words: String) = soccer(code, name, defaultIn, *words, table = false)

    private fun rugby(code: String, name: String, defaultIn: Set<String>?, vararg words: String, not: List<String> = emptyList(),
                      nations: Boolean = false, table: Boolean = true) =
        League("rugby/$code", name, SportDetect.RUGBY, words.toList(), lateMin = 30, defaultIn = defaultIn, notWords = not, nations = nations, table = table)

    private fun own(id: String, name: String, sport: String, vararg words: String) = League(id, name, sport, words.toList(), espn = false)

    val ALL: List<League> = listOf(
        soccer("fra.1", "Ligue 1", FR, "ligue 1", "ligue 1 mcdonald s", "ligue 1 uber eats", "чемпионат франции"),
        // the other confederations' and sports' Champions Leagues are competitions of their own (below)
        League("soccer/uefa.champions", "Champions League", SportDetect.FOOTBALL, listOf("champions league", "ligue des champions", "ucl",
            "liga de campeones", "liga dos campeoes", "liga dei campioni", "liga campionilor", "liga e kampioneve", "liga prvaka", "liga mistrzow",
            "sampiyonlar ligi", "лига чемпионов", "лига на шампионите", "ліга чемпіонів"), defaultIn = null,
            notWords = listOf("global champions", "basketball champions", "volleyball", "women s champions", "азии", "азії", "ehf", "cev",
                "afc", "caf", "handball", "handbal", "volley", "volejboll", "pallavolo"), table = true),
        soccer("uefa.europa", "Europa League", FR + UK + setOf("ES", "IT", "DE", "PT", "NL"), "europa league", "ligue europa", "liga europa",
            "uefa europa", "avrupa ligi", "лига европы", "лига европа", "ліга європи"),
        soccer("uefa.europa.conf", "Conference League", FR, "conference league", "ligue europa conference"),
        soccer("fra.2", "Ligue 2", emptySet(), "ligue 2", "ligue 2 bkt"),
        cup("fra.coupe_de_france", "Coupe de France", FR, "coupe de france"),
        League("soccer/eng.1", "Premier League", SportDetect.FOOTBALL, listOf("premier league", "epl", "чемпионат англии"), defaultIn = null,
            notWords = listOf("darts", "indian premier league", "ipl", "russian premier league", "ukrainian premier league", "egyptian",
                "netball", "snooker", "hockey", "kazakhstan", "bangladesh", "lebanese", "nigeria", "nigerian", "premier league of"), table = true),
        soccer("esp.1", "LaLiga", setOf("ES"), "laliga", "la liga", "liga espagnole", "чемпионат испании", "ла лига"),
        League("soccer/ita.1", "Serie A", SportDetect.FOOTBALL, listOf("serie a", "чемпионат италии"), defaultIn = setOf("IT"),
            matchOnly = listOf("calcio"), table = true,
            notWords = listOf("brasileirao", "brasileiro", "brasil", "brazil", "femminile", "serie a1", "serie a2")),
        League("soccer/ger.1", "Bundesliga", SportDetect.FOOTBALL, listOf("bundesliga", "чемпионат германии", "бундеслига"), defaultIn = setOf("DE", "AT", "CH"),
            notWords = listOf("2 bundesliga", "admiral bundesliga", "osterreich", "austria", "frauen", "handball", "basketball", "hockey"), table = true),
        soccer("por.1", "Liga Portugal", setOf("PT"), "liga portugal", "primeira liga", "liga portuguesa", "чемпионат португалии"),
        soccer("ned.1", "Eredivisie", setOf("NL"), "eredivisie", "чемпионат нидерландов"),
        cup("eng.fa", "FA Cup", UK, "fa cup"),
        soccer("usa.1", "MLS", setOf("US", "CA"), "mls"),
        rugby("270559", "Top 14", FR, "top 14"),
        rugby("180659", "Six Nations", FR + UK + setOf("IT"), "six nations", "6 nations", "tournoi des six nations", "tournoi des 6 nations", nations = true),
        rugby("267979", "Premiership Rugby", UK, "premiership rugby", "gallagher prem", "prem rugby"),
        rugby("270557", "United Rugby Championship", setOf("IE", "GB", "ZA", "IT"), "united rugby championship", "urc"),
        rugby("242041", "Super Rugby", setOf("NZ", "AU"), "super rugby"),
        rugby("244293", "Rugby Championship", setOf("NZ", "AU", "ZA", "AR"), "rugby championship", nations = true),
        rugby("289234", "Test matches", FR + UK, "test match", "tournee d automne", "autumn nations", "xv de france", nations = true, table = false),
        rugby("271937", "Champions Cup", FR + UK, "champions cup", "investec champions cup", not = listOf("world champions cup")),
        rugby("272073", "Challenge Cup", FR + UK, "epcr challenge cup", "rugby challenge cup", "challenge cup", not = listOf("rugby league", "volley", "cev", "ehf")),
        rugby("164205", "Rugby World Cup", null, "coupe du monde de rugby", "rugby world cup", nations = true),
        League("racing/f1", "Formula 1", SportDetect.MOTOR, listOf("formule 1", "formula 1", "formula one", "f1"), event = true, matchOnly = listOf("grand prix"),
            notWords = listOf("motogp", "moto gp", "moto2", "moto3", "indycar", "formule 2", "formula 2", "formule 3", "formula 3",
                "formule e", "formula e", "f2", "f3", "f1 academy", "f1h2o", "powerboat"), defaultIn = null, table = true),
        League("racing/nascar-premier", "NASCAR Cup Series", SportDetect.MOTOR, listOf("nascar", "nascar cup series"), event = true, defaultIn = setOf("US"),
            notWords = listOf("truck", "xfinity", "o reilly", "arca", "whelen"), table = true),
        League("tennis/atp", "ATP", SportDetect.TENNIS, listOf("atp"), event = true, notWords = listOf("wta"), defaultIn = null, matchOnly = listOf("tennis")),
        League("tennis/wta", "WTA", SportDetect.TENNIS, listOf("wta"), event = true, notWords = listOf("atp"), defaultIn = FR, matchOnly = listOf("tennis")),
        League("basketball/nba", "NBA", SportDetect.BASKETBALL, listOf("nba"), defaultIn = null, table = true),
        League("basketball/wnba", "WNBA", SportDetect.BASKETBALL, listOf("wnba"), defaultIn = emptySet(), women = true, table = true),
        League("hockey/nhl", "NHL", SportDetect.HOCKEY, listOf("nhl"), defaultIn = setOf("US", "CA"), table = true),
        League("football/nfl", "NFL", SportDetect.AMERICAN_FOOTBALL, listOf("nfl"), defaultIn = setOf("US", "CA"), table = true),
        League("baseball/mlb", "MLB", SportDetect.BASEBALL, listOf("mlb"), defaultIn = setOf("US", "CA"), table = true),
        League("mma/ufc", "UFC", SportDetect.COMBAT, listOf("ufc"), event = true, lateMin = 300, defaultIn = emptySet()),
        League("mma/pfl", "PFL", SportDetect.COMBAT, listOf("pfl"), event = true, lateMin = 300, defaultIn = emptySet()),
        // national teams
        soccer("fifa.world", "World Cup", null, "fifa world cup", "coupe du monde de football", "coupe du monde de la fifa", "copa mundial de la fifa", "fussball wm",
            not = OTHER_CUPS, nations = true),
        soccer("uefa.euro", "Euro", null, "uefa euro", "euro de football", "championnat d europe de football", "fussball em", not = OTHER_CUPS, nations = true),
        soccer("uefa.nations", "Nations League", FR + UK + setOf("ES", "IT", "DE", "PT", "NL", "HR"), "nations league", "ligue des nations", "liga de naciones", "liga das nacoes",
            "лига наций", not = listOf("volley", "volleyball", "women s nations league", "concacaf"), nations = true),
        soccer("fifa.worldq.uefa", "World Cup qualifiers", null, "world cup qualifier", "world cup qualifiers", "world cup qualifying", "qualifications coupe du monde",
            "eliminatoires coupe du monde", "eliminatoires de la coupe du monde", "wm qualifikation", not = OTHER_CUPS, nations = true),
        soccer("fifa.friendly", "International friendlies", NONE, "international friendly", "match amical international", "amistoso internacional", "amichevole internazionale",
            not = OTHER_CUPS, nations = true, table = false),
        soccer("caf.nations", "Africa Cup of Nations", FR, "coupe d afrique des nations", "africa cup of nations", "afcon", "copa africana de naciones", "copa africana de nacoes",
            "coppa d africa", "afrika cup", "كاس امم افريقيا", not = OTHER_CUPS, nations = true),
        // other clubs' competitions
        soccer("fra.w.1", "Arkema Première Ligue", NONE, "arkema premiere ligue", "d 1 arkema", "premiere ligue feminine", women = true),
        soccer("uefa.wchampions", "Women's Champions League", NONE, "women s champions league", "ligue des champions feminine", "champions league femenina", "womens champions league",
            women = true),
        soccer("eng.2", "Championship", NONE, "efl championship", "sky bet championship"),
        cup("eng.league_cup", "Carabao Cup", UK, "carabao cup", "efl cup", "coupe de la ligue anglaise"),
        soccer("esp.2", "LaLiga 2", NONE, "laliga 2", "la liga 2", "laliga hypermotion", "segunda division espanola"),
        cup("esp.copa_del_rey", "Copa del Rey", setOf("ES"), "copa del rey", "taca do rei", "coupe du roi", "кубок испании"),
        soccer("ita.2", "Serie B", NONE, "serie b", "serie bkt", not = listOf("brasileirao", "brasileiro", "brasil", "brazil", "femminile", "basket", "volley", "pallavolo", "rugby")),
        cup("ita.coppa_italia", "Coppa Italia", setOf("IT"), "coppa italia", "taca de italia", "copa de italia", "copa italia", "кубок италии"),
        soccer("ger.2", "2. Bundesliga", NONE, "2 bundesliga", not = listOf("handball", "basketball", "frauen", "hockey", "osterreich", "austria")),
        cup("ger.dfb_pokal", "DFB-Pokal", setOf("DE"), "dfb pokal", "coupe d allemagne", "copa de alemania", "taca da alemanha", "кубок германии"),
        soccer("bel.1", "Jupiler Pro League", setOf("BE"), "jupiler pro league", "belgian pro league", "pro league belge", "championnat de belgique"),
        soccer("tur.1", "Süper Lig", setOf("TR"), "super lig", "turkish super league", "turkish super lig", "championnat de turquie", "чемпионат турции", "liga turca"),
        soccer("ksa.1", "Saudi Pro League", setOf("SA"), "saudi pro league", "roshn saudi league", "liga arabia saudita", "liga saudi"),
        soccer("sco.1", "Scottish Premiership", NONE, "scottish premiership", "scottish premier league"),
        soccer("gre.1", "Super League Greece", setOf("GR"), "super league greece", "greek super league", "stoiximan super league"),
        soccer("bra.1", "Brasileirão", setOf("BR"), "brasileirao", "brasileirao serie a", "campeonato brasileiro", "brasileiro serie a", not = listOf("serie b", "serie c", "feminino")),
        soccer("arg.1", "Liga Profesional", setOf("AR"), "liga profesional argentina", "liga profesional de futbol", "primera division argentina", "torneo betano"),
        soccer("conmebol.libertadores", "Copa Libertadores", setOf("BR", "AR"), "copa libertadores", "libertadores", not = listOf("femenina", "feminina")),
        soccer("caf.champions", "CAF Champions League", NONE, "caf champions league", "ligue des champions africaine", "ligue des champions de la caf"),
        soccer("fifa.cwc", "Club World Cup", NONE, "club world cup", "coupe du monde des clubs", "mundial de clubes", "coppa del mondo per club",
            not = listOf("volley", "volleyball", "basket", "basketball", "handball", "hockey")),
        // named in guides, no scores
        own("euroleague", "EuroLeague", SportDetect.BASKETBALL, "euroleague", "euroligue"),
        own("betclic_elite", "Betclic Élite", SportDetect.BASKETBALL, "betclic elite"),
        own("pro_d2", "Pro D2", SportDetect.RUGBY, "pro d2"),
        own("motogp", "MotoGP", SportDetect.MOTOR, "motogp", "moto gp"),
        own("starligue", "Liqui Moly StarLigue", SportDetect.HANDBALL, "starligue"),
        own("tour_de_france", "Tour de France", SportDetect.CYCLING, "tour de france"),
        own("roland_garros", "Roland-Garros", SportDetect.TENNIS, "roland garros"),
        own("wimbledon", "Wimbledon", SportDetect.TENNIS, "wimbledon"),
        own("afc_champions", "AFC Champions League", SportDetect.FOOTBALL, "afc champions league", "afc champions league elite",
            "afc champions league two", "лига чемпионов азии", "ліга чемпіонів азії"),
        own("ehf_champions", "EHF Champions League", SportDetect.HANDBALL, "ehf champions league", "ehf men s champions league", "ehf women s champions league"),
        own("cev_champions", "CEV Champions League", SportDetect.VOLLEYBALL, "cev champions league"),
        own("bcl", "Basketball Champions League", SportDetect.BASKETBALL, "basketball champions league"),
        own("khl", "KHL", SportDetect.HOCKEY, "khl", "кхл"),
        own("efl", "EFL", SportDetect.FOOTBALL, "efl"),
    )

    /** the ids competitions had before ESPN's scores of them were shown: what was stored with one still finds it */
    private val OLD_IDS = mapOf("champions_cup" to "rugby/271937", "caf_champions" to "soccer/caf.champions", "coppa_italia" to "soccer/ita.coppa_italia",
        "copa_del_rey" to "soccer/esp.copa_del_rey", "dfb_pokal" to "soccer/ger.dfb_pokal", "super_lig" to "soccer/tur.1", "saudi_pro" to "soccer/ksa.1")

    private val BY_ID = ALL.associateBy { it.id }

    fun byId(id: String): League? = BY_ID[id] ?: OLD_IDS[id]?.let { BY_ID[it] }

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
     * Where a team followed from a game of [leagueId] plays: a club in its country's competitions and Europe's, a women's
     * or a national team in those of its kind. The big ones of its [family] when that game does not tell its country (a
     * Champions League one, a team typed in the settings): each competition is a request a day.
     */
    fun of(family: String, leagueId: String): List<League> {
        val all = withScores.filter { family(it.id) == family }
        val from = byId(leagueId)
        if (from?.nations == true) return all.filter { it.nations }
        if (from?.women == true) return all.filter { it.women }
        val men = all.filter { !it.nations && !it.women }
        if (family == "rugby") return if (from == null) all else men.filter { it === from || it.id in RUGBY_EUROPE }
        val country = leagueId.substringAfter("soccer/", "").substringBefore('.').takeIf { it.length == 3 }
            ?: return if (family == "soccer") men.filter { it.id in WIDE } else all
        return men.filter { it.id.startsWith("soccer/$country.") || it.id.startsWith("soccer/uefa.") }
    }

    private val RUGBY_EUROPE = setOf("rugby/271937", "rugby/272073")
    private val WIDE = listOf("fra.1", "fra.2", "fra.coupe_de_france", "uefa.champions", "uefa.europa", "uefa.europa.conf", "eng.1", "eng.fa", "esp.1", "ita.1",
        "ger.1", "por.1", "ned.1", "usa.1").mapTo(HashSet()) { "soccer/$it" }

    /** What a followed team is keyed on: ESPN keeps a club's id in every football competition, so "soccer" covers them all. */
    fun family(leagueId: String): String = leagueId.substringBefore('/').let { if (it == "soccer" || it == "rugby") it else leagueId }
}
