package com.thoxy.teluma.ui

import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.feature.NetStorage
import com.thoxy.teluma.util.T
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.dpf
import com.thoxy.teluma.util.sftp.HostKeyException
import com.thoxy.teluma.util.smb.SmbException
import com.thoxy.teluma.util.style

/**
 * File picker > "Setup SMB" / "Setup SFTP": the server of a network storage, in the guided step of [FolderScreen]
 * (left panel with the icon and the title, the rows in the middle, the buttons on the right). SMB: name, address,
 * share, user name, password, domain; SFTP: name, address, port, user name, password, folder, and the sign-in with the
 * app's own Ed25519 key, whose public line ([NetStorage.publicKey]) shows as text and QR code for authorized_keys.
 * "OK" tests the connection and saves the server when it works; "Test connection" only tests. An SFTP server's key is
 * trusted on first use, after the user saw its fingerprint, and a changed key is refused with a warning until trusted
 * again. Passwords stay in the app's private preferences and are never logged.
 */
class NetSetupScreen(act: MainActivity, private val kind: Int, private val onSaved: (NetStorage.Server) -> Unit) : Screen(act) {
    private val root = object : FrameLayout(act) {
        override fun focusSearch(focused: View?, direction: Int): View? =
            android.view.FocusFinder.getInstance().findNextFocus(this, focused, direction) ?: focused
    }
    override val view: View get() = root
    private val condensed = Typeface.create("sans-serif-condensed", Typeface.NORMAL)
    private val sftp = kind == NetStorage.SFTP
    private val id = NetStorage.newId()
    private var hostKey = ""

    private class Field(val label: String, var value: String, val password: Boolean = false, val number: Boolean = false) { lateinit var shown: TextView; lateinit var row: View }
    private fun s(id: Int) = act.getString(id)
    private fun optional(id: Int) = s(id) + " (" + s(R.string.optional) + ")"
    private val name = Field(optional(R.string.net_server_name), "")
    private val host = Field(s(R.string.wz_server), "")
    private val share = Field(if (sftp) optional(R.string.net_folder) else s(R.string.net_share), "")
    private val port = Field(s(R.string.net_port), if (sftp) "22" else "445", number = true)
    private val user = Field(s(R.string.username), "")
    private val pass = Field(s(R.string.password), "", password = true)
    private val domain = Field(optional(R.string.net_domain), "")
    private var useKey = false
    private lateinit var useKeyValue: TextView
    private lateinit var first: View

    private fun text(t: String, size: Float, color: Int) = TextView(act).apply {
        text = t; style(size, color); typeface = condensed; maxLines = 1; ellipsize = TextUtils.TruncateAt.END
    }

