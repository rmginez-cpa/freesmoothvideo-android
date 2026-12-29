package com.freesmoothvideo.engine

import java.nio.ByteBuffer

enum class TextureFormat { RGBA8, R8, RGBA16F }

/**
 * The small part of OpenGL ES 3.1 the engine needs. The app implements it with android.opengl,
 * the desktop tests with LWJGL, so both run the same pipeline code and shaders.
 *
 * Every call must be made on the thread that owns the GL context.
 */
interface Gles {
    fun computeProgram(source: String): Int
    fun renderProgram(vertex: String, fragment: String): Int
    fun deleteProgram(program: Int)
    fun useProgram(program: Int)
    fun uniformLocation(program: Int, name: String): Int
    fun uniform1i(location: Int, value: Int)
    fun uniform1f(location: Int, value: Float)
    fun uniform2f(location: Int, x: Float, y: Float)

    fun texture(width: Int, height: Int, format: TextureFormat, linear: Boolean, repeat: Boolean = false): Int
    fun uploadRgba8(texture: Int, width: Int, height: Int, pixels: ByteBuffer)
    fun deleteTexture(texture: Int)
    fun bindTexture(unit: Int, texture: Int)

    fun framebuffer(texture: Int): Int
    fun deleteFramebuffer(framebuffer: Int)

    /** Draws one full-viewport triangle into [framebuffer]; 0 is the window. */
    fun draw(framebuffer: Int, x: Int, y: Int, width: Int, height: Int)

    /** Runs a compute program that writes image unit 0, then makes the result readable as a texture. */
    fun compute(output: Int, format: TextureFormat, groupsX: Int, groupsY: Int)

    /** Call before [compute] writes to textures that earlier work may still be reading. */
    fun beforeOverwriting()

    fun readRgba8(framebuffer: Int, width: Int, height: Int, into: ByteBuffer)
    fun readFloats(framebuffer: Int, width: Int, height: Int): FloatArray

    /** Blocks until all submitted work is done. */
    fun finish()

    /** Throws [GlesException] if any earlier call failed. */
    fun checkErrors(where: String)
}

class GlesException(message: String) : RuntimeException(message)
