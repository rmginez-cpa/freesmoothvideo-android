package com.freesmoothvideo.app.video

import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import android.view.Display
import android.view.Surface
import com.freesmoothvideo.app.gl.AndroidGles
import com.freesmoothvideo.app.gl.EglCore
import com.freesmoothvideo.app.gl.GpuTimer
import com.freesmoothvideo.app.gl.PresentFeedback
import com.freesmoothvideo.app.gl.VsyncSource
import com.freesmoothvideo.core.FrameLedger
import com.freesmoothvideo.core.Pacer
import com.freesmoothvideo.core.SmoothingRule
import com.freesmoothvideo.core.SteadyClock
import com.freesmoothvideo.core.TimingLog
import com.freesmoothvideo.engine.GlesException
import com.freesmoothvideo.engine.Stage
import com.freesmoothvideo.engine.Tier
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * Owns the video's GL thread: copies every decoded picture and draws the one that is due on each
 * screen refresh, or computes one between two of them.
 *
 * Its methods can be called from the player's thread. Only [start], [closeWindow] and [release]
 * wait for the GL thread, and never for long.
 *
 * @param onFirstDrawn called on the GL thread when [takeFirstDrawn] has something new to say.
 * @param onFailure called once, on the GL thread, when drawing is no longer possible.
 */
