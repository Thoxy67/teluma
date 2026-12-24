package com.thoxy.teluma.data

import java.text.Normalizer

/**
 * Tells sport programmes from the rest of the TV guide, offline, from what the guide itself says: an XMLTV category
 * naming a sport decides; without one, a "Team A vs Team B" / "Team A - Team B" title or a competition's name counts
 * on a sports channel (by its name or group), and a competition's name with a matchup counts anywhere
 * ("Ligue 1 : PSG - OM" on a general channel). Placeholders ("No event", "Pas de programme") and anything a category
 * calls a film or a series never count.
 *
 * Every check is on [fold]ed text: lower case, no accents, punctuation as spaces, digits apart from letters, and a
 * space at both ends so that " word " finds whole words only.
 */
object SportDetect {
    private val MARKS = Regex("\\p{Mn}+")
    private val NON_WORD = Regex("[^\\p{L}\\p{N}]+")
    private val LETTER_DIGIT = Regex("(?<=\\p{L})(?=\\p{N})|(?<=\\p{N})(?=\\p{L})")

    /** " canal 2 fussball ": see the class comment. */
    fun fold(text: String): String {
        foldAscii(text)?.let { return it }
        return foldSlow(text)
    }

    /** [fold] by regular expressions, for any text. */
    internal fun foldSlow(text: String): String {
        val plain = MARKS.replace(Normalizer.normalize(text.lowercase().replace("ß", "ss").replace("œ", "oe").replace("æ", "ae")
            .replace('ł', 'l').replace('đ', 'd').replace('ø', 'o').replace('ı', 'i'), Normalizer.Form.NFD), "")
        return " " + LETTER_DIGIT.replace(NON_WORD.replace(plain, " ").trim(), " ") + " "
    }

    /**
     * [fold] of a plain ASCII text in one pass, without the regular expressions (most guide titles: the Sport section
     * and the guide import fold hundreds of thousands of them); null when the text has other characters.
     */
    private fun foldAscii(text: String): String? {
        val b = StringBuilder(text.length + 2).append(' ')
        var last = 0 // 0 nothing yet / a separator pending after a word, 1 letter, 2 digit
        var gap = false
        for (ch in text) {
            if (ch.code >= 128) return null
            val c = if (ch in 'A'..'Z') ch + 32 else ch
            val kind = if (c in 'a'..'z') 1 else if (c in '0'..'9') 2 else 0
            if (kind == 0) { if (last != 0) gap = true; continue }
            if (gap || (last != 0 && last != kind)) b.append(' ')
            gap = false
            b.append(c)
            last = kind
        }
        return b.append(' ').toString()
    }

    internal fun words(vararg w: String) = w.map(::fold)
    internal fun List<String>.foundIn(folded: String) = any { folded.contains(it) }

    /**
     * Phrases looked for as whole words in [fold]ed text, by their first word: one walk of the text's words instead of
     * a contains() per phrase (a guide import asks for every title).
     */
    internal class Phrases(list: List<String>) {
        private val byFirst = HashMap<String, Array<String>>()
        /** the phrases themselves, without their spaces: [isExactly] */
        private val whole = HashSet<String>()
        init {
            val f = list.map(::fold).filter { it.isNotBlank() }.distinct()
            for ((k, v) in f.groupBy { it.trim().substringBefore(' ') }) byFirst[k] = v.sortedByDescending { it.length }.toTypedArray()
            f.mapTo(whole) { it.trim() }
        }
        fun foundIn(folded: String): Boolean = at(folded) != null
        /** The first phrase in [folded] (the longest one at its place) and where it starts, null when none. */
        fun at(folded: String): Pair<Int, String>? {
            var i = 1
            while (i < folded.length) {
                val j = folded.indexOf(' ', i)
                if (j < 0) break
                if (j > i) byFirst[folded.substring(i, j)]?.let { ps -> for (p in ps) if (folded.startsWith(p, i - 1)) return (i - 1) to p }
                i = j + 1
            }
            return null
        }
        /** [folded] (trimmed) is one of the phrases, nothing more */
        fun isExactly(folded: String) = folded.trim() in whole
    }

    // ---- sports, each with the words that name it in guides (categories and titles), in several languages

    const val FOOTBALL = "football"
    const val RUGBY = "rugby"
    const val TENNIS = "tennis"
    const val MOTOR = "motor"
    const val BASKETBALL = "basketball"
    const val HOCKEY = "hockey"
    const val AMERICAN_FOOTBALL = "american_football"
    const val BASEBALL = "baseball"
    const val CYCLING = "cycling"
    const val GOLF = "golf"
    const val COMBAT = "combat"
    const val HANDBALL = "handball"
    const val VOLLEYBALL = "volleyball"
    const val ATHLETICS = "athletics"
    const val WINTER = "winter"
    const val OTHER = "other"

