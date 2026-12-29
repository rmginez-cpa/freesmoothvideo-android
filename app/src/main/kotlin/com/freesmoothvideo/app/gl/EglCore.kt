package com.freesmoothvideo.app.gl

import android.opengl.EGL14
import android.opengl.EGL15
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.view.Surface
import com.freesmoothvideo.engine.GlesException

/** An OpenGL ES 3.1 context with a tiny offscreen surface and, optionally, one window. */
class EglCore {
    val display: EGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private val config: EGLConfig
    private val context: EGLContext
    private val offscreen: EGLSurface
    var window: EGLSurface = EGL14.EGL_NO_SURFACE
        private set

    init {
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1), "eglInitialize")
        val attributes = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 0,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(100)
        val count = IntArray(1)
        check(EGL14.eglChooseConfig(display, attributes, 0, configs, 0, configs.size, count, 0) && count[0] > 0, "eglChooseConfig")
        // Those with more than 8 bits come first, but they cost more and the video has no use for them.
        val fitting = configs.take(count[0]).filterNotNull()
        config = fitting.firstOrNull { bits(it) == listOf(8, 8, 8, 0) } ?: fitting.firstOrNull { bits(it).take(3) == listOf(8, 8, 8) } ?: fitting.first()
        context = EGL14.eglCreateContext(
            display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL15.EGL_CONTEXT_MAJOR_VERSION, 3, EGL15.EGL_CONTEXT_MINOR_VERSION, 1, EGL14.EGL_NONE), 0,
        )
        check(context != EGL14.EGL_NO_CONTEXT, "eglCreateContext")
        offscreen = EGL14.eglCreatePbufferSurface(
            display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0,
        )
        try {
            check(offscreen != EGL14.EGL_NO_SURFACE, "eglCreatePbufferSurface")
            useOffscreen()
        } catch (e: GlesException) {
            release()
            throw e
        }
    }

    val hasWindow get() = window != EGL14.EGL_NO_SURFACE

    /** Width and height of the window's next buffer. */
    fun windowSize(): Pair<Int, Int> {
        val size = IntArray(2)
        EGL14.eglQuerySurface(display, window, EGL14.EGL_WIDTH, size, 0)
        EGL14.eglQuerySurface(display, window, EGL14.EGL_HEIGHT, size, 1)
        return size[0] to size[1]
    }

    fun useOffscreen() = check(EGL14.eglMakeCurrent(display, offscreen, offscreen, context), "eglMakeCurrent")

    fun openWindow(surface: Surface) {
        closeWindow()
        window = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
        check(window != EGL14.EGL_NO_SURFACE, "eglCreateWindowSurface")
        check(EGL14.eglMakeCurrent(display, window, window, context), "eglMakeCurrent")
    }

    fun closeWindow() {
        if (window == EGL14.EGL_NO_SURFACE) return
        try {
            useOffscreen()
        } finally {
            EGL14.eglDestroySurface(display, window)
            window = EGL14.EGL_NO_SURFACE
        }
    }

    /** Returns false when the window is gone. */
    fun swap(presentAtNs: Long): Boolean {
        EGLExt.eglPresentationTimeANDROID(display, window, presentAtNs)
        if (EGL14.eglSwapBuffers(display, window)) return true
        val error = EGL14.eglGetError()
        if (error == EGL14.EGL_BAD_SURFACE || error == EGL14.EGL_BAD_NATIVE_WINDOW || error == EGL14.EGL_BAD_ALLOC) return false
        throw GlesException("eglSwapBuffers failed: 0x${error.toString(16)}")
    }

    fun release() {
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, window)
        window = EGL14.EGL_NO_SURFACE
        if (offscreen != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, offscreen)
        EGL14.eglDestroyContext(display, context)
        // The display stays initialised: Android's own UI shares it.
    }

    private fun bits(config: EGLConfig) = listOf(EGL14.EGL_RED_SIZE, EGL14.EGL_GREEN_SIZE, EGL14.EGL_BLUE_SIZE, EGL14.EGL_ALPHA_SIZE).map {
        val value = IntArray(1)
        EGL14.eglGetConfigAttrib(display, config, it, value, 0)
        value[0]
    }

    private fun check(ok: Boolean, call: String) {
        if (!ok) throw GlesException("$call failed: 0x${EGL14.eglGetError().toString(16)}")
    }
}
