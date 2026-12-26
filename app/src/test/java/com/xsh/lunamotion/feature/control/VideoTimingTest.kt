// Kotlin guideline compliant (android-kotlin-standard)
@file:Suppress("MagicNumber")

package com.xsh.lunamotion.feature.control

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoTimingTest {
    private val clock = VideoTiming()

    @Test
    fun `FR-022 不同时间原点下正常帧不增加固定延迟`() {
        clock.arrived(500_000L, 90_000_000L)
        assertEquals(0L, clock.delayUs(500_000L, 500_000L, 90_002_000L))
        clock.rendered(90_002_000L)
        clock.arrived(533_333L, 90_033_333L)
        assertEquals(0L, clock.delayUs(533_333L, 533_333L, 90_035_333L))
    }

    @Test
    fun `FR-022 短时突发最多等待一帧且跳过过旧输出`() {
        clock.arrived(0L, 0L)
        clock.rendered(10_000L)
        clock.arrived(33_333L, 12_000L)
        assertTrue(clock.delayUs(33_333L, 33_333L, 14_000L) in 1..33_333L)
        assertEquals(-1L, clock.delayUs(33_333L, 233_333L, 50_000L))
        assertEquals(-1L, clock.delayUs(33_333L, 33_333L, 400_000L))
    }

    @Test
    fun `FR-022 长曝光五帧每秒不把单帧周期当作积压`() {
        clock.arrived(0L, 100_000L)
        clock.rendered(120_000L)
        clock.arrived(200_000L, 300_000L)
        assertEquals(0L, clock.delayUs(200_000L, 400_000L, 310_000L))
    }
}