    /**
     * The sports in the order the Sport screen lists them. Checked in that order on a text, except that American
     * football goes before football ("Football américain", "NFL") and rugby before football ("Coupe du monde de rugby").
     */
    val SPORTS = listOf(FOOTBALL, RUGBY, TENNIS, MOTOR, BASKETBALL, HOCKEY, AMERICAN_FOOTBALL, BASEBALL, CYCLING, GOLF, COMBAT,
        HANDBALL, VOLLEYBALL, ATHLETICS, WINTER, OTHER)

    /**
     * The names of each sport itself, in the languages of the lists ("Fußball", "Piłka nożna", "Футбол", "Μπάσκετ"):
     * a title led by one ("Snooker: UK Championship", "Fotbal") is a game or a race, and they tell the sport before a
     * competition does ("Pallavolo, CEV Champions League"). [OTHER] gathers the sports without a section of their own.
     */
    private val NOUNS: List<Pair<String, List<String>>> = listOf(
        // ("Monday Night Football" is also the Premier League's, in the United Kingdom)
        AMERICAN_FOOTBALL to listOf("college football", "sunday night football", "thursday night football", "football americain", "american football", "futbol americano", "futebol americano", "αμερικάνικο ποδόσφαιρο",
            "американский футбол"),
        RUGBY to listOf("rugby", "rugby union", "rugby league", "регби", "ράγκμπι"),
        FOOTBALL to listOf("football", "soccer", "foot", "fussball", "futbol", "futebol", "futboll", "fudbal", "fotbal", "fotball", "fotboll",
            "fodbold", "voetbal", "calcio", "labdarugas", "pilka nozna", "nogomet", "jalkapallo", "futsal", "ποδόσφαιρο", "футбол", "كرة القدم"),
        TENNIS to listOf("tennis", "tenis", "tenisz", "теннис", "тенис", "τένις"),
        MOTOR to listOf("formule 1", "formula 1", "formel 1", "formula one", "f 1", "формула 1", "motogp", "moto gp", "motorsport", "motorsports",
            "sport auto", "sports mecaniques", "sport mecanique", "rallye", "rally", "nascar", "indycar", "superbike", "motocross", "motociclismo",
            "automobilismo", "motorsport"),
        BASKETBALL to listOf("basket", "basketball", "basket ball", "baloncesto", "basquete", "basquetebol", "basquet", "pallacanestro", "basketbol",
            "basketboll", "kosarlabda", "koszykowka", "kosarka", "баскетбол", "μπάσκετ", "كرة السلة"),
        HOCKEY to listOf("hockey", "ice hockey", "hockey sur glace", "eishockey", "ishockey", "jaakiekko", "hokej", "hokey", "jegkorong", "hoquei", "hoquei em patins", "ledni hokej", "хоккей", "хокей"),
        BASEBALL to listOf("baseball", "beisbol", "бейсбол"),
        CYCLING to listOf("cyclisme", "cycling", "ciclismo", "radsport", "wielrennen", "cykling", "sykkel", "kolarstwo", "cyklistika", "mountainbike", "mountain bike", "vtt", "велоспорт"),
        GOLF to listOf("golf", "гольф"),
        COMBAT to listOf("boxe", "boxing", "boxeo", "boks", "pugilato", "бокс", "mma", "kickboxing", "kick boxing", "wrestling", "lucha libre",
            "judo", "karate", "taekwondo", "arts martiaux", "martial arts", "sporty walki"),
        HANDBALL to listOf("handball", "hand ball", "balonmano", "pallamano", "handebol", "andebol", "hentbol", "kezilabda", "pilka reczna",
            "rukomet", "hazena", "handbal", "гандбол", "χάντμπολ", "كرة اليد"),
        VOLLEYBALL to listOf("volley", "volleyball", "volley ball", "beach volley", "voleibol", "volei", "voleybol", "pallavolo", "siatkowka",
            "odbojka", "volejbal", "volejboll", "roplabda", "волейбол", "βόλεϊ"),
        ATHLETICS to listOf("athletisme", "athletics", "atletismo", "atletica", "leichtathletik", "lekkoatletyka", "atletika", "marathon"),
        WINTER to listOf("ski", "ski alpin", "alpine skiing", "ski jumping", "skispringen", "saut a ski", "biathlon", "biatlon", "patinage",
            "figure skating", "snowboard", "sports d hiver", "winter sports", "esqui", "esqui alpino", "sci", "sci alpino", "narciarstwo",
            "narciarstwo alpejskie", "skoki narciarskie", "biegi narciarskie", "langlauf", "ski de fond", "cross country skiing",
            "alp disiplini", "bobsleigh", "luge", "curling"),
        OTHER to listOf("cricket", "darts", "flechettes", "snooker", "billard", "equitation", "hippisme", "natation", "swimming", "voile",
            "sailing", "aviron", "rowing", "escrime", "fencing", "badminton", "tennis de table", "table tennis", "ping pong", "petanque",
            "surf", "esport", "padel", "squash", "netball", "lacrosse", "triathlon", "gymnastics", "gymnastique", "horse racing", "jumping",
            "show jumping", "equestrian", "hipismo", "powerboat"),
    )
    private val NOUN_PHRASES = NOUNS.map { (s, l) -> s to Phrases(l) }
    private val ANY_NOUN = Phrases(NOUNS.flatMap { it.second })

