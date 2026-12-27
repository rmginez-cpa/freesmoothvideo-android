package com.freesmoothvideo.core

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Collects how playback really went on this phone, so that uneven timing can be understood from
 * far away. Can be used from any thread.
 */
class TimingLog(private val clock: SteadyClock) {
    /** A picture on its way to the screen. */
    class Sent internal constructor(internal val run: Int, internal val mediaUs: Double, internal val targetNs: Long)

    /** What the player's position did after a start, compared with a perfect clock. */
    private class Trace(val reason: String, val startNs: Long, val speed: Double) {
        var firstUs = Double.NaN
        val points = ArrayList<Pair<Long, Long>>()
    }

    private val holds = sortedMapOf<Int, Int>()
    private val lateMs = Spread()
    private val soundMs = Spread()
    private val reportGapMs = Spread()
    private val traces = ArrayDeque<Trace>()
    private val screen = ArrayDeque<String>()
    private var beganNs = 0L
    private var run = 0
    private var hz = 0.0
    private var paced = 0
    private var locked = 0
    private var replaced = 0
    private var known = 0
    private var lastShown: Sent? = null
    private var lastShownNs = 0L
    private var lastReportNs = 0L

    /** Playback starts here, or goes on differently, for example after a seek. */
    @Synchronized
    fun start(reason: String, speed: Double, nowNs: Long) {
        if (beganNs == 0L) beganNs = nowNs
        run++
        lastReportNs = 0
        traces.addLast(Trace(reason, nowNs, speed))
        if (traces.size > 4) traces.removeFirst()
    }

    /** The player says it was at [positionUs] at [atNs]. */
    @Synchronized
    fun position(positionUs: Double, atNs: Long) {
        if (lastReportNs != 0L) reportGapMs.add((atNs - lastReportNs) / 1e6)
        lastReportNs = atNs
        val trace = traces.lastOrNull() ?: return
        if (trace.firstUs.isNaN()) trace.firstUs = positionUs
        val ms = (atNs - trace.startNs) / 1_000_000
        // The first second is the interesting one.
        if (ms > 5000 || ms - (trace.points.lastOrNull()?.first ?: -100) < if (ms < 1000) 25 else 200) return
        trace.points += ms to ((positionUs - trace.firstUs) / 1000 / trace.speed - ms).roundToLong()
    }

    @Synchronized
    fun asked(rate: Float, nowNs: Long) = note(if (rate == 0f) "no wish" else "asked for ${rate.roundToInt()}", nowNs)

    /** Call on every refresh. */
    @Synchronized
    fun refresh(periodNs: Double, picture: Picture<*>?, nowNs: Long) {
        val now = 1e9 / periodNs
        if (abs(now / hz - 1) > 0.03 || hz == 0.0) {
            hz = now
            note("%.1f Hz".format(Locale.US, now), nowNs)
        }
        if (picture == null) return
        paced++
        if (picture.locked) locked++
    }

    /** A picture leaves for the screen. */
    @Synchronized
    fun sent(frame: TimedFrame, targetNs: Long) = Sent(run, frame.timeUs, targetNs)

    /** It was really shown at [timeNs], or never if that is null. */
    @Synchronized
    fun shown(picture: Sent, timeNs: Long?) {
        if (timeNs == null) {
            replaced++
            return
        }
        known++
        val before = lastShown
        if (picture.run == run && before?.run == run) {
            val refreshes = ((timeNs - lastShownNs) * hz / 1e9).roundToInt()
            holds.merge(refreshes, 1, Int::plus)
            lateMs.add((timeNs - picture.targetNs) / 1e6)
            if (clock.moving) soundMs.add((picture.mediaUs - clock.mediaUsAt(timeNs)) / 1000 / clock.speed)
        }
        lastShown = picture
        lastShownNs = timeNs
    }

    /** One line per fact, in plain words. */
    @Synchronized
    fun lines(): List<String> = buildList {
        add("Screen (seconds since the start): " + screen.joinToString())
        if (paced > 0) add("Whole number of refreshes per frame: ${100L * locked / paced} % of the time")
        if (known == 0) {
            add("This phone does not say when pictures were really shown")
        } else {
            add("Refreshes each picture stayed: " + holds.entries.joinToString { (refreshes, times) -> "$refreshes: $times times" })
            add("Shown after the planned time: $lateMs")
            add("Picture ahead of the sound: $soundMs")
        }
        add("Pictures the system replaced before showing them: $replaced")
        add("Time between position reports: $reportGapMs")
        for (trace in traces) add("Position after ${trace.reason} (ms: ms ahead): " + trace.points.joinToString(" ") { (at, ahead) -> "$at:$ahead" })
    }

    private fun note(what: String, nowNs: Long) {
        screen.addLast("%.1f %s".format(Locale.US, if (beganNs == 0L) 0.0 else (nowNs - beganNs) / 1e9, what))
        if (screen.size > 30) screen.removeFirst()
    }

    /** Counts values in steps of half a millisecond, so that hours of playback need no more memory. */
    private class Spread {
        private val counts = IntArray(801)
        private var total = 0
        private var least = Double.MAX_VALUE
        private var most = -Double.MAX_VALUE

        fun add(ms: Double) {
            counts[(ms * 2).roundToInt().coerceIn(-400, 400) + 400]++
            total++
            least = minOf(least, ms)
            most = maxOf(most, ms)
        }

        private fun at(share: Double): Double {
            var left = ((total - 1) * share).roundToInt()
            return (counts.indices.first { left -= counts[it]; left < 0 } - 400) / 2.0
        }

        override fun toString() =
            if (total == 0) "unknown" else "%.1f ms (99 %% within %.1f to %.1f, all within %.1f to %.1f)".format(Locale.US, at(0.5), at(0.005), at(0.995), least, most)
    }
}
