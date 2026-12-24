package com.thoxy.teluma.ui

import android.graphics.Rect
import android.view.KeyEvent
import android.view.View

abstract class Screen(val act: MainActivity) {
    abstract val view: View
    /** back to where a screen reader was in the screen underneath, once this one closes (set by the activity) */
    internal var reading: (() -> Unit)? = null
    open val video: Int = VIDEO_NONE
    /** Where the preview goes when [video] is VIDEO_PREVIEW (coordinates in the screen view). */
    open fun previewRect(out: Rect) {}
    /** the part of the preview left undimmed under a side panel (empty: the panel dims it too) */
    open fun scrimHole(out: Rect) = previewRect(out)
    open fun onShow() {}
    open fun onHide() {}
    open fun onDestroy() {}
    /** The app leaves the screen, and comes back in front (the screens under the one on top are told too). */
    open fun onStop() {}
    open fun onStart() {}
    /** the screen plays streams of its own, not the player's (multiview) */
    open val ownStreams: Boolean = false
    /** The player is about to ask for a stream: this screen lets its own go (their places are the account's too). */
    open fun yieldStreams() {}
    /** Gets every key down first. */
    open fun onKey(e: KeyEvent): Boolean = false
    /** Key up, for long-press detection (only when no side panel is open). */
    open fun onKeyUp(e: KeyEvent): Boolean = false
    open fun onBack(): Boolean = false
    /** Back key down / up before the default handling (remapped Back and long Back). */
    open fun onBackKey(e: KeyEvent): Boolean = false
    /** a held Back does nothing here (reference: the sections of the main menu and the pages of a title) */
    open val ignoreLongBack: Boolean = false
    /** Playback state changed (new item, error, buffering). */
    open fun onPlayback() {}
    /** the full-screen player (TV or touch) */
    open val isPlayer: Boolean = false
    /** Touch interface: the section shown as current in the navigation, [Section.NONE] hides the navigation. */
    open val navSection: Int = Section.NONE
    /** Touch interface: the orientation this screen asks for (ActivityInfo.SCREEN_ORIENTATION_*). */
    open val orientation: Int = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    /** Touch interface: the device was turned or the window resized; the screen lays its views out again. */
    open fun onConfig() {}

    companion object {
        const val VIDEO_NONE = 0
        const val VIDEO_PREVIEW = 1
        const val VIDEO_FULL = 2
    }
}
