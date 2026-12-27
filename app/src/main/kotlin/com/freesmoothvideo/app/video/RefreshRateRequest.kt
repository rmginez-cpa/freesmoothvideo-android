package com.freesmoothvideo.app.video

import android.os.Build
import android.util.Log
import android.view.Display
import android.view.Surface
import com.freesmoothvideo.core.ScreenRates
import com.freesmoothvideo.core.TimingLog
import kotlin.math.abs

/**
 * Asks the system for the screen refresh rate that suits the video. It is only a wish: the phone
 * may refuse it, so nothing may depend on the answer. For the player's thread.
 */
internal class RefreshRateRequest(private val display: Display, private val log: TimingLog) {
    private var surface: Surface? = null
    private var asked = 0f
    private var pictureRate = 0.0

    /** The request belongs to the surface, and the next owner of the old one must not inherit it. */
    fun moveTo(surface: Surface?) {
        if (surface === this.surface) return
        clear()
        this.surface = surface
    }

    /** @param pictureRate different pictures per second */
    fun update(pictureRate: Double) {
        // The rate is measured and never quite still, but each change can cost a picture.
        if (asked != 0f && abs(pictureRate / this.pictureRate - 1) < 0.02) return
        this.pictureRate = pictureRate
        ScreenRates.best(pictureRate, display.supportedRefreshRates.asList())?.let(::ask)
    }

    fun clear() = ask(0f)

    private fun ask(rate: Float) {
        if (rate == asked || Build.VERSION.SDK_INT < 30) return
        val surface = surface ?: return
        asked = rate
        if (!surface.isValid) return
        try {
            surface.setFrameRate(rate, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
            log.asked(rate, System.nanoTime())
        } catch (e: IllegalStateException) {
            Log.w("FreeSmoothVideo", "The window has just gone", e)
        }
    }
}
