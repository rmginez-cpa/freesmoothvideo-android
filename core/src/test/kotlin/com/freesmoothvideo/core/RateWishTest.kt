package com.freesmoothvideo.core

import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RateWishTest {
    private val screen = listOf(60f, 120f)
    private val wish = RateWish()
    private var ms = 0L

    private fun play(rate: Double, forMs: Long, speed: Double = 1.0): Float {
        val end = ms + forMs
        while (ms < end) {
            wish.update(rate, speed, screen, ms * 1_000_000)
            ms += 100
        }
        return wish.rate
    }

    @Test
    fun `takes the first rate and a new speed at once`() {
        assertEquals(60f, play(30.0, 100))
        assertEquals(120f, play(24.0, 100, speed = 1.5))
        assertEquals(60f, play(30.0, 100, speed = 2.0))
        wish.clear()
        assertEquals(0f, wish.rate)
        assertEquals(120f, play(24.0, 100))
    }

    @Test
    fun `follows another frame rate only when it lasts`() {
        play(30.0, 5000)
        assertEquals(60f, play(24.0, 1900))
        assertEquals(60f, play(30.0, 100))
        assertEquals(60f, play(24.0, 1900))
        assertEquals(120f, play(24.0, 300))
        assertEquals("back takes longer", 120f, play(30.0, 29_900))
        assertEquals(60f, play(30.0, 300))
    }

    @Test
    fun `sees another screen after unfolding`() {
        wish.update(24.0, 1.0, listOf(60f), 0)
        assertEquals(60f, wish.rate)
        assertEquals(120f, play(24.0, 2500))
    }

    @Test
    fun `an uneven video does not make the screen switch again and again`() {
        for (errorMs in listOf(1.0, 2.0, 3.0)) {
            val random = Random(1)
            val wish = RateWish()
            val meter = FrameRateMeter()
            var changes = 0
            for (n in 0 until 18_000) {
                val ms = n * 1000 / 30.0
                meter.add(((ms + errorMs * random.nextGaussian().coerceIn(-3.0, 3.0)) * 1000).toLong())
                val before = wish.rate
                meter.rate?.let { wish.update(it.toDouble(), 1.0, screen, (ms * 1e6).toLong()) }
                if (wish.rate != before) changes++
            }
            assertTrue("$changes changes with an error of $errorMs ms", changes <= 3)
        }
    }
}
