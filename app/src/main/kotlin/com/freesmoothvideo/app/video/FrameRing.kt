package com.freesmoothvideo.app.video

import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES
import android.opengl.GLES31.*
import com.freesmoothvideo.app.gl.AndroidGles
import com.freesmoothvideo.app.gl.GpuTimer
import com.freesmoothvideo.core.PictureSize
import com.freesmoothvideo.engine.MotionPipeline
import com.freesmoothvideo.engine.MotionShaders
import com.freesmoothvideo.engine.Output
import com.freesmoothvideo.engine.Stage
import com.freesmoothvideo.engine.TextureFormat
import com.freesmoothvideo.engine.Tier

/**
 * The app's own copies of the latest pictures, and the pictures computed between them. The decoder
 * needs its buffers back quickly, and finding motion needs two pictures at once. Rows are stored
 * bottom first, as GL draws them.
 */
internal class FrameRing(private val gl: AndroidGles, private val tier: Tier, private val timer: GpuTimer) {
    /** @param pipeline null if the picture is too small for finding motion */
    private class Slot(val size: PictureSize, val pipeline: MotionPipeline?, val frame: MotionPipeline.Frame?, val texture: Int, val framebuffer: Int) {
        /** Whether the copies for finding motion belong to the picture in here now. */
        var prepared = false
    }

    private val slots = HashMap<Int, Slot>()
    private val pipelines = HashMap<Pair<Int, Int>, MotionPipeline>()
    private var analysed: Pair<Slot, Slot>? = null
    private val shaders = MotionShaders(gl, tier)

    private val matrix = FloatArray(16)
    private val importProgram = gl.renderProgram(VERTEX, IMPORT)
    private val importMatrix = gl.uniformLocation(importProgram, "transform")
    private val drawProgram = gl.renderProgram(VERTEX, DRAW)
    private val drawMatrix = gl.uniformLocation(drawProgram, "transform")
    private val drawExact = gl.uniformLocation(drawProgram, "exact")

    /** Where the decoder's current picture appears. */
    val decoderTexture = IntArray(1).also { glGenTextures(1, it, 0) }[0]

    /** Compiles one of the shaders for computing pictures. Returns false when there are no more. */
    fun compileNext() = shaders.compileNext()

    /**
     * Computes a picture that nobody sees. The first time is slow on many phones, even with
     * compiled shaders, and must not hold up a picture that is due.
     */
    fun rehearse(slot: Int) {
        val size = slots.getValue(slot).size
        val texture = gl.texture(size.width, size.height, TextureFormat.RGBA8, linear = false)
        val framebuffer = gl.framebuffer(texture)
        drawMixed(slot, slot, 0.5f, size.width, size.height, framebuffer)
        gl.deleteFramebuffer(framebuffer)
        gl.deleteTexture(texture)
        gl.flush()
    }

    /**
     * Copies the current picture of [source], upright and without padding, into a slot.
     * @param prepare whether pictures will probably be computed from it
     */
    fun store(slot: Int, size: PictureSize, source: SurfaceTexture, prepare: Boolean) {
        val target = slots[slot]?.takeIf { it.size == size } ?: create(slot, size)
        if (analysed?.toList()?.contains(target) == true) analysed = null
        target.prepared = false
        source.getTransformMatrix(matrix)
        timer.begin(Stage.IMPORT)
        gl.useProgram(importProgram)
        glUniformMatrix4fv(importMatrix, 1, false, matrix, 0)
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, decoderTexture)
        gl.draw(target.framebuffer, 0, 0, size.width, size.height)
        timer.end()
        if (prepare) prepare(target)
    }

    /** Whether a picture between these two can be computed. */
    fun canMix(a: Int, b: Int): Boolean {
        val pipeline = slots.getValue(a).pipeline
        return pipeline != null && pipeline === slots.getValue(b).pipeline
    }

    /** Finds the motion between two slots, unless they were the last ones it was done for. */
    fun analyse(a: Int, b: Int) {
        val pair = slots.getValue(a) to slots.getValue(b)
        if (pair == analysed) return
        prepare(pair.first)
        prepare(pair.second)
        pair.first.pipeline!!.analyse(pair.first.frame!!, pair.second.frame!!)
        analysed = pair
    }

    /** Draws a slot, unaltered, over the whole window. */
    fun draw(slot: Int, width: Int, height: Int) {
        val source = slots.getValue(slot)
        gl.useProgram(drawProgram)
        glUniformMatrix4fv(drawMatrix, 1, false, IDENTITY, 0)
        gl.uniform1i(drawExact, if (source.size.width == width && source.size.height == height) 1 else 0)
        gl.bindTexture(0, source.texture)
        gl.draw(0, 0, 0, width, height)
    }

    /** Draws the picture at [t] between two slots over the whole window. */
    fun drawMixed(a: Int, b: Int, t: Float, width: Int, height: Int, framebuffer: Int = 0) {
        analyse(a, b)
        val from = slots.getValue(a)
        from.pipeline!!.draw(from.frame!!, slots.getValue(b).frame!!, t, Output(framebuffer, 0, 0, width, height, flip = false))
    }

    fun free() {
        slots.keys.toList().forEach(::free)
        pipelines.values.forEach { it.release() }
        pipelines.clear()
    }

    private fun prepare(slot: Slot) {
        if (slot.prepared || slot.pipeline == null) return
        slot.pipeline.prepare(slot.frame!!)
        slot.prepared = true
    }

    private fun create(slot: Int, size: PictureSize): Slot {
        free(slot)
        val key = size.width to size.height
        // A video rarely changes its size, so the old one is not worth keeping.
        for (old in pipelines.keys - key - slots.values.map { it.size.width to it.size.height }) pipelines.remove(old)!!.release()
        val new = if (MotionPipeline.fits(size.width, size.height)) {
            val pipeline = pipelines.getOrPut(key) { MotionPipeline(gl, size.width, size.height, tier, timer, shaders) }
            val frame = pipeline.newFrame()
            Slot(size, pipeline, frame, frame.texture, frame.framebuffer)
        } else {
            val texture = gl.texture(size.width, size.height, TextureFormat.RGBA8, linear = true)
            Slot(size, null, null, texture, gl.framebuffer(texture))
        }
        slots[slot] = new
        return new
    }

    private fun free(slot: Int) {
        val old = slots.remove(slot) ?: return
        if (analysed?.toList()?.contains(old) == true) analysed = null
        if (old.frame != null) {
            old.frame.release()
        } else {
            gl.deleteFramebuffer(old.framebuffer)
            gl.deleteTexture(old.texture)
        }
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
layout(binding = 0) uniform highp sampler2D source;
uniform int exact;
in highp vec2 position;
layout(location = 0) out vec4 color;
void main() {
    // Some GPUs round even a centred read, and a real picture must not look different from the file.
    color = exact == 1 ? texelFetch(source, ivec2(gl_FragCoord.xy), 0) : texture(source, position);
}
"""
    }
}