    private val SPORT_WORDS: List<Pair<String, List<String>>> = listOf(
        AMERICAN_FOOTBALL to words("nfl", "super bowl", "ncaaf", "college football"),
        RUGBY to words("top 14", "pro d 2", "six nations", "6 nations", "xv de france", "champions cup", "super rugby", "urc"),
        FOOTBALL to words("ligue 1", "ligue 2", "premier league", "champions league", "ligue des champions", "europa league", "conference league",
            "coupe de france", "fa cup", "laliga", "la liga", "serie a", "bundesliga", "eredivisie", "liga portugal", "mls", "uefa", "fifa"),
        TENNIS to words("atp", "wta", "roland garros", "wimbledon", "us open", "australian open", "open d australie",
            "coupe davis", "davis cup", "billie jean king cup", "masters 1000", "rolex paris masters"),
        MOTOR to words("grand prix", "moto 2", "moto 3", "wrc", "formule e", "formula e", "endurance", "24 heures du mans"),
        BASKETBALL to words("nba", "wnba", "euroleague", "euroligue", "betclic elite", "ncaab"),
        HOCKEY to words("nhl", "khl"),
        BASEBALL to words("mlb"),
        CYCLING to words("tour de france", "giro", "vuelta", "paris roubaix", "velo", "cyclo cross"),
        GOLF to words("pga", "ryder cup", "lpga", "dp world tour", "liv golf"),
        COMBAT to words("ufc", "catch", "wwe", "pfl"),
        HANDBALL to words("starligue"),
        VOLLEYBALL to words(),
        ATHLETICS to words("diamond league", "ligue de diamant"),
        WINTER to words("slalom", "super g", "downhill", "descente", "discesa libera", "abfahrt", "coupe du monde de ski"),
    ).map { (s, w) -> s to (NOUNS.first { it.first == s }.second.map(::fold) + w) }

    /** Sports without a section of their own: a category naming one keeps a title's league from deciding ("Premier League Darts"). */
    private val OTHER_SPORTS = NOUNS.first { it.first == OTHER }.second.map(::fold)
    /** Words that make a category a sport one without naming the sport. */
    private val GENERIC = words("sport", "sports", "sportif", "sportive", "deporte", "deportes", "esporte", "esportes", "desporto", "spor",
        "спорт", "رياضة", "e sport", "multisports", "jeux olympiques", "olympics", "paralympiques") + OTHER_SPORTS
    private val FILMS = words("film", "films", "movie", "movies", "cinema", "telefilm", "serie", "series", "feuilleton", "soap", "sitcom")
    private val SERIE_A = fold("serie a")
    private val FILLERS = Phrases(listOf("no event", "no events", "off air", "tba", "tbd v tbd", "to be announced", "to be confirmed",
        "check back", "coming up", "coming soon", "pas de programme", "aucun programme", "fin des programmes", "programme a venir",
        "programme a communiquer", "a suivre", "no information", "pas d information", "sem emissao", "sem transmissao", "sendepause",
        "program sportiv", "programme sportif", "coverage of", "fora de horas", "channel"))

