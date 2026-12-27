package com.freesmoothvideo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.floor

class SteadyClockTest {
    private companion object {
        const val MS = 1_000_000L
        const val START_US = 5e6
    }

    /**
     * A player that reports its position about every 10 ms, sometimes sooner or later.
     * The position in us really advances by [speed] and can be moved by hand.
     */
    private class Player(seed: Long = 1, private val cutOff: Boolean = false, private val noiseUs: Double = 0.0) {
        val clock = SteadyClock()
        var speed = 1.0
        var positionUs = START_US
        var nowNs = 7_000 * MS
        private val random = Random(seed)
        private var nextReportNs = nowNs

        /** How far the clock is ahead of the true position. */
        val errorUs get() = clock.mediaUsAt(nowNs) - positionUs

        /** Lets time pass and calls [each] after every ms. */
        fun play(ms: Int, each: () -> Unit = {}) = repeat(ms) {
            nowNs += MS
            positionUs += 1000 * speed
            if (nowNs >= nextReportNs) report()
            each()
        }

        /** Returns after how many ms [done] was true. */
        fun until(mostMs: Int, done: () -> Boolean): Int {
            for (ms in 1..mostMs) {
                play(1)
                if (done()) return ms
            }
            throw AssertionError("not within $mostMs ms")
        }

        private fun report() {
            // The player cuts the time to whole ms, so on average it is half a ms too early. The caller makes up for that.
            val cutNs = if (cutOff) (random.nextDouble() * MS).toLong() - MS / 2 else 0
            // One of four reports is off, as in a player whose sound buffer is read in blocks.
            val noise = if (nowNs / (10 * MS) % 4 == 3L) noiseUs * random.nextDouble() else 0.0
            clock.report(floor(positionUs + noise), nowNs - cutNs)
            val chance = random.nextDouble()
            nextReportNs = nowNs + (MS * if (chance < 0.3) 1 + 8 * random.nextDouble() else if (chance < 0.32) 10 + 15 * random.nextDouble() else 10.0).toLong()
        }
    }

    /** A player that has been running for three seconds. */
    private fun running(speed: Double = 1.0) = Player().apply {
        clock.announceSpeed(speed, nowNs)
        this.speed = speed
        clock.start()
        play(3000)
        assertTrue(clock.settled)
    }

    @Test
    fun `knows nothing before the first report`() {
        val clock = SteadyClock()
        assertTrue(clock.mediaUsAt(0).isNaN())
        assertFalse(clock.started)
        clock.start()
        assertTrue(clock.started)
        assertFalse(clock.moving)
        assertTrue(clock.mediaUsAt(0).isNaN())
    }

    @Test
    fun `after a start or a seek it waits until the position moves`() {
        val clock = SteadyClock()
        var now = 0L
        fun report(us: Double) = clock.report(us, now).also { now += 10 * MS }
        fun startsAt(us: Double) {
            repeat(3) {
                report(us)
                assertFalse(clock.moving)
                assertEquals(us, clock.mediaUsAt(now + 500 * MS), 0.0)
            }
            report(us + 4000)
            assertTrue(clock.moving)
            assertEquals(us + 14_000, clock.mediaUsAt(now), 0.001)
        }
        clock.start()
        startsAt(1e6)
        clock.jump()
        assertTrue(clock.mediaUsAt(now).isNaN())
        startsAt(9e6)
        clock.jump()
        startsAt(2e6)
        clock.stop(now)
        clock.start()
        startsAt(2.1e6)
    }

    @Test
    fun `a big step while waiting is not the start`() {
        val clock = SteadyClock()
        clock.start()
        listOf(0.0, 250_000.0, 100_000.0).forEachIndexed { i, us ->
            clock.report(us, i * 10 * MS)
            assertFalse("$us", clock.moving)
            assertEquals(us, clock.mediaUsAt(90 * MS), 0.0)
        }
        clock.report(110_000.0, 30 * MS)
        assertTrue(clock.moving)
    }

    @Test
    fun `runs straight behind uneven reports`() {
        for (noiseUs in listOf(0.0, 5_000.0, 10_000.0, -10_000.0)) for (seed in 1L..20) {
            val player = Player(seed, cutOff = true, noiseUs)
            player.clock.start()
            player.play(2000)
            player.play(20_000) {
                assertEquals("noise $noiseUs, seed $seed, at ${player.nowNs / MS} ms", 0.0, player.errorUs, 1500.0)
                assertEquals(1.0, player.clock.speed, 0.0)
                assertTrue(player.clock.moving)
            }
            assertTrue(player.clock.settled)
        }
    }

    @Test
    fun `stops with the position and goes on with it`() {
        for (speed in listOf(1.0, 0.5, 2.0)) {
            val player = running(speed)
            player.speed = 0.0
            // 35 ms, and the time to the next report
            player.until(35 + 25) { !player.clock.moving }
            player.play(500) {
                assertFalse(player.clock.moving)
                assertTrue(player.clock.started)
                assertEquals(0.0, player.errorUs, 1.0)
            }
            player.speed = speed
            player.until(2 * 25) { player.clock.moving }
            player.play(200)
            assertEquals(0.0, player.errorUs, 1500.0)
        }
    }

