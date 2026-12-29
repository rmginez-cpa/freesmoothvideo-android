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
    class Sent internal constructor(
        internal val run: Int, internal val hz: Double, internal val speed: Double, internal val smoothed: Boolean,
        internal val mediaUs: Double, internal val targetNs: Long,
    ) {
        internal val conditions get() = Conditions(hz.roundToInt(), speed, smoothed)
    }

    /** What decides how long a picture should stay. */
    internal data class Conditions(val hz: Int, val speed: Double, val smoothed: Boolean)

    /** What the player's position did after a start, compared with a perfect clock. */
    private class Trace(val reason: String, val startNs: Long, val speed: Double) {
        var firstUs = Double.NaN
        val points = ArrayList<Pair<Long, Long>>()
    }

    private val holds = LinkedHashMap<Conditions, MutableMap<Int, Int>>()
    private val lateMs = Spread()
    private val soundMs = Spread()
    private val spareMs = Spread()
    private val spareSmoothedMs = Spread()
    private val reportGapMs = Spread()
    private val reportMs = Spread()
    private val traces = ArrayDeque<Trace>()
    private val screen = ArrayDeque<String>()
    private val gpuMs = LinkedHashMap<String, Spread>()
    private val minutes = ArrayList<String>()
    private var beganNs = 0L
    private var run = 0
    private var hz = 0.0
    private var modeHz = 0f
    private var refreshes = 0
    private var missed = 0
    private val locks = IntArray(Lock.entries.size)
    private var replaced = 0
    private var known = 0
    private var lastShown: Sent? = null
    private var lastShownNs = 0L
    private var lastReportNs = 0L
    private var real = 0

    /** Pictures drawn that are not in the video. */
    var computed = 0
        @Synchronized get
        private set

    // Since the last full minute
    private var minuteGpuMs = 0.0
    private var minuteFrames = 0
    private var minuteTimed = 0
    private var minuteComputed = 0
    private var minuteMissed = 0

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
        val expectedUs = clock.mediaUsAt(atNs)
        if (clock.moving && !expectedUs.isNaN()) reportMs.add((positionUs - expectedUs) / 1000)
        val trace = traces.lastOrNull() ?: return
        if (trace.firstUs.isNaN()) trace.firstUs = positionUs
        val ms = (atNs - trace.startNs) / 1_000_000
        // The first second is the interesting one.
        if (ms > 5000 || ms - (trace.points.lastOrNull()?.first ?: -100) < if (ms < 1000) 25 else 200) return
        trace.points += ms to ((positionUs - trace.firstUs) / 1000 / trace.speed - ms).roundToLong()
    }

    @Synchronized
    fun asked(rate: Float, nowNs: Long) = note(if (rate == 0f) "no wish" else "asked for ${rate.roundToInt()}", nowNs)

    @Synchronized
    fun smoothing(on: Boolean, nowNs: Long) = note(if (on) "smoothing" else "not smoothing", nowNs)

    /** What the system says about the screen. It can call us less often than that. */
    @Synchronized
    fun mode(hz: Float, nowNs: Long) {
        if (hz == modeHz) return
        modeHz = hz
        note("screen at ${hz.roundToInt()}", nowNs)
    }

    /**
     * Call on every refresh.
     * @param missed how many we missed so far
     */
    @Synchronized
    fun refresh(periodNs: Double, missed: Int, picture: Picture<*>?, nowNs: Long) {
        val now = 1e9 / periodNs
        if (abs(now / hz - 1) > 0.03 || hz == 0.0) {
            hz = now
            note("called at %.1f Hz".format(Locale.US, now), nowNs)
        }
        refreshes++
        this.missed = missed
        if (picture != null) locks[picture.lock.ordinal]++
    }

    /**
     * A picture leaves for the screen. The clock knows since when a new speed is really heard.
     * @param smoothed whether pictures are being computed now
     * @param computed whether this one was
     */
    @Synchronized
    fun sent(mediaUs: Double, targetNs: Long, smoothed: Boolean = false, computed: Boolean = false): Sent {
        if (computed) this.computed++ else real++
        return Sent(run, hz, clock.speed, smoothed, mediaUs, targetNs)
    }

    /** The GPU needed this long for one [step], in one of the frames that are timed. */
    @Synchronized
    fun gpu(step: String, ms: Double) {
        gpuMs.getOrPut(step) { Spread(0.05) }.add(ms)
        minuteGpuMs += ms
    }

    /**
     * A frame of the video has come from the decoder.
     * @param timed whether [gpu] will tell what the work until the next frame costs
     */
    @Synchronized
    fun frame(timed: Boolean = false) {
        minuteFrames++
        if (timed) minuteTimed++
    }

    /** Call after every minute of playback. [heat] is how the phone feels. */
    @Synchronized
    fun minute(heat: String) {
        val gpu = if (minuteTimed == 0) "" else "GPU %.1f ms per frame, ".format(Locale.US, minuteGpuMs / minuteTimed)
        minutes += "$minuteFrames frames, ${computed - minuteComputed} computed, ${missed - minuteMissed} refreshes missed, $gpu$heat"
        minuteGpuMs = 0.0
        minuteFrames = 0
        minuteTimed = 0
        minuteComputed = computed
        minuteMissed = missed
    }

    /**
     * It was really shown at [timeNs], or never if that is null. The GPU had finished it at [readyNs], if known.
     * A picture that was drawn twice counts once.
     */
    @Synchronized
    fun shown(picture: Sent, timeNs: Long?, readyNs: Long? = null) {
        if (picture === lastShown) return
        if (timeNs == null) {
            replaced++
            return
        }
        known++
        val before = lastShown
        if (picture.run == run && before?.run == run) {
            // While the screen or the speed changes, the number means nothing.
            if (picture.conditions == before.conditions) {
                val refreshes = ((timeNs - lastShownNs) * picture.hz / 1e9).roundToInt()
                holds.getOrPut(picture.conditions, ::sortedMapOf).merge(refreshes, 1, Int::plus)
            }
            if (readyNs != null) (if (picture.smoothed) spareSmoothedMs else spareMs).add((picture.targetNs - readyNs) / 1e6)
            lateMs.add((timeNs - picture.targetNs) / 1e6)
            // Read once: the player may stop the clock at any moment.
            val soundUs = clock.mediaUsAt(timeNs)
            if (clock.moving && !soundUs.isNaN()) soundMs.add((picture.mediaUs - soundUs) / 1000 / clock.speed)
        }
        lastShown = picture
        lastShownNs = timeNs
    }

    /** One line per fact, in plain words. */
    @Synchronized
    fun lines(): List<String> = buildList {
        add("Screen (seconds since the start): " + screen.joinToString())
        add("Refreshes we missed: $missed of ${missed + refreshes}")
        val paced = locks.sum()
        if (paced > 0) add("Whole number of refreshes per frame: " + Lock.entries.joinToString { "${it.name.lowercase()} ${100L * locks[it.ordinal] / paced} %" })
        if (known == 0) {
            add("This phone does not say when pictures were really shown")
        } else {
            for ((at, counts) in holds) {
                add("Refreshes each picture stayed at ${at.hz} Hz, speed ${at.speed}${if (at.smoothed) ", smoothed" else ""}: " + counts.entries.joinToString { (refreshes, times) -> "$refreshes: $times times" })
            }
            add("Shown after the planned time: $lateMs")
            add("Picture ahead of the sound: $soundMs")
            add("GPU finished ahead of the planned time: $spareMs")
            add("The same while smoothing: $spareSmoothedMs")
        }
        if (known + replaced > 0) add("Pictures the system replaced before showing them: $replaced")
        add("Pictures drawn: $real from the video, $computed computed")
        for ((step, ms) in gpuMs) add("GPU time for ${step.lowercase()}: $ms")
        // A long film has too many of them. The first ones and the last ones say the most.
        for ((n, minute) in minutes.withIndex()) if (n < 30 || n >= minutes.size - 10) add("Minute ${n + 1}: $minute")
        add("Time between position reports: $reportGapMs")
        add("Position reports ahead of our clock: $reportMs")
        for (trace in traces) add("Position after ${trace.reason} (ms: ms ahead): " + trace.points.joinToString(" ") { (at, ahead) -> "$at:$ahead" })
    }

    private fun note(what: String, nowNs: Long) {
        screen.addLast("%.1f %s".format(Locale.US, if (beganNs == 0L) 0.0 else (nowNs - beganNs) / 1e9, what))
        if (screen.size > 30) screen.removeFirst()
    }

    /** Counts values in steps of [stepMs], so that hours of playback need no more memory. */
    private class Spread(private val stepMs: Double = 0.5) {
        private val counts = IntArray(801)
        private var total = 0
        private var least = Double.MAX_VALUE
        private var most = -Double.MAX_VALUE

        fun add(ms: Double) {
            counts[(ms / stepMs).roundToInt().coerceIn(-400, 400) + 400]++
            total++
            least = minOf(least, ms)
            most = maxOf(most, ms)
        }

        private fun at(share: Double): Double {
            var left = ((total - 1) * share).roundToInt()
            return (counts.indices.first { left -= counts[it]; left < 0 } - 400) * stepMs
        }

        override fun toString() =
            if (total == 0) "unknown" else "%.1f ms (99 %% within %.1f to %.1f, all within %.1f to %.1f)".format(Locale.US, at(0.5), at(0.005), at(0.995), least, most)
    }
}
