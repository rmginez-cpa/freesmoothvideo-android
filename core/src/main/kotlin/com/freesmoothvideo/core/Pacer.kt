package com.freesmoothvideo.core

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.withSign

/** A decoded picture and its place in the video. */
interface TimedFrame {
    /** Its time, evened out. */
    val timeUs: Double

    /** The time between two frames here, or 0 where the video is uneven. */
    val intervalUs: Double
}

/** Whether the screen shows every frame for the same whole number of refreshes, and if not, why. */
enum class Lock { LOCKED, CLOCK_UNSETTLED, SCREEN_UNEVEN, FRAMES_UNEVEN, RATE_DOES_NOT_FIT }

/** What belongs on screen at one refresh. */
class Picture<F>(
    /** The real frame to show when nothing is computed. */
    val real: F,
    /** The picture lies between these two, [t] of the way. With t = 0 it is exactly [from]. */
    val from: F,
    val to: F?,
    val t: Float,
    /** The same as a media time. */
    val mediaUs: Double,
    val lock: Lock,
    /** The picture is moving back to where the sound is. */
    val gliding: Boolean,
) {
    val locked get() = lock == Lock.LOCKED
}

/**
 * Decides what belongs on each screen refresh. For one thread, apart from the clock.
 *
 * It keeps a playhead that always advances evenly. When the screen shows each frame for a whole
 * number of refreshes, the playhead only stops at even fractions of a frame; otherwise it follows
 * the clock. Either way it closes any distance to its goal slowly instead of jumping.
 *
 * @param targetRate wanted pictures per second, or 0 for one on every refresh
 */
class Pacer<F : TimedFrame>(private val clock: SteadyClock, refreshPeriodNs: Double, var targetRate: Double = 0.0) {
    private val screen = EvenGrid(refreshPeriodNs)
    private var refreshes = 0L

    // Where the picture is in the video, when that was, and how far this is from where it should be
    private var playhead = Double.NaN
    private var playheadNs = 0.0
    private var goal = Double.NaN
    private var distance = 0.0
    private var held = true

    // In a lock the goal only stops at whole cells
    private var lock = Lock.CLOCK_UNSETTLED
    private val locked get() = lock == Lock.LOCKED
    private var cell = 0.0

    private var lastReal: F? = null
    private var side = 0.0

    /** The measured time between two refreshes. */
    val refreshPeriodNs get() = screen.step

    /** How far the video moves from one picture to the next. */
    var stepUs = 0.0
        private set

    /** Refreshes that went by without a call during playback, once their spacing is known. */
    var missed = 0
        private set
    private var skipped = 0
    private var irregular = 0

    /** After a seek. */
    fun jump() {
        playhead = Double.NaN
        lastReal = null
        lock = Lock.CLOCK_UNSETTLED
    }

    /**
     * @param targetNs when the picture will be visible
     * @param frames the frames there are, oldest first, starting with the one on screen
     * @return null to leave the picture as it is
     */
    fun refresh(targetNs: Long, frames: List<F>): Picture<F>? {
        // Nobody calls during a pause. That says nothing about the time between two refreshes.
        if (targetNs - screen.at > 250e6) {
            screen.jump()
            skipped = 0
            irregular = 0
        }
        val steps = screen.add(targetNs.toDouble())
        if (steps == 0L) return null
        // Perhaps the screen has become slower and nothing was missed. The grid knows after 12 calls.
        irregular = if (held || !screen.even || steps == 1L) 0 else irregular + 1
        if (held || !screen.even) skipped = 0 else skipped += steps.toInt() - 1
        if (irregular == 0 || irregular > 12) {
            missed += skipped
            skipped = 0
        }
        refreshes += steps
        val perPicture = if (targetRate == 0.0) 1 else max(1, floor(1e9 / targetRate / screen.step + 0.1).toInt())
        // After a missed refresh, wait for the next regular one.
        if (!held && refreshes < 2 * perPicture && refreshes % perPicture != 0L) return null
        val now = clock.mediaUsAt(screen.at.toLong())
        if (!clock.moving || now.isNaN() || frames.isEmpty()) {
            held = true
            lock = Lock.CLOCK_UNSETTLED
            return null
        }
        refreshes = 0
        // A pause between two refreshes. Nobody told us, but nothing was shown either.
        if (screen.at - playheadNs > 250e6) held = true

        val speed = clock.speed
        val refresh = screen.step / 1000 * speed
        stepUs = perPicture * refresh
        val passed = if (held) perPicture * refresh else max(0.0, screen.at - playheadNs) / 1000 * speed
        val expected = if (playhead.isNaN()) now else playhead + passed
        held = false
        playheadNs = screen.at

        aim(now, expected, passed, perPicture, frames)
        glide(passed)
        playhead = goal + distance
        return pick(frames, refresh)
    }

