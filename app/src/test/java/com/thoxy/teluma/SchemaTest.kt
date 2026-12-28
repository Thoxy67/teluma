package com.thoxy.teluma

import com.thoxy.teluma.data.Schema
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The database's versions, run on the sqlite3 command (skipped where there is none). */
class SchemaTest {
    @get:Rule val tmp = TemporaryFolder()

    @Before fun sqliteIsThere() = assumeTrue(try { ProcessBuilder("sqlite3", "-version").start().waitFor() == 0 } catch (_: java.io.IOException) { false })

    private fun sql(db: File, text: String): List<String> {
        val p = ProcessBuilder("sqlite3", "-bail", "-batch", db.path).redirectErrorStream(true).start()
        p.outputStream.use { it.write(text.toByteArray()) }
        val out = p.inputStream.bufferedReader().readLines()
        assertEquals(out.joinToString("\n"), 0, p.waitFor())
        return out
    }

    private fun script(f: ((String) -> Unit) -> Unit): String = StringBuilder().also { sb -> f { sb.append(it).append(";\n") } }.toString()

    /** every table with its columns, in name order (added in another order, they are the same table) */
    private fun shape(db: File) = sql(db, "SELECT m.name || '.' || c.name || ' ' || c.type || ' ' || c.pk FROM sqlite_master m, pragma_table_info(m.name) c WHERE m.type='table' ORDER BY 1;")

    private val rows = "INSERT INTO playlist(id,name,type,url,user,pass,epg_updated) VALUES(1,'A',1,'http://a','u','p',99),(2,'B',1,'http://b','u','p',99);\n" +
        "INSERT INTO progress(k,pl,pos,dur,at,title,img,url) VALUES('v:1',1,5,10,100,'Film',NULL,'http://a/movie/u/p/1.mkv');\n" +
        "INSERT INTO fav(pl,k,at) VALUES(1,'x:1',1),(2,'x:1',2);\nINSERT INTO recent(pl,k,at) VALUES(1,'x:1',1);\n"

    @Test fun everyOldVersionBecomesTheNewOne() {
        val fresh = tmp.newFile("fresh.db")
        sql(fresh, script { Schema.create(it) })
        for (old in 1 until Schema.VERSION) {
            val db = tmp.newFile("v$old.db")
            sql(db, script { e -> Schema.v1(e); for (v in 2..old) Schema.step(v, e) } + rows +
                // a resume point without a playlist: since version 12 it says 0
                if (old < 12) "INSERT INTO progress(k,pos) VALUES('v:2',6);" else "INSERT INTO progress(k,pl,pos) VALUES('v:2',0,6);")
            sql(db, script { Schema.upgrade(old, it) })
            assertEquals("from $old", shape(fresh), shape(db))
            // every resume point is kept, one without a playlist too
            assertEquals("from $old", listOf("0|v:2|6", "1|v:1|5"), sql(db, "SELECT pl,k,pos FROM progress ORDER BY pl;"))
            assertEquals(listOf("3"), sql(db, "SELECT (SELECT COUNT(*) FROM fav) + (SELECT COUNT(*) FROM recent);"))
            // every guide is matched again, once (version 12)
            assertEquals(if (old < 12) listOf("0", "0") else listOf("99", "99"), sql(db, "SELECT epg_updated FROM playlist;"))
        }
    }

    /** a group locked in one playlist was locked in all: none opens with the update (a channel's number means nothing elsewhere) */
    @Test fun locksStayWhereTheyApplied() {
        val db = tmp.newFile("locks.db")
        sql(db, script { e -> Schema.v1(e); for (v in 2..11) Schema.step(v, e) } + rows +
            "INSERT INTO flag(pl,kind,k) VALUES(1,'lock','g:Adult'),(1,'lock','c:m:Night'),(1,'lock','c:x:7'),(1,'hide','g:News');")
        sql(db, script { Schema.upgrade(11, it) })
        assertEquals(listOf("1|c:m:Night", "1|c:x:7", "1|g:Adult", "2|c:m:Night", "2|g:Adult"), sql(db, "SELECT pl,k FROM flag WHERE kind='lock' ORDER BY pl,k;"))
        assertEquals(listOf("1"), sql(db, "SELECT pl FROM flag WHERE kind='hide';"))
    }

    /** version 12: the recordings there were are the user's own, and a series to record is kept like them */
    @Test fun recordingsGetTheirRule() {
        val db = tmp.newFile("rules.db")
        sql(db, script { e -> Schema.v1(e); for (v in 2..11) Schema.step(v, e) } + rows + "INSERT INTO recording(pl,ch,title,start,stop,state) VALUES(1,'x:1','News',5,9,2);")
        sql(db, script { Schema.upgrade(11, it) })
        assertEquals(listOf("News|0|0"), sql(db, "SELECT title,rule,ep FROM recording;"))
        sql(db, "INSERT INTO recrule(pl,ch,chname,title) VALUES(1,'x:1','One','The Show');")
        Schema.rebuild({ sql(db, "$it;") }, { sql(db, "$it;") })
        assertEquals(listOf("1|x:1|One|The Show|"), sql(db, "SELECT pl,ch,chname,title,skip FROM recrule;"))
    }

