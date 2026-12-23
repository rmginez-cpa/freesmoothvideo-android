package com.freesmoothvideo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OutputCadenceTest {
    @Test
    fun `60 on a 120 Hz screen uses every second refresh`() {
        val c = OutputCadence(1e9 / 120.02, 60.0)
        assertEquals(2, c.refreshesPerPicture)
        assertEquals(listOf(0f, 0.5f, 0f, 0.5f), (0L..3L).map { c.position(it).t })
        assertEquals(listOf(0L, 0L, 1L, 1L), (0L..3L).map { c.position(it).pair })
    }

    @Test
    fun `whole ratios repeat exactly for hours`() {
        val c = OutputCadence(1e9 / 119.6, 120.0)
        for (n in 0L until 4 * 3600 * 120) assertEquals((n % 4) / 4f, c.position(n).t, 0f)
    }

    @Test
    fun `a screen that stays at 60 gives 60 when 120 was wanted`() {
        val c = OutputCadence(1e9 / 60, 120.0)
        assertEquals(1, c.refreshesPerPicture)
        assertEquals(60.0, c.outputRate, 0.01)
    }

    @Test
    fun `odd ratios move forward evenly`() {
        val c = OutputCadence(1e9 / 72, 72.0)
        var before = -1.0
        for (n in 0L..1000L) {
            val p = c.position(n)
            val at = p.pair + p.t.toDouble()
            assertTrue(p.t >= 0f && p.t < 1f)
            if (n > 0) assertEquals(30.0 / 72, at - before, 1e-4)
            before = at
        }
    }

    @Test
    fun `refresh counter survives jitter and a wrong period`() {
        val real = 1e9 / 60
        val counter = RefreshCounter(real * 1.002)
        var missed = 0
        for (n in 0L..36000L) {
            if (n % 100 == 50L) continue
            missed += counter.advance((n * real + if (n % 2 == 0L) 900_000 else 0).toLong()) - 1
        }
        assertEquals(36000L, counter.count)
        assertEquals(360, missed)
    }

    @Test
    fun `repeated timestamps do not count`() {
        val counter = RefreshCounter(1e9 / 60)
        assertEquals(1, counter.advance(1_000_000_000))
        assertEquals(0, counter.advance(1_000_000_000))
        assertEquals(1, counter.advance(1_016_666_666))
    }

    @Test
    fun `a picture that is one refresh late on a faster screen is a hitch`() {
        val h = HitchCounter(1e9 / 60)
        var time = 0L
        for (n in 1..1000) {
            val late = n % 10 == 0
            time += (if (late) 25_000_000L else 16_666_667L) + (n % 3 - 1) * 20_000L
            h.shownAt(time)
        }
        assertEquals(100, h.hitches)
    }

    @Test
    fun `hitches are the missing pictures`() {
        val h = HitchCounter(10.0)
        for (t in listOf(0L, 10L, 21L, 40L, 50L, 80L)) h.shownAt(t)
        assertEquals(3, h.hitches)
        assertEquals(6, h.shown)
        assertEquals(3, h.takeHitches())
        assertEquals(0, h.hitches)
    }
}