    /**
     * Programmes about sport that show no game: magazines, talk, news, highlights and summaries, previews, press
     * conferences, documentaries, the best of past seasons and replays ("Premier League Highlights", "Après-match Pro D2",
     * "Real Sociedad - Sevilla FC (Samenvatting)", "Ligue des champions : Real - PSG (rediffusion)"). Never sport: the
     * page is for what can be watched as it happens.
     */
    private val NOT_LIVE = Phrases(listOf(
        // highlights, summaries
        "highlights", "highlight", "hlts", "hoogtepunten", "samenvatting", "resumen", "resumenes", "resume", "resumes", "resumo", "resumos",
        "rezumat", "rezumate", "sintesi", "zusammenfassung", "sestrih", "zostrih", "skrot", "skroty", "ozet", "στιγμιότυπα", "обзор", "огляд",
        "alle tore", "tous les buts", "top goals", "goals of", "best of", "lo mejor", "il meglio", "le meilleur", "o melhor", "classic match",
        "classic matches", "classics", "legends",
        // magazines, talk, news, studio
        "magazine", "magazin", "le mag", "mag", "podcast", "talk", "talkshow", "show", "review", "preview", "pre show", "preshow", "pregame",
        "pre game", "postgame", "post game", "pre match", "post match", "apres match", "avant match", "debrief", "terugblik",
        "voorbeschouwing", "nabeschouwing", "studio", "news", "noticias", "noticiero", "nouvelles", "nachrichten", "notizie", "stirile",
        "journal", "sportscenter", "sportscentre", "sportsnet central", "interview", "inside", "behind the scenes", "all access", "total access", "this week",
        "tonight", "gameday", "extra", "stories", "story", "the iconic", "paddock", "pit walk", "episode", "edicion", "edition", "дневник",
        "хроники", "εκπομπή", "ιστορίες", "doc", "specials", "special", "report", "impact", "update", "hl", "upcoming",
        "golf central", "full impact", "summary", "kids", "nba action",
        // press conferences, documentaries
        "press conference", "conferenza stampa", "conf stampa", "conference de presse", "pressekonferenz", "rueda de prensa",
        "conferencia de prensa", "documentary", "documentaire", "documental", "documentario", "doku", "dokumentation", "д с", "д ф",
        // replays
        "replay", "rediffusion", "rediff", "re live", "relive", "differita", "wiederholung", "tekrar", "bant", "en diferido", "diferido",
        "repeticion", "herhaling", "powtorka", "differe", "en differe", "delayed", "re air", "rerun", "repeat", "replica", "repeticao",
        "reposicao", "repriza", "reluare", "temps forts", "melhores momentos", "повтор", "إعادة", "ملخص"))

    /** Names of real events that hold a word of [NOT_LIVE] or [FILLERS]: put aside before those are looked for. */
    private val EVENT_NAMES = Phrases(listOf("show jumping", "horse show", "horse of the year show", "special stage", "special stages",
        "special olympics", "legends tour", "extra time", "spring classics", "ardennes classics", "ardennes classic", "channel islands",
        "live coverage of"))

    private fun withoutEventNames(folded: String): String {
        var t = folded
        while (true) t = t.replace((EVENT_NAMES.at(t) ?: return t).second, " ")
    }

    /** Categories of programmes that show no game ("Sports talk", "Sports non-event"); a "Magazine sportif" (Téléfoot) stays */
    private val TALK = Phrases(listOf("talk", "talkshow", "non event", "sports news", "sport news",
        "documentary", "documentaire", "documentales", "documental", "documentario", "dokumentation"))

    /** "S01E66", "S34" at the end, "Ep. 120": an episode of a series */
    private val EPISODE = Regex("\\bS\\d{1,2}\\s?E\\d{1,3}\\b|\\sS\\d{1,2}$|\\bEp\\.?\\s?\\d+\\b")

    /** "LIVE", "EN DIRECT" and the like before a title */
    private val LIVE_WORDS = Phrases(listOf("live", "en direct", "direct", "en vivo", "vivo", "ao vivo", "em direto", "direto", "diretta",
        "in diretta", "uzivo", "na zivo", "canli"))

    private val SPORTS_CHANNELS = Phrases(listOf("sport", "sports", "spor", "sportsnet", "sportdigital", "sportitalia", "sportdeutschland", "deporte",
        "deportes", "teledeporte", "esporte", "esportes", "desporto", "deportivo", "deportiva", "الرياضية", "الرياضة", "رياضة", "sportv", "espn", "bein",
        "dazn", "eurosport", "tsn", "supersport", "l equipe", "lequipe", "infosport", "automoto", "automotorsport", "golf", "foot", "rmc sport",
        "canal sport", "sky sports", "tnt sports", "fox sports", "nba", "nfl", "nhl", "mlb", "ufc", "wwe", "f 1", "tennis", "supertennis",
        "motorvision", "equidia", "polsat sport", "arena sport", "sportklub", "match tv", "ssc", "alkass", "al kass", "abu dhabi sports",
        "multisport", "setanta", "premier league", "serie a", "bundesliga", "eredivisie", "laliga", "liga de campeones", "ligue 1", "lnb tv", "handball tv", "fff tv", "euroleague tv", "lfctv", "mutv",
        "sporting tv", "benfica tv", "tudn", "arryadia", "спорт", "матч", "футбол", "кхл", "бокс"))

