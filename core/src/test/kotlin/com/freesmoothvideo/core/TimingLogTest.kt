package com.freesmoothvideo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TimingLogTest {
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
            log.refresh(8_333_333.0, 2, null, at)
            // Every tenth one comes a refresh late.
            log.shown(log.sent((at - startNs) / 1000.0 + aheadMs * 1000, at), at + if (i % 10 == 9) 8_333_333 else 0)
        }
    }

    @Test
    fun `tells how long pictures stayed and how late they were`() {
        play(1000, pictures = 101, aheadMs = 4)
        // Ten late ones, so ten long gaps and ten short ones after them.
        assertEquals("Refreshes each picture stayed at 120 Hz, speed 1.0: 3: 10 times, 4: 80 times, 5: 10 times", line("Refreshes each"))
        assertTrue(line("Shown after"), "0.0 ms (99 % within 0.0 to 8.5, all within 0.0 to 8.3)" in line("Shown after"))
        assertTrue(line("Picture ahead"), "sound: 4.0 ms (" in line("Picture ahead"))
        assertTrue(line("Time between"), "10.0 ms (99 % within 10.0 to 10.0" in line("Time between"))
        assertEquals("Screen (seconds since the start): 0.0 called at 120.0 Hz", line("Screen"))
        assertEquals("Refreshes we missed: 2 of 103", line("Refreshes we"))
        assertTrue(line("Position reports"), "clock: 0.0 ms (99 % within 0.0 to 0.0" in line("Position reports"))
    }

    @Test
    fun `a pause is not a picture that stayed too long`() {
        play(1000, pictures = 5)
        play(90_000, pictures = 5)
        assertEquals("Refreshes each picture stayed at 120 Hz, speed 1.0: 4: 8 times", line("Refreshes each"))
    }

    @Test
    fun `different screens and speeds are counted apart`() {
        clock.start()
        for ((run, hz) in listOf(120, 60, 120).withIndex()) {
            val speed = if (run == 2) 2.0 else 1.0
            clock.announceSpeed(speed, run * 10_000_000_000L)
            log.start("start", speed, run * 10_000_000_000L)
            for (n in 0L..9) {
                val at = run * 10_000_000_000L + n * 33_333_333
                log.refresh(1e9 / hz, 0, null, at)
                log.shown(log.sent(0.0, at), at)
            }
        }
        assertEquals(
            listOf("120 Hz, speed 1.0: 4: 9 times", "60 Hz, speed 1.0: 2: 9 times", "120 Hz, speed 2.0: 4: 9 times"),
            log.lines().filter { it.startsWith("Refreshes each") }.map { it.substringAfter("stayed at ") },
        )
    }

    @Test
    fun `a new speed counts from when it is heard`() {
        clock.start()
        log.start("start", 1.0, 0)
        log.refresh(1e9 / 60, 0, null, 0)
        var positionUs = 0.0
        for (ms in 0L until 4000 step 10) {
            if (ms == 2000L) {
                clock.announceSpeed(2.0, ms * 1_000_000)
                log.start("speed", 2.0, ms * 1_000_000)
            }
            clock.report(positionUs, ms * 1_000_000)
            // The sound that is already on its way still plays at the old speed.
            val speed = if (ms < 2500) 1 else 2
            positionUs += 10_000 * speed
            // 25 fps, as it should be at each speed.
            if (ms % (40 / speed) == 0L) log.shown(log.sent(positionUs, ms * 1_000_000), ms * 1_000_000)
        }
        val holds = log.lines().filter { it.startsWith("Refreshes each") }.map { it.substringAfter("stayed at ") }
        assertEquals("$holds", 2, holds.size)
        assertTrue("$holds", holds[0].startsWith("60 Hz, speed 1.0: ") && holds[1].startsWith("60 Hz, speed 2.0: 1: "))
        // One or two pictures pass before the clock is sure.
        assertTrue("$holds", holds[0].substringAfter("1.0: ").matches(Regex("(1: [12] times, )?2: [56]\\d times")))
    }

    @Test
    fun `a picture under way while the screen changes is not counted at the wrong rate`() {
        clock.start()
        log.start("start", 1.0, 0)
        // 30 fps on 120, 60 and 120 Hz. The times come two pictures later.
        val sent = List(90) { n ->
            val at = n * 33_333_333L
            log.refresh(if (n in 30 until 60) 1e9 / 60 else 1e9 / 120, 0, null, at)
            (log.sent(at / 1000.0, at) to at)
        }
        for ((picture, at) in sent) log.shown(picture, at)
        val holds = log.lines().filter { it.startsWith("Refreshes each") }.map { it.substringAfter("stayed at ") }
        assertEquals(listOf("120 Hz, speed 1.0: 4: 58 times", "60 Hz, speed 1.0: 2: 29 times"), holds)
    }

    @Test
    fun `a picture that is drawn twice counts once`() {
        clock.start()
        log.start("start", 1.0, 0)
        log.refresh(1e9 / 60, 0, null, 0)
        val pictures = List(4) { log.sent(it * 33_333.0, it * 33_333_333L) }
        for ((n, picture) in pictures.withIndex()) {
            log.shown(picture, n * 33_333_333L)
            if (n == 1) log.shown(picture, n * 33_333_333L + 16_666_667)
            if (n == 2) log.shown(picture, null)
        }
        assertEquals("Refreshes each picture stayed at 60 Hz, speed 1.0: 2: 3 times", line("Refreshes each"))
        assertEquals("Pictures the system replaced before showing them: 0", line("Pictures the"))
    }

    @Test
    fun `says why frames did not last a whole number of refreshes`() {
        fun picture(lock: Lock) = Picture(0, 0, null, 0f, 0.0, lock, false)
        repeat(3) { log.refresh(1e9 / 120, 0, picture(Lock.LOCKED), it.toLong()) }
        log.refresh(1e9 / 120, 0, picture(Lock.FRAMES_UNEVEN), 9)
        assertTrue(line("Whole"), "locked 75 %" in line("Whole") && "frames_uneven 25 %" in line("Whole"))
    }

    @Test
    fun `a clock that is not known yet does no harm`() {
        clock.start()
        log.start("start", 1.0, 0)
        log.position(5.0, 0)
        repeat(3) { log.shown(log.sent(0.0, 0), it.toLong()) }
        assertTrue(line("Picture ahead").endsWith("unknown"))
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
        log.mode(120f, 1_050_000_000)
        for (i in 0L..9) log.refresh(1e9 / 120, 0, null, 1_100_000_000 + i)
        log.refresh(1e9 / 60, 0, null, 2_500_000_000)
        log.shown(log.sent(0.0, 0), null)
        assertEquals("Screen (seconds since the start): 0.0 asked for 60, 0.1 screen at 120, 0.1 called at 120.0 Hz, 1.5 called at 60.0 Hz", line("Screen"))
        assertEquals("Pictures the system replaced before showing them: 1", line("Pictures the"))
        assertEquals("This phone does not say when pictures were really shown", line("This phone"))
    }

    @Test
    fun `tells what smoothing did and what it cost`() {
        clock.start()
        log.start("start", 1.0, 0)
        log.smoothing(true, 0)
        for (n in 0L until 240) {
            val at = n * 16_666_667
            if (n == 120L) log.minute("32.0 C")
            log.refresh(1e9 / 60, if (n < 200) 1 else 4, null, at)
            // Only the first frame of each ten is timed.
            if (n % 2 == 0L) log.frame()
            if (n % 20 == 0L) log.gpu("SEARCH", 2.0, newFrame = true)
            if (n % 20 == 1L) log.gpu("WARP", 1.25, newFrame = false)
            log.shown(log.sent(at / 1000.0, at, smoothed = true, computed = n % 2 == 1L), at + 1_000_000, readyNs = at - 9_000_000)
        }
        log.minute("33.5 C")
        log.smoothing(false, 5_000_000_000)
        assertTrue(line("Screen"), ", 0.0 smoothing" in line("Screen").replace(": ", ", ") && line("Screen").endsWith(" not smoothing"))
        assertEquals("Refreshes each picture stayed at 60 Hz, speed 1.0, smoothed: 1: 239 times", line("Refreshes each"))
        assertEquals("Pictures drawn: 120 from the video, 120 computed", line("Pictures drawn"))
        assertTrue(line("The same while"), "smoothing: 9.0 ms (" in line("The same while"))
        // Against the planned time, although it was shown a little later.
        assertTrue(line("GPU finished").endsWith("unknown"))
        assertTrue(line("GPU time for warp"), "warp: 1.3 ms (" in line("GPU time for warp"))
        assertEquals("Minute 1: 60 frames, 60 computed, 1 refreshes missed, GPU 3.3 ms per frame, 32.0 C", line("Minute 1"))
        assertEquals("Minute 2: 60 frames, 60 computed, 3 refreshes missed, GPU 3.3 ms per frame, 33.5 C", line("Minute 2"))
    }

    @Test
    fun `a long film keeps the first and the last minutes`() {
        repeat(120) { log.minute("") }
        val numbers = log.lines().filter { it.startsWith("Minute") }.map { it.substringAfter(' ').substringBefore(':').toInt() }
        assertEquals((1..30) + (111..120), numbers)
    }
}
