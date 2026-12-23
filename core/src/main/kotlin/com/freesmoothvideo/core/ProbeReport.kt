package com.freesmoothvideo.core

import java.util.Locale
import kotlin.math.abs

/** GPU milliseconds of one source-frame pair, split by step. Warp is the cost of one output picture. */
class TierCost(
    val tier: String,
    val import: Double,
    val pyramid: Double,
    val search: Double,
    val warp: Double,
    /** Time per pair at 60 fps output measured with a clock instead of GPU timers. */
    val wallAt60: Double,
    /** False when the driver has no usable GPU timers; only [wallAt60] is valid then. */
    val timed: Boolean,
) {
    /** @param picturesPerPair 2 for 60 fps from 30 fps video, 4 for 120. */
    fun perPair(picturesPerPair: Int) = import + pyramid + search + warp * picturesPerPair
}

/** What the screen did when the app asked for a refresh rate. */
class RateResult(val requested: Int, val measured: Double, val method: String) {
    val granted get() = measured > requested * 0.95 && measured < requested * 1.05
}

/** Ten seconds or so of a sustained run. */
class RunSample(
    val second: Int,
    val expected: Int,
    val hitches: Int,
    /** NaN when the driver has no GPU timers. */
    val gpuMsPerPair: Double,
    /** The refresh rate the system reported at the end of the sample. */
    val screenHz: Float,
    val thermalStatus: Int,
    val thermalHeadroom: Float,
    val batteryCelsius: Float,
)

class SustainedRun(
    val tier: String,
    val targetRate: Int,
    val screenRate: Double,
    val outputRate: Double,
    val samples: List<RunSample>,
    /** True when hitches come from real present times, false when they are estimated. */
    val presentTimesReal: Boolean,
    val swapP95Ms: Double,
    val stoppedForHeat: Boolean,
) {
    val hitchShare: Double get() = samples.hitchShare()

    /** The end of the run counts most: that is when the phone is warm. */
    private val warm get() = samples.takeLast((samples.size + 2) / 3)

    val verdict: Verdict
        get() {
            if (samples.isEmpty()) return Verdict.NOT_MEASURED
            if (outputRate < targetRate * 0.95) return Verdict.RATE_REFUSED
            if (stoppedForHeat) return Verdict.TOO_HOT
            if (samples.any { abs(it.screenHz - samples[0].screenHz) > samples[0].screenHz * 0.05f }) return Verdict.RATE_CHANGED
            val hitches = warm.hitchShare()
            if (presentTimesReal) {
                // What reached the screen is the whole truth. GPU time is not: an underused GPU
                // slows its clock down on purpose and then looks busy.
                return if (hitches < 0.01) Verdict.GOOD else if (hitches < 0.05) Verdict.BORDERLINE else Verdict.TOO_SLOW
            }
            val times = warm.map { it.gpuMsPerPair }.filterNot { it.isNaN() }
            val load = times.median() / PAIR_BUDGET_MS
            return when {
                times.isEmpty() -> if (hitches < 0.05) Verdict.BORDERLINE else Verdict.TOO_SLOW
                hitches < 0.01 && load < 0.8 -> Verdict.GOOD
                hitches < 0.05 && load < 1.0 -> Verdict.BORDERLINE
                else -> Verdict.TOO_SLOW
            }
        }

    private fun List<RunSample>.hitchShare() = sumOf { it.hitches }.toDouble() / maxOf(1, sumOf { it.expected })

    companion object {
        /** Time between two frames of 30 fps video. */
        const val PAIR_BUDGET_MS = 1000.0 / 30
    }
}

enum class Verdict(val text: String) {
    GOOD("good"),
    BORDERLINE("borderline"),
    TOO_SLOW("too slow"),
    TOO_HOT("stopped: phone too hot"),
    RATE_CHANGED("unclear: the screen changed its refresh rate during the run"),
    RATE_REFUSED("the screen did not switch to this rate"),
    NOT_MEASURED("not measured"),
}

/** Everything one test run found, as shareable text. */
class ProbeReport(
    val appVersion: String,
    /** Which test this was and when it ran. */
    val title: String,
    val device: List<String>,
    val selfTests: List<Pair<String, String>>,
    val costs: List<TierCost>,
    val rates: List<RateResult>,
    val runs: List<SustainedRun>,
    /** Runs that were left out, with the reason. */
    val skipped: List<String>,
    val notes: List<String>,
) {
    fun text(): String = buildString {
        appendLine("FreeSmoothVideo speed test, app $appVersion")
        appendLine(title)
        appendLine()
        appendLine("RESULT")
        for (run in runs) appendLine("${run.tier} at ${run.targetRate} fps: ${run.verdict.text}")
        skipped.forEach(::appendLine)
        for ((tier, result) in selfTests) {
            if (result.startsWith("FAILED")) appendLine("$tier: the PICTURE CHECK FAILED, so its results do not count")
        }
        appendLine()
        appendLine("PHONE")
        device.forEach(::appendLine)
        appendLine()
        appendLine("PICTURE CHECK (shaders on this GPU)")
        for ((tier, result) in selfTests) appendLine("$tier: $result")
        appendLine()
        appendLine("GPU TIME per pair of 1080p frames, budget ${ms(SustainedRun.PAIR_BUDGET_MS)}")
        for (c in costs) {
            if (c.timed) {
                appendLine("${c.tier}: ${ms(c.perPair(2))} for 60 fps, ${ms(c.perPair(4))} for 120 fps")
                appendLine("  copy ${ms(c.import)}, pyramid ${ms(c.pyramid)}, search ${ms(c.search)}, each picture ${ms(c.warp)}; clock says ${ms(c.wallAt60)} for 60 fps")
            } else {
                appendLine("${c.tier}: ${ms(c.wallAt60)} for 60 fps (by clock; no GPU timers)")
            }
        }
        appendLine()
        appendLine("SCREEN RATE")
        for (r in rates) appendLine("asked ${r.requested} Hz, got ${one(r.measured)} Hz ${if (r.granted) "(granted" else "(refused"}, ${r.method})")
        for (run in runs) {
            appendLine()
            appendLine("LONG RUN: ${run.tier}, ${run.targetRate} fps wanted, ${one(run.outputRate)} fps shown on a ${one(run.screenRate)} Hz screen")
            appendLine("hitches ${percent(run.hitchShare)} (${if (run.presentTimesReal) "real screen times" else "estimated"}), buffer swap p95 ${ms(run.swapP95Ms)}")
            appendLine("GPU ms depend on the clock speed the phone chose; the full-speed cost is under GPU TIME")
            appendLine(" sec  hitches  gpu ms  screen  heat  headroom  battery C")
            for (s in run.samples) {
                appendLine(
                    "%4d %8s %7s %7.0f %5d %9s %10.1f".format(
                        Locale.ROOT, s.second, "${s.hitches}/${s.expected}",
                        if (s.gpuMsPerPair.isNaN()) "-" else "%.2f".format(Locale.ROOT, s.gpuMsPerPair), s.screenHz, s.thermalStatus,
                        if (s.thermalHeadroom.isNaN()) "-" else "%.2f".format(Locale.ROOT, s.thermalHeadroom), s.batteryCelsius,
                    ),
                )
            }
        }
        if (notes.isNotEmpty()) {
            appendLine()
            appendLine("NOTES")
            notes.forEach(::appendLine)
        }
    }

    private fun ms(value: Double) = "%.2f ms".format(Locale.ROOT, value)
    private fun one(value: Double) = "%.1f".format(Locale.ROOT, value)
    private fun percent(share: Double) = "%.2f%%".format(Locale.ROOT, share * 100)
}
