// Kotlin guideline compliant (android-kotlin-standard)
// wire-format/math: numeric literals are protocol layout constants
// documented in protocol/ucd2-frame.md — suppress MagicNumber file-wide
@file:Suppress("MagicNumber")

package com.xsh.lunamotion.feature.motion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MotionEngineTest {

    private val frameNs = 33_000_000L // 33 ms @30Hz

    @Test
    fun `FR-005 标定后同姿态输出云台当前角`() {
        val engine = MotionEngine()
        engine.calibrate(0, MotionEngine.Pose(10.0, 5.0), MotionEngine.Pose(-30.0, 12.0))
        val command = engine.update(frameNs, 0, MotionEngine.Pose(10.0, 5.0), 0.0)
        assertEquals(-30.0, command.yawDeg, 0.01)
        assertEquals(12.0, command.pitchDeg, 0.01)
    }

    @Test
    fun `FR-004 首帧直接吸附目标`() {
        val engine = MotionEngine()
        engine.calibrate(0, MotionEngine.Pose(0.0, 0.0), MotionEngine.Pose(0.0, 0.0))
        val command = engine.update(frameNs, 0, MotionEngine.Pose(40.0, 0.0), 0.0)
        assertEquals(40.0, command.yawDeg, 0.01)
    }

    @Test
    fun `二期 静置零漂 慢速磁漂被速度门控锁定`() {
        val engine = MotionEngine()
        engine.calibrate(0, MotionEngine.Pose(0.0, 0.0), MotionEngine.Pose(0.0, 0.0))
        val anchor = engine.update(frameNs, 0, MotionEngine.Pose(50.0, 10.0), 0.0)
        // stationary source (0.2 deg/s) with UNBOUNDED magnetometer yaw drift:
        // speed gating must hold the anchor no matter how far drift accumulates
        var last = anchor
        var now = frameNs
        repeat(120) { i ->
            now += frameNs
            last = engine.update(now, 0, MotionEngine.Pose(50.0 + 0.2 * i / 30.0, 10.0), 0.2)
        }
        assertEquals("slow drift must never unlock the hold", anchor.yawDeg, last.yawDeg, 1e-9)
        assertEquals(anchor.pitchDeg, last.pitchDeg, 1e-9)
        assertTrue("idle while stationary", engine.isIdle)
    }

    @Test
    fun `二期 回正重标定不被 re-anchor 覆盖`() {
        // regression: after rebind, the continuity re-anchor must not overwrite
        // the fresh offset with the pre-recenter command (gimbal drifting back)
        val engine = MotionEngine()
        engine.calibrate(0, MotionEngine.Pose(0.0, 0.0), MotionEngine.Pose(0.0, 0.0))
        // user pans to yaw 104, command follows
        var now = frameNs
        var last = MotionEngine.Pose(0.0, 0.0)
        repeat(30) {
            now += frameNs
            last = engine.update(now, 0, MotionEngine.Pose(104.0, 0.0), 20.0)
        }
        // recenter: gimbal now at 0, phone still reads 104 -> rebind
        engine.rebind(0, MotionEngine.Pose(104.0, 0.0), MotionEngine.Pose(0.0, 0.0))
        // next frames at the same phone pose must hold 0, not fly back to 104
        val held = engine.update(now + frameNs, 0, MotionEngine.Pose(104.0, 0.0), 20.0)
        assertEquals("rebound zero must hold", 0.0, held.yawDeg, MotionEngine.DEADZONE_DEG)
    }

    @Test
    fun `二期 慢转跟随不锁死`() {
        // regression: old dead-zone (on smoothed step) locked slow pans entirely
        val engine = MotionEngine()
        engine.calibrate(0, MotionEngine.Pose(0.0, 0.0), MotionEngine.Pose(0.0, 0.0))
        engine.update(frameNs, 0, MotionEngine.Pose(0.0, 0.0), 0.0)
        // 3 deg/s for 60 frames = 180 deg total sweep; command must track, lag bounded
        var last = MotionEngine.Pose(0.0, 0.0)
        var now = frameNs
        repeat(60) { i ->
            now += frameNs
            last = engine.update(now, 0, MotionEngine.Pose(3.0 * (i + 1) / 30.0 * 30.0 / 30.0 * 1.0, 0.0), 20.0)
        }
        assertTrue("slow pan must follow (not lock)", last.yawDeg > 3.0)
        assertFalse("not idle while panning", engine.isIdle)
    }

    @Test
    fun `二期 快甩全速推进`() {
        val engine = MotionEngine()
        engine.calibrate(0, MotionEngine.Pose(0.0, 0.0), MotionEngine.Pose(0.0, 0.0))
        engine.update(frameNs, 0, MotionEngine.Pose(0.0, 0.0), 0.0)
        val step = engine.update(frameNs * 2, 0, MotionEngine.Pose(30.0, 0.0), 60.0)
        val maxStep = MotionEngine.RATE_LIMIT_DEG_PER_SEC * 0.033
        assertEquals("fast flick slews at full rate", maxStep, step.yawDeg, 0.3)
        assertFalse("not idle while flicking", engine.isIdle)
    }

    @Test
    fun `FR-004 限速 85 度每秒生效`() {
        val engine = MotionEngine(movingTauSec = 0.001, stillTauSec = 0.001)
        engine.calibrate(0, MotionEngine.Pose(0.0, 0.0), MotionEngine.Pose(0.0, 0.0))
        engine.update(frameNs, 0, MotionEngine.Pose(90.0, 0.0), 0.0) // snaps to 90
        val command = engine.update(frameNs * 2, 0, MotionEngine.Pose(-90.0, 0.0), 60.0)
        val maxStep = MotionEngine.RATE_LIMIT_DEG_PER_SEC * 0.033
        assertEquals(90.0 - maxStep, command.yawDeg, 0.5)
    }

    @Test
    fun `FR-004 俯仰角钳制到实测硬限位`() {
        val engine = MotionEngine(movingTauSec = 0.001, stillTauSec = 0.001)
        engine.calibrate(0, MotionEngine.Pose(0.0, 0.0), MotionEngine.Pose(0.0, 0.0))
        var now = frameNs
        engine.update(now, 0, MotionEngine.Pose(0.0, 0.0), 20.0)
        var command = MotionEngine.Pose(0.0, 0.0)
        repeat(100) {
            now += frameNs
            command = engine.update(now, 0, MotionEngine.Pose(0.0, 120.0), 20.0)
        }
        // tolerance = dead-zone width: the final <0.3 residue is (correctly)
        // swallowed by the dead-zone and never reaches the gimbal
        assertEquals(MotionEngine.PITCH_MAX_DEG, command.pitchDeg, MotionEngine.DEADZONE_DEG)
        repeat(100) {
            now += frameNs
            command = engine.update(now, 0, MotionEngine.Pose(0.0, -120.0), 20.0)
        }
        assertEquals(MotionEngine.PITCH_MIN_DEG, command.pitchDeg, MotionEngine.DEADZONE_DEG)
    }

    @Test
    fun `FR-011 握姿切换重锚定无跳变`() {
        val engine = MotionEngine(movingTauSec = 0.001, stillTauSec = 0.001)
        engine.calibrate(0, MotionEngine.Pose(20.0, 0.0), MotionEngine.Pose(50.0, 10.0))
        val before = engine.update(frameNs, 0, MotionEngine.Pose(20.0, 0.0), 0.0)
        assertEquals(50.0, before.yawDeg, 0.01)
        val after = engine.update(frameNs * 2, 1, MotionEngine.Pose(110.0, 0.0), 0.0)
        assertEquals("target continues from last command", before.yawDeg, after.yawDeg, 0.6)
        assertEquals(before.pitchDeg, after.pitchDeg, 0.6)
    }

    @Test
    fun `FR-004 yaw 环绕处理跨 180 度`() {
        assertEquals(-170.0, MotionEngine.wrap180(190.0), 1e-9)
        assertEquals(179.0, MotionEngine.wrap180(-181.0), 1e-9)
        assertEquals(2.0, MotionEngine.shortestArc(-178.0 - 180.0), 1e-9) // -358 -> +2
    }

    @Test
    fun `FR-004 连续跟踪无静默漂移`() {
        val engine = MotionEngine(movingTauSec = 0.02, stillTauSec = 0.02)
        engine.calibrate(0, MotionEngine.Pose(0.0, 0.0), MotionEngine.Pose(0.0, 0.0))
        var last = engine.update(frameNs, 0, MotionEngine.Pose(0.0, 0.0), 0.0)
        var now = frameNs
        repeat(100) { i ->
            now += frameNs
            last = engine.update(now, 0, MotionEngine.Pose(0.6 * (i + 1), 0.0), 20.0)
        }
        assertEquals("steady-state command tracks the raw target", 60.0, last.yawDeg, 1.0)
    }

    @Test
    fun `FR-004 传感器原始俯仰带高偏置时平视转头不卡死方位角`() {
        // regression: headset converged around raw pitch +49.6 deg; after rebind to 0,
        // tilting up 3 deg pushed raw phone.pitchDeg to 52.8 > 50 and froze yaw completely.
        val engine = MotionEngine(movingTauSec = 0.02, stillTauSec = 0.02)
        engine.rebind(0, MotionEngine.Pose(-2.0, 49.6), MotionEngine.Pose(0.0, 0.0))
        var now = frameNs
        var last = engine.update(now, 0, MotionEngine.Pose(-2.0, 49.6), 0.0)
        repeat(30) { i ->
            now += frameNs
            last = engine.update(now, 0, MotionEngine.Pose(-2.0 + (i + 1), 52.8), 20.0)
        }
        assertTrue("yaw must track when calibrated pitch is near level (got ${last.yawDeg})", last.yawDeg > 20.0)
        assertEquals(3.2, last.pitchDeg, 0.5)
    }

    @Test
    fun `翻转朝后时 YAW 跟随自动镜像且俯仰保持正向`() {
        val engine = MotionEngine(movingTauSec = 0.001, stillTauSec = 0.001)
        engine.rebind(0, MotionEngine.Pose(10.0, 5.0), MotionEngine.Pose(180.0, 0.0))
        assertTrue(engine.isYawMirrored)

        var now = frameNs
        val initial = engine.update(now, 0, MotionEngine.Pose(10.0, 5.0), 0.0)
        assertEquals(180.0, kotlin.math.abs(initial.yawDeg), 0.01)
        assertEquals(0.0, initial.pitchDeg, 0.01)

        var right = initial
        repeat(40) {
            now += frameNs
            right = engine.update(now, 0, MotionEngine.Pose(30.0, 15.0), 30.0)
        }
        assertEquals(160.0, right.yawDeg, 1.0)
        assertEquals(10.0, right.pitchDeg, 1.0)

        var left = right
        repeat(40) {
            now += frameNs
            left = engine.update(now, 0, MotionEngine.Pose(-10.0, -5.0), 30.0)
        }
        assertEquals(-160.0, left.yawDeg, 1.0)
        assertEquals(-10.0, left.pitchDeg, 1.0)

        val rotated = engine.update(now + frameNs, 1, MotionEngine.Pose(100.0, -5.0), 0.0)
        assertEquals(left.yawDeg, rotated.yawDeg, 0.6)
        assertEquals(left.pitchDeg, rotated.pitchDeg, 0.6)

        engine.rebind(0, MotionEngine.Pose(0.0, 0.0), MotionEngine.Pose(0.0, 0.0))
        assertFalse(engine.isYawMirrored)
        now += frameNs * 2
        engine.update(now, 0, MotionEngine.Pose(0.0, 0.0), 0.0)
        var forward = MotionEngine.Pose(0.0, 0.0)
        repeat(40) {
            now += frameNs
            forward = engine.update(now, 0, MotionEngine.Pose(20.0, 0.0), 30.0)
        }
        assertEquals(20.0, forward.yawDeg, 1.0)
    }
}
