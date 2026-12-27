package com.freesmoothvideo.core

import org.junit.Assert.assertEquals
import org.junit.Test

class ScreenRatesTest {
    @Test
    fun `asks for 60 Hz if that is even and otherwise for the highest rate`() {
        val many = listOf(120f, 24f, 30f, 48f, 60f, 80f, 96f)
        val cases = listOf(
            Triple(23.976, many, 120f),
            Triple(24.0, many, 120f),
            Triple(24.0, many - 96f, 120f),
            Triple(25.0, many, 120f),
            Triple(29.97, many, 60f),
            Triple(30.0, many, 60f),
            Triple(60.0, many, 60f),
            Triple(30.0 * 1.5, many, 120f),
            // More pictures than refreshes
            Triple(120.0, many, 120f),
            // Unknown
            Triple(0.0, many, 120f),
            Triple(24.0, listOf(60f), 60f),
            Triple(24.0, listOf(60f, 90f), 90f),
            Triple(30.0, listOf(59.94f, 120f), 59.94f),
            Triple(24.0, listOf(60f, 120f, 144f), 120f),
            Triple(30.0, listOf(24f, 30f, 144f), null),
            Triple(30.0, emptyList(), null),
        )
        for ((pictures, supported, expected) in cases) {
            assertEquals("$pictures on $supported", expected, ScreenRates.best(pictures, supported))
        }
    }
}
