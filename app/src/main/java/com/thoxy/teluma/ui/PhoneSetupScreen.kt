package com.thoxy.teluma.ui

import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.thoxy.teluma.R
import com.thoxy.teluma.feature.PhoneSetup
import com.thoxy.teluma.util.Qr
import com.thoxy.teluma.util.T
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.dpf
import com.thoxy.teluma.util.style

/**
 * The QR code of the phone page ([PhoneSetup]) with a line of text under it. The server runs exactly while this view
 * is on screen: shown, in a visible window (the app in front), and attached; hiding the view, covering its screen,
 * leaving the app or closing the screen stops it.
 */
class PhoneQr(override val act: MainActivity, override val wizard: Boolean, private val qrSize: Int, captionSize: Float = 12f) :
    LinearLayout(act), PhoneSetup.Host {
    private val image = ImageView(act)
    private val caption = TextView(act)
    private var running = false
    private var busy = false
    private var applied = false
    private var url: String? = null

    init {
        orientation = VERTICAL
        image.setBackgroundColor(0xFFFFFFFF.toInt())
        addView(image, LayoutParams(qrSize, qrSize))
        caption.style(captionSize, 0xFF919394.toInt())
        caption.setLineSpacing(dpf(2f), 1f)
        addView(caption, LayoutParams(-1, -2).apply { topMargin = dp(8) })
        image.visibility = View.INVISIBLE
    }

    /** Text under the code while it waits for the phone. */
    var hint: String = act.getString(R.string.ps_scan_wizard)
        set(v) { field = v; refresh() }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible && !running) { running = true; applied = false; PhoneSetup.start(this) }
        else if (!isVisible && running) { running = false; busy = false; PhoneSetup.stop(this); url = null; refresh() }
    }

    override fun onDetachedFromWindow() {
        if (running) { running = false; PhoneSetup.stop(this) }
        super.onDetachedFromWindow()
    }

    override fun onUrl(url: String?) {
        if (!running) return
        this.url = url
        if (url != null) {
            val b = Qr.bitmap(url, 8)
            image.setImageDrawable(BitmapDrawable(resources, b).apply { isFilterBitmap = false })
        }
        refresh()
    }

    /** The screen showing the code follows a validation sent from the phone (the assistant shows its loading step). */
    var onPhoneBusy: ((busy: Boolean, applied: Boolean) -> Unit)? = null
    var onPhoneChecked: ((counts: Triple<Int, Int, Int>) -> Unit)? = null

    override fun onBusy(busy: Boolean, applied: Boolean) {
        this.busy = busy
        if (!busy) this.applied = applied
        refresh()
        onPhoneBusy?.invoke(busy, applied)
    }

    override fun onChecked(counts: Triple<Int, Int, Int>) { onPhoneChecked?.invoke(counts) }

    private fun refresh() {
        image.visibility = if (url != null) View.VISIBLE else View.INVISIBLE
        caption.text = when {
            !running -> hint
            url == null -> act.getString(R.string.ps_no_network)
            busy -> act.getString(R.string.ps_phone_busy)
            applied -> act.getString(R.string.ps_phone_applied)
            else -> hint
        }
    }
}

/**
 * Settings > Playlists > "Manage from your phone": the left panel of the assistant (icon, title, explanation) and the
 * QR code on the right. Back closes it; Settings shows the playlists as the phone left them.
 */
class PhoneSetupScreen(act: MainActivity) : Screen(act) {
    private val root = FrameLayout(act)
    override val view: View get() = root
    private val qr = PhoneQr(act, wizard = false, qrSize = dp(240), captionSize = 14f)

    init {
        root.setBackgroundColor(T.SURFACE_DARK)
        val phone = act.isPhone
        val panel = View(act).apply { setBackgroundColor(T.SURFACE) }
        if (!phone) root.addView(panel, FrameLayout.LayoutParams(dp(470), -1))
        val texts = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(ImageView(act).apply {
            setImageResource(R.drawable.ic_playlist_add)
            imageTintList = android.content.res.ColorStateList.valueOf(0xFFFFFFFF.toInt())
        }, LinearLayout.LayoutParams(dp(96), dp(96)).apply { bottomMargin = dp(16) })
        texts.addView(TextView(act).apply {
            text = act.getString(R.string.ps_phone_setup); style(30f, 0xFFF1F1F1.toInt())
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL); maxLines = 3; ellipsize = TextUtils.TruncateAt.END
        })
        texts.addView(TextView(act).apply {
            text = act.getString(R.string.ps_phone_setup_sub); style(14f, 0xFF919394.toInt()); setLineSpacing(dpf(3f), 1f)
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        root.addView(texts, FrameLayout.LayoutParams(dp(if (phone) 300 else 340), -2, Gravity.CENTER_VERTICAL or Gravity.START).apply { marginStart = dp(if (phone) 24 else 64) })
        qr.hint = act.getString(R.string.ps_scan_note)
        root.addView(qr, FrameLayout.LayoutParams(dp(300), -2, Gravity.CENTER_VERTICAL or Gravity.START).apply { marginStart = dp(if (phone) 340 else 560) })
        root.isFocusable = true
    }

    override fun onShow() { root.requestFocus() }

    override fun onDestroy() { act.refreshPanels() }
}