    @Test fun twoAccountsKeepTheirOwnResumePoint() {
        val db = tmp.newFile("two.db")
        sql(db, script { Schema.create(it) } + "INSERT INTO progress(pl,k,pos) VALUES(1,'v:7',5),(2,'v:7',9);")
        assertEquals(listOf("1|5", "2|9"), sql(db, "SELECT pl,pos FROM progress ORDER BY pl;"))
    }

    @Test fun aLaterVersionIsMadeAgainWithWhatTheUserMade() {
        val db = tmp.newFile("later.db")
        sql(db, script { Schema.create(it) } + rows + "ALTER TABLE fav ADD COLUMN later TEXT;\nCREATE TABLE future(a INTEGER);\nCREATE INDEX future_a ON future(a);\n" +
            "UPDATE playlist SET epg_slot=1, updated=5;\nINSERT INTO channel(pl,name) VALUES(1,'gone');")
        Schema.rebuild({ sql(db, "$it;") }, { sql(db, "$it;") })
        val fresh = tmp.newFile("fresh.db")
        sql(fresh, script { Schema.create(it) })
        assertEquals(shape(fresh), shape(db))
        assertEquals(listOf("1|A|0|0", "2|B|0|0"), sql(db, "SELECT id,name,epg_slot,updated FROM playlist ORDER BY id;"))
        assertEquals(listOf("1|x:1", "2|x:1"), sql(db, "SELECT pl,k FROM fav ORDER BY pl;"))
        assertEquals(listOf("0"), sql(db, "SELECT COUNT(*) FROM channel;"))
    }

    /** version 12: titles by their number, and the other categories of a channel or a title */
    @Test fun theOtherCategoriesHaveTheirPlace() {
        val db = tmp.newFile("also.db")
        sql(db, script { e -> Schema.v1(e); for (v in 2..11) Schema.step(v, e) } + rows +
            "INSERT INTO channel(pl,num,name,grp,k) VALUES(1,1,'One','News','x:1');\nINSERT INTO vod(pl,kind,name,grp,sid) VALUES(1,0,'Film','Drama','7');")
        sql(db, script { Schema.upgrade(11, it) })
        assertEquals(listOf("News|1|Drama|1"), sql(db, "SELECT c.grp, c.also IS NULL, v.grp, v.also IS NULL FROM channel c, vod v;"))
        sql(db, "INSERT INTO vodalso(pl,kind,grp,sid) VALUES(1,0,'Classics','7');")
        // as Db reads a category's other titles, and drops at the end of an update those filed under it already
        val films = "SELECT name FROM vod WHERE pl=1 AND +kind=0 AND sid IN (SELECT sid FROM vodalso WHERE pl=1 AND kind=0 AND grp='Classics')"
        assertEquals(listOf("Film"), sql(db, "$films;"))
        val twice = "DELETE FROM vodalso WHERE pl=1 AND kind=0 AND EXISTS(SELECT 1 FROM vod v WHERE v.pl=vodalso.pl AND v.sid=vodalso.sid AND +v.kind=vodalso.kind AND +v.grp=vodalso.grp)"
        for (q in listOf(films, twice)) assertTrue(q, sql(db, "EXPLAIN QUERY PLAN $q;").any { "vod_sid" in it })
        sql(db, "INSERT INTO vodalso(pl,kind,grp,sid) VALUES(1,0,'Drama','7');\n$twice;")
        assertEquals(listOf("Classics"), sql(db, "SELECT grp FROM vodalso;"))
    }

    /** the search reads the titles of the guide from an index, on a new database and on one of before */
    @Test fun theGuideIsSearchedInItsIndex() {
        val fresh = tmp.newFile("guide.db"); val old = tmp.newFile("oldguide.db")
        sql(fresh, script { Schema.create(it) })
        sql(old, script { e -> Schema.v1(e); for (v in 2..11) Schema.step(v, e) })
        sql(old, script { e -> Schema.upgrade(11, e); Schema.guideIndexes(e) })
        for (db in listOf(fresh, old)) {
            assertEquals(listOf("prog_guide", "prog_sport"), sql(db, "SELECT name FROM sqlite_master WHERE type='index' AND tbl_name='prog' ORDER BY 1;"))
            val search = sql(db, "EXPLAIN QUERY PLAN SELECT ch,start,stop,title FROM prog WHERE pl=1 AND stop>5 AND title LIKE '%news%' ORDER BY start LIMIT 60;")
            assertTrue(search.joinToString(), search.any { "COVERING INDEX prog_guide" in it })
            // and a channel's programmes by their start, as before
            val channel = sql(db, "EXPLAIN QUERY PLAN SELECT start,stop,title FROM prog WHERE pl=1 AND ch='a' AND start<9 ORDER BY start;")
            assertTrue(channel.joinToString(), channel.any { "prog_guide" in it } && channel.none { "TEMP B-TREE" in it })
        }
    }
}
