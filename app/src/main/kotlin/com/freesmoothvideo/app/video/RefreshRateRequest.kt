package com.freesmoothvideo.app.video

import android.os.Build
import android.util.Log
import android.view.Display
import android.view.Surface
import com.freesmoothvideo.core.RateWish
import com.freesmoothvideo.core.TimingLog

/**
 * Asks the system for the screen refresh rate that suits the video. It is only a wish: the phone
 * may refuse it, so nothing may depend on the answer. For the player's thread.
 */
internal class RefreshRateRequest(private val display: Display, private val log: TimingLog) {
    private val wish = RateWish()
    private var surface: Surface? = null
    private var asked = 0f
    private var lookedNs = 0L

    /** The request belongs to the surface, and the next owner of the old one must not inherit it. */
    fun moveTo(surface: Surface?) {
        if (surface === this.surface) return
        clear()
        this.surface = surface
    }

    /** @param videoRate frames per second at normal speed */
    fun update(videoRate: Double, speed: Double) {
        val now = System.nanoTime()
        // Comes about a hundred times a second, but asking the display is not free.
        if (now - lookedNs < LOOK_EVERY_NS) return
        lookedNs = now
        log.mode(display.mode.refreshRate, now)
        wish.update(videoRate, speed, display.supportedRefreshRates.asList(), now)
        ask(wish.rate)
    }

    fun clear() {
        wish.clear()
        lookedNs = 0
        ask(0f)
    }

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

    private companion object {
        const val LOOK_EVERY_NS = 250_000_000L
    }
}
