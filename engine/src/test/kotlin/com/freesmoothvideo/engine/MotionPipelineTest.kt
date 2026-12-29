package com.freesmoothvideo.engine

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.log10
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Test

class MotionPipelineTest {
    @Test
    fun `every tier passes the self-test`() {
        val problems = ArrayList<String>()
        for (tier in Tier.entries) {
            val r = SelfTest.run(gl, tier)
            println("$tier: ${r.summary}")
            assertTrue("$tier is no better than blending", r.psnr > r.blendPsnr + 3)
            assertTrue("$tier motion ${r.correctMotion}", r.correctMotion >= 0.9)
            assertTrue("$tier altered a real frame", r.realFrameUntouched)
            assertTrue("$tier missed the cut", r.cutDetected)
            assertFalse("$tier saw a cut that is not there", r.falseCut)
            if (abs(SelfTest.expectedPsnr(tier) - r.psnr) > 0.1) problems += "Update SelfTest.expectedPsnr($tier): ${r.psnr}"
            if (!r.passed) problems += "$tier failed"
        }
        assertEquals(emptyList<String>(), problems)
    }

    @Test
    fun `a cut holds the nearest real frame`() = scene(320, 180) { pipeline, pattern, a, b, out ->
        pattern.draw(a.framebuffer, 0f)
        pattern.draw(b.framebuffer, 1f, scene = 1)
        pipeline.prepare(a)
        pipeline.prepare(b)
        pipeline.analyse(a, b)
        assertTrue(pipeline.readVerdict().cut)
        pipeline.draw(a, b, 0.25f, out)
        assertEquals(pixels(a.framebuffer, 320, 180), pixels(out.framebuffer, 320, 180))
        pipeline.draw(a, b, 0.75f, out)
        assertEquals(pixels(b.framebuffer, 320, 180), pixels(out.framebuffer, 320, 180))
    }

    /** Real cuts are harder to see than the plain pattern: films have black bars and dark scenes. */
    @Test
    fun `cuts are seen in spite of black bars and dim light`() {
        val looks = mapOf<String, (Int, Int, Int) -> Int>(
            "wide screen" to { _, y, value -> if (y in 45 until 315) value else 0 },
            "wide screen, dark grey bars" to { _, y, value -> if (y in 45 until 315) value else 16 },
            "upright" to { x, _, value -> if (x in 219 until 421) value else 0 },
            "dim" to { _, _, value -> value / 2 },
        )
        for (tier in Tier.entries) for ((name, look) in looks) scene(640, 360, tier) { pipeline, pattern, a, b, out ->
            fun show(frame: MotionPipeline.Frame, time: Float, scene: Int) {
                pattern.draw(out.framebuffer, time, scene)
                val picture = pixels(out.framebuffer, 640, 360)
                for (i in 0 until picture.capacity()) if (i % 4 != 3) {
                    picture.put(i, look(i / 4 % 640, i / 4 / 640, picture.get(i).toInt() and 255).toByte())
                }
                gl.uploadRgba8(frame.texture, 640, 360, picture)
                pipeline.prepare(frame)
            }
            show(a, 0f, 0)
            show(b, 1f, 0)
            pipeline.analyse(a, b)
            pipeline.readVerdict().let { assertFalse("$tier, $name: false cut, ${it.badShare} ${it.histogramDistance}", it.cut) }
            show(b, 1f, 1)
            pipeline.analyse(a, b)
            pipeline.readVerdict().let { assertTrue("$tier, $name: missed, ${it.badShare} ${it.histogramDistance}", it.cut) }
        }
    }

    @Test
    fun `black pictures are not a cut`() = scene(320, 180) { pipeline, _, a, b, _ ->
        for (frame in listOf(a, b)) {
            gl.uploadRgba8(frame.texture, 320, 180, ByteBuffer.allocateDirect(320 * 180 * 4))
            pipeline.prepare(frame)
        }
        pipeline.analyse(a, b)
        assertFalse(pipeline.readVerdict().cut)
    }

