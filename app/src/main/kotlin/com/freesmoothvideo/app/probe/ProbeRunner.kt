package com.freesmoothvideo.app.probe

import android.os.SystemClock
import android.view.Display
import android.view.Surface
import com.freesmoothvideo.app.PhoneHealth
import com.freesmoothvideo.app.gl.AndroidGles
import com.freesmoothvideo.app.gl.EglCore
import com.freesmoothvideo.app.gl.GpuTimer
import com.freesmoothvideo.app.gl.PresentFeedback
import com.freesmoothvideo.app.gl.VsyncSource
import com.freesmoothvideo.core.HitchCounter
import com.freesmoothvideo.core.OutputCadence
import com.freesmoothvideo.core.ProbeReport
import com.freesmoothvideo.core.RateResult
import com.freesmoothvideo.core.RefreshCounter
import com.freesmoothvideo.core.RunSample
import com.freesmoothvideo.core.SustainedRun
import com.freesmoothvideo.core.TierCost
import com.freesmoothvideo.core.median
import com.freesmoothvideo.core.percentile
import com.freesmoothvideo.engine.GlesException
import com.freesmoothvideo.engine.MotionPipeline
import com.freesmoothvideo.engine.Output
import com.freesmoothvideo.engine.SelfTest
import com.freesmoothvideo.engine.Stage
import com.freesmoothvideo.engine.TestPattern
import com.freesmoothvideo.engine.TextureFormat
import com.freesmoothvideo.engine.Tier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

/**
 * Runs the measurements. Everything happens on the GL thread, in one coroutine, so nothing
 * overlaps. Create one per run and call [test] or [preview] once.
 */