    /** Big football clubs: the sport of "Galatasaray - Fenerbahçe" on a channel that says none (clubs as well known in basketball left out). */
    private val CLUBS = Phrases(listOf("arsenal", "chelsea", "liverpool", "tottenham", "manchester united", "manchester city", "man utd", "man city",
        "newcastle", "everton", "aston villa", "west ham", "brentford", "fulham", "crystal palace", "brighton", "wolverhampton", "nottingham forest",
        "leeds", "sunderland", "atletico madrid", "atletico de madrid", "sevilla", "villarreal", "real sociedad", "athletic bilbao", "real betis",
        "celta", "juventus", "inter", "ac milan", "napoli", "lazio", "fiorentina", "atalanta", "sassuolo", "bayern", "dortmund", "leverkusen",
        "rb leipzig", "eintracht", "schalke", "werder", "psg", "paris saint germain", "paris sg", "marseille", "lyon", "lens", "lille",
        "rennes", "nantes", "benfica", "porto", "sporting cp", "ajax", "psv", "feyenoord", "galatasaray", "besiktas", "trabzonspor", "celtic",
        "rangers", "flamengo", "palmeiras", "corinthians", "fluminense", "cruzeiro", "botafogo", "gremio", "santos", "vasco", "boca juniors", "river plate", "al hilal", "al nassr", "al ahly", "zamalek",
        "wydad", "esperance", "dinamo zagreb", "hajduk", "ferencvaros", "legia", "slavia", "sparta praha", "anderlecht",
        "club brugge", "genk"))

    private val VERSUS = Regex("\\S\\s+(?:vs?\\.?|@|at|x|×)\\s+\\S", RegexOption.IGNORE_CASE)
    private val DASH = Regex("\\S\\s+[-–—/]\\s+\\S")
    /** Words that only say "against", "live" or the like: left out of [gameKey]. */
    private val KEY_NOISE = setOf("v", "vs", "at", "x", "live", "direct", "en", "le", "la", "les", "de", "du", "the", "match", "multiplex")

    enum class Verdict { NO, YES, ON_SPORTS_CHANNEL,
        /** on a channel whose own name says sport only ("A - B" or "LIVE: …" alone): a group that holds sports among other channels is not enough */
        ON_SPORTS_NAME }

    /**
     * What a programme says by itself ([categories] as XMLTV gives them); [isSport] with the channel. A category naming
     * a sport decides; without one, a competition or a sport named at the head of the title ("Fußball: …") with a
     * matchup counts anywhere, and so does a sport at the head behind "LIVE" or with an event ("Natation : Championnats du
     * monde"). On sports channels a competition, a matchup, a sport at the head, a sport with an event ("Biatlon Dünya
     * Kupası") or "LIVE" at the head ("LIVE: UK Championship") are enough.
     */
    fun verdict(title: String, categories: List<String>): Verdict {
        val t = fold(title)
        val named = withoutEventNames(t)
        if (FILLERS.foundIn(named)) return Verdict.NO
        val cats = categories.map(::fold)
        if (cats.any(::saysFilm)) return Verdict.NO
        if (NOT_LIVE.foundIn(named) || cats.any(TALK::foundIn)) return Verdict.NO
        if (title.any(Char::isDigit) && EPISODE.containsMatchIn(title)) return Verdict.NO
        if (cats.any(::namesSport)) return Verdict.YES
        val league = Leagues.find(t) != null
        val noun = ANY_NOUN.foundIn(t)
        val head = head(title, t, noun)
        val led = head and LED != 0
        val live = head and LIVE != 0
        val event = noun && EVENTS.foundIn(t)
        val matchup = isMatchup(title, sportsChannel = true)
        if ((league || led) && matchup) return Verdict.YES
        if (led && (live || event)) return Verdict.YES
        if (league || led || event || (matchup && isMatchup(title, sportsChannel = false))) return Verdict.ON_SPORTS_CHANNEL
        // a dash ("Bonsoir Bruxelles – L'actu") or LIVE ("LIVE: De Afspraak") alone: also news and talk do so
        return if (matchup || live) Verdict.ON_SPORTS_NAME else Verdict.NO
    }

