package com.thoxy.teluma.data

/**
 * The tables of teluma.db and how each version turns into the next, as SQL alone ([exec] runs one statement): [Db] runs
 * it on a device, the tests on the sqlite3 command, from every version there was.
 */
internal object Schema {
    const val VERSION = 14

    /** what is locked by its name in one playlist is locked in all: how locks applied before version 12 ([v12], older backups) */
    const val LOCKS_IN_ALL = "INSERT OR IGNORE INTO flag(pl,kind,k) SELECT p.id,f.kind,f.k FROM flag f, playlist p WHERE f.kind='lock' AND (f.k LIKE 'g:%' OR f.k LIKE 'c:m:%')"

    /** what the user made: kept whatever happens. The other tables are downloaded again. */
    val USER_TABLES = listOf("playlist", "fav", "recent", "progress", "mylist", "reminder", "recording", "recrule", "flag", "parked", "download")

    fun create(exec: (String) -> Unit) {
        v1(exec)
        exec("ALTER TABLE playlist ADD COLUMN opts INTEGER DEFAULT 3")
        for (v in 3..VERSION) step(v, exec)
        guideIndexes(exec)
    }

    fun upgrade(old: Int, exec: (String) -> Unit) { for (v in old + 1..VERSION) step(v, exec) }

    /** What turns version [v] - 1 into version [v]. */
    fun step(v: Int, exec: (String) -> Unit): Unit = when (v) {
        2 -> exec("ALTER TABLE playlist ADD COLUMN opts INTEGER DEFAULT 3")
        3 -> v3(exec)
        // logos the EPG gives its channels (XMLTV <channel><icon src>), by XMLTV channel id
        4 -> exec("CREATE TABLE IF NOT EXISTS chlogo(pl INTEGER, ch TEXT, url TEXT, PRIMARY KEY(pl, ch)) WITHOUT ROWID")
        // every channel of the EPG sources (Assign EPG lists them, programmes or not)
        5 -> exec("CREATE TABLE IF NOT EXISTS epgch(pl INTEGER, ch TEXT, name TEXT, src TEXT, PRIMARY KEY(pl, ch)) WITHOUT ROWID")
        // the sport categories of a programme (see SportDetect.storedCategories), for the Sport section
        6 -> exec("ALTER TABLE prog ADD COLUMN cat TEXT")
        7 -> v7(exec)
        // season and episode of a programme (XMLTV episode-num, see Xmltv.packEp)
        8 -> exec("ALTER TABLE prog ADD COLUMN ep INTEGER DEFAULT 0")
        // What SportDetect.storedVerdict says of a programme (0 no sport, 1 sport, 2 sport on a sports channel), worked
        // out when the guide is stored. Left NULL on the rows of a guide stored before: Db.prepareSport fills them once.
        9 -> exec("ALTER TABLE prog ADD COLUMN sp INTEGER")
        // Which of its two guide slots a playlist reads (see Db.stage): 0 its own id, 1 the stage. A guide update writes
        // the other one and flips this column: the old guide is never moved, only dropped afterwards. Guides stored
        // before are under the playlist's own id, slot 0.
        10 -> exec("ALTER TABLE playlist ADD COLUMN epg_slot INTEGER DEFAULT 0")
        // The guide channel each channel was matched to by name (or given by the panel or portal: "x:<id>"), by the
        // channel's key: kept apart from the channel rows, which a list update rewrites (the match used to be lost at
        // each one, and with it the guide). channel.epg keeps the playlist's own tvg-id.
        11 -> exec("CREATE TABLE IF NOT EXISTS chepg(pl INTEGER, k TEXT, epg TEXT, PRIMARY KEY(pl, k)) WITHOUT ROWID")
        12 -> v12(exec)
        // why a recording failed or is incomplete; taken from the archive after its broadcast (1) or live (0)
        13 -> { exec("ALTER TABLE recording ADD COLUMN why TEXT"); exec("ALTER TABLE recording ADD COLUMN arch INTEGER DEFAULT 0")
            // when the provider added a title (seconds), for the sorting "Last added"
            exec("ALTER TABLE vod ADD COLUMN added INTEGER DEFAULT 0")
            // what the profiles not in use keep (feature/Profiles): tbl a table and its row as JSON, or a settings file and a value
            exec("CREATE TABLE IF NOT EXISTS parked(prof INTEGER, tbl TEXT, pl INTEGER, k TEXT, row TEXT, PRIMARY KEY(prof, tbl, pl, k)) WITHOUT ROWID")
            // the genres of a title when the list names them ("Drama, Crime"), for the filter of the walls
            exec("ALTER TABLE vod ADD COLUMN genre TEXT")
            // what a film or a series is called without the panel's decorations (FilmName): its versions, and the titles
            // other services name, are found by it in any catalogue. NULL for M3U episodes, and until the next list update
            exec("ALTER TABLE vod ADD COLUMN fk TEXT"); exec("CREATE INDEX vod_fk ON vod(pl, fk) WHERE fk IS NOT NULL")
            // its number at TMDB, which most panels give (0: not): two films of one name, one film of two names
            exec("ALTER TABLE vod ADD COLUMN tmdb INTEGER DEFAULT 0"); exec("CREATE INDEX vod_tmdb ON vod(pl, tmdb) WHERE tmdb > 0")
            // films and episodes kept to watch offline (feature/Downloads): k is the key of their resume point, tag what
            // the server names the file's version by, skey the series' own key
            exec("CREATE TABLE IF NOT EXISTS download(id INTEGER PRIMARY KEY, pl INTEGER, k TEXT, kind INTEGER, title TEXT, series TEXT, skey TEXT, season INTEGER, episode INTEGER, " +
                "img TEXT, year TEXT, dur INTEGER DEFAULT 0, url TEXT, file TEXT, state INTEGER, got INTEGER DEFAULT 0, total INTEGER DEFAULT 0, tag TEXT, why TEXT, at INTEGER)")
            // the title's Jellyfin server says it is seen, as this very point does: any later point written here clears it
            exec("ALTER TABLE progress ADD COLUMN said INTEGER DEFAULT 0") }
        // when a recording was asked for (0: not known): one taken from the archive is as old as that, not as its broadcast
        14 -> exec("ALTER TABLE recording ADD COLUMN made INTEGER DEFAULT 0")
        else -> {}
    }

