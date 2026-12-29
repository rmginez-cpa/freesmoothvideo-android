package com.freesmoothvideo.engine

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.lwjgl.BufferUtils
import org.lwjgl.egl.EGL
import org.lwjgl.egl.EGL10
import org.lwjgl.egl.EGL12
import org.lwjgl.egl.EGL14
import org.lwjgl.egl.EGL15
import org.lwjgl.opengles.GLES
import org.lwjgl.opengles.GLES31.*

/** [Gles] on a headless desktop driver. */
class DesktopGles : Gles, AutoCloseable {
    private val display = EGL10.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private val context: Long
    private val vertexArray: Int

    init {
        val major = IntArray(1)
        val minor = IntArray(1)
        check(EGL10.eglInitialize(display, major, minor)) { "No EGL driver. Install libegl1 and libgles2 (Mesa)." }
        EGL.createDisplayCapabilities(display, major[0], minor[0])
        EGL12.eglBindAPI(EGL12.EGL_OPENGL_ES_API)
        val config = BufferUtils.createPointerBuffer(1)
        EGL10.eglChooseConfig(
            display,
            intArrayOf(EGL10.EGL_SURFACE_TYPE, EGL10.EGL_PBUFFER_BIT, EGL12.EGL_RENDERABLE_TYPE, EGL15.EGL_OPENGL_ES3_BIT, EGL10.EGL_NONE),
            config,
            IntArray(1),
        )
        context = EGL10.eglCreateContext(
            display, config[0], 0,
            intArrayOf(EGL15.EGL_CONTEXT_MAJOR_VERSION, 3, EGL15.EGL_CONTEXT_MINOR_VERSION, 1, EGL10.EGL_NONE),
        )
        check(EGL10.eglMakeCurrent(display, 0, 0, context)) { "Cannot use a GLES 3.1 context" }
        GLES.createCapabilities()
        vertexArray = glGenVertexArrays()
        glBindVertexArray(vertexArray)
    }

    val renderer: String get() = glGetString(GL_RENDERER) + " / " + glGetString(GL_VERSION)

    override fun close() {
        EGL10.eglMakeCurrent(display, 0, 0, 0)
        EGL10.eglDestroyContext(display, context)
        GLES.setCapabilities(null)
    }

    override fun computeProgram(source: String) = link(shader(GL_COMPUTE_SHADER, source))
    override fun renderProgram(vertex: String, fragment: String) =
        link(shader(GL_VERTEX_SHADER, vertex), shader(GL_FRAGMENT_SHADER, fragment))

    private fun shader(type: Int, source: String): Int {
        val id = glCreateShader(type)
        glShaderSource(id, source)
        glCompileShader(id)
        if (glGetShaderi(id, GL_COMPILE_STATUS) == 0) throw GlesException(glGetShaderInfoLog(id))
        return id
    }

    private fun link(vararg shaders: Int): Int {
        val id = glCreateProgram()
        shaders.forEach { glAttachShader(id, it) }
        glLinkProgram(id)
        shaders.forEach { glDeleteShader(it) }
        if (glGetProgrami(id, GL_LINK_STATUS) == 0) throw GlesException(glGetProgramInfoLog(id))
        return id
    }

    override fun deleteProgram(program: Int) = glDeleteProgram(program)
    override fun useProgram(program: Int) = glUseProgram(program)
    override fun uniformLocation(program: Int, name: String) = glGetUniformLocation(program, name)
    override fun uniform1i(location: Int, value: Int) = glUniform1i(location, value)
    override fun uniform1f(location: Int, value: Float) = glUniform1f(location, value)
    override fun uniform2f(location: Int, x: Float, y: Float) = glUniform2f(location, x, y)

    override fun texture(width: Int, height: Int, format: TextureFormat, linear: Boolean, repeat: Boolean): Int {
        val id = glGenTextures()
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GL_TEXTURE_2D, id)
        glTexStorage2D(GL_TEXTURE_2D, 1, internal(format), width, height)
        val filter = if (linear) GL_LINEAR else GL_NEAREST
        val wrap = if (repeat) GL_REPEAT else GL_CLAMP_TO_EDGE
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, filter)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, filter)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, wrap)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, wrap)
        return id
    }

    override fun uploadRgba8(texture: Int, width: Int, height: Int, pixels: ByteBuffer) {
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GL_TEXTURE_2D, texture)
        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, width, height, GL_RGBA, GL_UNSIGNED_BYTE, pixels)
    }

    override fun deleteTexture(texture: Int) = glDeleteTextures(texture)
    override fun bindTexture(unit: Int, texture: Int) {
        glActiveTexture(GL_TEXTURE0 + unit)
        glBindTexture(GL_TEXTURE_2D, texture)
    }

    override fun framebuffer(texture: Int): Int {
        val id = glGenFramebuffers()
        glBindFramebuffer(GL_FRAMEBUFFER, id)
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture, 0)
        if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) throw GlesException("Framebuffer is incomplete")
        return id
    }

    override fun deleteFramebuffer(framebuffer: Int) = glDeleteFramebuffers(framebuffer)

    override fun draw(framebuffer: Int, x: Int, y: Int, width: Int, height: Int) {
        glBindFramebuffer(GL_FRAMEBUFFER, framebuffer)
        glViewport(x, y, width, height)
        glDrawArrays(GL_TRIANGLES, 0, 3)
    }

    override fun compute(output: Int, format: TextureFormat, groupsX: Int, groupsY: Int) {
        glBindImageTexture(0, output, 0, false, 0, GL_WRITE_ONLY, internal(format))
        glDispatchCompute(groupsX, groupsY, 1)
        glMemoryBarrier(GL_TEXTURE_FETCH_BARRIER_BIT)
    }

    override fun beforeOverwriting() = glMemoryBarrier(GL_SHADER_IMAGE_ACCESS_BARRIER_BIT)

    override fun readRgba8(framebuffer: Int, width: Int, height: Int, into: ByteBuffer) {
        glBindFramebuffer(GL_FRAMEBUFFER, framebuffer)
        glReadPixels(0, 0, width, height, GL_RGBA, GL_UNSIGNED_BYTE, into)
    }

    override fun readFloats(framebuffer: Int, width: Int, height: Int): FloatArray {
        val buffer = ByteBuffer.allocateDirect(width * height * 16).order(ByteOrder.nativeOrder()).asFloatBuffer()
        glMemoryBarrier(GL_FRAMEBUFFER_BARRIER_BIT)
        glBindFramebuffer(GL_FRAMEBUFFER, framebuffer)
        glReadPixels(0, 0, width, height, GL_RGBA, GL_FLOAT, buffer)
        return FloatArray(width * height * 4).also { buffer.get(it) }
    }

    override fun finish() = glFinish()

    override fun checkErrors(where: String) {
        val error = glGetError()
        if (error != GL_NO_ERROR) throw GlesException("GL error 0x${error.toString(16)} in $where")
    }

    private fun internal(format: TextureFormat) = when (format) {
        TextureFormat.RGBA8 -> GL_RGBA8
        TextureFormat.R8 -> GL_R8
        TextureFormat.RGBA16F -> GL_RGBA16F
    }
}
