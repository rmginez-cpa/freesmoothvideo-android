package com.freesmoothvideo.engine

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.Random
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
    fun `a small object moves instead of fading`() {
        val random = Random(5).let { r -> DoubleArray(256 * 256) { r.nextDouble() * 100 - 50 } }
        val w = 1920
        val h = 1080
        val size = 120
        val move = 24
        val left = w / 3
        val top = (h - size) / 2
        // Smooth random texture. A regular one would match in more than one place.
        fun texture(x: Int, y: Int): Double {
            val u = x * 128.0 / w
            val v = y * 128.0 / w
            val row = v.toInt() * 256 + u.toInt()
            val above = random[row] * (1 - u % 1) + random[row + 1] * (u % 1)
            val below = random[row + 256] * (1 - u % 1) + random[row + 257] * (u % 1)
            return above * (1 - v % 1) + below * (v % 1)
        }
        fun picture(shift: Int) = ByteBuffer.allocateDirect(w * h * 4).also { bytes ->
            for (y in 0 until h) for (x in 0 until w) {
                val inside = x - left - shift in 0 until size && y - top in 0 until size
                val value = (if (inside) 175 + texture(x - left - shift, y) else 95 + texture(x, y + 100)).toInt().toByte()
                bytes.put(value).put(value).put(value).put(-1)
            }
            bytes.flip()
        }
        val pictures = listOf(0, move / 2, move).map(::picture)
        val truth = pictures[1]
        // Scores only the area around the object.
        fun psnr(guess: (Int) -> Int): Double {
            var sum = 0.0
            var count = 0
            for (y in top - move until top + size + move) for (x in left - move until left + size + 2 * move) {
                val i = (y * w + x) * 4
                val d = (truth[i].toInt() and 255) - guess(i)
                sum += d * d
                count++
            }
            return 10 * log10(255.0 * 255.0 * count / sum)
        }
        for (tier in Tier.entries) for ((before, after) in listOf(pictures[0] to pictures[2], pictures[2] to pictures[0])) scene(w, h, tier) { pipeline, _, a, b, out ->
            gl.uploadRgba8(a.texture, w, h, before)
            gl.uploadRgba8(b.texture, w, h, after)
            pipeline.prepare(a)
            pipeline.prepare(b)
            pipeline.analyse(a, b)
            pipeline.draw(a, b, 0.5f, out)
            val drawn = pixels(out.framebuffer, w, h)
            val score = psnr { drawn[it].toInt() and 255 }
            val blend = psnr { ((before[it].toInt() and 255) + (after[it].toInt() and 255)) / 2 }
            println("$tier small object: %.2f dB, blend %.2f".format(score, blend))
            assertTrue("$tier: $score dB, blending gives $blend dB", score > blend + if (tier == Tier.LIGHT) 2.5 else 8.0)
        }
    }

    @Test
    fun `a flat box is where it belongs at any time`() {
        for (tier in Tier.entries) scene(640, 360, tier) { pipeline, _, a, b, out ->
            for ((frame, left) in listOf(a to 300, b to 306)) {
                val picture = ByteBuffer.allocateDirect(640 * 360 * 4)
                for (y in 0 until 360) for (x in 0 until 640) {
                    val value = (if (x in left until left + 40 && y in 160 until 200) 250 else 126).toByte()
                    picture.put(value).put(value).put(value).put(-1)
                }
                picture.flip()
                gl.uploadRgba8(frame.texture, 640, 360, picture)
                pipeline.prepare(frame)
            }
            pipeline.analyse(a, b)
            for (t in listOf(0f, 0.25f, 0.5f, 0.75f, 1f)) {
                pipeline.draw(a, b, t, out)
                val drawn = pixels(out.framebuffer, 640, 360)
                fun grey(x: Int) = drawn.get((180 * 640 + x) * 4).toInt() and 255
                // Where the brightness passes the middle, between two pixels
                val x = (280 until 330).first { grey(it) > 188 }
                val edge = x - 1 + (188f - grey(x - 1)) / (grey(x) - grey(x - 1)) + 0.5f
                assertEquals("$tier at $t", 300 + 6 * t, edge, 1f)
            }
        }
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
            "crowd_run" to doubleArrayOf(23.35, 23.05, 22.55),
            "old_town_cross" to doubleArrayOf(36.31, 36.29, 35.78),
            "riverbed" to doubleArrayOf(21.28, 21.05, 21.06),
            "tractor" to doubleArrayOf(29.13, 29.11, 28.77),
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
