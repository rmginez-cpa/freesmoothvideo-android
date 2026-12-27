package com.freesmoothvideo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.floor

class EvenGridTest {
    private companion object {
        const val SEEDS = 50L
    }

    /** A grid that has seen 40 even times: 0, 10, 20 and so on. */
    private fun evenGrid() = EvenGrid(10.0).apply { repeat(40) { add(it * 10.0) } }

    /** Watches a screen for one second and checks the step. The noise is in ms. */
    private fun findsRate(noises: List<Double>, tolerance: Double) {
        for (noise in noises) for (rate in listOf(59.94, 60.0, 90.0, 120.0)) for (hint in listOf(60.0, 120.0)) for (seed in 0 until SEEDS) {
            val random = Random(seed)
            val grid = EvenGrid(1e9 / hint)
            for (n in 0..rate.toInt()) grid.add(5e9 + n * 1e9 / rate + noise * 1e6 * random.nextGaussian().coerceIn(-3.0, 3.0))
            assertEquals("$rate Hz, started with $hint, noise $noise ms, seed $seed", 1.0, grid.step * rate / 1e9, tolerance)
        }
    }

    @Test
    fun `finds the refresh rate from a wrong start value`() = findsRate(listOf(0.0, 0.1), 0.0005)

    // Later times keep moving the step a little, so that it can follow a change. A lock allows 0.5 %.
    @Test
    fun `finds the refresh rate with more noise`() = findsRate(listOf(0.3), 0.002)

    // Even the best straight line through one second of such times is often more than 0.05 % off,
    // so this only asks for what a lock needs.
    @Test
    fun `finds the refresh rate with 1 ms of noise`() = findsRate(listOf(1.0), 0.005)

    @Test
    fun `finds 60 Hz after 120 when every second refresh is a little late`() {
        val grid = EvenGrid(1e9 / 120)
        repeat(600) { grid.add(it * 1e9 / 60 + it % 2 * 700_000) }
        assertEquals(1e9 / 60, grid.step, 1e9 / 60 * 0.005)
    }

    @Test
    fun `counts missed refreshes`() {
        val grid = evenGrid()
        assertEquals(listOf(1L, 2L, 1L, 5L, 1L), listOf(400.0, 420.0, 430.0, 480.0, 490.0).map(grid::add))
        assertEquals(490.0, grid.at, 1e-6)
        assertEquals(10.0, grid.step, 1e-6)
    }

    @Test
    fun `a repeated or slightly earlier time changes nothing`() {
        val grid = evenGrid()
        for (again in listOf(390.0, 389.0, 370.0, 392.0)) assertEquals("$again", 0, grid.add(again))
        assertEquals(390.0, grid.at, 1e-6)
        assertEquals(1, grid.add(400.0))
        assertEquals(400.0, grid.at, 1e-6)
        assertEquals(10.0, grid.step, 1e-6)
        assertTrue(grid.even)
    }

    @Test
    fun `repeated times do not disturb a change of the spacing`() {
        val (once, twice) = List(2) { evenGrid() }
        for (n in 1..60) {
            val time = 390 + n * 14.0
            assertEquals(once.add(time), twice.add(time))
            for (again in listOf(0.0, 1.0, -1.0)) assertEquals(0, twice.add(time + again))
            assertEquals("$n", listOf(once.step, once.at, once.even), listOf(twice.step, twice.at, twice.even))
        }
        assertEquals(14.0, twice.step, 1e-6)
    }

    @Test
    fun `one or two wrong times do not move the grid`() {
        val grid = evenGrid()
        for (time in listOf(404.0, 410.0, 424.0, 436.0, 440.0)) {
            val right = time % 10 == 0.0
            grid.add(time)
            assertEquals("$time", right, grid.onGrid)
            assertEquals(0.0, grid.at % 10, 1e-6)
        }
        assertEquals(440.0, grid.at, 1e-6)
        assertEquals(10.0, grid.step, 1e-6)
        assertTrue(grid.even)
    }

    @Test
    fun `a lasting shift moves the grid with the third time`() {
        val grid = evenGrid()
        val offsets = listOf(405.0, 415.0, 425.0, 435.0).map { grid.add(it); abs(it - grid.at) }
        assertEquals(listOf(5.0, 5.0, 0.0, 0.0), offsets)
        assertEquals(10.0, grid.step, 1e-6)
        assertTrue("the spacing is the same, so it is still even", grid.even)
    }

    @Test
    fun `takes a new spacing after 6 equal gaps, or 12 if it could be missed times`() {
        // Old and new spacing, and the most gaps it may take
        for ((old, new, gaps) in listOf(Triple(10.0, 14.0, 6), Triple(10.0, 12.5, 6), Triple(20.0, 10.0, 6), Triple(10.0, 20.0, 12), Triple(10.0, 30.0, 12))) {
            val grid = EvenGrid(old)
            repeat(40) { grid.add(it * old) }
            val taken = (1..20).first { grid.add(39 * old + it * new); abs(grid.step / new - 1) < 0.001 }
            assertTrue("$old to $new after $taken", taken <= gaps)
            // Missed times must not look like a new spacing too early.
            if (gaps == 12) assertEquals("$old to $new", 12, taken)
            assertFalse(grid.even)
            repeat(24) { grid.add(39 * old + (taken + 1 + it) * new) }
            assertTrue(grid.even)
        }
    }

    @Test
    fun `finds the frame rate behind times in whole milliseconds`() {
        for (rate in listOf(24_000 / 1001.0, 30_000 / 1001.0)) {
            val grid = EvenGrid(most = 1600.0)
            for (n in 0..1000) {
                grid.add(floor(n * 1000 / rate) * 1000)
                if (n < 100) continue
                assertTrue("$rate fps, frame $n", grid.even && grid.onGrid)
                assertEquals("$rate fps, frame $n", 1.0, grid.step * rate / 1e6, 0.0005)
            }
        }
    }

    @Test
    fun `a jump keeps the spacing`() {
        val grid = evenGrid()
        grid.jump()
        assertEquals(1, grid.add(7.0))
        assertEquals(7.0, grid.at, 0.0)
        assertEquals(1, grid.add(17.0))
        assertEquals(10.0, grid.step, 1e-6)
        assertTrue(grid.even)
    }
}
