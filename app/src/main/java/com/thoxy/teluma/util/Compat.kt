@file:Suppress("DEPRECATION") // the only file that calls what newer Androids replaced: Teluma runs from Android 8 on

package com.thoxy.teluma.util

import android.app.Activity
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.view.Display
import android.view.View
import android.view.Window
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.net.InetAddress

/** What each Android version does its own way: the present call where there is one, the older one below. */
object Compat {
    /** levels Android still sends to an app in front, up to 13 */
    const val TRIM_RUNNING_LOW = ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW

    /** Wi-Fi kept awake with the screen off too, which the low-latency mode that replaces it does not do */
    const val WIFI_HIGH_PERF = WifiManager.WIFI_MODE_FULL_HIGH_PERF

    /** a reminder lights the screen from the background, where no window of ours can ask for it */
    const val WAKE_SCREEN = PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP

    fun versionCode(p: PackageInfo): Long = if (Build.VERSION.SDK_INT >= 28) p.longVersionCode else p.versionCode.toLong()

    /** the flags that make [signatures] readable */
    val signatureFlags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES else PackageManager.GET_SIGNATURES

    fun signatures(p: PackageInfo?): Array<Signature> {
        val s = if (Build.VERSION.SDK_INT >= 28) p?.signingInfo?.let { if (it.hasMultipleSigners()) it.apkContentsSigners else it.signingCertificateHistory } else null
        // Android 9 reads no signingInfo from a file, only the older field
        return s ?: p?.signatures ?: emptyArray()
    }

    fun intentExtra(i: Intent, key: String): Intent? =
        if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(key, Intent::class.java) else i.getParcelableExtra(key)

    fun regionDecoder(data: ByteArray): BitmapRegionDecoder? =
        if (Build.VERSION.SDK_INT >= 31) BitmapRegionDecoder.newInstance(data, 0, data.size) else BitmapRegionDecoder.newInstance(data, 0, data.size, false)

    fun setConfiguration(r: Resources, c: Configuration) = r.updateConfiguration(c, r.displayMetrics)

    fun hosts(i: NsdServiceInfo): List<InetAddress> = if (Build.VERSION.SDK_INT >= 34) i.hostAddresses else listOfNotNull(i.host)

    // ---- display and window

    /** the display [act] is on */
    fun display(act: Activity): Display? =
        if (Build.VERSION.SDK_INT >= 30) act.display else act.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)

    fun display(ctx: Context): Display? = ctx.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)

    /** Display.HdrCapabilities.HDR_TYPE_*: given by the display's mode since Android 14 */
    fun hdrTypes(d: Display): IntArray = (if (Build.VERSION.SDK_INT >= 34) d.mode.supportedHdrTypes else d.hdrCapabilities?.supportedHdrTypes) ?: IntArray(0)

    fun statusBar(i: WindowInsets): Int =
        if (Build.VERSION.SDK_INT >= 30) i.getInsets(WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()).top else i.systemWindowInsetTop

    fun systemBars(w: Window, hidden: Boolean) {
        if (Build.VERSION.SDK_INT >= 30) {
            val c = w.insetsController ?: return
            if (hidden) { c.hide(WindowInsets.Type.systemBars()); c.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE }
            else c.show(WindowInsets.Type.systemBars())
        } else {
            w.decorView.systemUiVisibility = if (hidden) (View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION) else 0
        }
    }

    /** Android 8-10 say nothing of the keyboard in the insets: there the window makes room for it, when [resize] */
    fun keyboardRoom(w: Window, resize: Boolean) {
        if (Build.VERSION.SDK_INT < 30) w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN or
            if (resize) WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE else WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
    }

    // ---- screen reader

    /** words said as they are, for what no item on the screen holds */
    const val EVENT_ANNOUNCE = AccessibilityEvent.TYPE_ANNOUNCEMENT

    fun event(type: Int): AccessibilityEvent = if (Build.VERSION.SDK_INT >= 30) AccessibilityEvent(type) else AccessibilityEvent.obtain(type)

    fun node(host: View): AccessibilityNodeInfo = if (Build.VERSION.SDK_INT >= 30) AccessibilityNodeInfo(host) else AccessibilityNodeInfo.obtain(host)

    fun node(host: View, id: Int): AccessibilityNodeInfo = if (Build.VERSION.SDK_INT >= 30) AccessibilityNodeInfo(host, id) else AccessibilityNodeInfo.obtain(host, id)

    fun boundsInParent(n: AccessibilityNodeInfo, r: Rect) { if (Build.VERSION.SDK_INT < 29) n.setBoundsInParent(r) }

    fun checked(n: AccessibilityNodeInfo, on: Boolean) {
        if (Build.VERSION.SDK_INT >= 36) n.setChecked(if (on) AccessibilityNodeInfo.CHECKED_STATE_TRUE else AccessibilityNodeInfo.CHECKED_STATE_FALSE) else n.isChecked = on
    }

    fun percent(v: Float): AccessibilityNodeInfo.RangeInfo =
        if (Build.VERSION.SDK_INT >= 30) AccessibilityNodeInfo.RangeInfo(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_PERCENT, 0f, 100f, v)
        else AccessibilityNodeInfo.RangeInfo.obtain(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_PERCENT, 0f, 100f, v)
}
