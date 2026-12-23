package com.freesmoothvideo.app.gl

import android.opengl.EGLDisplay
import android.opengl.EGLSurface

/** Real on-screen times of the buffers swapped to one window. GL thread only. */
class PresentFeedback(display: EGLDisplay, surface: EGLSurface) {
    private val display = display.nativeHandle
    private val surface = surface.nativeHandle
    private val pending = ArrayDeque<Long>()

    /** False when the driver cannot tell; the other calls then do nothing. */
    val supported = enable(this.display, this.surface)

    /** Call right before each swap. */
    fun beforeSwap() {
        if (!supported) return
        val id = nextFrameId(display, surface)
        if (id >= 0) pending.addLast(id)
    }

    /** Hands over the times that have become known, oldest first; null for a picture the system dropped. */
    fun poll(onShown: (Long?) -> Unit) {
        while (pending.isNotEmpty()) {
            val time = presentTime(display, surface, pending.first())
            if (time == PENDING) {
                // The system keeps only a few frames; a much older one will never be answered.
                if (pending.size <= MAX_PENDING) return
                onShown(null)
            } else {
                onShown(time.takeIf { it > 0 })
            }
            pending.removeFirst()
        }
    }

    companion object {
        private const val PENDING = -2L
        private const val MAX_PENDING = 16

        init {
            System.loadLibrary("smoothnative")
        }

        @JvmStatic private external fun enable(display: Long, surface: Long): Boolean
        @JvmStatic private external fun nextFrameId(display: Long, surface: Long): Long
        @JvmStatic private external fun presentTime(display: Long, surface: Long, id: Long): Long
    }
}
