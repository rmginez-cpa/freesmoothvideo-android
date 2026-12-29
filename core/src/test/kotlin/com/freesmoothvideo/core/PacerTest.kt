package com.freesmoothvideo.core

import java.util.Random
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PacerTest {
    /** One combination of a video, a screen and a wanted output rate (0 = every refresh). */
    private data class Case(val video: String, val hz: Double, val target: Double = 0.0, val speed: Double = 1.0, val seed: Int = 1) {
        /** Time between two pictures, on a screen that may have changed its rate. */
        fun stepMs(hz: Double = this.hz) = (if (target == 0.0) 1 else max(1, floor(hz / target + 0.1).toInt())) * 1000 / hz

        fun world(lengthMs: Double, noise: Noise = Noise()) =
            PlaybackWorld(times(video, lengthMs * speed), hz, target, speed, noise, seed * 100L + hashCode() % 100)

        fun played(ms: Double, ppm: Double = 0.0, noise: Noise = Noise()) = world(ms + 15_000, noise).apply {
            start()
            play(ms, ppm)
        }

        /** Half an output step can not be avoided, and the clock is never exact. */
        fun mostOff(hz: Double = this.hz, moreMs: Double = 3.0) = stepMs(hz) / 2 + moreMs
    }

    private fun cases(videos: List<String>, screens: List<Double> = SCREENS, targets: List<Double> = listOf(0.0, 60.0), seeds: Int = 1) =
        videos.flatMap { v -> screens.flatMap { hz -> targets.flatMap { t -> (1..seeds).map { Case(v, hz, t, seed = it) } } } }

    @Test
    fun `normal videos run evenly and close to the sound on every screen`() {
        for (case in cases(EVEN + WHOLE_MS)) for (ppm in listOf(100.0, -100.0)) {
            val world = case.played(LONG, ppm)
            val shown = world.shown
            assertForward(case, shown)
            val later = shown.from(START + 3000)
            assertSteps(case, later, 0.96..1.04)
            assertInSync(case, later, case.mostOff())
            if (case.target == 0.0) {
                val changes = world.realChanges(START + 3000).filter { (_, b) -> !world.missedNear(b, b) }
                for ((_, b) in changes) assertTrue("$case: real frame ${b.realErrorMs} ms off at ${b.atMs}", abs(b.realErrorMs) <= case.mostOff())
            }
        }
    }

    @Test
    fun `uneven videos run evenly too`() {
        for (case in cases(UNEVEN)) for (ppm in listOf(100.0, -100.0)) {
            val world = case.played(LONG, ppm)
            assertForward(case, world.shown)
            val later = world.shown.from(START + 3000)
            assertSteps(case, later, 0.85..1.20)
            // The frames themselves are not where they belong, so allow more.
            assertInSync(case, later, case.mostOff(moreMs = 7.5))
        }
    }

    @Test
    fun `frames that last a whole number of refreshes are all shown equally long`() {
        val table = listOf("24" to 120.0, "30" to 120.0, "29.97" to 60.0, "30" to 60.0, "30" to 90.0)
        for ((video, hz) in table) for (ppm in listOf(100.0, -100.0)) for (target in listOf(0.0, 60.0)) {
            val case = Case(video, hz, target)
            val world = case.played(LONG, ppm)
            val later = world.shown.from(START + 2000)
            assertTrue("$case: not locked", later.all { it.locked })

            if (target != 0.0) continue
            val refreshes = hz / fps(video)
            val whole = refreshes.roundToInt()
            // Screen and sound drift apart. Whenever that adds up to a refresh, one frame has to be shorter or longer.
            val drift = abs(refreshes / whole - 1 - ppm * 1e-6) * LONG / (1000 / hz)
            val holds = world.holds(START + 2000)
            val slips = holds.filter { it != whole }
            assertTrue("$case: $slips", slips.size <= floor(drift) + 1 && slips.all { abs(it - whole) == 1 })
        }
    }

    @Test
    fun `other frames change as regularly as the screen allows`() {
        for ((video, hz, allowed) in listOf(Triple("24", 60.0, 2..3), Triple("25", 60.0, 2..3), Triple("24", 90.0, 3..4))) {
            for (ppm in listOf(100.0, -100.0)) {
                val case = Case(video, hz)
                val world = case.played(LONG, ppm)
                val holds = world.holds(START + 2000)
                assertTrue("$case: ${holds.groupingBy { it }.eachCount()}", holds.all { it in allowed })
                assertTrue("$case locked", world.shown.none { it.locked })
                if (video != "24" || hz != 60.0) continue
                // 2 and 3 in turn. The drift of 12 ms passes at most two places where the order turns round.
                val same = world.holdsInTurn(START + 2000).count { (a, b) -> a == b }
                assertTrue("$case: $same times the same twice", same <= 2)
            }
        }
    }

    @Test
    fun `a frame in the middle between two refreshes does not go to and fro`() {
        // Every second frame of 24 fps falls there while screen and sound drift past each other.
        for (seed in 1..6) for (ppm in listOf(100.0, -100.0)) {
            val case = Case("24", 60.0, seed = seed)
            val world = case.played(60_000.0, ppm, Noise(refreshMs = 1.0, missed = 0.0))
            val same = world.holdsInTurn(START + 3000).count { (a, b) -> a == b }
            assertTrue("$case: $same times the same twice", same <= 2)
        }
    }

    @Test
    fun `60 pictures per second skip refreshes only where the screen is twice as fast`() {
        for ((hz, expected) in listOf(59.94 to 1, 60.0 to 1, 90.0 to 1, 120.0 to 2)) for (video in EVEN) {
            val case = Case(video, hz, 60.0)
            val world = case.played(10_000.0)
            for ((a, b) in world.shown.from(START + 1000).zipWithNext()) {
                val refreshes = b.refresh - a.refresh
                // After a missed refresh it waits for the next regular one.
                val fine = refreshes == expected || world.missedNear(a, b) && (refreshes % expected == 0 || refreshes > 2 * expected)
                assertTrue("$case: $refreshes at ${b.atMs}", fine)
            }
        }
    }

    @Test
    fun `says how far the next picture is`() {
        for (hz in listOf(60.0, 90.0, 120.0)) for (speed in listOf(1.0, 1.5)) {
            val case = Case("30", hz, 60.0, speed)
            val world = case.played(20_000.0)
            val pairs = world.shown.from(START + 3000).zipWithNext().filter { (a, b) -> !world.missedNear(a, b) && !a.gliding && !b.gliding }
            for ((a, b) in pairs) assertEquals("$case at ${b.atMs}", b.mediaMs - a.mediaMs, a.stepMs, 0.3)
            assertTrue("$case: ${pairs.size}", pairs.size > 500)
        }
    }

    @Test
    fun `locked pictures divide the way between two frames evenly`() {
        // At 30 fps every second picture is a real frame.
        for ((video, places) in listOf("30" to listOf(0f, 0.5f), "24" to listOf(0f, 0.2f, 0.4f, 0.6f, 0.8f))) {
            val shown = Case(video, 120.0, 60.0).played(30_000.0).shown.from(START + 3000)
            // While the playhead moves back to the sound, the places are in between.
            val (moving, exact) = shown.partition { it.gliding }
            for (it in exact) assertTrue("$video fps: ${it.t} at ${it.atMs}", places.any { place -> abs(place - it.t) < 1e-3 })
            assertTrue("$video fps: ${moving.size} of ${shown.size}", moving.size < shown.size / 20)
        }
    }

    @Test
    fun `bad refresh times and missed refreshes do no harm`() {
        val troubles = mapOf(
            "1 ms noise" to Noise(refreshMs = 1.0),
            "10 % missed" to Noise(missed = 0.1),
            "given twice" to Noise(repeated = 0.02),
            "every second only" to Noise(everySecondOnly = true),
        )
        for ((name, noise) in troubles) for (case in cases(EVEN)) {
            val world = case.played(60_000.0, 100.0, noise)
            assertForward("$name $case", world.shown)
            val hz = if (noise.everySecondOnly) case.hz / 2 else case.hz
            assertInSync("$name $case", world.shown.from(START + 3000), case.mostOff(hz))
        }
    }

    @Test
    fun `playback goes on when the screen changes its rate`() {
        for ((before, after) in listOf(60.0 to 120.0, 120.0 to 60.0, 60.0 to 90.0)) for (case in cases(EVEN, listOf(before), seeds = 3)) {
            val world = case.played(5000.0)
            val changed = world.changeScreen(after)
            world.play(5000.0)
            assertEvent("$case to $after", world, changed, case.mostOff(after), 100.0)
        }
    }

    @Test
    fun `other speeds stay close to the sound`() {
        for (speed in listOf(0.5, 0.75, 1.25, 1.5, 1.75, 2.0)) for (plain in cases(EVEN)) {
            val case = plain.copy(speed = speed)
            val world = case.played(60_000.0, 100.0)
            assertForward(case, world.shown)
            assertInSync(case, world.shown.from(START + 3000), case.mostOff())
        }
    }

    @Test
    fun `a new speed counts from when it is heard`() {
        val waits = mutableListOf<Double>()
        for ((from, to) in listOf(1.0 to 1.5, 1.0 to 0.75, 1.5 to 1.0, 1.0 to 2.0)) for (plain in cases(EVEN, seeds = 2)) {
            val case = plain.copy(speed = from)
            val world = case.played(5000.0)
            world.changeSpeed(to, heardAfterMs = 200.0)
            val heard = world.now
            world.play(4000.0)
            assertForward("$case to $to", world.shown)
            waits += world.shown.from(heard).waitForSync(heard, case.mostOff())
        }
        waits.sort()
        // Where the noise hides the new speed it takes longer.
        assertTrue("95 % take up to ${waits[waits.size * 95 / 100]} ms", waits[waits.size * 95 / 100] <= 330)
    }

    @Test
    fun `playback goes on where it was after a pause`() {
        for (pause in listOf(500.0, 5000.0)) for (case in cases(EVEN, seeds = 5)) {
            val world = case.played(4000.0)
            val last = world.shown.last()
            world.pause(pause)
            world.start()
            val corrected = world.now
            world.play(3000.0)
            val first = world.shown.first { it.atMs > last.atMs }
            assertTrue("$case", first.atMs - last.atMs > pause)
            assertForward(case, world.shown)
            assertEvent("$case", world, corrected, case.mostOff(), 140.0)
        }
    }

    @Test
    fun `the first picture after a pause is at most one step further`() {
        class Frame(override val timeUs: Double, override val intervalUs: Double = 40_000.0) : TimedFrame

        val clock = SteadyClock()
        val pacer = Pacer<Frame>(clock, 1e7)
        val frames = List(50) { Frame(it * 40_000.0) }
        val shown = mutableListOf<Double>()

        // A perfect position every ms, a refresh every 10 ms that shows what is asked for 20 ms before
        fun play(times: IntRange, positionMs: Int) {
            clock.start()
            for (ms in times) {
                clock.report((positionMs + ms - times.first) * 1000.0, ms * 1_000_000L)
                if (ms % 10 == 0) pacer.refresh((ms + 20) * 1_000_000L, frames)?.let { shown += it.mediaUs / 1000 }
            }
            clock.stop(times.last * 1_000_000L)
        }
        play(0..1009, 0)
        val last = shown.last()
        play(6001..6100, 1009)
        val first = shown.first { it > last }
        // One step is 10 ms, or up to 12 while it closes a distance to the sound.
        assertTrue("from $last to $first ms", first - last in 0.0..12.0)
    }

    @Test
    fun `an early pause does not freeze the picture afterwards`() {
        for (hint in listOf(60.0, 120.0)) for (playMs in listOf(100, 200, 500)) for (offMs in 0..16 step 2) {
            class Frame(override val timeUs: Double, override val intervalUs: Double = 0.0) : TimedFrame

            val clock = SteadyClock()
            val pacer = Pacer<Frame>(clock, 1e9 / hint)
            val frames = List(100) { Frame(it * 40_000.0) }
            var shown = 0
            fun play(fromMs: Double, positionMs: Double, forMs: Int) {
                clock.start()
                for (n in 0..forMs * 60 / 1000) {
                    val ns = ((fromMs + n * 1000 / 60.0) * 1e6).toLong()
                    clock.report((positionMs + n * 1000 / 60.0) * 1000, ns)
                    if (pacer.refresh(ns + 33_333_333, frames) != null) shown++
                }
                clock.stop(((fromMs + forMs) * 1e6).toLong())
            }
            play(0.0, 0.0, playMs)
            shown = 0
            play(20_000.0 + offMs, playMs.toDouble(), 200)
            assertTrue("hint $hint, $playMs ms, $offMs ms off: only $shown of 13", shown >= 10)
            assertTrue("${pacer.missed} missed", pacer.missed == 0)
        }
    }

    @Test
    fun `counts the refreshes nobody told it about`() {
        val world = Case("30", 120.0).played(20_000.0, noise = Noise(missed = 0.05))
        // It counts from the moment it knows the spacing, about 24 refreshes after the start.
        val first = world.shown.first().refresh
        val last = world.shown.last().refresh
        val most = world.missed.count { it in first..last }
        val least = world.missed.count { it in first + 40..last }
        assertTrue("$least", least > 50)
        assertTrue("${world.countedAsMissed}, not $least to $most", world.countedAsMissed in least..most)
    }

    @Test
    fun `a screen that becomes slower has not missed anything`() {
        for ((from, to) in listOf(120.0 to 60.0, 120.0 to 48.0, 120.0 to 40.0, 60.0 to 120.0)) {
            val world = Case("24", from).played(3000.0, noise = Noise(missed = 0.0))
            world.changeScreen(to)
            world.play(3000.0)
            assertEquals("$from to $to", 0, world.countedAsMissed)
        }
    }

    @Test
    fun `a phone that is always too slow still counts what it missed`() {
        class Frame(override val timeUs: Double, override val intervalUs: Double = 1e6 / 60) : TimedFrame

        for (seed in 1L..5) {
            val random = Random(seed)
            val clock = SteadyClock()
            val pacer = Pacer<Frame>(clock, 1e9 / 120)
            clock.start()
            var refresh = 0
            var missed = 0
            while (refresh < 7200) {
                // One good second, then every call comes 2 or 3 refreshes after the last one.
                val steps = if (refresh < 120) 1 else 2 + random.nextInt(2)
                refresh += steps
                val ns = (refresh * 1e9 / 120).toLong()
                clock.report(ns / 1000.0, ns)
                pacer.refresh(ns, List(3) { Frame((floor(ns / 1e9 * 60) + it) * 1e6 / 60) })
                // The spacing itself may be taken for a slower one in between. Then nothing counts as missed.
                if (1e9 / pacer.refreshPeriodNs > 110) missed += steps - 1
            }
            assertTrue("seed $seed: ${pacer.missed} of $missed", pacer.missed > 300 && pacer.missed >= 0.9 * missed)
        }
    }

    @Test
    fun `the picture finds the sound after a start or a seek`() {
        for (sound in Sound.entries) for (case in cases(EVEN, seeds = 3)) {
            val world = case.world(40_000.0)
            world.start(sound)
            val started = world.now
            world.play(5000.0)
            assertEvent("$case start $sound", world, started, case.mostOff(), 140.0)
            for (to in listOf(20_010.0, 3020.0)) {
                val before = world.shown.size
                world.seek(to, sound)
                val corrected = world.now
                world.play(5000.0)
                val after = world.shown.drop(before)
                assertForward("$case seek to $to", after)
                assertTrue("$case: old frame after the seek", after.all { it.realMs >= to })
                assertEvent("$case seek to $to $sound", world, corrected, case.mostOff(), 140.0)
            }
        }
    }

    @Test
    fun `a sound that jumps far ahead is followed at once`() {
        for (case in cases(EVEN, seeds = 3)) {
            val world = case.played(5000.0)
            world.jumpAhead(1000.0)
            val jumped = world.now
            world.play(3000.0)
            assertEvent("$case", world, jumped, case.mostOff(), 140.0)
        }
    }

    @Test
    fun `the last frame stays while the decoder stalls`() {
        for (case in cases(EVEN, seeds = 3)) {
            val world = case.played(5000.0)
            // Five frames are waiting. After that nothing comes for 300 ms.
            world.decoderStalls = true
            world.play(300 + 5 * 1000 / fps(case.video))
            val last = world.shown.last()
            world.decoderStalls = false
            world.play(3000.0)
            assertForward(case, world.shown)
            val waiting = world.shown.filter { it.fromMs == last.fromMs && it.toMs == null }
            assertTrue("$case: only ${waiting.size} pictures", waiting.last().atMs - waiting.first().atMs > 250)
            assertTrue("$case", waiting.all { it.t == 0f && it.realMs == last.realMs })
            val again = world.shown.first { it.realMs > last.realMs }.atMs
            assertInSync(case, world.shown.from(again + 50), case.mostOff())
        }
    }

    @Test
    fun `strange frame times do no harm`() {
        val videos = mapOf<String, List<Number>>(
            "no frames" to emptyList(),
            "one frame" to listOf(0),
            "two frames" to listOf(0, 33.3),
            "all times equal" to List(50) { 0 },
            "every 10th time doubled" to List(150) { (if (it % 10 == 9) it - 1 else it) * 33.3 },
            "every 10th time 5 ms back" to List(150) { it * 33.3 - if (it % 10 == 9) 38.3 else 0.0 },
            "1 fps" to List(6) { it * 1000 },
        )
        for ((name, ms) in videos) for (hz in SCREENS) for (target in listOf(0.0, 60.0)) {
            val world = PlaybackWorld(ms.map { (it.toDouble() * 1000).roundToLong() }, hz, target)
            world.start()
            world.play(6000.0)
            assertEquals(name, ms.isEmpty(), world.shown.isEmpty())
            for (it in world.shown) assertTrue("$name on $hz: t = ${it.t}, at ${it.mediaMs}", it.t >= 0 && it.t < 1 && it.mediaMs.isFinite())
            if (ms.isNotEmpty()) assertEquals("$name on $hz", ms.last().toDouble(), world.shown.last().realMs, 0.001)
            assertTrue("$name on $hz goes back", world.shown.zipWithNext().all { (a, b) -> b.realMs >= a.realMs })
        }
    }

    @Test
    fun `the last frame is shown and stays`() {
        for (case in cases(EVEN + WHOLE_MS)) for (seek in listOf(false, true)) {
            val length = if (seek) 10_000.0 else 3000.0
            val world = case.world(length)
            val end = times(case.video, length).last() / 1000.0
            world.start()
            world.play(2000.0)
            if (seek) world.seek(end - 200)
            world.play(3000.0)
            val stays = world.shown.takeLastWhile { it.realMs == end && it.t == 0f && it.fromMs == end }
            assertTrue("$case, seek $seek: only ${stays.size} pictures", stays.isNotEmpty() && stays.last().atMs - stays.first().atMs > 1500)
        }
    }

    @Test
    fun `nothing is made up across a long gap`() {
        for (case in cases(listOf("long gaps"))) {
            val world = case.played(10_000.0)
            assertForward(case, world.shown)
            val inGap = world.shown.filter { it.toMs != null && it.toMs - it.fromMs > 100 }
            assertTrue("$case", inGap.size > 20 && inGap.all { it.t == 0f })
            // The frame after the gap comes in time.
            for (after in inGap.map { it.toMs }.distinct()) {
                val next = world.shown.firstOrNull { it.realMs == after && !world.missedNear(it, it) } ?: continue
                assertTrue("$case: ${next.realErrorMs} ms off", abs(next.realErrorMs) <= case.mostOff())
            }
        }
    }

    private fun assertForward(name: Any, shown: List<PlaybackWorld.Shown>) {
        for ((a, b) in shown.zipWithNext()) {
            assertTrue("$name: back from ${a.mediaMs} to ${b.mediaMs} at ${b.atMs}", b.mediaMs > a.mediaMs - 0.001 && b.realMs >= a.realMs)
        }
    }

    /** How far the picture moves on, as a share of the time that passed. */
    private fun assertSteps(name: Any, shown: List<PlaybackWorld.Shown>, allowed: ClosedRange<Double>) {
        for ((a, b) in shown.zipWithNext()) {
            val step = (b.mediaMs - a.mediaMs) / (b.atMs - a.atMs)
            assertTrue("$name: step $step at ${b.atMs}", step in allowed)
        }
    }

    private fun assertInSync(name: Any, shown: List<PlaybackWorld.Shown>, mostMs: Double) {
        assertTrue("$name: nothing shown", shown.isNotEmpty())
        val worst = shown.maxBy { abs(it.errorMs) }
        assertTrue("$name: ${worst.errorMs} ms off at ${worst.atMs}, allowed $mostMs", abs(worst.errorMs) <= mostMs)
    }

    /** Something happened at [atMs]: the picture never goes back, never stands still for long and is soon with the sound again. */
    private fun assertEvent(name: String, world: PlaybackWorld, atMs: Double, mostMs: Double, withinMs: Double) {
        val shown = world.shown.from(atMs)
        assertForward(name, shown)
        val moves = shown.filterIndexed { i, it -> i == 0 || it.mediaMs > shown[i - 1].mediaMs }
        val still = moves.zipWithNext().filter { (a, b) -> !world.missedNear(a, b) }.maxOf { (a, b) -> b.atMs - a.atMs }
        assertTrue("$name: stood still for $still ms", still <= 70)
        val wait = shown.waitForSync(atMs, mostMs)
        assertTrue("$name: in sync only after $wait ms", wait <= withinMs)
    }

    private fun List<PlaybackWorld.Shown>.waitForSync(atMs: Double, mostMs: Double) = (lastOrNull { abs(it.errorMs) > mostMs }?.atMs ?: atMs) - atMs

    private fun List<PlaybackWorld.Shown>.from(ms: Double) = filter { it.atMs >= ms }

    /** Every place where another real frame appears, with the picture before it. */
    private fun PlaybackWorld.realChanges(fromMs: Double) = shown.from(fromMs).zipWithNext().filter { (a, b) -> a.realMs != b.realMs }

    private fun PlaybackWorld.missedNear(a: PlaybackWorld.Shown, b: PlaybackWorld.Shown) = (a.refresh - 2..b.refresh).any { it in missed }

    /** For how many refreshes each real frame stayed, or null where the screen itself missed one. */
    private fun PlaybackWorld.allHolds(fromMs: Double) =
        realChanges(fromMs).map { it.second }.zipWithNext { a, b -> if (missedNear(a, b)) null else b.refresh - a.refresh }

    private fun PlaybackWorld.holds(fromMs: Double) = allHolds(fromMs).filterNotNull()

    private fun PlaybackWorld.holdsInTurn(fromMs: Double) = allHolds(fromMs).zipWithNext().filter { (a, b) -> a != null && b != null }

    private companion object {
        /** The world starts playing after 0.3 s. */
        const val START = 300.0
        const val LONG = 120_000.0

        val SCREENS = listOf(59.94, 60.0, 90.0, 120.0)
        val EVEN = listOf("23.976", "24", "25", "29.97", "30")
        val WHOLE_MS = listOf("23.976 ms", "29.97 ms", "30 ms")
        val UNEVEN = listOf("phone", "phone with gaps", "24 and 30 in turn", "slowly changing", "3:2 pulldown")
        const val FRAME_30 = 1000 / 30.0

        fun fps(video: String) = when (val fps = video.substringBefore(' ').toDouble()) {
            23.976, 29.97 -> fps.roundToInt() * 1000 / 1001.0
            else -> fps
        }

        /** The times of the frames in us. */
        fun times(video: String, lengthMs: Double): List<Long> {
            val random = Random(5)
            val times = mutableListOf<Long>()
            var ms = 0.0
            while (ms < lengthMs) {
                times += when (video) {
                    in WHOLE_MS -> ms.roundToLong() * 1000
                    "phone with gaps" -> (ms * 1000 + 300 * random.nextGaussian().coerceIn(-3.0, 3.0)).roundToLong()
                    else -> (ms * 1000).roundToLong()
                }
                val n = times.size
                ms += when (video) {
                    "phone" -> if (random.nextDouble() < 0.02) 50.0 else 28 + 5 * random.nextDouble()
                    "phone with gaps" -> if (n % 300 == 0) 50.0 else FRAME_30
                    "24 and 30 in turn" -> if ((ms / 20_000).toInt() % 2 == 0) 1000 / 24.0 else FRAME_30
                    "slowly changing" -> FRAME_30 * (1 + 0.02 * sin(n / 200.0))
                    "3:2 pulldown" -> if (n % 5 == 0) 2 * FRAME_30 else FRAME_30
                    "long gaps" -> if (n % 100 == 0) 700.0 else FRAME_30
                    else -> 1000 / fps(video)
                }
            }
            return times
        }
    }
}
