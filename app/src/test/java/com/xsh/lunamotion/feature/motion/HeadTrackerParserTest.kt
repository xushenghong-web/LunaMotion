// Kotlin guideline compliant (android-kotlin-standard)
@file:Suppress("MagicNumber")

package com.xsh.lunamotion.feature.motion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.roundToInt

/**
 * JVM tests for WF-1000XM5 real HID report descriptor decoding, unit exponent
 * sign handling, packed Input Report decoding, and rotation-vector → Yaw/Pitch
 * axis conventions.
 */
class HeadTrackerParserTest {

    @Test
    fun `FR-004 解析真实 WF-1000XM5 170B HID 描述符得到正确旋转矢量字段与负指数`() {
        val desc = requireNotNull(HeadTrackerParser.decodeHex(XM5_REAL_DESCRIPTOR_HEX))
        assertEquals(170, desc.size)

        val field = HeadTrackerParser.findRotationField(desc)
        assertNotNull("rotation vector field (0x0020:0x0544) should be found", field)
        val rot = requireNotNull(field)
        assertEquals(1, rot.reportId)
        assertEquals(0, rot.bitOffset)
        assertEquals(16, rot.bitSize)
        assertEquals(3, rot.reportCount)
        assertEquals(-32767, rot.logicalMin)
        assertEquals(32767, rot.logicalMax)
        assertEquals(-314159264, rot.physicalMin)
        assertEquals(314159265, rot.physicalMax)
        assertEquals(-8, rot.unitExponent)
    }

    @Test
    fun `FR-004 14B 输入报告正确跳过 ReportID 并换算右转为正、抬头为正`() {
        val desc = requireNotNull(HeadTrackerParser.decodeHex(XM5_REAL_DESCRIPTOR_HEX))
        val field = requireNotNull(HeadTrackerParser.findRotationField(desc))
        val resetField = requireNotNull(HeadTrackerParser.findResetCounterField(desc))
        assertEquals(96, resetField.bitOffset)
        assertEquals(8, resetField.bitSize)

        // Right turn 90 deg in Android Head Tracker frame = -PI/2 around +Z
        val rightTurnReport = buildXm5InputReport(rx = 0.0, ry = 0.0, rz = -PI / 2.0, resetCounter = 7)
        val rightPose = requireNotNull(HeadTrackerParser.decodeReport(rightTurnReport, field, resetField))
        assertEquals(90.0, rightPose.yawDeg, 0.15)
        assertEquals(0.0, rightPose.pitchDeg, 0.15)
        assertEquals(7, rightPose.resetCounter)

        // Left turn 45 deg = +PI/4 around +Z -> negative yawDeg
        val leftTurnReport = buildXm5InputReport(rx = 0.0, ry = 0.0, rz = PI / 4.0)
        val leftPose = requireNotNull(HeadTrackerParser.decodeReport(leftTurnReport, field))
        assertEquals(-45.0, leftPose.yawDeg, 0.15)
        assertEquals(0.0, leftPose.pitchDeg, 0.15)

        // Look up 30 deg = +PI/6 around +X -> positive pitchDeg
        val lookUpReport = buildXm5InputReport(rx = PI / 6.0, ry = 0.0, rz = 0.0)
        val upPose = requireNotNull(HeadTrackerParser.decodeReport(lookUpReport, field))
        assertEquals(0.0, upPose.yawDeg, 0.15)
        assertEquals(30.0, upPose.pitchDeg, 0.15)

        // Look down 20 deg = -PI/9 around +X -> negative pitchDeg
        val lookDownReport = buildXm5InputReport(rx = -PI / 9.0, ry = 0.0, rz = 0.0)
        val downPose = requireNotNull(HeadTrackerParser.decodeReport(lookDownReport, field))
        assertEquals(0.0, downPose.yawDeg, 0.15)
        assertEquals(-20.0, downPose.pitchDeg, 0.15)
    }

    @Test
    fun `FR-004 Helper 行协议正确解析 READY、DESC、REPORT 与 ERROR`() {
        val ready = HeadTrackerParser.parseLine("READY WF-1000XM5 #AndroidHeadTracker#1.0")
        assertTrue(ready is HeadTrackerParser.HelperMessage.Ready)
        ready as HeadTrackerParser.HelperMessage.Ready
        assertEquals("WF-1000XM5", ready.deviceName)
        assertEquals("#AndroidHeadTracker#1.0", ready.marker)

        val desc = HeadTrackerParser.parseLine("DESC $XM5_REAL_DESCRIPTOR_HEX")
        assertTrue(desc is HeadTrackerParser.HelperMessage.Descriptor)
        assertEquals(170, (desc as HeadTrackerParser.HelperMessage.Descriptor).bytes.size)

        val err = HeadTrackerParser.parseLine("ERROR no_head_tracker_hidraw")
        assertTrue(err is HeadTrackerParser.HelperMessage.Error)
        assertEquals("no_head_tracker_hidraw", (err as HeadTrackerParser.HelperMessage.Error).reason)
    }