    private const val LED = 1
    private const val LIVE = 2
    private val PARTS = Regex("\\s*[|:.,;!()]+\\s*|\\s+[-–—]+\\s+")
    /** Words of a sporting event: with the name of a sport, a title is one ("Biatlon Dünya Kupası", "Natation : Championnats du monde") */
    private val EVENTS = Phrases(listOf("world cup", "coupe du monde", "weltcup", "copa del mundo", "copa do mundo", "coppa del mondo",
        "dunya kupasi", "puchar swiata", "svetovy pohar", "championnat", "championnats", "championship", "championships", "campeonato",
        "campionato", "campionati", "meisterschaft", "weltmeisterschaft", "europameisterschaft", "sampiyonasi", "grand slam", "open",
        "masters", "trophy", "finals", "final", "finale", "grand prix", "jeux olympiques", "olympics", "mondiaux", "mondial", "euro", "wk", "ek"))

    /**
     * The head of the title: [LED] when it is the name of a sport alone in its part ("Snooker: UK Championship",
     * "Football : Coupe d'Allemagne", "Piłka nożna", "Футбол. Чемпионат Англии"; not "Football's Greatest" or "Late
     * Football Club"), [LIVE] when "LIVE", "EN DIRECT" or the like comes first and something follows. [noun]: the title
     * names a sport somewhere.
     */
    private fun head(title: String, folded: String, noun: Boolean): Int {
        if (!noun && LIVE_WORDS.at(folded)?.first != 0) return 0
        var live = false
        for (part in title.split(PARTS)) {
            var f = fold(part)
            if (f.isBlank()) continue
            // "LIVE", "LIVE: …", "LIVE! Хоккей"
            while (true) {
                val (at, w) = LIVE_WORDS.at(f) ?: break
                if (at != 0) break
                live = true
                f = f.substring(w.length - 1)
            }
            if (f.isBlank()) continue
            return (if (live) LIVE else 0) or (if (noun && ANY_NOUN.isExactly(f)) LED else 0)
        }
        return 0
    }

    fun isSport(title: String, categories: List<String>, channelName: String?, groupName: String?): Boolean = when (verdict(title, categories)) {
        Verdict.NO -> false
        Verdict.YES -> true
        Verdict.ON_SPORTS_CHANNEL -> isSportsChannel(channelName, groupName)
        Verdict.ON_SPORTS_NAME -> isSportsChannel(channelName, null)
    }

    /** A sports channel by its name or group ("beIN Sports 1", "RMC Sport", "L'Équipe", a "Sport FR" group). */
    fun isSportsChannel(channelName: String?, groupName: String?): Boolean {
        val f = fold("${channelName.orEmpty()} ${groupName.orEmpty()}")
        // "MagentaSport", "BandSports", "SkySport1": the word at the end of a name written in one piece
        return SPORTS_CHANNELS.foundIn(f) || f.split(' ').any { (it.endsWith("sport") || it.endsWith("sports")) && it.trimEnd('s') !in NO_SPORT }
    }

    private val NO_SPORT = setOf("transport", "passport")

    /** True when [categories] name a sport and none says film or series. */
    fun isSportCategory(categories: List<String>): Boolean = categories.map(::fold).let { c -> c.none(::saysFilm) && c.any(::namesSport) }

    /** True when [categories] call the programme a film or a series ("Serie A" is a league). */
    fun isFilmCategory(categories: List<String>): Boolean = categories.any { saysFilm(fold(it)) }

    /** "A v B", "A vs. B", "A @ B", "A at B", "A x B"; on a sports channel also "A - B", "A – B" and "A / B". */
    fun isMatchup(title: String, sportsChannel: Boolean): Boolean = spaced(title, if (sportsChannel) MATCH_ANY else MATCH_VERSUS)

    internal fun isMatchupByRegex(title: String, sportsChannel: Boolean): Boolean =
        VERSUS.containsMatchIn(title) || (sportsChannel && DASH.containsMatchIn(title))

    private val MATCH_VERSUS = arrayOf("vs.", "vs", "v.", "v", "@", "at", "x", "×")
    private val MATCH_ANY = MATCH_VERSUS + arrayOf("-", "–", "—", "/")
    /** lower case as the regular expressions' IGNORE_CASE matches it ("ſ", the long s, is an "s" to them too) */
    private fun lowerAscii(c: Char) = if (c in 'A'..'Z') c + 32 else if (c == 'ſ') 's' else c
    private fun ws(c: Char) = c == ' ' || c == '\t' || c == '\n' || c == '\u000B' || c == '\u000C' || c == '\r'