    @Test
    fun `a still picture stays still`() = scene(1280, 720) { pipeline, pattern, a, b, out ->
        pattern.draw(a.framebuffer, 3f)
        pattern.draw(b.framebuffer, 3f)
        pipeline.prepare(a)
        pipeline.prepare(b)
        pipeline.analyse(a, b)
        pipeline.draw(a, b, 0.5f, out)
        val expected = pixels(a.framebuffer, 1280, 720)
        val actual = pixels(out.framebuffer, 1280, 720)
        val worst = (0 until expected.capacity()).maxOf { abs((expected[it].toInt() and 255) - (actual[it].toInt() and 255)) }
        assertTrue("worst difference $worst", worst <= 1)
    }

    @Test
    fun `odd and portrait sizes work`() {
        for ((w, h) in listOf(1080 to 1920, 853 to 479, 640 to 360, 176 to 144, 64 to 64)) {
            for (tier in Tier.entries) scene(w, h, tier) { pipeline, pattern, a, b, out ->
                pattern.draw(a.framebuffer, 0f)
                pattern.draw(b.framebuffer, 1f)
                pipeline.prepare(a)
                pipeline.prepare(b)
                pipeline.analyse(a, b)
                pipeline.draw(a, b, 0f, out)
                assertEquals("$w x $h $tier", pixels(a.framebuffer, w, h), pixels(out.framebuffer, w, h))
                pipeline.draw(a, b, 0.5f, out)
            }
        }
    }

    @Test
    fun `flip turns the picture upside down`() = scene(320, 180) { pipeline, pattern, a, b, out ->
        pattern.draw(a.framebuffer, 0f)
        pattern.draw(b.framebuffer, 1f)
        pipeline.prepare(a)
        pipeline.prepare(b)
        pipeline.analyse(a, b)
        pipeline.draw(a, b, 0f, Output(out.framebuffer, 0, 0, 320, 180, flip = true))
        val source = pixels(a.framebuffer, 320, 180)
        val flipped = pixels(out.framebuffer, 320, 180)
        for (y in 0 until 180) for (x in 0 until 320) {
            assertEquals(source.getInt((y * 320 + x) * 4), flipped.getInt(((179 - y) * 320 + x) * 4))
        }
    }

    @Test
    fun `import copies the picture and a partial draw leaves the rest alone`() = scene(320, 180) { pipeline, pattern, a, b, out ->
        pattern.draw(a.framebuffer, 0f)
        pattern.draw(b.framebuffer, 1f)
        pipeline.prepare(a)
        pipeline.prepare(b)
        pipeline.analyse(a, b)
        pipeline.draw(a, b, 1f, out)
        pipeline.draw(a, b, 0f, Output(out.framebuffer, 0, 0, 320, 180, flip = false, visibleWidth = 160))
        val left = pixels(a.framebuffer, 320, 180)
        val right = pixels(b.framebuffer, 320, 180)
        val both = pixels(out.framebuffer, 320, 180)
        for (y in 0 until 180) for (x in 0 until 320) {
            val i = (y * 320 + x) * 4
            assertEquals((if (x < 160) left else right).getInt(i), both.getInt(i))
        }
        pipeline.import(b.texture, a)
        assertEquals(right, pixels(a.framebuffer, 320, 180))
    }

