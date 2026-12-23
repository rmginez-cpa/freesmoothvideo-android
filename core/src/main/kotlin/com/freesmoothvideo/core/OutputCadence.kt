package com.freesmoothvideo.core

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Says which picture belongs on which screen refresh.
 *
 * Refreshes are counted, not computed from the clock, so small errors in the measured refresh
 * period never add up. When the output rate is a whole multiple of the video rate, the
 * in-between positions repeat exactly; otherwise they follow the ratio.
 */
class OutputCadence(refreshPeriodNs: Double, targetRate: Double, private val videoRate: Double = 30.0) {
    /** Refreshes per output picture. */
    val refreshesPerPicture = (1e9 / targetRate / refreshPeriodNs).roundToInt().coerceAtLeast(1)

    /** Time between two output pictures. */
    val picturePeriodNs = refreshPeriodNs * refreshesPerPicture
    val outputRate = 1e9 / picturePeriodNs

    private val ratio = outputRate / videoRate
    private val wholeRatio = ratio.roundToInt().takeIf { it >= 1 && abs(ratio - it) < ratio * 0.01 }

    class Position(val pair: Long, val t: Float)

    fun position(picture: Long): Position {
        if (wholeRatio != null) return Position(picture / wholeRatio, (picture % wholeRatio).toFloat() / wholeRatio)
        val at = picture / ratio
        val pair = floor(at)
        return Position(pair.toLong(), (at - pair).toFloat())
    }
}

/** Counts the refreshes between vsync timestamps, and with them the ones that were missed. */
class RefreshCounter(private val periodNs: Double) {
    private var last = Long.MIN_VALUE
    var count = 0L
        private set

    /** Returns how many refreshes passed since the last call: 1 is normal, 0 is a repeat. */
    fun advance(targetNs: Long): Int {
        if (last == Long.MIN_VALUE) {
            last = targetNs
            return 1
        }
        val steps = ((targetNs - last) / periodNs).roundToInt()
        if (steps <= 0) return 0
        last = targetNs
        count += steps
        return steps
    }
}

/**
 * Counts pictures that stayed on screen too long, from the times they were really shown.
 * A picture the system dropped has no such time; the longer gap around it is the hitch.
 */
class HitchCounter(private val picturePeriodNs: Double) {
    private var last = Long.MIN_VALUE
    var hitches = 0
        private set
    var shown = 0
        private set

    fun shownAt(timeNs: Long) {
        if (last != Long.MIN_VALUE) {
            // A gap of three periods is two missed pictures. Half a period too long, one refresh
            // at 60 fps on a 120 Hz screen, already shows, so only a quarter is forgiven.
            hitches += ceil((timeNs - last) / picturePeriodNs - 1.25).toInt().coerceAtLeast(0)
        }
        last = timeNs
        shown++
    }

    fun takeHitches() = hitches.also { hitches = 0 }
}
