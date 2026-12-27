package com.freesmoothvideo.core

import kotlin.math.abs
import kotlin.math.roundToInt

object ScreenRates {
    /**
     * The refresh rate to ask for, or null if the screen has none that fits.
     *
     * That is 60 Hz (or the lowest above it) if it shows every picture equally long, and otherwise
     * the highest, which hides uneven steps best. Rates in between are left out, because phones
     * rarely use them and may refuse. Below 60 Hz the system may also slow down our own drawing.
     *
     * @param pictureRate different pictures per second, with the playback speed already in it
     */
    fun best(pictureRate: Double, supported: List<Float>): Float? {
        val usable = supported.filter { it in 59f..121f }
        val lowest = usable.minOrNull() ?: return null
        val refreshes = lowest / pictureRate
        val even = refreshes > 0.9 && abs(refreshes / refreshes.roundToInt() - 1) < 0.005
        return if (even) lowest else usable.max()
    }
}
