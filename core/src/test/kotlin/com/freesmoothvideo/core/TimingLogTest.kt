package com.freesmoothvideo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TimingLogTest {
    private class Frame(override val timeUs: Double) : TimedFrame {
        override val intervalUs = 0.0
    }

    private val clock = SteadyClock()
    private val log = TimingLog(clock)
    private fun line(start: String) = log.lines().single { it.startsWith(start) }

    /** Plays 30 fps on 120 Hz, with every picture [aheadMs] ahead of the sound. */
    private fun play(startMs: Long, pictures: Int, aheadMs: Long = 0) {
        val startNs = startMs * 1_000_000
        clock.start()
        log.start("start", 1.0, startNs)
        for (ms in 0L..pictures * 34L step 10) {
            clock.report(ms * 1000.0, startNs + ms * 1_000_000)
            log.position(ms * 1000.0, startNs + ms * 1_000_000)
        }
        repeat(pictures) { i ->
            val at = startNs + i * 4 * 8_333_333L
            log.refresh(8_333_333.0, null, at)
            // Every tenth one comes a refresh late.
            log.shown(log.sent(Frame((at - startNs) / 1000.0 + aheadMs * 1000), at), at + if (i % 10 == 9) 8_333_333 else 0)
        }
    }

    @Test
    fun `tells how long pictures stayed and how late they were`() {
        play(1000, pictures = 101, aheadMs = 4)
        // Ten late ones, so ten long gaps and ten short ones after them.
        assertEquals("Refreshes each picture stayed: 3: 10 times, 4: 80 times, 5: 10 times", line("Refreshes"))
        assertTrue(line("Shown after"), "0.0 ms (99 % within 0.0 to 8.5, all within 0.0 to 8.3)" in line("Shown after"))
        assertTrue(line("Picture ahead"), "4.0 ms" in line("Picture ahead"))
        assertTrue(line("Time between"), "10.0 ms (99 % within 10.0 to 10.0" in line("Time between"))
        assertEquals("Screen (seconds since the start): 0.0 120.0 Hz", line("Screen"))
    }

    @Test
    fun `a pause is not a picture that stayed too long`() {
        play(1000, pictures = 5)
        play(90_000, pictures = 5)
        assertEquals("Refreshes each picture stayed: 4: 8 times", line("Refreshes"))
    }

    @Test
    fun `shows how the position behaved after a start`() {
        log.start("start", 2.0, 0)
        // The sound comes 70 ms later than the player thinks, then runs at double speed.
        for (ms in 0L..6000 step 10) log.position(maxOf(0, ms - 70) * 2000.0, ms * 1_000_000)
        val points = line("Position after start").substringAfter("ahead): ").split(" ")
        assertEquals(listOf("0:0", "30:-30", "60:-60", "90:-70", "120:-70"), points.take(5))
        assertEquals("4990:-70", points.last())
        assertTrue("${points.size} points", points.size < 70)
    }

    @Test
    fun `notes changes of the screen and pictures nobody saw`() {
        log.start("start", 1.0, 1_000_000_000)
        log.asked(60f, 1_000_000_000)
        for (i in 0L..9) log.refresh(1e9 / 120, null, 1_100_000_000 + i)
        log.refresh(1e9 / 60, null, 2_500_000_000)
        log.shown(log.sent(Frame(0.0), 0), null)
        assertEquals("Screen (seconds since the start): 0.0 asked for 60, 0.1 120.0 Hz, 1.5 60.0 Hz", line("Screen"))
        assertEquals("Pictures the system replaced before showing them: 1", line("Pictures"))
        assertEquals("This phone does not say when pictures were really shown", line("This phone"))
    }
}
