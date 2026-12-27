package com.freesmoothvideo.core

import kotlin.math.abs
import kotlin.math.sign

/**
 * Turns the player's uneven position reports into a clock that runs straight.
 *
 * The player's thread feeds it, the GL thread reads it.
 */
class SteadyClock {
    private enum class State { STOPPED, WAITING, MOVING }

    private var state = State.STOPPED
    private var held = Double.NaN

    // The line: this position at this time, and [speed] from there
    private var lineUs = 0.0
    private var lineNs = 0L
    private var announced = 1.0
    private var announcedNs = 0L

    // The latest reports
    private val positions = DoubleArray(SIZE)
    private val times = LongArray(SIZE)
    private var first = 0
    private var next = 0
    private val errors = DoubleArray(SIZE)
    private var lastUs = 0.0
    private var lastNs = 0L
    private var movedNs = 0L

    private var calmUs = 0.0
    private var calmNs = 0L
    private var restlessNs = 0L

    /** The speed the position really has. A new speed arrives about half a second after it was announced. */
    var speed = 1.0
        @Synchronized get
        private set

    /** Whether the player is started, even if its position does not move yet. */
    val started: Boolean @Synchronized get() = state != State.STOPPED

    /** False while the player is stopped, and while it is started but its position stands still. */
    val moving: Boolean @Synchronized get() = state == State.MOVING

    /** Whether the position has been running evenly for a while. */
    var settled = false
        @Synchronized get
        private set

    /** The media time that belongs to [timeNs], or NaN if nothing is known yet. */
    @Synchronized
    fun mediaUsAt(timeNs: Long): Double = if (state == State.MOVING) line(timeNs) else held

    @Synchronized
    fun start() {
        if (state == State.STOPPED) await(Double.NaN)
    }

    @Synchronized
    fun stop(nowNs: Long) {
        if (state == State.MOVING) held = line(nowNs)
        state = State.STOPPED
        speed = announced
    }

    /** After a seek. */
    @Synchronized
    fun jump() {
        if (state == State.MOVING) state = State.WAITING
        held = Double.NaN
        speed = announced
    }

    @Synchronized
    fun announceSpeed(speed: Double, nowNs: Long) {
        if (speed == announced) return
        announced = speed
        announcedNs = nowNs
        if (state != State.MOVING) this.speed = speed
    }

    /** The player says it was at [positionUs] at [atNs]. */
    @Synchronized
    fun report(positionUs: Double, atNs: Long) {
        when (state) {
            State.STOPPED -> held = positionUs
            // The sound starts later than the player. A big step is a correction, not the start.
            State.WAITING -> if (positionUs > held && positionUs < held + 200_000 * speed.coerceAtLeast(1.0)) begin(positionUs, atNs) else held = positionUs
            State.MOVING -> follow(positionUs, atNs)
        }
    }

    private fun follow(positionUs: Double, atNs: Long) {
        if (atNs - lastNs < 2_000_000) return
        if (positionUs > lastUs) movedNs = atNs else if (atNs - movedNs > STILL_NS) return await(positionUs)
        val elapsedNs = atNs - lastNs
        remember(positionUs, atNs)

        if (speed != announced && (atNs - announcedNs > 1_000_000_000 || hasNewSpeed(atNs))) {
            speed = announced
            return begin(positionUs, atNs)
        }

        while (atNs - times[first % SIZE] > WINDOW_NS) first++
        val count = next - first
        for (i in 0 until count) errors[i] = positions[(first + i) % SIZE] - line(times[(first + i) % SIZE])
        errors.sort(0, count)
        val error = errors[count / 2]

        if (settled && abs(error) > JUMP_US * speed) settled = false.also { restlessNs = atNs }
        lineUs = line(atNs) + if (settled) error * elapsedNs / SLOW_NS else error
        lineNs = atNs
        if (settled) return
        if (abs(lineUs - calmUs - (atNs - calmNs) / 1000.0 * speed) > CALM_US * speed) {
            calmUs = lineUs
            calmNs = atNs
        }
        // A clock that never calms down is as good as it gets.
        settled = atNs - calmNs > CALM_NS || atNs - restlessNs > RESTLESS_NS
    }

    /** Whether the latest positions have all left the line in the direction of the new speed. */
    private fun hasNewSpeed(atNs: Long): Boolean {
        val direction = sign(announced - speed)
        val recent = (first until next).filter { it >= next - 3 || atNs - times[it % SIZE] <= 25_000_000 }
        return recent.size >= 3 && recent.all { (positions[it % SIZE] - line(times[it % SIZE])) * direction > 4000 }
    }

    private fun begin(positionUs: Double, atNs: Long) {
        state = State.MOVING
        lineUs = positionUs
        lineNs = atNs
        first = next
        remember(positionUs, atNs)
        movedNs = atNs
        settled = false
        calmUs = positionUs
        calmNs = atNs
        restlessNs = atNs
    }

    private fun await(positionUs: Double) {
        state = State.WAITING
        held = positionUs
        speed = announced
    }

    private fun remember(positionUs: Double, atNs: Long) {
        lastUs = positionUs
        lastNs = atNs
        positions[next % SIZE] = positionUs
        times[next++ % SIZE] = atNs
        if (next - first > SIZE) first++
    }

    private fun line(timeNs: Long) = lineUs + (timeNs - lineNs) / 1000.0 * speed

    private companion object {
        const val SIZE = 64
        const val WINDOW_NS = 100_000_000L
        const val STILL_NS = 35_000_000L
        const val SLOW_NS = 2e9
        const val JUMP_US = 12_000
        const val CALM_US = 3000
        const val CALM_NS = 500_000_000L
        const val RESTLESS_NS = 3_000_000_000L
    }
}