    /** Sets the [goal] for this picture, and how far the playhead is from it. */
    private fun aim(now: Double, expected: Double, passed: Double, perPicture: Int, frames: List<F>) {
        val speed = clock.speed
        val refresh = screen.step / 1000 * speed
        val near = frames.lastOrNull { it.timeUs <= expected } ?: frames.first()
        val perFrame = near.intervalUs / refresh
        val whole = perFrame.roundToInt()
        val wasLocked = locked
        lock = when {
            !clock.settled -> Lock.CLOCK_UNSETTLED
            !screen.even -> Lock.SCREEN_UNEVEN
            near.intervalUs == 0.0 -> Lock.FRAMES_UNEVEN
            whole >= 1 && abs(perFrame / whole - 1) < (if (wasLocked) 0.0075 else 0.005) -> Lock.LOCKED
            else -> Lock.RATE_DOES_NOT_FIT
        }
        cell = (if (locked) gcd(perPicture, whole) else perPicture) * refresh

        val before = goal
        goal = if (locked && wasLocked) snap(goal + passed, frames) else now
        if (locked && (!wasLocked || abs(goal - now) > cell / 2 + 250 * speed)) goal = snap(now, frames)
        // As long as the goal moves evenly the playhead goes with it. Otherwise the playhead goes on evenly by itself.
        if (!locked || !wasLocked || abs(goal - before - passed) > 0.15 * cell) distance = expected - goal
        // Too far apart for gliding: 100 ms behind or a second ahead.
        if (distance < -100_000 * speed || distance > 1e6 * speed) {
            distance = 0.0
            if (goal < playhead) lastReal = null
        }
    }

    /** Closes a part of the [distance]. One cell takes a second. Without a lock, or from further away, it goes faster. */
    private fun glide(passed: Double) {
        val speed = clock.speed
        val rest = abs(distance)
        val beyond = max(0.0, if (locked) rest - cell else rest)
        val share = if (distance > 100_000 * speed) 0.5 else min(0.12, (cell + beyond / 0.15) / 1e6 / speed)
        distance = if (rest <= share * passed) 0.0 else (rest - share * passed).withSign(distance)
    }

    /** The nearest place that divides the way from one frame to the next into even cells. */
    private fun snap(us: Double, frames: List<F>): Double {
        val at = max(0, frames.indexOfLast { it.timeUs <= us + cell / 2 })
        val from = frames[at].timeUs
        val gap = if (at + 1 < frames.size) frames[at + 1].timeUs - from else cell
        val even = gap / max(1, (gap / cell).roundToInt())
        return from + floor((us - from) / even + 0.5) * even
    }

    private fun pick(frames: List<F>, refresh: Double): Picture<F> {
        val at = max(0, frames.indexOfLast { it.timeUs <= playhead + 1 })
        val from = frames[at]
        val to = frames.getOrNull(at + 1)
        var t = 0.0
        if (to != null && to.timeUs - from.timeUs <= 100_000) t = max(0.0, (playhead - from.timeUs) / (to.timeUs - from.timeUs))
        if (t < 1e-4) t = 0.0

        // The nearest real frame. One that falls in the middle between two refreshes stays on its side.
        var real = frames.lastOrNull { it.timeUs - playhead <= (0.5 + side) * refresh } ?: frames.first()
        lastReal?.let { if (it.timeUs > real.timeUs) real = it }
        if (real !== lastReal) {
            val early = (real.timeUs - playhead) / refresh
            if (locked) side = 0.0 else if (early > 0.4) side = 0.05 else if (early < -0.4) side = -0.05
        }
        lastReal = real
        return Picture(real, from, to, t.toFloat(), playhead, lock, distance != 0.0)
    }

    private tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
}