    /**
     * [VERSUS] / [DASH] without a regular expression (asked for every programme of a guide import): a non-space,
     * spaces, one of [tokens] (letters in any case, as [lowerAscii]), spaces, a non-space. The spaces are those of `\s`.
     */
    private fun spaced(t: String, tokens: Array<String>): Boolean {
        val n = t.length
        var i = 1
        while (i < n) {
            if (!ws(t[i]) || ws(t[i - 1])) { i++; continue }
            var j = i
            while (j < n && ws(t[j])) j++
            for (tok in tokens) {
                val k = j + tok.length
                if (k >= n || !ws(t[k])) continue
                var same = true
                for (x in tok.indices) { if (lowerAscii(t[j + x]) != tok[x]) { same = false; break } }
                if (!same) continue
                var m = k
                while (m < n && ws(t[m])) m++
                if (m < n) return true
            }
            i = j
        }
        return false
    }

    /**
     * Which sport: from the categories first, then the title (the name of a sport, then a competition), then the
     * channel's name, then a big football club in the title; [OTHER] when none says.
     */
    fun sportOf(title: String, categories: List<String>, channelName: String? = null): String {
        val t = fold(title)
        val league = Leagues.find(t)
        for (c in categories) sportIn(fold(c))?.let {
            // American guides say "Football" for theirs: the title tells ("NFL: Bills at Jets", "College Football: ...")
            return if (it == FOOTBALL && (league?.sport == AMERICAN_FOOTBALL || nounIn(t) == AMERICAN_FOOTBALL)) AMERICAN_FOOTBALL else it
        }
        if (categories.any { OTHER_SPORTS.foundIn(fold(it)) }) return OTHER
        // "NFL Football", "Thursday Night Football": the competition tells which football
        nounIn(t)?.let { return if (it == FOOTBALL && league?.sport == AMERICAN_FOOTBALL) AMERICAN_FOOTBALL else it }
        league?.let { return it.sport }
        sportIn(t)?.let { return it }
        channelName?.let { n -> fold(n).let { f -> (nounIn(f) ?: sportIn(f))?.let { return it } } }
        if (CLUBS.foundIn(t)) return FOOTBALL
        return OTHER
    }

    /** The sport named first in [folded] (the longest name at that place; "football américain" before "football"). */
    private fun nounIn(folded: String): String? {
        var best: String? = null
        var at = Int.MAX_VALUE
        var len = 0
        for ((sport, p) in NOUN_PHRASES) {
            val (i, w) = p.at(folded) ?: continue
            if (i < at || (i == at && w.length > len)) { best = sport; at = i; len = w.length }
        }
        return best
    }

    private fun sportIn(folded: String): String? = SPORT_WORDS.firstOrNull { it.second.foundIn(folded) }?.first

    /** The competition a programme is in, by its title then its categories (null when none is named). */
    fun leagueOf(title: String, categories: List<String>): League? =
        (Leagues.find(fold(title)) ?: categories.firstNotNullOfOrNull { Leagues.find(fold(it)) })?.takeIf { it.sport == sportOf(title, categories) }

    /** The same for one game however guides write it: "EN DIRECT : PSG - OM" -> "psg om". */
    fun gameKey(title: String): String {
        var t = fold(title)
        Leagues.find(t)?.let { l -> for (w in l.words) t = t.replace(fold(w), " ") }
        return t.trim().split(' ').filter { it.isNotEmpty() && it !in KEY_NOISE }.joinToString(" ")
    }

    /**
     * The title only names its channel ("Sky Bundesliga 3" on "|DE| SKY SPORT BUNDESLIGA 3 FHD (EVENT ONLY)", "M+ LaLiga 2"):
     * what event channels show between their games, never a game.
     */
    fun namesChannel(title: String, channelName: String): Boolean {
        val t = fold(title).trim()
        if (t.isEmpty()) return false
        val c = fold(channelName).trim().split(' ').toHashSet()
        if (t.split(' ').all { it in c }) return true
        // "M+ Liga de Campeones 2" on "M. L.CAMPEONES 2": what is left besides the competition
        val l = Leagues.find(" $t ") ?: return false
        var rest = " $t "
        for (w in l.folded) rest = rest.replace(w, " ")
        val words = rest.trim().split(' ').filter { it.isNotEmpty() }
        return words.isNotEmpty() && words.all { it in c }
    }

    private val YEARS = Regex("\\b(?:19|20)\\d\\d\\b")

    /** The title names only years before [year] - 1 ("Madrid 2009: Nadal v Djokovic", "GP Abu Dhabi 2021"): a game of the past. */
    fun ofThePast(title: String, year: Int): Boolean {
        var any = false
        for (m in YEARS.findAll(title)) { if (m.value.toInt() >= year - 1) return false; any = true }
        return any
    }

