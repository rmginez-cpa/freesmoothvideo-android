package com.freesmoothvideo.core

/** Says which moment of the video belongs to a system time, between the player's own updates. */
class MediaClock {
    private class Anchor(val mediaUs: Long, val atNs: Long, val speed: Float, val running: Boolean)

    @Volatile private var anchor = Anchor(0, 0, 1f, false)

    val running get() = anchor.running

    fun update(mediaUs: Long, atNs: Long, speed: Float, running: Boolean) {
        anchor = Anchor(mediaUs, atNs, speed, running)
    }

    fun mediaUsAt(timeNs: Long): Long {
        val now = anchor
        return if (now.running) now.mediaUs + ((timeNs - now.atNs) / 1000.0 * now.speed).toLong() else now.mediaUs
    }
}
