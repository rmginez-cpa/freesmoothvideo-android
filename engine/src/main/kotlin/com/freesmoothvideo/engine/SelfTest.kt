package com.freesmoothvideo.engine

import java.nio.ByteBuffer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.log10

/**
 * Checks that a GPU runs the shaders correctly: it hides the middle picture of a known motion,
 * lets the pipeline guess it, and scores the guess.
 */
object SelfTest {
    const val WIDTH = 1920
    const val HEIGHT = 1080

    /** Allowed difference from the desktop reference, in dB. GPUs round texture reads differently. */
    const val TOLERANCE_DB = 0.5

    class Result(
        val tier: Tier,
        /** Closeness to the true picture in dB, higher is better. */
        val psnr: Double,
        /** The same score for simply blending both frames. */
        val blendPsnr: Double,
        /** Share of background blocks whose motion is right to within half a pixel. */
        val correctMotion: Double,
        val realFrameUntouched: Boolean,
        val cutDetected: Boolean,
        val falseCut: Boolean,
    ) {
        val summary: String
            get() = "%.2f dB, expected %.2f, blend %.2f, motion %.1f%%, real frame %s, cut %s, false cut %s".format(
                Locale.ROOT, psnr, expectedPsnr(tier), blendPsnr, correctMotion * 100,
                if (realFrameUntouched) "intact" else "ALTERED",
                if (cutDetected) "seen" else "MISSED",
                if (falseCut) "YES" else "none",
            )

        val passed: Boolean
            get() = psnr >= expectedPsnr(tier) - TOLERANCE_DB && correctMotion >= 0.9 &&
                realFrameUntouched && cutDetected && !falseCut
    }

    /** Scores of the desktop reference run; a unit test keeps them up to date. */
    fun expectedPsnr(tier: Tier) = when (tier) {
        Tier.QUALITY -> 33.04
        Tier.BALANCED -> 34.90
        Tier.LIGHT -> 33.08
    }

    fun run(gl: Gles, tier: Tier): Result {
        val pattern = TestPattern(gl, WIDTH, HEIGHT)
        val pipeline = MotionPipeline(gl, WIDTH, HEIGHT, tier)
        val a = pipeline.newFrame()
        val b = pipeline.newFrame()
        val outTexture = gl.texture(WIDTH, HEIGHT, TextureFormat.RGBA8, linear = false)
        val outBuffer = gl.framebuffer(outTexture)
        try {
            fun read(framebuffer: Int): ByteBuffer {
                val pixels = ByteBuffer.allocateDirect(WIDTH * HEIGHT * 4)
                gl.readRgba8(framebuffer, WIDTH, HEIGHT, pixels)
                return pixels
            }
            val output = Output(outBuffer, 0, 0, WIDTH, HEIGHT, flip = false)

            pattern.draw(outBuffer, 0.5f)
            val truth = read(outBuffer)
            pattern.draw(a.framebuffer, 0f)
            pattern.draw(b.framebuffer, 1f)
            pipeline.prepare(a)
            pipeline.prepare(b)
            pipeline.analyse(a, b)
            pipeline.draw(a, b, 0.5f, output)
            val guess = read(outBuffer)
            val pixelsA = read(a.framebuffer)
            val pixelsB = read(b.framebuffer)
            pipeline.draw(a, b, 0f, output)
            val untouched = read(outBuffer) == pixelsA
            val motion = correctMotion(pipeline.readField())
            val falseCut = pipeline.readVerdict().cut

            pattern.draw(b.framebuffer, 1f, scene = 1)
            pipeline.prepare(b)
            pipeline.analyse(a, b)
            val cut = pipeline.readVerdict().cut
            gl.checkErrors("self-test")
            return Result(
                tier,
                psnr(truth) { guess.get(it).toInt() and 255 },
                psnr(truth) { ((pixelsA.get(it).toInt() and 255) + (pixelsB.get(it).toInt() and 255) + 1) / 2 },
                motion,
                untouched,
                cut,
                falseCut,
            )
        } finally {
            gl.deleteFramebuffer(outBuffer)
            gl.deleteTexture(outTexture)
            a.release()
            b.release()
            pipeline.release()
            pattern.release()
        }
    }

    /** Looks only at a large area that holds nothing but background at the time of the test. */
    private fun correctMotion(field: Field): Double {
        var right = 0
        var total = 0
        for (row in 608 / field.blockSize until 960 / field.blockSize) {
            for (column in 128 / field.blockSize until 832 / field.blockSize) {
                total++
                if (abs(field.x(column, row) - TestPattern.PAN_X) < 0.5f && abs(field.y(column, row) - TestPattern.PAN_Y) < 0.5f) right++
            }
        }
        return right.toDouble() / total
    }

    private inline fun psnr(truth: ByteBuffer, value: (Int) -> Int): Double {
        var sum = 0L
        val pixels = truth.capacity() / 4
        for (pixel in 0 until pixels) {
            for (channel in 0 until 3) {
                val i = pixel * 4 + channel
                val d = (truth.get(i).toInt() and 255) - value(i)
                sum += d * d
            }
        }
        return 10 * log10(255.0 * 255.0 / maxOf(sum.toDouble() / (pixels * 3L), 1e-9))
    }
}
