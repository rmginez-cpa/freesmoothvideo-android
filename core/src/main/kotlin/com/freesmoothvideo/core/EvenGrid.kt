package com.freesmoothvideo.core

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Finds the even spacing behind a row of slightly noisy times: screen refreshes, or the frames of a video.
 * All values in one unit; the caller chooses it.
 *
 * @param step the spacing to start with, or 0 if it is not known
 * @param most how far a time may be off the grid at most, besides 30 % of a step
 */
class EvenGrid(step: Double = 0.0, private val most: Double = Double.MAX_VALUE) {
    /** The spacing. */
    var step = step
        private set

    /** The latest time, put on the grid. */
    var at = Double.NaN
        private set

    /** Whether the latest time lies on the grid. */
    var onGrid = true
        private set

    private var fits = 0
    private var odd = 0
    private var last = Double.NaN
    private var gap = 0.0
    private var sameGaps = 0

    // Since when each time came the same number of steps after the one before
    private var steps = 0L
    private var sameSteps = 0
    private var sameSince = 0.0

    /** Whether the times have been even for a while. */
    val even get() = fits >= ENOUGH

    /** Takes the next time. Returns how many steps passed; 0 means it belongs to the same place as the one before. */
    fun add(time: Double): Long {
        val passed = time - last
        if (last.isNaN() || passed < -10 * step || step == 0.0) {
            if (passed > 0) step = passed
            last = time
            at = time
            return 1
        }
        if (passed < 0.25 * min(step, if (sameGaps > 0) gap else step)) return 0
        last = time
        val tolerance = min(0.3 * step, most)
        if (abs(passed - gap) <= tolerance / 2) {
            gap += (passed - gap) / ++sameGaps
        } else {
            gap = passed
            sameGaps = 1
        }

        val steps = max(0, ((time - at) / step).roundToLong())
        if (steps != this.steps) {
            this.steps = steps
            sameSteps = 0
            sameSince = time - passed
        }
        sameSteps++
        val off = time - at - steps * step
        onGrid = abs(off) <= tolerance
        when {
            onGrid && steps > 0 -> {
                odd = 0
                // A least-squares line through the first times, then one that slowly forgets.
                val n = min(++fits + 1, 1000).toDouble()
                at += steps * step + off * max(0.1, 2 * (2 * n - 1) / (n * (n + 1)))
                step += off / steps * max(0.005, 6 / (n * (n + 1)))
            }
            // A few wrong ones do not change the grid.
            onGrid || even && ++odd < 3 -> at += steps * step
            // The same spacing goes on from another place.
            even && sameGaps >= 2 && abs(gap - step) <= tolerance / 2 -> restart(time, step, fits)
            // One odd gap says little if the grid was about right.
            else -> restart(time, if (sameGaps >= 2) gap else if (abs(passed - step) < 0.5 * step) step else passed, 0)
        }

        // Another spacing can also look like this grid with places left out, so wait longer in that case.
        val ratio = gap / step
        val whole = floor(ratio + 0.5)
        if (sameGaps >= 6 && (whole == 0.0 || abs(ratio - whole) >= 0.15)) {
            restart(time, gap, 0)
        } else if (sameSteps >= 12 && steps > 1) {
            restart(time, (time - sameSince) / sameSteps, 0)
        }
        return steps
    }

    /** The next time has nothing to do with the last one. The spacing stays. */
    fun jump() {
        last = Double.NaN
        odd = 0
        sameGaps = 0
        steps = 0
        sameSteps = 0
    }

    private fun restart(time: Double, step: Double, fits: Int) {
        this.step = step
        this.fits = fits
        at = time
        odd = 0
        steps = 0
        sameSteps = 0
    }

    private companion object {
        const val ENOUGH = 24
    }
}
