package com.thoxy.teluma

import com.sun.net.httpserver.HttpServer
import com.thoxy.teluma.data.Account
import com.thoxy.teluma.data.Xtream
import com.thoxy.teluma.util.Http
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import java.net.InetSocketAddress
import java.util.Calendar
import java.util.TimeZone

/** Account status and end date: Xtream user_info, Stalker end_date, as the account line keeps them. */
class AccountTest {
    private val utc = TimeZone.getTimeZone("UTC")
    // 2026-12-03 12:00 UTC
    private val now = Calendar.getInstance(utc).apply { clear(); set(2026, 11, 3, 12, 0) }.timeInMillis

    private fun kind(info: String, xtream: Boolean = true) = Account.of(info, xtream, now, utc).kind

    @Test fun xtreamLine() {
        assertEquals(Account.OK, kind("Active · ⏱ 2027-06-01 · ⇄ 2"))
        assertEquals(Account.SOON, kind("Active · ⏱ 2026-12-05 · ⇄ 1"))
        // the end day itself still counts as ending, the day after as ended
        assertEquals(Account.SOON, kind("Active · ⏱ 2026-12-03"))
        assertEquals(Account.EXPIRED, kind("Active · ⏱ 2026-12-02 · ⇄ 1"))
        val banned = Account.of("Banned · ⏱ 2027-06-01", true, now, utc)
        assertEquals(Account.INACTIVE to "Banned", banned.kind to banned.status)
        assertEquals(Account.EXPIRED, kind("Expired · ⇄ 1"))
        assertEquals(Account.OK, kind("Active · ⇄ 1"))
        assertEquals(Account.OK, kind(""))
        assertEquals("01/06/2027", Account.shown("2027-06-01"))
    }

    @Test fun stalkerLine() {
        // the first part is the subscriber's name, not a status
        assertEquals(Account.OK, kind("John · ⏱ 2027-06-01 · Premium", xtream = false))
        assertEquals(Account.EXPIRED, kind("John · ⏱ 2026-11-30", xtream = false))
        assertEquals(Account.OK, kind("John", xtream = false))
    }

    @Test fun refusedLoginIsAnAuthError() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var code = 884
        var body = ""
        server.createContext("/player_api.php") { ex ->
            val b = body.toByteArray()
            if (code != 200) { ex.sendResponseHeaders(code, -1); ex.close() } else { ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) } }
        }
        server.start()
        try {
            val x = Xtream("http://127.0.0.1:${server.address.port}", "u", "p")
            for (c in Xtream.REFUSED) {
                code = c
                try { Http.syncing("ua", 0) { x.login() }; fail("HTTP $c accepted") } catch (e: Xtream.BadAnswer) { assertEquals(Xtream.BadAnswer.AUTH, e.kind) }
            }
            // an account that answers but is no longer active: its status leads the account line
            code = 200
            body = """{"user_info":{"auth":1,"status":"Expired","exp_date":"1700000000","max_connections":"1"},"server_info":{}}"""
            val line = Http.syncing("ua", 0) { x.login() }
            assertEquals(Account.EXPIRED, Account.of(line, true, now, utc).kind)
        } finally { server.stop(0) }
    }
}
