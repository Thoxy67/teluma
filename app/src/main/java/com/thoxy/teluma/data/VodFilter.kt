package com.thoxy.teluma.data

/**
 * What a wall of Movies or Series is narrowed to: a genre, a span of years, a lowest rating ("" / 0: any). Kept as text
 * per playlist and kind. One pass over the list, without regular expressions: lists of 100,000 titles exist.
 */
class VodFilter(/** as shown; compared by [genreKey] */ val genre: String = "", val from: Int = 0, /** 0: any year */ val to: Int = 0, val rating: Int = 0) {
    val on get() = genre.isNotEmpty() || to > 0 || rating > 0
    val years get() = from..to

    fun with(genre: String = this.genre, years: IntRange = this.years, rating: Int = this.rating) = VodFilter(genre, years.first, years.last, rating)

    fun apply(l: List<Vod>): List<Vod> {
        if (!on) return l
        val want = genreKey(genre)
        // a list writes the same few hundred genre texts again and again: each is read once
        val known = HashMap<String, Boolean>()
        return l.filter { v ->
            (rating == 0 || ratingOf(v) >= rating) && (to == 0 || yearOf(v) in from.coerceAtLeast(1)..to) &&
                (want.isEmpty() || v.genre?.let { g -> known.getOrPut(g) { genresOf(g).any { genreKey(it) == want } } } == true)
        }
    }

    fun encode(): String = if (!on) "" else "$from|$to|$rating|$genre"

    /** what a list can be narrowed to; an empty part is not offered */
    class Facets(val genres: List<String>, val years: List<IntRange>, val ratings: List<Int>) {
        val none get() = genres.isEmpty() && years.isEmpty() && ratings.isEmpty()
    }

