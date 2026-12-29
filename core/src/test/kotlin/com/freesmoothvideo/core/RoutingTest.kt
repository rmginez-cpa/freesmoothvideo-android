package com.freesmoothvideo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoutingTest {
    private val phoneVideo = VideoFacts(1920, 1080, 30f, hdr = false, bitDepth = 8, codecs = "avc1.640028", protected = false)

    @Test
    fun `ordinary videos can be smoothed`() {
        assertNull(Routing.check(phoneVideo))
        assertNull(Routing.check(phoneVideo.copy(width = 1080, height = 1920)))
        assertNull(Routing.check(phoneVideo.copy(width = 1920, height = 1088)))
        assertNull(Routing.check(phoneVideo.copy(frameRate = 29.97f)))
        assertNull(Routing.check(VideoFacts(null, null, null, hdr = false, bitDepth = null, codecs = null, protected = false)))
    }

    @Test
    fun `the others are not`() {
        assertEquals(NotSmoothed.TOO_LARGE, Routing.check(phoneVideo.copy(width = 3840, height = 2160)))
        assertEquals(NotSmoothed.TOO_LARGE, Routing.check(phoneVideo.copy(width = 2160, height = 3840)))
        assertEquals(NotSmoothed.ALREADY_SMOOTH, Routing.check(phoneVideo.copy(frameRate = 59.94f)))
        assertEquals(NotSmoothed.HDR, Routing.check(phoneVideo.copy(hdr = true, bitDepth = 10)))
        assertEquals(NotSmoothed.TEN_BIT, Routing.check(phoneVideo.copy(bitDepth = 10)))
        assertEquals(NotSmoothed.TEN_BIT, Routing.check(phoneVideo.copy(bitDepth = null, codecs = "hvc1.2.4.L120.B0")))
        assertEquals(NotSmoothed.PROTECTED, Routing.check(phoneVideo.copy(protected = true)))
    }

    @Test
    fun `pictures in between only where there is room for them`() {
        for (screen in listOf(59.94, 60.0, 90.0)) for (rate in listOf(23.976, 24.0, 25.0, 29.97, 30.0, 48.0, 48.02)) {
            assertTrue("$rate on $screen", Routing.smooths(rate, 1.0, screen))
        }
        assertTrue(Routing.smooths(30.0, 1.5, 60.0))
        assertTrue(Routing.smooths(30.0, 0.25, 60.0))
        assertFalse("every refresh has its own frame", Routing.smooths(30.0, 2.0, 60.0))
        assertFalse(Routing.smooths(25.0, 2.0, 60.0))
        assertFalse(Routing.smooths(50.0, 1.0, 120.0))
        assertFalse("not known yet", Routing.smooths(null, 1.0, 60.0))
    }

    @Test
    fun `bit depth comes from the codec string`() {
        assertEquals(8, Routing.bitDepth("hvc1.1.6.L93.B0"))
        assertEquals(10, Routing.bitDepth("hev1.A2.4.L120"))
        assertEquals(10, Routing.bitDepth("av01.0.08M.10"))
        assertEquals(8, Routing.bitDepth("vp09.00.41.08"))
        assertEquals(10, Routing.bitDepth("vp09.02.41.10.01.09.16.09"))
        assertEquals(8, Routing.bitDepth("avc1.4D401F"))
        assertEquals(10, Routing.bitDepth("avc1.6E0032"))
        assertNull(Routing.bitDepth("dvhe.08.07"))
        assertNull(Routing.bitDepth(null))
    }
}
