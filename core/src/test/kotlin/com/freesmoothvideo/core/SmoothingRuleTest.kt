package com.freesmoothvideo.core

import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmoothingRuleTest {
    private val rule = SmoothingRule()
    private var ms = 0L

    private fun play(rate: Double?, forMs: Long, speed: Double = 1.0, output: Double = 60.0, wanted: Boolean = true): Boolean {
        val end = ms + forMs
        while (ms < end) {
            rule.update(wanted, rate, speed, output, ms * 1_000_000)
            ms += 10
        }
        return rule.on
    }

    @Test
    fun `helps only where there is room for more pictures`() {
        for (screen in listOf(59.94, 60.0, 90.0)) for (rate in listOf(23.976, 24.0, 25.0, 29.97, 30.0, 48.0, 48.035)) {
            assertTrue("$rate on $screen", SmoothingRule.helps(rate, 1.0, screen))
        }
        assertTrue(SmoothingRule.helps(30.0, 1.5, 60.0))
        assertTrue(SmoothingRule.helps(24.0, 2.0, 60.0))
        assertTrue(SmoothingRule.helps(30.0, 0.25, 60.0))
        assertFalse("every refresh has its own frame", SmoothingRule.helps(30.0, 2.0, 60.0))
        assertFalse("too much work", SmoothingRule.helps(30.0, 2.0, 90.0))
        assertFalse(SmoothingRule.helps(25.0, 2.0, 60.0))
        assertFalse(SmoothingRule.helps(50.0, 0.5, 120.0))
    }

    @Test
    fun `starts, stops and follows the speed at once`() {
        assertFalse("rate not known yet", play(null, 500))
        assertTrue(play(30.0, 10))
        assertFalse(play(30.0, 10, speed = 2.0))
        assertTrue(play(30.0, 10, speed = 1.0))
        assertFalse(play(30.0, 10, wanted = false))
        assertTrue(play(30.0, 10))
    }

    @Test
    fun `a short change does not matter`() {
        play(30.0, 5000)
        repeat(10) {
            assertTrue(play(30.0, 1900, output = 30.0))
            assertTrue(play(30.0, 100))
        }
        assertFalse(play(30.0, 2100, output = 30.0))
    }

    @Test
    fun `a phone that is too slow does not try again and again`() {
        play(30.0, 100)
        var changes = 0
        repeat(30_000) {
            val before = rule.on
            // Computing halves the rate at which the screen asks for pictures.
            play(30.0, 10, output = if (before) 30.0 else 60.0)
            if (rule.on != before) changes++
        }
        assertTrue("$changes changes in 5 minutes", changes in 3..10)
        // Switching it off and on is a new chance.
        play(30.0, 10, wanted = false)
        assertTrue(play(30.0, 10))
    }

    @Test
    fun `an uneven video near the limit does not make it come and go`() {
        for ((rate, speed) in listOf(48.0 to 1.0, 24.0 to 2.0, 30.0 to 1.5)) {
            val random = Random(1)
            val rule = SmoothingRule()
            val meter = FrameRateMeter()
            var changes = 0
            var us = 0.0
            for (n in 0 until (rate * 120).toInt()) {
                us += 1e6 / rate * (1 + 0.1 * random.nextGaussian().coerceIn(-3.0, 3.0))
                meter.add(us.toLong())
                val before = rule.on
                rule.update(true, meter.rate?.toDouble(), speed, 60.0, (us * 1000 / speed).toLong())
                if (rule.on != before) changes++
            }
            assertTrue("$changes changes at $rate, speed $speed", changes <= 3)
        }
    }

    @Test
    fun `is off for good when the video is fast`() {
        assertFalse(play(59.94, 20_000, output = 120.0))
        assertEquals(false, rule.on)
    }
}