    fun v1(exec: (String) -> Unit) {
        exec("CREATE TABLE playlist(id INTEGER PRIMARY KEY, name TEXT, type INTEGER, url TEXT, user TEXT, pass TEXT, epg TEXT DEFAULT '', epg_auto TEXT DEFAULT '', updated INTEGER DEFAULT 0, epg_updated INTEGER DEFAULT 0, info TEXT DEFAULT '')")
        exec("CREATE TABLE channel(id INTEGER PRIMARY KEY, pl INTEGER, num INTEGER, name TEXT, logo TEXT, grp TEXT, url TEXT, epg TEXT, cu TEXT, cu_days INTEGER, cu_src TEXT, sid TEXT, k TEXT, ua TEXT)")
        exec("CREATE INDEX channel_pl ON channel(pl, id)")
        exec("CREATE TABLE vod(id INTEGER PRIMARY KEY, pl INTEGER, kind INTEGER, name TEXT, img TEXT, grp TEXT, url TEXT, sid TEXT, ext TEXT, rating TEXT, year TEXT, series TEXT, season INTEGER, episode INTEGER)")
        exec("CREATE INDEX vod_pl ON vod(pl, kind, grp)")
        exec("CREATE TABLE prog(pl INTEGER, ch TEXT, start INTEGER, stop INTEGER, title TEXT, descr TEXT)")
        exec("CREATE INDEX prog_ch ON prog(pl, ch, start)")
        exec("CREATE TABLE fav(pl INTEGER, k TEXT, at INTEGER, PRIMARY KEY(pl, k)) WITHOUT ROWID")
        exec("CREATE TABLE recent(pl INTEGER, k TEXT, at INTEGER, PRIMARY KEY(pl, k)) WITHOUT ROWID")
        exec("CREATE TABLE progress(k TEXT PRIMARY KEY, pl INTEGER, pos INTEGER, dur INTEGER, at INTEGER, title TEXT, img TEXT, url TEXT)")
    }

    private fun v3(exec: (String) -> Unit) {
        // my list: programmes, movies, series kept for later
        exec("CREATE TABLE IF NOT EXISTS mylist(pl INTEGER, k TEXT, kind INTEGER, title TEXT, img TEXT, sub TEXT, data TEXT, at INTEGER, PRIMARY KEY(pl, k)) WITHOUT ROWID")
        exec("CREATE TABLE IF NOT EXISTS reminder(id INTEGER PRIMARY KEY, pl INTEGER, ch TEXT, chname TEXT, title TEXT, start INTEGER, stop INTEGER)")
        exec("CREATE TABLE IF NOT EXISTS recording(id INTEGER PRIMARY KEY, pl INTEGER, ch TEXT, chname TEXT, title TEXT, start INTEGER, stop INTEGER, url TEXT, file TEXT, state INTEGER, size INTEGER DEFAULT 0)")
        // per playlist flags: kind 'hide' / 'lock', key "g:<group>" or "c:<channel key>"
        exec("CREATE TABLE IF NOT EXISTS flag(pl INTEGER, kind TEXT, k TEXT, PRIMARY KEY(pl, kind, k)) WITHOUT ROWID")
    }

    /**
     * tvg-name of M3U channels (the guide matches it before the shown name), and the order the channel list is read in
     * (pl, num, id): no temporary sort of the whole list when it loads. It also serves every "pl=?" lookup.
     */
    private fun v7(exec: (String) -> Unit) {
        exec("ALTER TABLE channel ADD COLUMN tvg_name TEXT")
        exec("DROP INDEX IF EXISTS channel_pl")
        exec("CREATE INDEX IF NOT EXISTS channel_order ON channel(pl, num, id)")
    }

