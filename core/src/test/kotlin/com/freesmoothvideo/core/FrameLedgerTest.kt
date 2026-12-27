package com.freesmoothvideo.core

import com.freesmoothvideo.core.FrameLedger.First
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameLedgerTest {
    private companion object {
        val SIZE = PictureSize(64, 36)
    }

    private val ledger = FrameLedger(slots = 4, maxInFlight = 2)

    private fun accept(ptsMs: Long, nowMs: Long = 0) = ledger.accept(ptsMs * 1000, SIZE, nowMs * 1_000_000)

    private fun deliver(ptsMs: Long): FrameLedger.Frame {
        val frame = accept(ptsMs)!!
        val arrived = ledger.arrived(frame.stampNs)!!
        ledger.stored(arrived)
        return arrived
    }

    @Test
    fun `shows each picture once, when it is due`() {
        ledger.firstPicture(First.AT_ONCE)
        deliver(0)
        deliver(33)
        assertEquals(0L, ledger.pick(0.0, true)?.ptsUs)
        assertNull(ledger.pick(32_000.0, true))
        assertEquals(33_000L, ledger.pick(33_000.0, true)?.ptsUs)
        assertNull(ledger.pick(50_000.0, true))
        assertEquals(0, ledger.dropped)
        assertEquals(2, ledger.shown)
    }

    @Test
    fun `drops pictures whose time has passed`() {
        listOf(0L, 33, 66).forEach(::deliver)
        assertEquals(66_000L, ledger.pick(70_000.0, true)?.ptsUs)
        assertEquals(2, ledger.dropped)
    }

    @Test
    fun `the first picture follows its rule`() {
        deliver(500)
        ledger.firstPicture(First.WHEN_STARTED)
        assertNull(ledger.pick(0.0, started = false))
        ledger.allowFirstBeforeStart()
        assertNotNull(ledger.pick(0.0, started = false))

        ledger.flush(newPosition = true)
        ledger.firstPicture(First.WHEN_DUE)
        deliver(900)
        assertNull(ledger.pick(0.0, started = true))
        assertNotNull(ledger.pick(900_000.0, started = true))
    }

    @Test
    fun `takes no more than it can store`() {
        accept(0)
        accept(33)
        assertNull(accept(66))
        ledger.clear()
        val few = FrameLedger(slots = 2, maxInFlight = 2)
        repeat(2) { i ->
            val frame = few.accept(i * 33_000L, SIZE, 0)!!
            few.stored(few.arrived(frame.stampNs)!!)
        }
        assertNull(few.accept(66_000, SIZE, 0))
        few.pick(0.0, true)
        assertNull("the picture on screen still needs its slot", few.accept(66_000, SIZE, 0))
        few.pick(33_000.0, true)
        assertNotNull(few.accept(66_000, SIZE, 0))
    }

    @Test
    fun `pictures from before a seek are thrown away`() {
        ledger.firstPicture(First.AT_ONCE)
        deliver(0)
        val late = accept(33)!!
        ledger.flush(newPosition = true)
        assertFalse(ledger.hasReady)
        // The same moment again after the seek, so only the stamp tells them apart.
        val fresh = accept(33)!!
        assertNotEquals(late.stampNs, fresh.stampNs)
        assertNull(ledger.arrived(late.stampNs))
        val arrived = ledger.arrived(fresh.stampNs)!!
        ledger.stored(arrived)
        assertEquals(fresh, ledger.pick(0.0, false))
    }

    @Test
    fun `a seek during the copy gives the slot back`() {
        repeat(20) {
            val frame = accept(it * 33L)!!
            val arrived = ledger.arrived(frame.stampNs)!!
            ledger.flush(newPosition = true)
            ledger.stored(arrived)
        }
        assertFalse(ledger.hasReady)
        assertNotNull(accept(0))
        assertNotNull(accept(33))
    }

    @Test
    fun `the picture on screen survives a seek but not a clear`() {
        ledger.firstPicture(First.AT_ONCE)
        val frame = deliver(0)
        ledger.pick(0.0, true)
        ledger.flush(newPosition = true)
        assertEquals(frame, ledger.current)
        assertFalse(ledger.hasShown)
        ledger.clear()
        assertNull(ledger.current)
    }

    @Test
    fun `ends when the last picture was shown`() {
        ledger.end()
        assertTrue("no pictures at all", ledger.isEnded)
        val frame = accept(0)!!
        assertFalse(ledger.isEnded)
        ledger.end()
        assertFalse(ledger.isEnded)
        ledger.stored(ledger.arrived(frame.stampNs)!!)
        assertFalse(ledger.isEnded)
        ledger.pick(0.0, true)
        assertTrue(ledger.isEnded)
        ledger.flush(newPosition = true)
        assertFalse(ledger.isEnded)
    }

    @Test
    fun `a picture that never arrives does not block the rest`() {
        accept(0)
        val second = accept(33)!!
        ledger.arrived(second.stampNs)
        assertEquals(1, ledger.lost)

        accept(66)
        ledger.end()
        assertFalse(ledger.isEnded)
        assertTrue(ledger.hasRoom(3_000_000_000))
        assertTrue(ledger.isEnded)
        assertEquals(2, ledger.lost)
    }

    @Test
    fun `a picture that comes back after it was given up is ignored`() {
        deliver(0)
        val old = accept(33)!!
        ledger.flush(newPosition = true)
        assertTrue(ledger.hasRoom(300_000_000))
        val fresh = accept(500, nowMs = 300)!!
        assertNull(ledger.arrived(old.stampNs))
        assertEquals(fresh, ledger.arrived(fresh.stampNs))
    }

    @Test
    fun `an unknown stamp means the oldest picture`() {
        val frame = accept(0)
        accept(33)
        assertEquals(frame, ledger.arrived(-5))
        assertNull(FrameLedger().arrived(1))
    }
}
