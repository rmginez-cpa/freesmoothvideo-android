package com.freesmoothvideo.core

/**
 * The refresh rate we would like. Stays still while the measured rate of an uneven video moves
 * about, because every change can cost a picture.
 */
class RateWish {
    /** In Hz, or 0 for no wish. */
    var rate = 0f
        private set
    private var speed = 0.0
    private var other = 0f
    private var otherSinceNs = 0L

    /** @param videoRate frames per second at normal speed */
    fun update(videoRate: Double, speed: Double, supported: List<Float>, nowNs: Long) {
        val best = ScreenRates.best(videoRate * speed, supported) ?: return
        if (best != other) {
            other = best
            otherSinceNs = nowNs
        }
        // The higher rate suits more videos, so go there sooner than back.
        val waitNs = if (rate == 0f || speed != this.speed) 0 else if (best > rate) UP_NS else DOWN_NS
        if (nowNs - otherSinceNs >= waitNs) rate = best
        this.speed = speed
    }

    fun clear() {
        rate = 0f
    }

    private companion object {
        const val UP_NS = 2_000_000_000L
        const val DOWN_NS = 30_000_000_000L
    }
}
