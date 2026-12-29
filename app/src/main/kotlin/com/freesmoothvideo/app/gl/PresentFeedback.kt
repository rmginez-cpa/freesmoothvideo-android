package com.freesmoothvideo.app.gl

import android.opengl.EGLDisplay
import android.opengl.EGLSurface

/**
 * Real on-screen times of the buffers swapped to one window. GL thread only.
 *
 * @param T what the caller wants to know about each of them again
 */
class PresentFeedback<T>(display: EGLDisplay, surface: EGLSurface) {
    private val display = display.nativeHandle
    private val surface = surface.nativeHandle
    private val pending = ArrayDeque<Pair<Long, T>>()

    /** False when the driver cannot tell; the other calls then do nothing. */
    val supported = enable(this.display, this.surface)

    /** Call right before each swap, with the same object if the same picture is drawn again. */
    fun beforeSwap(picture: T) {
        if (!supported) return
        val id = nextFrameId(display, surface)
        if (id >= 0) pending.addLast(id to picture)
    }

    /**
     * Hands over the times that have become known, oldest first; null for a picture the system dropped.
     * After that comes when the GPU had finished it, or null where the phone does not say.
     * If the same picture is still on its way a second time, it is not dropped yet.
     */
    fun poll(onShown: (T, Long?, Long?) -> Unit) {
        fun dropped(picture: T) {
            if (pending.drop(1).none { it.second === picture }) onShown(picture, null, null)
        }
        while (pending.isNotEmpty()) {
            val (id, picture) = pending.first()
            val time = presentTime(display, surface, id)
            if (time == PENDING) {
                // The system keeps only a few frames; a much older one will never be answered.
                if (pending.size <= MAX_PENDING) return
                dropped(picture)
            } else if (time > 0) {
                onShown(picture, time, readyTime(display, surface, id).takeIf { it > 0 })
            } else {
                dropped(picture)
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
        @JvmStatic private external fun readyTime(display: Long, surface: Long, id: Long): Long
        @JvmStatic private external fun presentTime(display: Long, surface: Long, id: Long): Long
    }
}
