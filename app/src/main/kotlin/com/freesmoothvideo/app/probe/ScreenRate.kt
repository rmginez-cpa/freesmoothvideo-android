package com.freesmoothvideo.app.probe

import android.app.Activity
import android.os.Build
import android.view.Surface
import kotlin.math.abs

/** Asks the system for a screen refresh rate, first politely through the surface, then through the window. */
class ScreenRate(private val activity: Activity, private val surface: Surface) {
    fun askThroughSurface(rate: Float) {
        if (!surface.isValid) return
        when {
            Build.VERSION.SDK_INT >= 31 ->
                surface.setFrameRate(rate, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT, Surface.CHANGE_FRAME_RATE_ALWAYS)
            Build.VERSION.SDK_INT >= 30 -> surface.setFrameRate(rate, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
        }
    }

    fun askThroughWindow(rate: Float) = activity.runOnUiThread {
        val display = activity.window.decorView.display ?: return@runOnUiThread
        val current = display.mode
        val mode = display.supportedModes.firstOrNull {
            it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight && abs(it.refreshRate - rate) < 1f
        }
        activity.window.attributes = activity.window.attributes.apply {
            preferredRefreshRate = rate
            preferredDisplayModeId = mode?.modeId ?: 0
        }
    }

    /** A window request overrides the one of the surface inside it, so drop it before asking again. */
    fun clearWindow() = activity.runOnUiThread {
        activity.window.attributes = activity.window.attributes.apply {
            preferredRefreshRate = 0f
            preferredDisplayModeId = 0
        }
    }

    fun clear() {
        clearWindow()
        askThroughSurface(0f)
    }
}