    @Test
    fun `FR-004 耳塞斜戴带大滚转角时纯左右转头俯仰角零串扰`() {
        // Earbud seated in ear canal with fixed mount tilt (pitch=+25 deg, roll=-45 deg).
        // Pure horizontal head turn around world Z must change yaw 1:1 and keep pitch constant.
        val qPitch = axisAngleToQuat(Math.toRadians(25.0), 0.0, 0.0)
        val qRoll = axisAngleToQuat(0.0, Math.toRadians(-45.0), 0.0)
        val qMount = quatMul(qPitch, qRoll)
        val angles = listOf(-60.0, -30.0, 0.0, 30.0, 60.0)
        for (rightTurnDeg in angles) {
            val qWorld = quatMul(axisAngleToQuat(0.0, 0.0, -Math.toRadians(rightTurnDeg)), qMount)
            val rv = quatToAxisAngle(qWorld)
            val pose = HeadTrackerParser.rotationVectorToHeadPose(rv[0], rv[1], rv[2])
            assertEquals("yaw at $rightTurnDeg deg", rightTurnDeg, pose.yawDeg, 0.05)
            assertEquals("pitch must stay constant at $rightTurnDeg deg", 25.0, pose.pitchDeg, 0.05)
        }
    }

    @Test
    fun `FR-004 纯歪头 Roll 不影响方位角与俯仰角`() {
        val pose = HeadTrackerParser.rotationVectorToHeadPose(0.0, Math.toRadians(45.0), 0.0)
        assertEquals(0.0, pose.yawDeg, 0.05)
        assertEquals(0.0, pose.pitchDeg, 0.05)
    }

    @Test
    fun `FR-004 佩戴偏三度时低头到接近垂直不产生大幅偏航`() {
        val desc = requireNotNull(HeadTrackerParser.decodeHex(XM5_REAL_DESCRIPTOR_HEX))
        val field = requireNotNull(HeadTrackerParser.findRotationField(desc))
        val mount = axisAngleToQuat(0.0, 0.0, Math.toRadians(-3.0))
        val tracker = HeadTrackerParser.HeadingTracker()
        val engine = MotionEngine()
        val origin = MotionEngine.Pose(0.0, 0.0)
        var maximum = 0.0
        for (i in 0..120) {
            val pitch = -minOf(i, 89).toDouble()
            val rv = quatToAxisAngle(quatMul(axisAngleToQuat(Math.toRadians(pitch), 0.0, 0.0), mount))
            val report = buildXm5InputReport(rv[0], rv[1], rv[2])
            val pose = requireNotNull(HeadTrackerParser.decodeReport(report, field, tracker = tracker))
            val input = MotionEngine.Pose(pose.yawDeg, pose.pitchDeg)
            if (i == 0) engine.calibrate(0, input, origin)
            val command = engine.update((i + 1) * 40_000_000L, 0, input, 25.0)
            maximum = maxOf(maximum, kotlin.math.abs(command.yawDeg))
        }
        println("peak unwanted yaw = $maximum")
        assertTrue("unwanted yaw = $maximum", maximum < 2.0)
        assertEquals(-57.3, requireNotNull(engine.currentCommand()).pitchDeg, 0.4)
    }

    @Test
    fun `FR-019 俯仰越过正负九十度且回到平视时保持航向`() {
        for (sign in listOf(-1, 1)) {
            val tracker = HeadTrackerParser.HeadingTracker()
            for (i in 0..210) {
                val pitch = sign * minOf(i, 210 - i)
                val pose = track(tracker, 36.0, pitch.toDouble())
                assertEquals("pitch=$pitch", 36.0, pose.yawDeg, 0.01)
            }
        }
    }

