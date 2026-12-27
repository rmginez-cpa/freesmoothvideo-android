package com.freesmoothvideo.app.gl

import android.os.Build
import android.view.Choreographer
import android.view.Display
import androidx.annotation.RequiresApi
import kotlin.coroutines.resume
import kotlin.math.ceil
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Waits for screen refreshes. Must be created and used on one thread with a Looper, from a
 * coroutine that resumes in place.
 */
class VsyncSource(private val display: Display) {
    private val choreographer = Choreographer.getInstance()

    class Vsync(
        /** When this refresh started. Good for measuring the refresh rate. */
        val startNs: Long,
        /** When a picture drawn now should be visible, about two refreshes ahead. */
        val targetNs: Long,
    )

    /** @param periodNs the refresh period, as well as it is known. Newer systems know it better themselves. */
    suspend fun await(periodNs: Double): Vsync = suspendCancellableCoroutine { next ->
        if (Build.VERSION.SDK_INT >= 33) Timelines.post(choreographer, periodNs, next) else post(periodNs, next)
    }

    private fun post(periodNs: Double, next: CancellableContinuation<Vsync>) {
        val callback = Choreographer.FrameCallback { frameTime ->
            // Before Android 13 the callback time is shifted from the real refresh by this offset.
            val refresh = frameTime - display.appVsyncOffsetNanos
            next.resume(Vsync(refresh, refresh + (2 * periodNs).toLong()))
        }
        choreographer.postFrameCallback(callback)
        next.invokeOnCancellation { choreographer.removeFrameCallback(callback) }
    }

    @RequiresApi(33)
    private object Timelines {
        fun post(choreographer: Choreographer, periodNs: Double, next: CancellableContinuation<Vsync>) {
            val callback = Choreographer.VsyncCallback { data ->
                val start = data.frameTimeNanos
                val timelines = data.frameTimelines
                val times = timelines.map { it.expectedPresentationTimeNanos }
                val period = if (times.size > 1) (times.last() - times.first()).toDouble() / (times.size - 1) else periodNs
                val wanted = start + 1.75 * period
                // Take a real refresh time from the system where it offers one far enough ahead
                // that also leaves the GPU about one refresh to finish. The first deadline is often
                // exactly that far away, and the measured period varies a little around it.
                val target = timelines.firstOrNull { it.expectedPresentationTimeNanos >= wanted && it.deadlineNanos >= start + 0.95 * period }
                    ?.expectedPresentationTimeNanos
                    ?: times.last().let { last ->
                        last + (ceil((wanted - last) / period).coerceAtLeast(0.0) * period).toLong()
                    }
                next.resume(Vsync(start, target))
            }
            choreographer.postVsyncCallback(callback)
            next.invokeOnCancellation { choreographer.removeVsyncCallback(callback) }
        }
    }
}
