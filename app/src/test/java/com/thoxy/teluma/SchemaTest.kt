package com.thoxy.teluma

import com.thoxy.teluma.data.Schema
import org.junit.Assert.assertEquals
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
            sql(db, script { e -> Schema.v1(e); for (v in 2..old) Schema.step(v, e) } + rows + "INSERT INTO progress(k,pos) VALUES('v:2',6);")
            sql(db, script { Schema.upgrade(old, it) })
            assertEquals("from $old", shape(fresh), shape(db))
            // every resume point is kept, one without a playlist too
            assertEquals("from $old", listOf("0|v:2|6", "1|v:1|5"), sql(db, "SELECT pl,k,pos FROM progress ORDER BY pl;"))
            assertEquals(listOf("3"), sql(db, "SELECT (SELECT COUNT(*) FROM fav) + (SELECT COUNT(*) FROM recent);"))
            // every guide is matched again
            assertEquals(listOf("0", "0"), sql(db, "SELECT epg_updated FROM playlist;"))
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
}
