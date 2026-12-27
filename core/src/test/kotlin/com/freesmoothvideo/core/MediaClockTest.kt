package com.freesmoothvideo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MediaClockTest {
    @Test
    fun `runs at the playback speed and stops when paused`() {
        val clock = MediaClock()
        clock.update(1_000_000, 5_000_000_000, 2f, running = true)
        assertEquals(1_020_000, clock.mediaUsAt(5_010_000_000))
        assertEquals(990_000, clock.mediaUsAt(4_995_000_000))
        clock.update(1_020_000, 5_010_000_000, 2f, running = false)
        assertEquals(1_020_000, clock.mediaUsAt(9_000_000_000))
    }

    @Test
    fun `measures the frame rate`() {
        val meter = FrameRateMeter()
        repeat(12) { meter.add(it * 1_000_000L / 60) }
        assertNull(meter.rate)
        meter.jump()
        // One missing picture and a seek do not matter.
        (0..13).filter { it != 5 }.forEach { meter.add(90_000_000 + it * 1_000_000L / 60) }
        assertEquals(60f, meter.rate!!, 0.1f)
        meter.reset()
        // MKV files round times to milliseconds.
        (0..12).forEach { meter.add(it * 1_000L / 24 * 1000) }
        assertEquals(24f, meter.rate!!, 0.1f)
        meter.reset()
        assertNull(meter.rate)
    }
}