    @Test
    fun `a short stop does not matter`() {
        val player = running()
        player.speed = 0.0
        player.play(20) { assertTrue(player.clock.moving) }
        player.speed = 1.0
        player.play(500) { assertTrue(player.clock.moving) }
    }

    @Test
    fun `keeps its place while stopped`() {
        val player = running()
        player.clock.stop(player.nowNs)
        assertFalse(player.clock.started)
        assertEquals(player.positionUs, player.clock.mediaUsAt(player.nowNs + 5000 * MS), 1500.0)
    }

    @Test
    fun `takes a new speed when the position shows it`() {
        for ((old, new) in listOf(1.0 to 1.5, 1.0 to 2.0, 1.0 to 1.25, 1.0 to 0.75, 1.0 to 0.5, 2.0 to 1.0, 1.5 to 1.75)) for (delay in listOf(0, 200, 500)) {
            val player = running(old)
            val clock = player.clock
            clock.announceSpeed(new, player.nowNs)
            player.play(delay) { assertEquals("$old to $new, not heard yet", old, clock.speed, 0.0) }
            player.speed = new
            // 4 ms off, seen for 25 ms, and the time to the next report
            val most = (4 / abs(new - old) + 25 + 25).toInt()
            player.until(most) { clock.speed == new }
            player.play(100)
            player.play(2000) {
                assertEquals(new, clock.speed, 0.0)
                assertEquals("$old to $new after $delay ms", 0.0, player.errorUs, 1500.0)
            }
        }
    }

    @Test
    fun `takes a new speed after a second at the latest`() {
        // Too small a difference to see
        val player = running()
        val clock = player.clock
        clock.announceSpeed(1.001, player.nowNs)
        player.play(1000) { assertEquals(1.0, clock.speed, 0.0) }
        player.until(25) { clock.speed == 1.001 }
    }

    @Test
    fun `two new speeds in a row`() {
        // Announced 200 ms apart and both heard 500 ms later
        for ((first, second) in listOf(1.5 to 0.9, 0.5 to 2.0, 1.5 to 1.0, 1.25 to 2.0)) {
            val player = running()
            val clock = player.clock
            clock.announceSpeed(first, player.nowNs)
            player.play(200)
            clock.announceSpeed(second, player.nowNs)
            player.play(300) { assertEquals(1.0, clock.speed, 0.0) }
            player.speed = first
            player.play(200)
            player.speed = second
            player.until(500 + 25) { clock.speed == second }
            player.play(600)
            player.play(3000) {
                assertEquals(second, clock.speed, 0.0)
                assertEquals("$first, then $second", 0.0, player.errorUs, 1500.0)
            }
        }
    }

    @Test
    fun `a speed is taken at once while nothing moves`() {
        val clock = SteadyClock()
        clock.announceSpeed(1.5, 0)
        assertEquals(1.5, clock.speed, 0.0)
        val player = running()
        player.clock.announceSpeed(2.0, player.nowNs)
        assertEquals(1.0, player.clock.speed, 0.0)
        player.clock.stop(player.nowNs)
        assertEquals(2.0, player.clock.speed, 0.0)
    }

    @Test
    fun `takes a new speed soon even if the player reports rarely`() {
        val clock = SteadyClock()
        clock.start()
        var positionUs = 0.0
        fun play(from: Int, to: Int, speed: Double) {
            for (ms in from until to step 20) {
                clock.report(positionUs, ms * 1_000_000L)
                positionUs += 20_000 * speed
            }
        }
        play(0, 2000, 2.0)
        clock.announceSpeed(2.0, 0)
        play(2000, 5000, 2.0)
        clock.announceSpeed(0.5, 5_000_000_000)
        play(5000, 5100, 0.5)
        assertEquals(0.5, clock.speed, 0.0)
    }

    @Test
    fun `follows a jump of 60 ms quickly`() {
        for (jump in listOf(60_000, -60_000)) {
            val player = running()
            player.positionUs += jump
            player.play(600)
            player.play(2000) { assertEquals("$jump", 0.0, player.errorUs, 1500.0) }
        }
    }

    @Test
    fun `follows a jump of 5 ms slowly`() {
        for (jump in listOf(5000, -5000)) {
            val player = running()
            player.positionUs += jump
            var before = player.errorUs
            // It follows with a time constant of two seconds.
            player.play(500) {
                assertEquals(before, player.errorUs, 50.0)
                before = player.errorUs
            }
            assertTrue(abs(player.errorUs) > 5000 * 0.75)
            player.play(3500)
            assertEquals(0.0, player.errorUs, 1500.0)
            assertTrue(player.clock.settled)
        }
    }
}
