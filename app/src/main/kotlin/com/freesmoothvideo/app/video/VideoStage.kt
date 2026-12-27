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
import com.freesmoothvideo.app.gl.PresentFeedback
import com.freesmoothvideo.app.gl.VsyncSource
import com.freesmoothvideo.core.FrameLedger
import com.freesmoothvideo.core.Pacer
import com.freesmoothvideo.core.SteadyClock
import com.freesmoothvideo.core.TimingLog
import com.freesmoothvideo.engine.GlesException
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
 * screen refresh.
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
    private var lastDrawn: FrameLedger.Frame? = null
    private var lastSent: TimingLog.Sent? = null
    private var lastTickNs = 0L
    private var windowsLost = 0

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
                ring = FrameRing(gl)
                texture = SurfaceTexture(ring.decoderTexture)
                texture.setOnFrameAvailableListener({ guard { pictureArrived() } }, handler)
                input = Surface(texture)
                scope.launch { drawOnEveryRefresh() }
                output?.let { open(it) }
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
                if (freeMemory) ring.free()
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
        handler?.post { guard { ledger.current?.let { draw(it, System.nanoTime()) } } }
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

    private fun pictureArrived() {
        texture.updateTexImage()
        val frame = ledger.arrived(texture.timestamp) ?: return
        ring.store(frame.slot, frame.size, texture)
        gl.checkErrors("copying a picture")
        ledger.stored(frame)
        if (!clock.started) showDue(System.nanoTime())
    }

    private fun onRefresh(targetNs: Long) {
        val waiting = !ledger.hasShown
        if (waiting) showDue(targetNs)
        // Also called without pictures, because it measures the screen.
        val picture = pacer.refresh(targetNs, if (waiting) emptyList() else ledger.choice())
        log.refresh(pacer.refreshPeriodNs, pacer.missed, picture, lastTickNs)
        feedback?.poll(log::shown)
        if (picture == null || !ledger.show(picture.real, picture.from)) return
        lastPickNs = lastTickNs
        draw(picture.real, targetNs)
    }

    /** Without pacing: the first picture after a seek, while paused, and while there are no refreshes. */
    private fun showDue(atNs: Long) {
        val firstOne = !ledger.hasShown
        val frame = ledger.pick(clock.mediaUsAt(atNs), clock.started)
        // The pacer must go on from here. If nothing changed, it goes on from where it was.
        if (firstOne || frame != null) pacer.jump()
        if (frame == null) return
        lastPickNs = System.nanoTime()
        if (firstOne) announceFirst = true
        draw(frame, atNs)
    }

    private fun draw(frame: FrameLedger.Frame, atNs: Long) {
        val egl = egl ?: return
        if (!egl.hasWindow) return
        val (width, height) = egl.windowSize()
        ring.draw(frame.slot, width, height)
        // Drawing the same picture again, for a window of another size, is not a new one.
        val sent = lastSent?.takeIf { frame === lastDrawn } ?: log.sent(frame, atNs)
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
        if (frame !== lastDrawn) drawn++
        lastDrawn = frame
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
        ledger.current?.let { draw(it, System.nanoTime()) }
        wake.trySend(Unit)
    }

    private fun closeWindow() {
        feedback = null
        egl?.closeWindow()
    }

    private fun reopenSoon(surface: Surface, attempt: Int) {
        handler?.postDelayed({ guard { if (output === surface && egl?.hasWindow == false) open(surface, attempt) } }, 100)
    }

    private companion object {
        const val TAG = "FreeSmoothVideo"
        const val TIMEOUT_MS = 3000L
        const val CLOSE_TIMEOUT_MS = 1500L
        const val OPEN_ATTEMPTS = 5

        /** Always less than a refresh, even if the screen is faster than our drawing. */
        const val MAX_EARLY_NS = 4e6
        const val REFRESHES_STOPPED_NS = 250_000_000L
    }
}
