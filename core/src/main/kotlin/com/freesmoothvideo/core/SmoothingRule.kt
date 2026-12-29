package com.freesmoothvideo.core

/**
 * Decides whether to compute pictures between the frames. The frame rate of an uneven video moves
 * about, and a screen can become slower because computing takes too long. Neither may make
 * smoothing come and go all the time, because the viewer would see every change.
 */
class SmoothingRule {
    var on = false
        private set
    private var speed = Double.NaN
    private var agreedNs = 0L
    private var backAfterNs = START_NS

    /**
     * Call on every refresh.
     * @param wanted false while smoothing is switched off or not ready
     * @param frameRate of the video at normal speed, or null while it is not known
     * @param outputRate how many pictures per second the screen can show
     */
    fun update(wanted: Boolean, frameRate: Double?, speed: Double, outputRate: Double, nowNs: Long): Boolean {
        if (!wanted || frameRate == null) {
            on = false
            this.speed = Double.NaN
            return false
        }
        val helps = helps(frameRate, speed, outputRate, if (on) KEEP_GAIN else LEAST_GAIN)
        if (speed != this.speed) {
            // A start, or somebody chose something. That has to show at once.
            this.speed = speed
            on = helps
            // The screen's rate may have been measured badly while the player was starting.
            backAfterNs = if (on) FIRST_BACK_NS else START_NS
        }
        if (helps == on) {
            agreedNs = nowNs
        } else if (nowNs - agreedNs >= if (on) OFF_NS else backAfterNs) {
            // Each time it did not last, wait longer before trying again.
            if (!on) backAfterNs = (2 * backAfterNs).coerceIn(FIRST_BACK_NS, LAST_BACK_NS)
            on = helps
            agreedNs = nowNs
        }
        return on
    }

    companion object {
        /** With fewer new pictures than this for each frame, computing them brings nothing. */
        private const val LEAST_GAIN = 1.22
        private const val KEEP_GAIN = 1.15
        private const val START_NS = 500_000_000L
        private const val OFF_NS = 2_000_000_000L
        private const val FIRST_BACK_NS = 10_000_000_000L
        private const val LAST_BACK_NS = 300_000_000_000L

        /** Whether there is room for pictures between the frames. */
        fun helps(frameRate: Double, speed: Double, outputRate: Double, leastGain: Double = LEAST_GAIN): Boolean =
            frameRate <= Routing.MAX_FRAME_RATE && frameRate * speed <= Routing.MAX_FRAME_RATE && outputRate > leastGain * frameRate * speed
    }
}