internal class VideoStage(
    private val display: Display,
    private val ledger: FrameLedger,
    private val clock: SteadyClock,
    private val log: TimingLog,
    private val onFirstDrawn: () -> Unit,
    private val onFailure: (Exception) -> Unit,
) {
    private val nudged = AtomicBoolean()
    private val firstDrawn = AtomicBoolean()

    /** Whether to compute pictures between those of the video, if that brings anything. */
    @Volatile var wanted = true

    /** Pictures per second in the video at normal speed, or null while that is not known. */
    @Volatile var frameRate: Double? = null

    /** Whether pictures are being computed. Stays as it was while playback is paused. */
    @Volatile var smoothing = false
        private set

    /** For tests: whether the window has a picture of the video and not a computed one. */
    internal val showsRealPicture get() = lastDrawn.let { it != null && it.to == null }

    /** For tests: the place in the video of the picture in the window. */
    internal val shownUs get() = lastDrawn?.timeUs ?: 0.0

    /** When the picture last changed. */
    @Volatile var lastPickNs = 0L
        private set

    /** How many different pictures have reached the window. Only tests need it. */
    @Volatile internal var drawn = 0
        private set

    // Created on first use, so that a player that never needs this path has no extra thread.
    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    // Only touched on the GL thread
    private lateinit var scope: CoroutineScope
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var egl: EglCore? = null
    private lateinit var gl: AndroidGles
    private lateinit var ring: FrameRing
    private lateinit var texture: SurfaceTexture
    private lateinit var input: Surface
    private val pacer = Pacer<FrameLedger.Frame>(clock, 1e9 / display.refreshRate)
    private var feedback: PresentFeedback<TimingLog.Sent>? = null
    private var output: Surface? = null
    private var failed = false
    private var announceFirst = false
    private lateinit var timer: GpuTimer
    @Volatile private var lastDrawn: Shot? = null
    private var lastSent: TimingLog.Sent? = null
    private var lastTickNs = 0L
    private var lastTimedNs = 0L
    private var windowsLost = 0
    private val rule = SmoothingRule()
    private var warming = false
    private var compiled = false
    private var ready = false
    private var settles = true

    /** Prepares the GPU and returns the surface the decoder draws into. */
    fun start(): Surface {
        check(thread == null)
        val thread = HandlerThread("smooth-video", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
        this.thread = thread
        val handler = Handler(thread.looper).also { this.handler = it }
        try {
            return ask(handler) {
                scope = CoroutineScope(SupervisorJob() + handler.asCoroutineDispatcher().immediate)
                egl = EglCore()
                gl = AndroidGles()
                timer = GpuTimer(gl)
                ring = FrameRing(gl, Tier.BALANCED, timer)
                texture = SurfaceTexture(ring.decoderTexture)
                texture.setOnFrameAvailableListener({ guard { pictureArrived() } }, handler)
                input = Surface(texture)
                scope.launch { drawOnEveryRefresh() }
                output?.let { open(it) }
                // While the decoder starts.
                handler.post { warmUp() }
                input
            }
        } catch (e: Exception) {
            release()
            throw e
        }
    }

    /** Uses [surface] from now on. Also call it when its size has changed. */
    fun openWindow(surface: Surface) {
        val handler = handler
        if (handler == null) output = surface else handler.post { guard { open(surface) } }
    }

    /** When this returns, the surface is no longer in use. */
    fun closeWindow(freeMemory: Boolean) {
        val handler = handler
        if (handler == null) {
            output = null
            return
        }
        try {
            // Less than the two seconds after which the player gives up on us.
            ask(handler, CLOSE_TIMEOUT_MS) {
                output = null
                if (failed) return@ask
                closeWindow()
                if (freeMemory) {
                    ring.free()
                    lastDrawn = null
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "The window did not close cleanly", e)
        }
    }

    /** Shows what is due without waiting for a refresh, when there are no refreshes to wait for. */
    fun nudge() {
        if (!nudged.compareAndSet(false, true)) return
        val posted = handler?.post {
            nudged.set(false)
            wake.trySend(Unit)
            val now = System.nanoTime()
            // While playing, refreshes do this. They stop when the screen is off.
            if (!clock.started || egl?.hasWindow != true || now - lastTickNs > REFRESHES_STOPPED_NS) guard { showDue(now) }
        }
        if (posted != true) nudged.set(false)
    }

    fun redraw() {
        handler?.post { guard { drawAgain() } }
    }

    /** True once after the first picture of a video, a seek or a new window has been drawn. */
    fun takeFirstDrawn() = firstDrawn.getAndSet(false)

    fun release() {
        val handler = handler ?: return
        this.handler = null
        handler.post {
            if (::scope.isInitialized) scope.cancel()
            if (::texture.isInitialized) texture.release()
            if (::input.isInitialized) input.release()
            egl?.release()
            egl = null
        }
        // Not waiting here would let the owner destroy the surface under a running draw call.
        thread?.quitSafely()
        thread?.join(TIMEOUT_MS)
    }

    /** For tests: takes the GL context and the window away, or fails while both are still there. */
    internal fun breakForTest(loseContext: Boolean) {
        handler?.post { if (loseContext) egl?.release() else guard { throw GlesException("Broken for a test") } }
    }

    /**
     * For tests: shows a computed picture at [t] between the one on screen and the next, and leaves
     * it there. Pause first.
     */
    internal fun mixForTest(t: Float) {
        handler?.post {
            guard {
                settles = false
                val (from, to) = ledger.choice()
                draw(Shot(from, to, t), System.nanoTime())
            }
        }
    }

    private fun <T> ask(handler: Handler, timeoutMs: Long = TIMEOUT_MS, task: () -> T): T {
        val future = FutureTask(task)
        handler.post(future)
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: ExecutionException) {
            throw e.cause as? Exception ?: e
        } catch (_: TimeoutException) {
            throw GlesException("The GPU did not answer in time")
        }
    }

    private inline fun guard(action: () -> Unit) {
        if (failed || egl == null) return
        try {
            action()
        } catch (e: Exception) {
            failed = true
            Log.e(TAG, "The smoothing path failed", e)
            // Only one producer can use a surface, and the normal renderer needs it next.
            feedback = null
            egl?.release()
            egl = null
            onFailure(e)
        }
    }

    private suspend fun drawOnEveryRefresh() {
        val vsync = VsyncSource(display)
        while (!failed) {
            if (!clock.started || egl?.hasWindow != true) {
                wake.receive()
                continue
            }
            val refresh = vsync.await(pacer.refreshPeriodNs)
            lastTickNs = System.nanoTime()
            guard { onRefresh(refresh.targetNs) }
        }
    }

    /** Gets ready for computing pictures in small steps, so that everything else can go on in between. */
    private fun warmUp() {
        // Goes on where it stopped when smoothing is switched on again.
        val go = wanted
        warming = go
        if (!go) return
        guard { if (ring.compileNext()) handler?.post { warmUp() } else compiled = true }
        rehearse()
    }

    private fun rehearse() {
        if (ready || !compiled) return
        val slot = ledger.current?.slot ?: return
        guard {
            if (!ring.canMix(slot, slot)) return
            timer.enabled = false
            ring.rehearse(slot)
            gl.checkErrors("the first computed picture")
            ready = true
        }
    }

    private fun pictureArrived() {
        // Android forgets earlier errors in the next call, so look at them now.
        gl.checkErrors("drawing")
        texture.updateTexImage()
        val frame = ledger.arrived(texture.timestamp) ?: return
        // Timers cost something themselves, so they only look at the work for one frame now and then.
        val now = System.nanoTime()
        timer.enabled = now - lastTimedNs > TIMED_EVERY_NS
        if (timer.enabled) lastTimedNs = now
        ring.store(frame.slot, frame.size, texture, prepare = smoothing)
        gl.flush()
        gl.checkErrors("copying a picture")
        log.frame()
        ledger.stored(frame)
        if (!clock.started) showDue(System.nanoTime())
        rehearse()
    }

    private fun onRefresh(targetNs: Long) {
        if (wanted && !warming) warmUp()
        val smooth = rule.update(wanted && ready, frameRate, clock.speed, minOf(TARGET_RATE, 1e9 / pacer.refreshPeriodNs), lastTickNs)
        if (smooth != smoothing) log.smoothing(smooth, lastTickNs)
        smoothing = smooth
        pacer.targetRate = if (smooth) TARGET_RATE else 0.0
        val waiting = !ledger.hasShown
        if (waiting) showDue(targetNs)
        // Also called without pictures, because it measures the screen.
        val picture = pacer.refresh(targetNs, if (waiting) emptyList() else ledger.choice())
        log.refresh(pacer.refreshPeriodNs, pacer.missed, picture, lastTickNs)
        feedback?.poll(log::shown)
        timer.disjoint()
        timer.poll { stage, ms -> log.gpu(stage.name, ms, newFrame = stage == Stage.IMPORT) }
        // The sound is stuck, although nobody pressed pause.
        if (picture == null && !clock.moving && lastTickNs - lastPickNs > STUCK_NS) settle(targetNs)
        // A seek may have come in between.
        if (picture == null || picture.from !in ledger.choice()) return
        if (!smooth) {
            if (!ledger.show(picture.real, picture.from)) return
            lastPickNs = lastTickNs
            return draw(Shot(picture.real), targetNs)
        }
        ledger.show(picture.from)
        val to = picture.to?.takeIf { picture.t > 0 && ring.canMix(picture.from.slot, it.slot) }
        val shot = Shot(picture.from, to, if (to == null) 0f else picture.t)
        if (shot.isSameAs(lastDrawn)) return
        lastPickNs = lastTickNs
        draw(shot, targetNs)
        prepareNext(shot.timeUs + pacer.stepUs)
    }

    /** Finds the motion for the next picture already now, so that no refresh has to do all the work. */
    private fun prepareNext(timeUs: Double) {
        val frames = ledger.choice()
        val at = frames.indexOfLast { it.timeUs <= timeUs + 1 }
        val from = frames.getOrNull(at) ?: return
        val to = frames.getOrNull(at + 1) ?: return
        // A real picture comes next. There is time for this after that one.
        if (timeUs - from.timeUs < 1e-4 * (to.timeUs - from.timeUs)) return
        if (ring.canMix(from.slot, to.slot)) {
            ring.analyse(from.slot, to.slot)
            gl.flush()
        }
    }

    /**
     * A picture that stands still is always a real one. It is the next one, because even a small step back
     * would be seen.
     */
    private fun settle(atNs: Long) {
        val last = lastDrawn?.takeIf { settles } ?: return
        if (last.to != null && ledger.current === last.from && ledger.show(last.to)) draw(Shot(last.to), atNs)
    }

    /** Without pacing: the first picture after a seek, while paused, and while there are no refreshes. */
    private fun showDue(atNs: Long) {
        if (!clock.started) settle(atNs)
        val firstOne = !ledger.hasShown
        val frame = ledger.pick(clock.mediaUsAt(atNs), clock.started)
        // The pacer must go on from here. If nothing changed, it goes on from where it was.
        if (firstOne || frame != null) pacer.jump()
        if (frame == null) return
        lastPickNs = System.nanoTime()
        if (firstOne) announceFirst = true
        draw(Shot(frame), atNs)
    }

    /** After the window has changed. */
    private fun drawAgain() {
        val current = ledger.current ?: return
        val last = lastDrawn?.takeIf { it.from === current && (it.to == null || it.to in ledger.choice()) }
        draw(last ?: Shot(current), System.nanoTime())
    }

    private fun draw(shot: Shot, atNs: Long) {
        val egl = egl ?: return
        if (!egl.hasWindow) return
        val (width, height) = egl.windowSize()
        if (shot.to == null) ring.draw(shot.from.slot, width, height) else ring.drawMixed(shot.from.slot, shot.to.slot, shot.t, width, height)
        // Drawing the same picture again, for a window of another size, is not a new one.
        val again = shot.isSameAs(lastDrawn)
        val sent = lastSent?.takeIf { again } ?: log.sent(shot.timeUs, atNs, smoothing, computed = shot.to != null)
        lastSent = sent
        feedback?.beforeSwap(sent)
        // A little early, so that rounding cannot push it to the next refresh.
        if (!egl.swap(atNs - (0.5 * pacer.refreshPeriodNs).coerceAtMost(MAX_EARLY_NS).toLong())) {
            closeWindow()
            // Usually its owner is about to replace it. If not, try to use it again.
            if (++windowsLost > OPEN_ATTEMPTS) throw GlesException("The window keeps failing")
            Log.w(TAG, "The window is gone")
            output?.let { reopenSoon(it, 1) }
            return
        }
        windowsLost = 0
        if (!again) drawn++
        lastDrawn = shot
        // After a seek the old picture may be drawn again before the new one is there.
        if (announceFirst && ledger.hasShown) {
            announceFirst = false
            firstDrawn.set(true)
            onFirstDrawn()
        }
    }

    private fun open(surface: Surface, attempt: Int = 1) {
        val egl = egl ?: return
        if (output !== surface || !egl.hasWindow) {
            output = surface
            // Its owner may have destroyed it already. Then a new one will come.
            if (!surface.isValid) return
            try {
                egl.openWindow(surface)
                feedback = PresentFeedback(egl.display, egl.window)
            } catch (e: Exception) {
                if (!surface.isValid) return
                if (attempt == OPEN_ATTEMPTS) throw e
                // The renderer that had it before may still be letting go.
                return reopenSoon(surface, attempt + 1)
            }
            announceFirst = true
        }
        drawAgain()
        wake.trySend(Unit)
    }

    private fun closeWindow() {
        feedback = null
        egl?.closeWindow()
    }

    private fun reopenSoon(surface: Surface, attempt: Int) {
        handler?.postDelayed({ guard { if (output === surface && egl?.hasWindow == false) open(surface, attempt) } }, 100)
    }

    /** What is drawn: a real picture, or one computed [t] of the way to the next. */
    private class Shot(val from: FrameLedger.Frame, val to: FrameLedger.Frame? = null, val t: Float = 0f) {
        val timeUs get() = from.timeUs + if (to == null) 0.0 else t * (to.timeUs - from.timeUs)
        fun isSameAs(other: Shot?) = other != null && from === other.from && to === other.to && t == other.t
    }

    private companion object {
        /** Pictures per second when smoothing. */
        const val TARGET_RATE = 60.0

        const val TAG = "FreeSmoothVideo"
        const val TIMEOUT_MS = 3000L
        const val CLOSE_TIMEOUT_MS = 1500L
        const val OPEN_ATTEMPTS = 5

        /** Always less than a refresh, even if the screen is faster than our drawing. */
        const val MAX_EARLY_NS = 4e6
        const val STUCK_NS = 100_000_000L
        const val TIMED_EVERY_NS = 1_000_000_000L
        const val REFRESHES_STOPPED_NS = 250_000_000L
    }
}
