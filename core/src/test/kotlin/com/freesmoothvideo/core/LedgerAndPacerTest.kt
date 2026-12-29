package com.freesmoothvideo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.floor

/** Ledger, clock and pacer together, called the way the app calls them. */
class LedgerAndPacerTest {
    private companion object {
        const val MS = 1_000_000L
        const val SLOTS = 6
        val SIZE = PictureSize(64, 36)
    }

    private class Player(val name: String, val fps: Double, rate: Double, var smooth: Boolean, val random: Random) {
        val ledger = FrameLedger(SLOTS)
        val clock = SteadyClock()
        val pacer = Pacer<FrameLedger.Frame>(clock, 1e9 / rate)
        val periodNs = (1e9 / rate).toLong()

        var nowNs = 0L
        var positionUs = 0.0
        var speed = 1.0
        var next = 0
        val flying = ArrayDeque<FrameLedger.Frame>()

        /** The latest picture on screen since the last seek. */
        var last: FrameLedger.Frame? = null

        /** The place the pacer chose last, in us. */
        var place = 0.0

        /** The place of the picture on screen, and the frame after it if that picture is a computed one. */
        var seen = 0.0
        var after: FrameLedger.Frame? = null
        var settled = 0
        var changedNs = 0L

        fun start() {
            clock.start()
        }

        /** A computed picture gives way to the frame after it. */
        fun pause() {
            clock.stop(nowNs)
            settle()
        }

        private fun settle() {
            after?.let {
                if (ledger.show(it)) {
                    settled++
                    shown(it)
                    see(it.timeUs)
                }
            }
            after = null
        }

        fun seek(frame: Int) {
            ledger.flush(newPosition = true)
            clock.jump()
            next = frame
            positionUs = frame * 1e6 / fps
            last = null
            after = null
            place = 0.0
            seen = 0.0
        }

        fun changeSpeed(speed: Double) {
            clock.announceSpeed(speed, nowNs)
            this.speed = speed
        }

        fun report() = clock.report(floor(positionUs), nowNs)

        /** The decoder hands over what fits. One of [lossy] pictures never arrives. */
        fun decode(lossy: Int = 0) {
            while (true) {
                val frame = ledger.accept((next * 1e6 / fps).toLong(), SIZE, nowNs) ?: return
                next++
                if (lossy == 0 || random.nextInt(lossy) != 0) flying.addLast(frame)
            }
        }

        fun arrive() {
            val frame = ledger.arrived((flying.removeFirstOrNull() ?: return).stampNs) ?: return
            assertFalse("$name: slot used twice", frame.slot in (ledger.choice() + ledger.current).filterNotNull().map { it.slot })
            ledger.stored(frame)
        }

        /** What the GL thread does at a refresh. The player's thread may do something [meanwhile]. */
        fun refresh(meanwhile: () -> Unit = {}) {
            val targetNs = nowNs + 2 * periodNs
            val waiting = !ledger.hasShown
            if (waiting) showDue(targetNs)
            pacer.targetRate = if (smooth) 60.0 else 0.0
            val picture = pacer.refresh(targetNs, if (waiting) emptyList() else ledger.choice())
            if (picture == null) {
                if (!clock.moving && nowNs - changedNs > 100 * MS) settle()
                // The frame after it can be missing when the decoder was emptied.
                val stuck = after != null && after in ledger.choice() && nowNs - changedNs > 250 * MS
                assertFalse("$name: a computed picture stands still", stuck)
                return
            }
            meanwhile()
            if (picture.from !in ledger.choice()) return
            val frame = if (smooth) picture.from else picture.real
            val new = ledger.show(frame, picture.from)
            if (new) shown(frame)
            assertSame(name, frame, ledger.current)
            assertTrue("$name: the picture in between needs this one", picture.from in ledger.choice())
            picture.to?.let { assertTrue("$name: the picture in between needs this one too", it in ledger.choice()) }
            moveTo(with(picture) { from.timeUs + if (to == null) 0.0 else t * (to.timeUs - from.timeUs) })
            if (smooth) see(place) else if (new) see(frame.timeUs)
            if (smooth) after = picture.to.takeIf { picture.t > 0 } else if (new) after = null
        }

        /** What the GL thread does when something changes while there are no refreshes. */
        fun showDue(atNs: Long = nowNs) {
            if (!ledger.hasShown) pacer.jump()
            val frame = ledger.pick(clock.mediaUsAt(atNs), clock.started) ?: return
            pacer.jump()
            shown(frame)
            moveTo(frame.timeUs)
            see(frame.timeUs)
            after = null
        }

        private fun see(us: Double) {
            assertTrue("$name: at ${nowNs / MS} ms the screen went from $seen back to $us", us > seen - 1)
            if (us != seen) changedNs = nowNs
            seen = us
        }

        private fun moveTo(us: Double) {
            assertTrue("$name: at ${nowNs / MS} ms the computed picture $us came after $place", us > place - 1)
            place = us
        }