    private fun pill() = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), GradientDrawable().apply { setColor(T.pill(0xFFDEE0E2.toInt())); cornerRadius = dpf(6f) })
    }

    /** a row with its label and its value under it (62.5 dp), [click] on OK */
    private fun valueRow(label: String, value: String, click: () -> Unit): Pair<LinearLayout, TextView> {
        val l = text(label, 14f, 0xFFFFFFFF.toInt())
        val v = text(value, 12.15f, 0xFF5D5F61.toInt())
        val row = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), 0, dp(14), 0)
            isFocusable = true; isFocusableInTouchMode = true; isClickable = true; defaultFocusHighlightEnabled = false
            addView(l); addView(v, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
            background = pill()
            setOnFocusChangeListener { _, f -> l.setTextColor(if (f) T.onPill(0xFF000000.toInt()) else 0xFFFFFFFF.toInt()); v.setTextColor(if (f) T.onPill2(0xFF6F7071.toInt()) else 0xFF5D5F61.toInt()) }
            setOnClickListener { click() }
        }
        return row to v
    }

    private fun shownValue(f: Field) = if (f.password && f.value.isNotEmpty()) "•".repeat(f.value.length.coerceAtMost(12)) else f.value.ifEmpty { "—" }

    /** a single-line button (44 dp): light pill and black text while focused */
    private fun button(label: String, run: () -> Unit) = text(label, 14f, 0xFFFFFFFF.toInt()).apply {
        isFocusable = true; isFocusableInTouchMode = true; isClickable = true; defaultFocusHighlightEnabled = false
        gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), 0, dp(14), 0); maxLines = 2
        setTextColor(android.content.res.ColorStateList(arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()), intArrayOf(T.onPill(0xFF000000.toInt()), 0xFFFFFFFF.toInt())))
        background = pill()
        setOnClickListener { run() }
    }

    init {
        root.setBackgroundColor(T.SURFACE_DARK)
        root.addView(View(act).apply { setBackgroundColor(T.SURFACE) }, FrameLayout.LayoutParams(dp(470), -1))
        root.addView(ImageView(act).apply { setImageResource(R.drawable.ic_folder) }, FrameLayout.LayoutParams(dp(128), dp(128)).apply { leftMargin = dp(56); topMargin = dp(152) })
        root.addView(TextView(act).apply {
            text = s(if (sftp) R.string.sftp else R.string.smb); style(36f, 0xFFF1F1F1.toInt()); typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            maxLines = 2; ellipsize = TextUtils.TruncateAt.END; setPadding(0, dp(2), 0, dp(4))
        }, FrameLayout.LayoutParams(dp(198), -2).apply { leftMargin = dp(208); topMargin = dpf(173.5f).toInt() })

        val rows = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(40), 0, dp(40)) }
        val fields = if (sftp) listOf(name, host, port, user, pass, share) else listOf(name, host, share, user, pass, domain)
        for (f in fields) {
            val (row, v) = valueRow(f.label, shownValue(f)) {
                act.editText(f.label, f.value, password = f.password) { nv ->
                    f.value = if (f.number) nv.filter { it.isDigit() }.take(5) else nv
                    f.shown.text = shownValue(f)
                    f.row.post { f.row.requestFocus() }
                }
            }
            f.shown = v; f.row = row
            rows.addView(row, LinearLayout.LayoutParams(-1, dpf(62.5f).toInt()).apply { bottomMargin = dp(8) })
        }
        if (sftp) {
            val (row, v) = valueRow(s(R.string.net_use_key), s(R.string.off)) { useKey = !useKey; useKeyValue.text = s(if (useKey) R.string.on else R.string.off) }
            useKeyValue = v
            rows.addView(row, LinearLayout.LayoutParams(-1, dpf(62.5f).toInt()).apply { bottomMargin = dp(8) })
            rows.addView(button(s(R.string.net_show_key)) { showKey() }, LinearLayout.LayoutParams(-1, dp(44)).apply { bottomMargin = dp(8) })
        }
        first = rows.getChildAt(1)
        val scroll = ScrollView(act).apply { isVerticalScrollBarEnabled = false; isFocusable = false; addView(rows) }
        root.addView(scroll, FrameLayout.LayoutParams(dpf(297.5f).toInt(), -1).apply { leftMargin = dp(490) })
        root.addView(View(act).apply { setBackgroundColor(0xFF222527.toInt()) }, FrameLayout.LayoutParams(dp(1), -1).apply { leftMargin = dpf(807.5f).toInt() })
        root.addView(button(s(android.R.string.ok)) { test(save = true) }, FrameLayout.LayoutParams(dp(112), dp(44)).apply { leftMargin = dpf(827.5f).toInt(); topMargin = dp(189) })
        root.addView(button(s(R.string.net_test)) { test(save = false) }, FrameLayout.LayoutParams(dp(112), -2).apply { leftMargin = dpf(827.5f).toInt(); topMargin = dp(241) })
        root.addView(button(s(R.string.g_cancel)) { act.pop() }, FrameLayout.LayoutParams(dp(112), dp(44)).apply { leftMargin = dpf(827.5f).toInt(); topMargin = dp(301) })
    }

    private var shown = false
    /** opens on the server address */
    override fun onShow() { super.onShow(); if (!shown) { shown = true; root.post { first.requestFocus() } } }

    /** the address, and a port typed after it ("nas.local:1445") */
    private fun hostPort(): Pair<String, Int> {
        val h = host.value.trim().removePrefix("smb://").removePrefix("sftp://").trimEnd('/')
        val m = Regex("^([^:\\[\\]]+|\\[[^\\]]+\\]):(\\d{1,5})$").find(h)
        return if (m != null) m.groupValues[1].trim('[', ']') to m.groupValues[2].toInt() else h to (port.value.toIntOrNull() ?: 0)
    }

    private fun server() = NetStorage.Server(id, kind, name.value.trim(), hostPort().first, hostPort().second,
        share.value.trim().trim('/', '\\').let { if (sftp) share.value.trim() else it }, user.value.trim(), pass.value, domain.value.trim(), useKey, hostKey)

    /** connects with what was typed; [save]: keeps the server and goes back to the picker when it works */
    private fun test(save: Boolean) {
        val s = server()
        if (s.host.isEmpty() || (!sftp && s.share.isEmpty()) || (sftp && s.user.isEmpty())) {
            (if (s.host.isEmpty()) host else if (!sftp && s.share.isEmpty()) share else user).shown.let { (it.parent as View).requestFocus() }
            return
        }
        val wait = act.progress(s(R.string.net_testing))
        App.io.execute {
            val err = try { NetStorage.test(s); null } catch (e: Throwable) { e }
            App.main.post {
                wait.dismiss()
                when {
                    err == null -> if (save) { NetStorage.save(s); onSaved(s) } else act.toast(s(R.string.net_ok))
                    err is HostKeyException -> askHostKey(err, save)
                    else -> act.toast(act.getString(R.string.net_failed, reason(act, err)))
                }
            }
        }
    }

    /** trust on first use: the fingerprint is shown, and a key that changed is said so */
    private fun askHostKey(e: HostKeyException, save: Boolean) {
        val msg = act.getString(if (e.changed) R.string.net_host_key_changed else R.string.net_host_key, e.keyType, e.fingerprint)
        act.confirm2(s(R.string.net_host_key_q), msg, s(R.string.net_trust), s(R.string.v_cancel)) {
            hostKey = e.fingerprint
            test(save)
        }
    }

    /** the app's public key, as text and QR code, for the server's authorized_keys */
    private fun showKey() {
        val key = NetStorage.publicKey()
        val box = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(8), dp(16), dp(8))
            addView(TextView(act).apply { text = s(R.string.net_key_desc); style(13f, 0xFFC8C9CA.toInt()) })
            addView(ImageView(act).apply { setImageBitmap(com.thoxy.teluma.util.Qr.bitmap(key, 4)) },
                LinearLayout.LayoutParams(dp(160), dp(160)).apply { topMargin = dp(12); gravity = Gravity.CENTER_HORIZONTAL })
            addView(TextView(act).apply { text = key; style(11f, 0xFFFFFFFF.toInt()); setTextIsSelectable(false) },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        }
        SidePanel(act, s(R.string.net_show_key), listOf(MenuItem(s(android.R.string.ok))), wide = true, topView = box).show()
    }

    override fun onKey(e: KeyEvent): Boolean = false

    companion object {
        /** what went wrong, in a few words */
        fun reason(act: MainActivity, e: Throwable): String = when (e) {
            is java.net.UnknownHostException, is java.net.ConnectException, is java.net.NoRouteToHostException, is java.net.SocketTimeoutException ->
                act.getString(R.string.net_unreachable, e.message?.substringBefore(':')?.takeIf { it.isNotBlank() && e !is java.net.SocketTimeoutException } ?: "")
                    .trim()
            is SmbException -> e.message ?: e.toString()
            else -> e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
        }
    }
}