    /** Scores real footage against the frames that were left out. The files are grey 1080p triples. */
    @Test
    fun `real clips match the planned quality`() {
        val dir = System.getProperty("clipsDir")?.let(::File)
        assumeTrue("No clips given", dir != null)
        // Reference scores from the plan, section 5: Quality, Balanced, Light.
        val planned = mapOf(
            "crowd_run" to doubleArrayOf(23.22, 22.92, 22.46),
            "old_town_cross" to doubleArrayOf(36.31, 36.27, 35.83),
            "riverbed" to doubleArrayOf(20.99, 20.67, 20.62),
            "tractor" to doubleArrayOf(28.95, 28.68, 28.27),
        )
        val problems = ArrayList<String>()
        for (tier in Tier.entries) scene(1920, 1080, tier) { pipeline, _, a, b, out ->
            for ((name, scores) in planned) {
                val file = File(dir, "$name.gray")
                assertTrue("$file is missing", file.exists())
                val triples = (file.length() / (3L * 1920 * 1080)).toInt()
                var sum = 0.0
                var worstBad = 0f
                var worstHistogram = 0f
                for (n in 0 until triples) {
                    upload(a, file, n * 3L)
                    upload(b, file, n * 3L + 2)
                    pipeline.analyse(a, b)
                    val verdict = pipeline.readVerdict()
                    worstBad = maxOf(worstBad, verdict.badShare)
                    worstHistogram = maxOf(worstHistogram, verdict.histogramDistance)
                    if (verdict.cut) problems += "$tier $name: false cut at $n"
                    pipeline.draw(a, b, 0.5f, out)
                    sum += greyPsnr(grey(file, n * 3L + 1), pixels(out.framebuffer, 1920, 1080))
                }
                val score = sum / triples
                println("%s %s: %.2f dB, planned %.2f, bad %.2f, histogram %.3f".format(tier, name, score, scores[tier.ordinal], worstBad, worstHistogram))
                if (score < scores[tier.ordinal] - 0.2) problems += "$tier $name: $score dB"
            }
        }
        assertEquals(emptyList<String>(), problems)
    }

    private fun upload(frame: MotionPipeline.Frame, file: File, index: Long) {
        val source = grey(file, index)
        val rgba = ByteBuffer.allocateDirect(source.size * 4)
        for (value in source) rgba.put(value).put(value).put(value).put(-1)
        rgba.flip()
        gl.uploadRgba8(frame.texture, 1920, 1080, rgba)
        current!!.prepare(frame)
    }

    private fun grey(file: File, index: Long) = ByteArray(1920 * 1080).also { bytes ->
        RandomAccessFile(file, "r").use { it.seek(index * bytes.size); it.readFully(bytes) }
    }

    /** Same measure as the plan: 16 pixels at each edge are left out. */
    private fun greyPsnr(truth: ByteArray, guess: ByteBuffer): Double {
        var sum = 0L
        for (y in 16 until 1064) for (x in 16 until 1904) {
            val i = y * 1920 + x
            val d = (truth[i].toInt() and 255) - (guess[i * 4].toInt() and 255)
            sum += d * d
        }
        return 10 * log10(255.0 * 255.0 * 1048 * 1888 / maxOf(sum, 1))
    }

    private var current: MotionPipeline? = null

    private fun scene(
        width: Int,
        height: Int,
        tier: Tier = Tier.BALANCED,
        test: (MotionPipeline, TestPattern, MotionPipeline.Frame, MotionPipeline.Frame, Output) -> Unit,
    ) {
        val pipeline = MotionPipeline(gl, width, height, tier)
        val pattern = TestPattern(gl, width, height)
        val a = pipeline.newFrame()
        val b = pipeline.newFrame()
        val texture = gl.texture(width, height, TextureFormat.RGBA8, linear = false)
        val framebuffer = gl.framebuffer(texture)
        current = pipeline
        test(pipeline, pattern, a, b, Output(framebuffer, 0, 0, width, height, flip = false))
        gl.checkErrors("test")
        gl.deleteFramebuffer(framebuffer)
        gl.deleteTexture(texture)
        a.release()
        b.release()
        pattern.release()
        pipeline.release()
    }

    private fun pixels(framebuffer: Int, width: Int, height: Int): ByteBuffer =
        ByteBuffer.allocateDirect(width * height * 4).also { gl.readRgba8(framebuffer, width, height, it) }

    companion object {
        private lateinit var gl: DesktopGles

        @BeforeClass @JvmStatic
        fun open() {
            gl = DesktopGles()
            println("GL: ${gl.renderer}")
        }

        @AfterClass @JvmStatic
        fun close() = gl.close()
    }
}