    /** Words of a side that tell no team ("United", "FC", "Real"), left out of [sides]. */
    private val SIDE_NOISE = setOf("united", "city", "real", "club", "town", "athletic", "atletico", "sporting", "olympique", "rovers",
        "wanderers", "county", "albion", "inter", "women", "men", "live", "direct", "the", "and", "des", "del", "los", "las", "les", "der",
        "die", "das", "vs", "fc", "cf", "sc", "ac", "sv", "fk", "sk", "as", "nk", "afc")
    private val SIDE_SPLIT = Regex("\\s+(?:vs?\\.?|@|at|x|×|-|–|—|/)\\s+|\\s*:\\s+|\\s+\\|\\s+", RegexOption.IGNORE_CASE)
    private val YEAR = Regex("\\b(?:19|20)\\d\\d\\b")

    /**
     * The two sides of a game however a guide writes it, as the words that name each ("Manchester City vs Leeds United -
     * English Premier League 2026/2027 - Week 13" and "Manchester City - Leeds United" -> {manchester} / {leeds}): the
     * first two parts in a row that are neither a competition, a sport nor a season. Null without a matchup.
     */
    fun sides(title: String): Pair<Set<String>, Set<String>>? {
        if (!isMatchup(title, true)) return null
        var last: Set<String>? = null
        for (part in title.split(SIDE_SPLIT)) {
            val f = fold(part)
            val words = if (YEAR.containsMatchIn(part) || Leagues.find(f) != null || ANY_NOUN.foundIn(f)) null
                else f.trim().split(' ').filterTo(HashSet()) { it.length >= 3 && it !in SIDE_NOISE && it.any { c -> !c.isDigit() } }.takeIf { it.isNotEmpty() }
            if (words != null && last != null) return last to words
            last = words
        }
        return null
    }

    /** Women's and youth teams: another game than the men's of the same clubs. */
    internal val WOMEN = Phrases(listOf("women", "womens", "ladies", "feminine", "feminin", "feminines", "femenino", "femenina", "feminino",
        "feminina", "femminile", "frauen", "damen", "vrouwen", "d 1 arkema", "arkema premiere ligue", "liga f", "wsl", "nwsl"))
    internal val YOUTH = Phrases(listOf("youth", "espoirs", "primavera", "reserves", "u 16", "u 17", "u 18", "u 19", "u 20", "u 21", "u 23",
        "moins de 20 ans"))

    /** Which teams of the clubs play: 0 the first men's team (or not said), 1 women, 2 youth or reserves, 3 both. */
    fun team(title: String): Int = fold(title).let { (if (WOMEN.foundIn(it)) 1 else 0) or (if (YOUTH.foundIn(it)) 2 else 0) }

    private fun namesSport(category: String) = GENERIC.foundIn(category) || SPORT_WORDS.any { it.second.foundIn(category) }

    private fun saysFilm(category: String) = FILMS.foundIn(category.replace(SERIE_A, " "))

    /**
     * What the guide database keeps of a programme's categories (column prog.cat): the categories when one names a
     * sport, [FILM_MARK] when one says film or series (a "Batman v Superman" is then never taken for a game), else
     * nothing: the categories of every other programme would only take room.
     */
    fun storedCategories(categories: List<String>): String? = when {
        categories.isEmpty() -> null
        isFilmCategory(categories) -> FILM_MARK
        categories.any { namesSport(fold(it)) } -> categories.joinToString(CAT_SEP.toString()).take(200)
        else -> null
    }

    /** The stored form back to a list of categories ([FILM_MARK] reads as a film category). */
    fun categoriesOf(stored: String?): List<String> = when (stored) {
        null, "" -> emptyList()
        FILM_MARK -> listOf("film")
        else -> stored.split(CAT_SEP)
    }

    /**
     * [verdict] as the guide database keeps it for every programme (column prog.sp, worked out when the guide is
     * stored, from the title and the stored categories): [SP_NO], [SP_YES], [SP_ON_SPORTS_CHANNEL] or [SP_ON_SPORTS_NAME]. Sport then
     * reads only the programmes above 0, by an index, instead of the whole guide.
     */
    fun storedVerdict(title: String, storedCats: String?): Int = when (verdict(title, categoriesOf(storedCats))) {
        Verdict.NO -> SP_NO
        Verdict.YES -> SP_YES
        Verdict.ON_SPORTS_CHANNEL -> SP_ON_SPORTS_CHANNEL
        Verdict.ON_SPORTS_NAME -> SP_ON_SPORTS_NAME
    }

    /** The version of the rules behind the stored verdicts: a new one judges the stored guide again (Db.prepareSport). */
    const val RULES = 4

    const val SP_NO = 0
    const val SP_YES = 1
    const val SP_ON_SPORTS_CHANNEL = 2
    const val SP_ON_SPORTS_NAME = 3

    const val FILM_MARK = "!"
    const val CAT_SEP = '|'
}
