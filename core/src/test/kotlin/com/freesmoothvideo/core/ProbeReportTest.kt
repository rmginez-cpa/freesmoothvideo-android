package com.freesmoothvideo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProbeReportTest {
    private fun run(gpu: Double, hitches: Int, rate: Double = 60.0, hot: Boolean = false, early: Int = 0, real: Boolean = true, endHz: Float = 120f) = SustainedRun(
        "BALANCED", 60, 120.0, rate,
        List(9) { RunSample((it + 1) * 10, 600, if (it < 3) early else hitches, gpu, if (it < 7) 120f else endHz, 1, Float.NaN, 33.5f) },
        presentTimesReal = real, swapP95Ms = 1.5, stoppedForHeat = hot,
    )

    @Test
    fun `verdicts follow the warm end of the run`() {
        assertEquals(Verdict.GOOD, run(10.0, 2).verdict)
        assertEquals("a rough start is forgiven", Verdict.GOOD, run(10.0, 0, early = 100).verdict)
        assertEquals(Verdict.BORDERLINE, run(10.0, 12).verdict)
        assertEquals("a slow clock without hitches is fine", Verdict.GOOD, run(30.0, 0).verdict)
        assertEquals(Verdict.TOO_SLOW, run(10.0, 60).verdict)
        assertEquals(Verdict.TOO_HOT, run(10.0, 0, hot = true).verdict)
        assertEquals(Verdict.RATE_REFUSED, run(10.0, 0, rate = 30.0).verdict)
        assertEquals(Verdict.RATE_CHANGED, run(10.0, 0, endHz = 60f).verdict)
    }

    @Test
    fun `without real screen times the GPU load counts too`() {
        assertEquals(Verdict.GOOD, run(10.0, 0, real = false).verdict)
        assertEquals(Verdict.BORDERLINE, run(30.0, 0, real = false).verdict)
        assertEquals(Verdict.TOO_SLOW, run(40.0, 0, real = false).verdict)
        assertEquals("nothing was timed", Verdict.BORDERLINE, run(Double.NaN, 0, real = false).verdict)
        assertEquals(Verdict.TOO_SLOW, run(Double.NaN, 100, real = false).verdict)
    }

    @Test
    fun `a failed picture check spoils the result`() {
        val text = ProbeReport("1", "Quick test", emptyList(), listOf("BALANCED" to "FAILED, 12 dB"), emptyList(), emptyList(),
            listOf(run(10.0, 0)), listOf("120 fps: not tested"), emptyList()).text()
        assertTrue("BALANCED: the PICTURE CHECK FAILED" in text.substringBefore("PHONE"))
        assertTrue("120 fps: not tested" in text.substringBefore("PHONE"))
    }

    @Test
    fun `percentiles`() {
        assertEquals(0.0, emptyList<Double>().median(), 0.0)
        assertEquals(3.0, listOf(5.0, 1.0, 3.0).median(), 0.0)
        assertEquals(95.0, (0..100).map { it.toDouble() }.percentile(0.95), 0.0)
    }

    @Test
    fun `text holds the numbers`() {
        val cost = TierCost("LIGHT", 0.5, 0.25, 1.0, 0.75, 3.5, timed = true)
        assertEquals(3.25, cost.perPair(2), 1e-9)
        val text = ProbeReport("1", "Quick test", listOf("Test phone"), listOf("LIGHT" to "ok"), listOf(cost),
            listOf(RateResult(120, 60.0, "surface request")), listOf(run(10.0, 2)), emptyList(), listOf("a note")).text()
        println(text)
        for (part in listOf("BALANCED at 60 fps: good", "3.25 ms for 60 fps", "asked 120 Hz, got 60.0 Hz (refused", "a note", "Test phone"))
            assertTrue(part, part in text)
    }
}
