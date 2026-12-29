package com.freesmoothvideo.app.gl

import android.opengl.GLES31.*
import com.freesmoothvideo.engine.Gles
import com.freesmoothvideo.engine.GlesException
import com.freesmoothvideo.engine.TextureFormat
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** [Gles] on the phone's own driver. */
class AndroidGles : Gles {
    private val scratch = IntArray(1)

    init {
        // GLES 3 draws nothing without a bound vertex array on some drivers.
        glGenVertexArrays(1, scratch, 0)
        glBindVertexArray(scratch[0])
    }

    val renderer: String get() = glGetString(GL_RENDERER).orEmpty()
    val version: String get() = glGetString(GL_VERSION).orEmpty()
    val extensions: Set<String> get() = glGetString(GL_EXTENSIONS).orEmpty().split(' ').toSet()

    override fun computeProgram(source: String) = link(shader(GL_COMPUTE_SHADER, source))
    override fun renderProgram(vertex: String, fragment: String) =
        link(shader(GL_VERTEX_SHADER, vertex), shader(GL_FRAGMENT_SHADER, fragment))

    private fun shader(type: Int, source: String): Int {
        val id = glCreateShader(type)
        glShaderSource(id, source)
        glCompileShader(id)
        glGetShaderiv(id, GL_COMPILE_STATUS, scratch, 0)
        if (scratch[0] == 0) throw GlesException("Shader: " + glGetShaderInfoLog(id))
        return id
    }

    private fun link(vararg shaders: Int): Int {
        val id = glCreateProgram()
        shaders.forEach { glAttachShader(id, it) }
        glLinkProgram(id)
        shaders.forEach { glDeleteShader(it) }
        glGetProgramiv(id, GL_LINK_STATUS, scratch, 0)
        if (scratch[0] == 0) throw GlesException("Program: " + glGetProgramInfoLog(id))
        return id
    }

    override fun deleteProgram(program: Int) = glDeleteProgram(program)
    override fun useProgram(program: Int) = glUseProgram(program)
    override fun uniformLocation(program: Int, name: String) = glGetUniformLocation(program, name)
    override fun uniform1i(location: Int, value: Int) = glUniform1i(location, value)
    override fun uniform1f(location: Int, value: Float) = glUniform1f(location, value)
    override fun uniform2f(location: Int, x: Float, y: Float) = glUniform2f(location, x, y)

    override fun texture(width: Int, height: Int, format: TextureFormat, linear: Boolean, repeat: Boolean): Int {
        glGenTextures(1, scratch, 0)
        val id = scratch[0]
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

    override fun deleteTexture(texture: Int) = glDeleteTextures(1, intArrayOf(texture), 0)
    override fun bindTexture(unit: Int, texture: Int) {
        glActiveTexture(GL_TEXTURE0 + unit)
        glBindTexture(GL_TEXTURE_2D, texture)
    }

    override fun framebuffer(texture: Int): Int {
        glGenFramebuffers(1, scratch, 0)
        val id = scratch[0]
        glBindFramebuffer(GL_FRAMEBUFFER, id)
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture, 0)
        if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) throw GlesException("Framebuffer is incomplete")
        return id
    }

    override fun deleteFramebuffer(framebuffer: Int) = glDeleteFramebuffers(1, intArrayOf(framebuffer), 0)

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

    /** Lets the GPU begin with what it was given so far. Without this it may wait for the next picture. */
    fun flush() = glFlush()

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