    /**
     * A resume point belongs to a playlist as everything else does: two accounts that number their films alike kept one
     * point for both. (Db then files the rows under the playlist they come from, see [Db.refile].)
     * A lock belongs to its playlist too: until now a group (or a named channel) locked in one was locked in all, so
     * what was locked is locked in each of them, and nothing opens by itself with the update.
     * And every guide is due: names are matched by better rules, the matches kept are those of the old ones.
     * A title or a channel can be in several categories (the lists stored before have only the first of each: they are
     * complete at their next update).
     */
    private fun v12(exec: (String) -> Unit) {
        exec("CREATE TABLE progress_new(pl INTEGER, k TEXT, pos INTEGER, dur INTEGER, at INTEGER, title TEXT, img TEXT, url TEXT, PRIMARY KEY(pl, k)) WITHOUT ROWID")
        exec("INSERT OR REPLACE INTO progress_new(pl,k,pos,dur,at,title,img,url) SELECT COALESCE(pl,0),k,pos,dur,at,title,img,url FROM progress WHERE k IS NOT NULL")
        exec("DROP TABLE progress")
        exec("ALTER TABLE progress_new RENAME TO progress")
        exec(LOCKS_IN_ALL)
        exec("UPDATE playlist SET epg_updated=0")
        // The other categories a panel lists a channel or a title in, after grp, the first one ([Also.pack]; NULL: none).
        exec("ALTER TABLE channel ADD COLUMN also TEXT")
        exec("ALTER TABLE vod ADD COLUMN also TEXT")
        // The same for the titles, by category: the films of a category are read without a pass over all of them.
        // kind: 0 films, 1 series; sid: the title's number.
        exec("CREATE TABLE vodalso(pl INTEGER, kind INTEGER, grp TEXT, sid TEXT, PRIMARY KEY(pl, kind, grp, sid)) WITHOUT ROWID")
        // titles by their number (History, My list, and the table above)
        exec("CREATE INDEX vod_sid ON vod(pl, sid)")
        // Series to record (feature/SeriesRules): a title on a channel; skip: moments of the airings the user cancelled.
        exec("CREATE TABLE recrule(id INTEGER PRIMARY KEY, pl INTEGER, ch TEXT, chname TEXT, title TEXT, skip TEXT DEFAULT '')")
        // the rule that planned a recording (0: the user did), and its episode (as prog.ep)
        exec("ALTER TABLE recording ADD COLUMN rule INTEGER DEFAULT 0")
        exec("ALTER TABLE recording ADD COLUMN ep INTEGER DEFAULT 0")
    }

    /**
     * Sport reads its programmes by a small covering index of the sport ones only (a few percent of the guide), not
     * by a scan of every programme and its description. Made with the tables on a new install, and by [Db.prepareSport]
     * on a worker after an upgrade (building them over a big guide takes seconds). A plain index on (pl, start) was
     * tried for the other window reads: slower, its order jumps all over a table stored channel after channel.
     *
     * The search reads titles from prog_guide, the index by channel with the end and the title added: a quarter of the
     * pages of the table and its descriptions. It takes the place of prog_ch, whose order it has. Measured on a million
     * programmes: +12 % on the file and +10 % on writing them, where an index by title, or a table of the distinct
     * titles and an index to it, made the writing three times longer (a guide comes channel after channel, not in the
     * order of its titles).
     */
    fun guideIndexes(exec: (String) -> Unit) {
        exec("CREATE INDEX IF NOT EXISTS prog_sport ON prog(pl, stop, start, ch, title, cat, sp) WHERE sp>0")
        exec("CREATE INDEX IF NOT EXISTS prog_guide ON prog(pl, ch, start, stop, title)")
        exec("DROP INDEX IF EXISTS prog_ch")
    }

    /**
     * The database of a later version, opened by this one (an older APK installed over it): Android would refuse to open
     * it and the app would close at every start. The tables are made again as this version knows them, what the user
     * made is copied (the columns both know), the rest is downloaded again. [query]: the first column of each row.
     */
    fun rebuild(exec: (String) -> Unit, query: (String) -> List<String>) {
        for (i in query("SELECT name FROM sqlite_master WHERE type='index' AND sql IS NOT NULL")) exec("DROP INDEX \"$i\"")
        val kept = ArrayList<String>()
        for (t in query("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' AND name<>'android_metadata'")) {
            if (t in USER_TABLES) { exec("ALTER TABLE $t RENAME TO kept_$t"); kept += t } else exec("DROP TABLE \"$t\"")
        }
        create(exec)
        fun columns(t: String) = query("SELECT name FROM pragma_table_info('$t')")
        for (t in kept) {
            val both = (columns("kept_$t") intersect columns(t).toSet()).joinToString(",")
            if (both.isNotEmpty()) exec("INSERT OR IGNORE INTO $t($both) SELECT $both FROM kept_$t")
            exec("DROP TABLE kept_$t")
        }
        exec("UPDATE playlist SET epg_slot=0, updated=0, epg_updated=0")
    }
}
