// Kotlin guideline compliant (android-kotlin-standard)
@file:Suppress("MagicNumber")

package com.xsh.lunamotion.feature.motion

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Virtual-time scheduler checks and first-command response for FR-020. */
@OptIn(ExperimentalCoroutinesApi::class)
class MotionResponseTest {
    @Test
    fun `FR-020 静置降频且运动打断等待但不超发`() = runTest {
        val speed = MutableStateFlow(0.0)
        awaitMotionFrame(speed, idle = true, spentMs = 0)
        assertEquals(200L, currentTime)
        launch {
            delay(48)
            speed.value = MotionEngine.IDLE_SPEED_DEG_PER_SEC
        }
        awaitMotionFrame(speed, idle = true, spentMs = 0)
        assertEquals(248L, currentTime)
        awaitMotionFrame(speed, idle = true, spentMs = 0)
        assertEquals(281L, currentTime)
        awaitMotionFrame(speed, idle = false, spentMs = 3)
        assertEquals(311L, currentTime)
    }

    @Test
    fun `FR-020 快速起动首帧跟随增强且长静止后不会大步跳转`() {
        val old = MotionEngine(movingTauSec = 0.05)
        val faster = MotionEngine()
        val baseline = step(old, 2.0, 33)
        val improved = step(faster, 2.0, 33)
        assertTrue("old=$baseline new=$improved", improved > baseline * 1.25)
        assertTrue(step(MotionEngine(), 60.0, 200) <= 3.41)
    }

    @Test
    fun `FR-019 云台在大俯仰时仍响应主动转头`() {
        val engine = MotionEngine()
        engine.update(1L, 0, MotionEngine.Pose(0.0, 86.0), 0.0)
        repeat(40) { i ->
            engine.update((i + 1) * 33_000_000L, 0, MotionEngine.Pose(30.0, 86.0), 40.0)
        }
        assertEquals(30.0, requireNotNull(engine.currentCommand()).yawDeg, 0.4)
    }

    private fun step(engine: MotionEngine, yaw: Double, ms: Long): Double {
        engine.update(1L, 0, MotionEngine.Pose(0.0, 0.0), 0.0)
        return engine.update(ms * 1_000_000L + 1, 0, MotionEngine.Pose(yaw, 0.0), 60.0).yawDeg
    }
}
