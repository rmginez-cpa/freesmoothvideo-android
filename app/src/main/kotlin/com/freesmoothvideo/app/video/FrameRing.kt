package com.freesmoothvideo.app.video

import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES
import android.opengl.GLES31.*
import com.freesmoothvideo.app.gl.AndroidGles
import com.freesmoothvideo.core.PictureSize
import com.freesmoothvideo.engine.TextureFormat

/**
 * The app's own copies of the latest pictures. The decoder needs its buffers back quickly, and
 * finding motion needs two pictures at once. Rows are stored bottom first, as GL draws them.
 */
internal class FrameRing(private val gl: AndroidGles) {
    private class Slot(val size: PictureSize, val texture: Int, val framebuffer: Int)

    private val slots = HashMap<Int, Slot>()
    private val matrix = FloatArray(16)
    private val importProgram = gl.renderProgram(VERTEX, IMPORT)
    private val importMatrix = gl.uniformLocation(importProgram, "transform")
    private val drawProgram = gl.renderProgram(VERTEX, DRAW)
    private val drawMatrix = gl.uniformLocation(drawProgram, "transform")

    /** Where the decoder's current picture appears. */
    val decoderTexture = IntArray(1).also { glGenTextures(1, it, 0) }[0]

    /** Copies the current picture of [source], upright and without padding, into a slot. */
    fun store(slot: Int, size: PictureSize, source: SurfaceTexture) {
        val target = slots[slot]?.takeIf { it.size == size } ?: create(slot, size)
        source.getTransformMatrix(matrix)
        gl.useProgram(importProgram)
        glUniformMatrix4fv(importMatrix, 1, false, matrix, 0)
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, decoderTexture)
        gl.draw(target.framebuffer, 0, 0, size.width, size.height)
    }

    /** Draws a slot over the whole window. */
    fun draw(slot: Int, width: Int, height: Int) {
        gl.useProgram(drawProgram)
        glUniformMatrix4fv(drawMatrix, 1, false, IDENTITY, 0)
        gl.bindTexture(0, slots.getValue(slot).texture)
        gl.draw(0, 0, 0, width, height)
    }

    fun free() {
        slots.keys.toList().forEach(::free)
    }

    private fun create(slot: Int, size: PictureSize): Slot {
        free(slot)
        val texture = gl.texture(size.width, size.height, TextureFormat.RGBA8, linear = true)
        return Slot(size, texture, gl.framebuffer(texture)).also { slots[slot] = it }
    }

    private fun free(slot: Int) {
        val old = slots.remove(slot) ?: return
        gl.deleteFramebuffer(old.framebuffer)
        gl.deleteTexture(old.texture)
    }

    private companion object {
        val IDENTITY = FloatArray(16) { if (it % 5 == 0) 1f else 0f }

        const val VERTEX = """#version 310 es
uniform mat4 transform;
out highp vec2 position;
void main() {
    vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
    position = (transform * vec4(p, 0.0, 1.0)).xy;
    gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
}
"""

        // Only Android has this kind of texture, so this shader is not part of the engine.
        const val IMPORT = """#version 310 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
layout(binding = 0) uniform samplerExternalOES source;
in highp vec2 position;
layout(location = 0) out vec4 color;
void main() {
    color = vec4(texture(source, position).rgb, 1.0);
}
"""

        const val DRAW = """#version 310 es
precision highp float;
layout(binding = 0) uniform sampler2D source;
in highp vec2 position;
layout(location = 0) out vec4 color;
void main() {
    color = texture(source, position);
}
"""
    }
}