    @Test
    fun `FR-019 大俯仰主动转头跨越正负一百八十度及硬件重置`() {
        for (pitch in listOf(-89.0, 89.0)) {
            val tracker = HeadTrackerParser.HeadingTracker()
            for (yaw in 150..210) {
                val pose = track(tracker, yaw.toDouble(), pitch)
                assertEquals(0.0, MotionEngine.shortestArc(pose.yawDeg - yaw), 0.01)
            }
            val reset = HeadTrackerParser.rotationVectorToHeadPose(0.0, 0.0, 0.0, tracker, resetCounter = 1)
            assertEquals(0.0, reset.yawDeg, 0.01)
        }
    }

    @Test
    fun `FR-019 残缺的旋转数据或清零计数不进入跟踪`() {
        val desc = requireNotNull(HeadTrackerParser.decodeHex(XM5_REAL_DESCRIPTOR_HEX))
        val field = requireNotNull(HeadTrackerParser.findRotationField(desc))
        val reset = requireNotNull(HeadTrackerParser.findResetCounterField(desc))
        val report = buildXm5InputReport(0.0, 0.0, 0.0)
        assertEquals(null, HeadTrackerParser.decodeReport(report.copyOf(6), field))
        assertEquals(null, HeadTrackerParser.decodeReport(report.copyOf(13), field, reset))
    }

    private fun track(
        tracker: HeadTrackerParser.HeadingTracker,
        yaw: Double,
        pitch: Double,
    ): HeadTrackerParser.HeadPose {
        val turn = axisAngleToQuat(0.0, 0.0, -Math.toRadians(yaw))
        val tilt = axisAngleToQuat(Math.toRadians(pitch), 0.0, 0.0)
        val rv = quatToAxisAngle(quatMul(turn, tilt))
        return HeadTrackerParser.rotationVectorToHeadPose(rv[0], rv[1], rv[2], tracker)
    }

    private fun axisAngleToQuat(vx: Double, vy: Double, vz: Double): DoubleArray {
        val ang = kotlin.math.sqrt(vx * vx + vy * vy + vz * vz)
        if (ang < 1e-12) return doubleArrayOf(1.0, 0.0, 0.0, 0.0)
        val s = kotlin.math.sin(ang * 0.5) / ang
        return doubleArrayOf(kotlin.math.cos(ang * 0.5), vx * s, vy * s, vz * s)
    }

    private fun quatMul(a: DoubleArray, b: DoubleArray): DoubleArray = doubleArrayOf(
        a[0] * b[0] - a[1] * b[1] - a[2] * b[2] - a[3] * b[3],
        a[0] * b[1] + a[1] * b[0] + a[2] * b[3] - a[3] * b[2],
        a[0] * b[2] - a[1] * b[3] + a[2] * b[0] + a[3] * b[1],
        a[0] * b[3] + a[1] * b[2] - a[2] * b[1] + a[3] * b[0],
    )

    private fun quatToAxisAngle(q: DoubleArray): DoubleArray {
        val sign = if (q[0] < 0.0) -1.0 else 1.0
        val w = (q[0] * sign).coerceIn(-1.0, 1.0)
        val half = kotlin.math.acos(w)
        val s = kotlin.math.sin(half)
        if (kotlin.math.abs(s) < 1e-12) return doubleArrayOf(0.0, 0.0, 0.0)
        val f = 2.0 * half / s * sign
        return doubleArrayOf(q[1] * f, q[2] * f, q[3] * f)
    }

    private fun buildXm5InputReport(rx: Double, ry: Double, rz: Double, resetCounter: Int = 0): ByteArray {
        val buf = ByteArray(14)
        buf[0] = 0x01 // Report ID 1
        putInt16Le(buf, 1, (rx / PI * 32767.0).roundToInt())
        putInt16Le(buf, 3, (ry / PI * 32767.0).roundToInt())
        putInt16Le(buf, 5, (rz / PI * 32767.0).roundToInt())
        buf[13] = (resetCounter and 0x7F).toByte()
        return buf
    }

    private fun putInt16Le(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value shr 8) and 0xFF).toByte()
    }

    private companion object {
        // Captured verbatim from OPPO Ace2 /sys/bus/hid/devices/0005:054C:0E63.0001/report_descriptor
        const val XM5_REAL_DESCRIPTOR_HEX =
            "052009e1a10185020a08031500257f75089517b1030a02031580257f75089510" +
                "b10385010a16031500250175019501a1020a40080a4108b100c00a1903150025" +
                "0175019501a1020a55080a5108b100c00a0e031500253f352845297506950166" +
                "0110550db1020a440516018026ff7f37604f46ed47a1b0b91255087510950381" +
                "020a450516018026ff7f35e0452055007510950381020a46051500257f350045" +
                "005500750895018102c0"
    }
}