    companion object {
        val NONE = VodFilter()
        /** genres offered at most, the most frequent ones */
        private const val GENRES = 60

        fun decode(s: String): VodFilter {
            val p = s.split('|', limit = 4)
            if (p.size < 4) return NONE
            return VodFilter(p[3], p[0].toIntOrNull() ?: 0, p[1].toIntOrNull() ?: 0, p[2].toIntOrNull() ?: 0)
        }

        private fun pref(kind: Int) = if (kind == Vod.MOVIE) "vfilter0" else "vfilter1"
        fun of(pl: Long, kind: Int): VodFilter = decode(com.thoxy.teluma.App.prefs.plStr(pl, pref(kind)))
        fun keep(pl: Long, kind: Int, f: VodFilter) = com.thoxy.teluma.App.prefs.plPut(pl, pref(kind), f.encode())

        /** "Drama, Crime / Thriller" one by one; "Action & Adventure" is one genre */
        fun genresOf(text: String?): List<String> = text?.split(',', '/', '|', ';')?.map { it.trim() }?.filter { it.length > 1 } ?: emptyList()

        /** one key for "Science-Fiction", "science fiction" and "SCIENCE FICTION", and for "Drame", "Dramma" and "Drama" */
        fun genreKey(g: String): String {
            if (g.isEmpty()) return ""
            // Arabic written with the letters' drawn forms
            val k = SportDetect.fold(if (g.any { it in '\uFB50'..'\uFEFC' }) java.text.Normalizer.normalize(g, java.text.Normalizer.Form.NFKC) else g).trim()
            return SAME[k] ?: k
        }

        /** the genres of films and series as panels write them, in the languages they mix in one list */
        private val SAME: Map<String, String> by lazy(LazyThreadSafetyMode.PUBLICATION) {
            val m = HashMap<String, String>()
            for (row in listOf(
                "Drama,Drame,Dramma,Dram,Drammatico,Dramat,Драма,دراما",
                "Comedy,Comédie,Comedia,Commedia,Comédia,Komödie,Komedie,Komedi,Comedie,Komedia,Комедия,كوميديا,كوميدي",
                "Crime,Crimen,Krimi,Misdaad,Suç,Policier,Poliziesco,Giallo,Kryminał,Криминал,جريمة",
                "Action,Acción,Azione,Ação,Actie,Aksiyon,Akcja,Боевик,أكشن,حركة",
                "Adventure,Aventure,Aventura,Avventura,Abenteuer,Avontuur,Macera,Przygodowy,Приключения,مغامرة,مغامرات",
                "Action & Adventure,Action et Aventure,Acción y Aventura,Azione e Avventura,Aksiyon & Macera,Actie & Avontuur,Ação e Aventura,حركة ومغامرة",
                "Animation,Animación,Animazione,Animação,Animatie,Animasyon,Animacja,Мультфильм,رسوم متحركة",
                "Mystery,Mystère,Misterio,Mistero,Mistério,Mysterie,Gizem,Tajemnica,Детектив,غموض",
                "Documentary,Documentaire,Documental,Documentales,Documentario,Documentário,Dokumentarfilm,Dokumentation,Belgesel,Documentaar,Dokumentalny,Документальный,وثائقي",
                "Science Fiction,Sci-Fi,Ciencia ficción,Fantascienza,Ficção científica,Sciencefiction,Bilim Kurgu,Фантастика,خيال علمي",
                "Sci-Fi & Fantasy,Science-Fiction & Fantastique,Science Fiction & Fantasy,Bilim Kurgu & Fantazi,خيال علمي وفانتازيا",
                "Fantasy,Fantastique,Fantasía,Fantasia,Fantasie,Fantastik,Fantastico,Фэнтези,فانتازيا",
                "Family,Familial,Famille,Famiglia,Familia,Família,Familie,Aile,Familijny,Семейный,عائلي",
                "Kids,Enfants,Bambini,Kinder,Crianças,Infantil,Çocuk,Детский,أطفال",
                "Horror,Horreur,Terror,Orrore,Korku,Ужасы,رعب",
                "Thriller,Suspense,Suspenso,Gerilim,Триллер,تشويق,إثارة,تشويق وإثارة",
                "Romance,Romantique,Romantico,Romántico,Romantik,Romantiek,Romancy,Liebesfilm,Romans,Мелодрама,رومانسي,رومانسية",
                "Reality,Reality-TV,Télé-réalité,Téléréalité,Réalité,Realidad,Gerçeklik,واقع",
                "War,Guerre,Guerra,Kriegsfilm,Oorlog,Savaş,Военный,حرب",
                "War & Politics,Guerre & Politique,Savaş & Politik,حرب وسياسة",
                "History,Histoire,Historique,Historia,Storia,Storico,História,Historie,Tarih,История,تاريخ,تاريخي",
                "Music,Musique,Música,Musica,Musik,Muziek,Müzik,Музыка,موسيقى",
                "Western,Faroeste,Vahşi Batı,Вестерн", "Soap,Pembe Dizi,أوبرا صابونية", "Religion,Religious,Religieux,ديني",
                "News,Actualités,Noticias,Nachrichten,Nieuws,Haber", "Biography,Biographie,Biografico,Biografía,Biyografi", "Sport,Sports,Deporte,Spor")) {
                val names = row.split(','); val key = SportDetect.fold(names[0]).trim()
                for (n in names) m[SportDetect.fold(n).trim()] = key
            }
            m
        }

        fun ratingOf(v: Vod): Float = v.rating?.replace(',', '.')?.toFloatOrNull() ?: 0f

        /** the year the list gives, else the one of the name; 0: not known */
        fun yearOf(v: Vod): Int {
            yearAt(v.year?.trim() ?: "", 0).let { if (it > 0) return it }
            return yearIn(v.name)
        }

        /** the year a name says for sure: in brackets ("Dune (2021)"), or last after a tag or a dash ("Dune (FR) FHD 2021", "Dune - 2021"); else 0 */
        fun yearIn(n: String): Int {
            var i = n.lastIndexOf('(').coerceAtLeast(n.lastIndexOf('['))
            while (i >= 0) {
                val y = yearAt(n, i + 1)
                if (y > 0 && n.getOrNull(i + 5).let { it == ')' || it == ']' }) return y
                i = if (i == 0) -1 else n.lastIndexOf('(', i - 1).coerceAtLeast(n.lastIndexOf('[', i - 1))
            }
            var e = n.length
            while (e > 0 && (n[e - 1] == ' ' || n[e - 1] == '.')) e--
            val y = if (e > 4) yearAt(n, e - 4) else 0
            if (y == 0 || n[e - 5].isDigit()) return 0
            var b = e - 4
            while (b > 0 && n[b - 1] == ' ') b--
            if (b == 0) return 0
            // "|FR| 2040", "(FR) 1917", "FR - 1917": a film called by a year
            if (n[b - 1] == ')' || n[b - 1] == ']') return if (n.lastIndexOf(if (n[b - 1] == ')') '(' else '[', b - 1).let { it > 0 && titled(n, it) }) y else 0
            if (n[b - 1] in "-–|") return if (b < e - 4 && titled(n, b - 1)) y else 0
            var w = b
            while (w > 0 && n[w - 1] != ' ' && n[w - 1] != ')' && n[w - 1] != ']') w--
            return if (n.substring(w, b) in FilmName.QUALITY && titled(n, w)) y else 0
        }

        /** whether the first [end] characters of [n] hold more than codes in capitals ("|FR| ", "[4K] ", "FR-EN") */
        private fun titled(n: String, end: Int): Boolean {
            var run = 0
            for (i in 0 until end) {
                val c = n[i]
                if (c.isLetterOrDigit()) { if (c.isLetter() && !c.isUpperCase() || ++run > 5) return true } else run = 0
            }
            return false
        }

        private fun yearAt(s: String, at: Int): Int {
            if (at + 4 > s.length) return 0
            var y = 0
            for (i in at until at + 4) { val d = s[i] - '0'; if (d !in 0..9) return 0; y = y * 10 + d }
            return if (y in 1880..2099) y else 0
        }

        /**
         * The choices [l] allows: genres (the most frequent first) when at least one title in five has some, this year
         * and the last one, then the decades, and the whole ratings from 9 down to 5; only those with titles.
         */
        fun facets(l: List<Vod>, thisYear: Int): Facets {
            val texts = HashMap<String, Int>(); val years = IntArray(2100); var best = 0f; var with = 0
            for (v in l) {
                v.genre?.let { g -> texts[g] = (texts[g] ?: 0) + 1; with++ }
                years[yearOf(v)]++
                val r = ratingOf(v); if (r > best) best = r
            }
            // each genre under its most frequent spelling
            val counts = HashMap<String, Int>(); val names = HashMap<String, HashMap<String, Int>>()
            for ((t, n) in texts) for (g in genresOf(t)) {
                val k = genreKey(g).ifEmpty { null } ?: continue
                counts[k] = (counts[k] ?: 0) + n
                names.getOrPut(k) { HashMap() }.let { it[g] = (it[g] ?: 0) + n }
            }
            val genres = if (with * 5 < l.size || counts.size < 2) emptyList() else counts.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
                .take(GENRES).map { e -> names[e.key]!!.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key }).first().key }
            val spans = ArrayList<IntRange>()
            // as for the genres: years that only a few titles give would hide nearly all the others
            if ((l.size - years[0]) * 5 >= l.size) {
                for (y in listOf(thisYear, thisYear - 1)) if (years.getOrElse(y) { 0 } > 0) spans += y..y
                for (d in thisYear / 10 * 10 downTo OLD step 10) if ((d..d + 9).any { years[it] > 0 }) spans += d..d + 9
                if ((1 until OLD).any { years[it] > 0 }) spans += 0 until OLD
            }
            return Facets(genres, spans, (9 downTo 5).filter { best >= it })
        }

        /** the first decade offered by itself */
        const val OLD = 1950
    }
}
