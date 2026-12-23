package com.freesmoothvideo.engine

import java.nio.ByteBuffer

/**
 * Draws a moving test picture for any point in time, including the exact in-between pictures
 * the pipeline has to guess.
 */
class TestPattern(private val gl: Gles, private val width: Int, private val height: Int) {
    private val program = Program(gl, gl.renderProgram(Shaders.load("fullscreen.vert"), Shaders.load("pattern.frag")))
    private val noise = gl.texture(SIZE, SIZE, TextureFormat.RGBA8, linear = true, repeat = true)

    init {
        gl.uploadRgba8(noise, SIZE, SIZE, noisePixels())
        gl.checkErrors("test pattern setup")
    }

    /** @param time in source frames. @param scene a different number gives a different-looking shot. */
    fun draw(framebuffer: Int, time: Float, scene: Int = 0) {
        program.use()
        gl.bindTexture(0, noise)
        program.set("time", time)
        program.set("scene", scene.toFloat())
        program.set("size", width.toFloat(), height.toFloat())
        gl.draw(framebuffer, 0, 0, width, height)
    }

    fun release() {
        program.release()
        gl.deleteTexture(noise)
    }

    companion object {
        /** Background motion per source frame, in pixels of a 1920-wide picture. */
        const val PAN_X = 14f
        const val PAN_Y = 5f
        private const val SIZE = 512

        /** Smooth, tileable noise in three channels. Integer maths, so it is the same on every device. */
        private fun noisePixels(): ByteBuffer {
            val out = ByteBuffer.allocateDirect(SIZE * SIZE * 4)
            var seed = 12345
            fun next(): Int {
                seed = seed * 1103515245 + 12345
                return (seed ushr 16) and 255
            }
            val total = Array(4) { IntArray(SIZE * SIZE) }
            val octaves = intArrayOf(64, 32, 16, 8)
            val weights = intArrayOf(3, 3, 2, 2)
            for (channel in total) {
                for ((octave, cell) in octaves.withIndex()) {
                    val n = SIZE / cell
                    val lattice = IntArray(n * n) { next() }
                    for (y in 0 until SIZE) {
                        val gy = y / cell
                        val fy = y % cell
                        for (x in 0 until SIZE) {
                            val gx = x / cell
                            val fx = x % cell
                            val a = lattice[gy * n + gx]
                            val b = lattice[gy * n + (gx + 1) % n]
                            val c = lattice[(gy + 1) % n * n + gx]
                            val d = lattice[(gy + 1) % n * n + (gx + 1) % n]
                            val top = a * (cell - fx) + b * fx
                            val bottom = c * (cell - fx) + d * fx
                            channel[y * SIZE + x] += (top * (cell - fy) + bottom * fy) / (cell * cell) * weights[octave]
                        }
                    }
                }
            }
            for (i in 0 until SIZE * SIZE) {
                // The octave sum is grey on average; stretch it for more contrast.
                // The fourth channel is shared by all colours, which keeps them natural.
                for (c in 0 until 3) {
                    val value = (total[c][i] + 3 * total[3][i]) / 40
                    out.put(((value - 128) * 5 / 2 + 128).coerceIn(0, 255).toByte())
                }
                out.put(-1)
            }
            out.flip()
            return out
        }
    }
}