class ProbeRunner(
    private val surface: Surface,
    private val display: Display,
    private val screen: ScreenRate,
    private val health: PhoneHealth,
    private val appVersion: String,
    private val title: String,
    private val phone: List<String>,
    private val progress: (String) -> Unit,
) {
    private lateinit var egl: EglCore
    private lateinit var gl: AndroidGles
    private lateinit var timer: GpuTimer
    private lateinit var vsync: VsyncSource
    private lateinit var feedback: PresentFeedback<Any>
    private val notes = ArrayList<String>()

    @Volatile private var lastHealth = health.read()

    suspend fun test(full: Boolean): ProbeReport = withGl {
        progress("Checking the picture")
        val checks = Tier.entries.map { tier ->
            yield()
            val result = SelfTest.run(gl, tier)
            tier.name to (if (result.passed) "PASSED, " else "FAILED, ") + result.summary
        }
        val costs = Tier.entries.map { tier ->
            progress("Measuring ${tier.name.lowercase()} quality")
            yield()
            cost(tier)
        }

        val rates = ArrayList<RateResult>()
        val runs = ArrayList<SustainedRun>()
        val skipped = ArrayList<String>()
        yield() // the window may be gone if the test was stopped just now
        openWindow()
        for (rate in listOf(60, 90, 120)) {
            progress("Asking the screen for $rate Hz")
            rates += switchTo(rate)
        }
        for ((rate, seconds) in if (full) listOf(60 to 600, 120 to 300) else listOf(60 to 30, 120 to 30)) {
            if (!rates.first { it.requested == rate }.granted && rate != 60) {
                skipped += "$rate fps: not tested, the screen did not switch to $rate Hz"
                continue
            }
            if (runs.any { it.stoppedForHeat }) {
                skipped += "$rate fps: not tested, the phone was too hot"
                continue
            }
            val measured = switchTo(rate)
            runs += sustained(rate, measured.measured, seconds, if (full) 10 else 5)
        }
        notes += "Video decoding and sound are not part of this test. They add some heat in real playback."
        val device = phone + listOf(
            "GPU ${gl.renderer}",
            "Driver ${gl.version}",
            "GPU timers ${yes(timer.supported)}, real screen times ${yes(feedback.supported)}",
        )
        ProbeReport(appVersion, title, device, checks, costs, rates, runs, skipped, notes)
    }

    /** Shows the left half as recorded and the right half smoothed until cancelled. */
    suspend fun preview() = withGl {
        yield()
        openWindow()
        switchTo(120)
        while (true) {
            val rate = present(PRESENT_CHECK_SECONDS)
            paced(rate, 120, Tier.BALANCED, seconds = 20, sampleSeconds = 20, split = true) {}
        }
    }

    private suspend fun <T> withGl(work: suspend CoroutineScope.() -> T): T = coroutineScope {
        val reader = launch(Dispatchers.Default) {
            while (isActive) {
                lastHealth = health.read()
                delay(5_000)
            }
        }
        try {
            egl = EglCore()
            gl = AndroidGles()
            timer = GpuTimer(gl)
            vsync = VsyncSource(display)
            work()
        } finally {
            reader.cancel()
            screen.clear()
            if (::timer.isInitialized) timer.release()
            if (::egl.isInitialized) egl.release()
        }
    }

    private fun openWindow() {
        egl.openWindow(surface)
        feedback = PresentFeedback<Any>(egl.display, egl.window)
    }

    /** GPU time of each step, at full speed, without a screen. */
    private suspend fun cost(tier: Tier): TierCost {
        val scene = Scene(tier)
        val target = gl.texture(WIDTH, HEIGHT, TextureFormat.RGBA8, linear = false)
        val framebuffer = gl.framebuffer(target)
        val output = Output(framebuffer, 0, 0, WIDTH, HEIGHT, flip = false)
        try {
            val sources = List(2) { gl.texture(WIDTH, HEIGHT, TextureFormat.RGBA8, linear = false) }
            for ((n, source) in sources.withIndex()) {
                val buffer = gl.framebuffer(source)
                scene.pattern.draw(buffer, n.toFloat())
                gl.deleteFramebuffer(buffer)
            }
            fun pair(n: Int) {
                scene.pipeline.import(sources[n % 2], scene.next)
                scene.pipeline.prepare(scene.next)
                scene.pipeline.analyse(scene.current, scene.next)
                scene.pipeline.draw(scene.current, scene.next, 0f, output)
                scene.pipeline.draw(scene.current, scene.next, 0.5f, output)
                scene.swap()
            }

            // First by the clock, without timers in the way. This also wakes the GPU up.
            timer.enabled = false
            repeat(10) { pair(it) }
            gl.finish()
            val start = SystemClock.elapsedRealtimeNanos()
            var pairs = 0
            while (pairs < 60 && SystemClock.elapsedRealtimeNanos() - start < 3_000_000_000L) {
                pair(pairs++)
                if (pairs % 10 == 0) gl.finish()
            }
            gl.finish()
            val wall = (SystemClock.elapsedRealtimeNanos() - start) / 1e6 / pairs
            yield()

            val times = Stage.entries.associateWith { ArrayList<Double>() }
            timer.enabled = true
            timer.disjoint()
            val timedStart = SystemClock.elapsedRealtimeNanos()
            var timedPairs = 0
            while (timer.supported && timedPairs < 60 && SystemClock.elapsedRealtimeNanos() - timedStart < 3_000_000_000L) {
                pair(timedPairs++)
                gl.finish()
                timer.poll { stage, ms -> times.getValue(stage) += ms }
            }
            if (timer.disjoint()) notes += "GPU clock changed while measuring ${tier.name}; its step times are less certain."
            gl.checkErrors("cost of ${tier.name}")
            fun of(stage: Stage) = times.getValue(stage).median()
            // The first draw of each pair is the plain frame and the second the in-between one.
            val inBetween = times.getValue(Stage.WARP).filterIndexed { n, _ -> n % 2 == 1 }.median()
            sources.forEach(gl::deleteTexture)
            return TierCost(tier.name, of(Stage.IMPORT), of(Stage.PYRAMID), of(Stage.SEARCH), inBetween, wall, timer.supported && inBetween > 0)
        } finally {
            timer.enabled = true
            gl.deleteFramebuffer(framebuffer)
            gl.deleteTexture(target)
            scene.release()
        }
    }

    private suspend fun switchTo(rate: Int): RateResult {
        screen.clearWindow()
        screen.askThroughSurface(rate.toFloat())
        val first = RateResult(rate, present(SWITCH_SECONDS), "surface request")
        if (first.granted) return first
        screen.askThroughWindow(rate.toFloat())
        return RateResult(rate, present(SWITCH_SECONDS), "window request")
    }

    /** Shows simple pictures for a while and returns the refresh rate at the end of it. */
    private suspend fun present(seconds: Double): Double {
        val pattern = TestPattern(gl, WIDTH, HEIGHT)
        try {
            val starts = ArrayList<Long>()
            var period = 1e9 / display.refreshRate
            val end = SystemClock.elapsedRealtimeNanos() + (seconds * 1e9).toLong()
            while (SystemClock.elapsedRealtimeNanos() < end) {
                val v = vsync.await(period)
                starts += v.startNs
                pattern.draw(0, starts.size * 30f / display.refreshRate)
                swap(v.targetNs - (period / 2).toLong())
                if (starts.size % 30 == 0) gaps(starts.takeLast(30)).median().let { if (it > 0) period = it }
            }
            val typical = gaps(starts.takeLast(starts.size / 2)).median()
            return if (typical > 0) 1e9 / typical else display.refreshRate.toDouble()
        } finally {
            pattern.release()
        }
    }

    private fun gaps(times: List<Long>) = times.zipWithNext { a, b -> (b - a).toDouble() }

    private suspend fun sustained(rate: Int, screenRate: Double, seconds: Int, sampleSeconds: Int): SustainedRun =
        paced(screenRate, rate, Tier.BALANCED, seconds, sampleSeconds, split = false) { second ->
            progress("Playing at $rate fps: ${second / 60}:${"%02d".format(second % 60)} of ${seconds / 60}:${"%02d".format(seconds % 60)}")
        }

    /** The real workload: 30 new frames a second, smoothed to [wantedRate], each timed for one refresh. */
    private suspend fun paced(
        screenRate: Double,
        wantedRate: Int,
        tier: Tier,
        seconds: Int,
        sampleSeconds: Int,
        split: Boolean,
        onSample: (Int) -> Unit,
    ): SustainedRun {
        val period = 1e9 / screenRate
        val cadence = OutputCadence(period, wantedRate.toDouble())
        val refreshes = RefreshCounter(period)
        val shown = HitchCounter(cadence.picturePeriodNs)
        val samples = ArrayList<RunSample>()
        val estimated = ArrayList<Int>()
        val swaps = ArrayList<Double>()
        val pairCosts = ArrayList<Double>()
        var pairCost = 0.0
        var sent = 0
        var known = 0
        var hot = false

        val scene = Scene(tier)
        val source = gl.texture(WIDTH, HEIGHT, TextureFormat.RGBA8, linear = false)
        val sourceBuffer = gl.framebuffer(source)
        val window = Output(0, 0, 0, WIDTH, HEIGHT, flip = false)
        val leftHalf = Output(0, 0, 0, WIDTH, HEIGHT, flip = false, visibleWidth = WIDTH / 2)
        try {
            fun load(time: Long, frame: MotionPipeline.Frame) {
                scene.pattern.draw(sourceBuffer, time.toFloat())
                scene.pipeline.import(source, frame)
                scene.pipeline.prepare(frame)
            }

            var pair = -2L
            var picture = -1L
            var samplePicture = 0L
            var skipped = 0
            feedback.poll { _, _, _ -> } // forget pictures from before this run
            val start = SystemClock.elapsedRealtimeNanos()
            onSample(0)
            while (true) {
                val v = vsync.await(period)
                if (refreshes.advance(v.targetNs) == 0) continue
                val due = refreshes.count / cadence.refreshesPerPicture
                if (due != picture) {
                    skipped += (due - picture - 1).toInt()
                    picture = due
                    val at = cadence.position(due)
                    if (at.pair != pair) {
                        if (at.pair == pair + 1) scene.swap() else load(at.pair, scene.current)
                        load(at.pair + 1, scene.next)
                        scene.pipeline.analyse(scene.current, scene.next)
                        pair = at.pair
                    }
                    scene.pipeline.draw(scene.current, scene.next, at.t, window)
                    if (split) scene.pipeline.draw(scene.current, scene.next, 0f, leftHalf)
                    val before = SystemClock.elapsedRealtimeNanos()
                    swap(v.targetNs - (period / 2).toLong())
                    swaps += (SystemClock.elapsedRealtimeNanos() - before) / 1e6
                    sent++
                }
                timer.poll { stage, ms ->
                    if (stage == Stage.IMPORT) {
                        if (pairCost > 0) pairCosts += pairCost
                        pairCost = 0.0
                    }
                    pairCost += ms
                }
                feedback.poll { _, time, _ ->
                    // A dropped picture has no time. It counts through the longer gap it leaves.
                    if (time != null) {
                        known++
                        shown.shownAt(time)
                    }
                }

                val elapsed = ((SystemClock.elapsedRealtimeNanos() - start) / 1_000_000_000L).toInt()
                if (elapsed >= (samples.size + 1) * sampleSeconds) {
                    gl.checkErrors("long run")
                    val now = lastHealth
                    samples += RunSample(
                        elapsed, (picture - samplePicture).toInt(), shown.takeHitches(),
                        if (pairCosts.isEmpty()) Double.NaN else pairCosts.median(), display.refreshRate,
                        now.thermalStatus, now.thermalHeadroom, now.batteryCelsius,
                    )
                    estimated += skipped
                    skipped = 0
                    samplePicture = picture
                    pairCosts.clear()
                    onSample(elapsed)
                    hot = now.thermalStatus >= PhoneHealth.TOO_HOT
                    if (hot || elapsed >= seconds) break
                }
            }
        } finally {
            gl.deleteFramebuffer(sourceBuffer)
            gl.deleteTexture(source)
            scene.release()
        }
        // Many missing times are a sign of dropped pictures, not of a driver that cannot tell.
        val real = known > sent / 10
        return SustainedRun(
            tier.name, wantedRate, screenRate, cadence.outputRate,
            if (real) samples else samples.mapIndexed { n, s ->
                RunSample(s.second, s.expected, estimated[n], s.gpuMsPerPair, s.screenHz, s.thermalStatus, s.thermalHeadroom, s.batteryCelsius)
            },
            real, swaps.percentile(0.95), hot,
        )
    }

    private fun swap(presentAtNs: Long) {
        feedback.beforeSwap(Any())
        if (!egl.swap(presentAtNs)) throw GlesException("The video window was closed")
    }

    private fun yes(value: Boolean) = if (value) "yes" else "no"

    /** The pipeline with the two frames it is working on. */
    private inner class Scene(tier: Tier) {
        val pattern = TestPattern(gl, WIDTH, HEIGHT)
        val pipeline = MotionPipeline(gl, WIDTH, HEIGHT, tier, timer)
        var current = pipeline.newFrame()
            private set
        var next = pipeline.newFrame()
            private set

        fun swap() {
            current = next.also { next = current }
        }

        fun release() {
            current.release()
            next.release()
            pipeline.release()
            pattern.release()
        }
    }

    companion object {
        const val WIDTH = 1920
        const val HEIGHT = 1080
        private const val SWITCH_SECONDS = 2.5
        private const val PRESENT_CHECK_SECONDS = 1.0
    }
}
