package com.thoxy.teluma.util.drive

import com.thoxy.teluma.data.Json
import com.thoxy.teluma.data.obj
import com.thoxy.teluma.data.s
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** The account is not connected (any more): the viewer has to do it again. */
class SignedOut(m: String) : IOException(m)

/**
 * Google's sign-in for devices without a keyboard ("TV and Limited Input devices"), with the viewer's own Google Cloud
 * project: a code typed on another screen, then a token that is made new by itself. [keep] stores what is to be kept
 * (null: signed out), [kept] gives it back. Nothing here needs Android.
 */
internal class GoogleAuth(
    private val base: () -> String, private val id: () -> String, private val secret: () -> String, private val agent: String,
    private val kept: () -> String?, private val keep: (String?) -> Unit, private val now: () -> Long = System::currentTimeMillis,
) {
    class Code(val url: String, val code: String, internal val device: String, val everySec: Long, val until: Long)
    /** what came of a look at whether the code was typed */
    enum class Typed { YES, NOT_YET, /** asked too often */ SLOWER }

    private class Answer(val code: Int, val body: Map<String, Any?>) { val error get() = body.s("error") }

    private fun post(path: String, vararg form: Pair<String, String>): Answer {
        val c = URL(base() + path).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 10_000; c.readTimeout = 20_000
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            c.setRequestProperty("User-Agent", agent)
            c.outputStream.use { it.write(form.joinToString("&") { (k, v) -> k + "=" + URLEncoder.encode(v, "UTF-8") }.toByteArray()) }
            val s = c.responseCode
            val t = (if (s in 200..299) c.inputStream else c.errorStream)?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
            return Answer(s, runCatching { Json.parse(t) }.getOrNull().obj().orEmpty())
        } finally { c.disconnect() }
    }

    private fun Answer.failed() = IOException(body.s("error_description") ?: error ?: "HTTP $code")

    fun askCode(): Code {
        val a = post("/device/code", "client_id" to id(), "scope" to SCOPE)
        val dev = a.body.s("device_code") ?: throw a.failed()
        return Code(a.body.s("verification_url", "verification_uri") ?: "https://www.google.com/device", a.body.s("user_code").orEmpty(), dev,
            a.body.s("interval")?.toLongOrNull()?.coerceIn(1, 60) ?: 5, now() + (a.body.s("expires_in")?.toLongOrNull() ?: 1800) * 1000)
    }

    fun poll(c: Code): Typed {
        val a = post("/token", "client_id" to id(), "client_secret" to secret(), "device_code" to c.device, "grant_type" to "urn:ietf:params:oauth:grant-type:device_code")
        return when {
            a.code in 200..299 -> { store(a.body, null); Typed.YES }
            a.error == "authorization_pending" -> Typed.NOT_YET
            a.error == "slow_down" -> Typed.SLOWER
            else -> throw a.failed()
        }
    }

    private fun store(m: Map<String, Any?>, before: String?) {
        val t = m.s("access_token") ?: throw IOException("no token")
        // (a renewal does not say the refresh token again)
        val r = m.s("refresh_token") ?: before ?: throw IOException("no refresh token")
        keep(listOf(t, r, now() + (m.s("expires_in")?.toLongOrNull() ?: 3600) * 1000).joinToString("\n"))
    }

    private fun parts() = kept()?.split('\n')?.takeIf { it.size == 3 }
    val signedIn get() = parts() != null

    /** The token to send, made new a few minutes before its end, or when the server [refused] the one it is given back. */
    @Synchronized fun token(refused: String? = null): String {
        val (t, r, end) = parts() ?: throw SignedOut("not connected")
        if (t != refused && now() < (end.toLongOrNull() ?: 0) - 300_000) return t
        val a = post("/token", "client_id" to id(), "client_secret" to secret(), "refresh_token" to r, "grant_type" to "refresh_token")
        if (a.error == "invalid_grant") { keep(null); throw SignedOut("not connected") }
        if (a.code !in 200..299) throw a.failed()
        store(a.body, r)
        return parts()!![0]
    }

    /** Forgets the account at once; what is given back tells Google, on the network (what fails there is of no matter here). */
    fun signOut(): () -> Unit {
        val p = parts()
        keep(null)
        return { if (p != null) try { post("/revoke", "token" to p[1]) } catch (_: IOException) {} }
    }

    private companion object { const val SCOPE = "https://www.googleapis.com/auth/drive.file" }
}