        private fun shown(frame: FrameLedger.Frame) {
            assertSame(name, frame, ledger.current)
            last?.let { assertTrue("$name: at ${nowNs / MS} ms ${frame.ptsUs} came after ${it.ptsUs}", frame.ptsUs > it.ptsUs) }
            last = frame
        }
    }

    @Test
    fun `200 random runs lose no slot and never go back`() {
        var shown = 0
        var settled = 0
        for (run in 0 until 200) {
            val random = Random(run.toLong())
            val rate = listOf(60.0, 90.0, 120.0)[run % 3]
            val fps = listOf(24.0, 25.0, 30.0, 27.0, 60.0)[run % 5]
            val player = Player("run $run", fps, rate, run % 2 == 1, random)
            var stalled = 0
            var dark = 0
            var silent = 0
            player.start()
            repeat(3000) {
                fun oneOf(n: Int) = random.nextInt(n) == 0
                with(player) {
                    nowNs += periodNs
                    if (clock.started && silent-- <= 0) positionUs += periodNs / 1000.0 * speed
                    if (oneOf(400)) seek(random.nextInt(5000))
                    if (oneOf(900)) changeSpeed(listOf(0.5, 1.0, 1.5, 2.0)[random.nextInt(4)])
                    if (oneOf(900)) ledger.flush(newPosition = false)
                    if (oneOf(700)) smooth = !smooth
                    if (oneOf(300)) if (clock.started) {
                        pause()
                        // The player then says where the sound was, a little earlier.
                        positionUs -= random.nextInt(20_000)
                    } else {
                        start()
                        silent = random.nextInt(20)
                    }
                    // The sound can get stuck without a pause.
                    if (oneOf(900)) silent = random.nextInt(200)
                    if (oneOf(300)) stalled = random.nextInt(60)
                    if (oneOf(500)) dark = random.nextInt(200)
                    report()
                    if (stalled-- <= 0) decode(lossy = 200)
                    if (!oneOf(3)) arrive()
                    if (dark-- > 0 || !clock.started) showDue() else if (!oneOf(50)) refresh { if (oneOf(1000)) seek(random.nextInt(5000)) }
                    val used = (ledger.choice() + ledger.current).filterNotNull().distinct().map { it.slot }
                    assertEquals("$name: slot used twice", used.size, used.toSet().size)
                }
            }
            shown += player.ledger.shown
            settled += player.settled
            assertAllFree(player)
        }
        // About as many as in the simulations, so the runs were not idle.
        assertTrue("$shown, $settled", shown > 50_000 && settled > 200)
    }

    private fun assertAllFree(player: Player) = with(player.ledger) {
        clear()
        assertTrue(hasRoom(Long.MAX_VALUE / 2))
        val slots = (0 until SLOTS).map {
            val frame = accept(it * 33_000L, SIZE, 0)
            assertNotNull("${player.name}: only $it slots left", frame)
            arrived(frame!!.stampNs)!!.also(::stored).slot
        }
        assertEquals(player.name, (0 until SLOTS).toSet(), slots.toSet())
        assertFalse(hasRoom(0))
    }

    @Test
    fun `goes on after a pause with the same picture or a newer one`() {
        for (rate in listOf(60.0, 90.0, 120.0)) for (fps in listOf(24.0, 25.0, 30.0)) for (smooth in listOf(false, true)) for (seed in 0L until 10) {
            val random = Random(seed)
            val player = Player("$fps fps on $rate Hz, smoothing $smooth, seed $seed", fps, rate, smooth, random)
            fun play(refreshes: Int, moving: Boolean = true) = repeat(refreshes) {
                with(player) {
                    nowNs += periodNs
                    if (moving) positionUs += periodNs / 1000.0
                    report()
                    decode()
                    arrive()
                    if (clock.started) refresh() else showDue()
                }
            }
            player.start()
            play(150 + random.nextInt(20))
            repeat(5) {
                player.pause()
                val before = player.last!!
                player.positionUs -= random.nextInt(30_000)
                play(random.nextInt(100), moving = false)
                assertSame("${player.name}: a pause changes nothing", before, player.last)
                player.start()
                play(random.nextInt(15), moving = false)
                // Player.shown compares each picture with the one before.
                play(100)
                assertTrue(player.last!!.ptsUs > before.ptsUs)
            }
        }
    }

    @Test
    fun `after a seek only the new place is shown`() {
        val player = Player("seek", 30.0, 120.0, true, Random(1))
        fun play(refreshes: Int) = repeat(refreshes) {
            with(player) {
                nowNs += periodNs
                positionUs += periodNs / 1000.0
                report()
                decode()
                arrive()
                refresh()
            }
        }
        player.start()
        for (frame in listOf(0, 900, 300, 310, 0)) {
            player.seek(frame)
            play(1)
            player.last?.let { assertEquals(frame * 1e6 / 30, it.ptsUs.toDouble(), 1.0) }
            play(60)
            assertEquals(player.positionUs, player.last!!.ptsUs.toDouble(), 1e6 / 30)
        }
    }
}
