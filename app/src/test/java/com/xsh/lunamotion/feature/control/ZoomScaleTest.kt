// Kotlin guideline compliant (android-kotlin-standard)
@file:Suppress("MagicNumber")

package com.xsh.lunamotion.feature.control

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ZoomScaleTest {
    @Test
    fun presetBandsAreContinuousWithGapsAndHigherTie() {
        val bands = listOf(
            1.0..1.4, 1.6..2.4, 2.6..3.4, 5.2..6.8, 10.5..13.499, 13.5..15.0,
        )
        bands.forEachIndexed { i, band ->
            listOf(band.start, band.endInclusive, (band.start + band.endInclusive) / 2).forEach {
                assertEquals("tap $it", ZoomScale.major[i], ZoomScale.tap(ZoomScale.fraction(it)))
            }
        }
        listOf(1.5, 2.41, 2.59, 3.41, 5.19, 6.81, 10.49).forEach {
            assertNull(ZoomScale.tap(ZoomScale.fraction(it)))
        }
    }

    @Test
    fun dragPreservesAllTicksIncludingThoseInsidePresetBands() {
        val expected = (10..30) + (32..60 step 2) + (65..150 step 5)
        assertEquals(expected.map { it / 10.0 }, ZoomScale.ticks)
        for (v in ZoomScale.ticks) assertEquals(v, ZoomScale.drag(ZoomScale.fraction(v)), 0.0)
        for (v in listOf(3.0, 6.0)) {
            assertEquals(ZoomScale.fraction(2.0), ZoomScale.fraction(v * 2) - ZoomScale.fraction(v), 1e-9)
        }
    }
}
