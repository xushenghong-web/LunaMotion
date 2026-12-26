// Kotlin guideline compliant (android-kotlin-standard)
@file:Suppress("MagicNumber")

package com.xsh.lunamotion.feature.motion

import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-Kotlin decoder for the `libhidtracker_helper.so` stdout line protocol
 * and Android Head Tracker rotation-vector → gimbal Yaw/Pitch conversion.
 *
 * Axis convention (Android Head Tracker right-handed frame, `R_world_from_head`):
 *  - X = right ear, Y = forward (nose), Z = world up.
 *  - Decomposes the world-space forward aim ray `R * (0, 1, 0)` in intrinsic
 *    Z-X-Y order (`Rz(yaw) * Rx(pitch) * Ry(roll)`):
 *      - right turn → positive yawDeg
 *      - look up    → positive pitchDeg
 *      - arbitrary mounting roll in the ear canal produces ZERO pitch coupling
 *        during pure horizontal head turns.
 */
object HeadTrackerParser {

    /** Parsed head orientation in degrees (LunaMotion user sign convention) plus hardware reset counter. */
    data class HeadPose(val yawDeg: Double, val pitchDeg: Double, val resetCounter: Int = 0)

    /** One parsed line from the native hidraw helper. */
    sealed interface HelperMessage {
        data class Ready(val deviceName: String, val marker: String) : HelperMessage
        data class Descriptor(val bytes: ByteArray) : HelperMessage
        data class Report(val bytes: ByteArray) : HelperMessage
        data class Error(val reason: String) : HelperMessage
        data object Ignored : HelperMessage
    }

    /** Parses a single trimmed line emitted by `libhidtracker_helper.so`. */
    fun parseLine(line: String): HelperMessage {
        val trimmed = line.trim()
        val firstSpace = trimmed.indexOf(' ')
        if (firstSpace <= 0) return HelperMessage.Ignored
        val tag = trimmed.substring(0, firstSpace)
        val payload = trimmed.substring(firstSpace + 1).trim()
        return when (tag) {
            "READY" -> {
                val parts = payload.split(' ', limit = 2)
                val name = parts.getOrElse(0) { "unknown" }
                val marker = parts.getOrElse(1) { "" }
                HelperMessage.Ready(name, marker)
            }
            "DESC" -> decodeHex(payload)?.let { HelperMessage.Descriptor(it) } ?: HelperMessage.Ignored
            "REPORT" -> decodeHex(payload)?.let { HelperMessage.Report(it) } ?: HelperMessage.Ignored
            "ERROR" -> HelperMessage.Error(payload)
            else -> HelperMessage.Ignored
        }
    }

    /** Locates the Android Head Tracker rotation-vector field (usage 0x0020:0x0544). */
    fun findRotationField(reportDescriptor: ByteArray): HidReportDescriptor.HidField? =
        HidReportDescriptor.parse(reportDescriptor).fields.firstOrNull {
            it.isInput && it.usagePage == SENSOR_PAGE && it.usage == USAGE_ROTATION
        }

    /** Locates the optional Android Head Tracker reset-counter field (usage 0x0020:0x0546). */
    fun findResetCounterField(reportDescriptor: ByteArray): HidReportDescriptor.HidField? =
        HidReportDescriptor.parse(reportDescriptor).fields.firstOrNull {
            it.isInput && it.usagePage == SENSOR_PAGE && it.usage == USAGE_RESET_COUNTER
        }

    /** Decodes a raw HID input report into [HeadPose], or null if mismatched/short. */
    @Suppress("ReturnCount") // guard chain: reportId / packed field length
    fun decodeReport(
        report: ByteArray,
        rotationField: HidReportDescriptor.HidField,
        resetCounterField: HidReportDescriptor.HidField? = null,
        tracker: HeadingTracker? = null,
    ): HeadPose? {
        if (rotationField.reportId != 0) {
            if (report.isEmpty() || (report[0].toInt() and 0xFF) != rotationField.reportId) {
                return null
            }
        }
        val values = HidReportDescriptor.decodePacked(report, rotationField)
        if (values.size < 3) return null
        val resetCounter = resetCounterField?.let { field ->
            HidReportDescriptor.decodePacked(report, field).firstOrNull()?.toInt() ?: return null
        } ?: 0
        return rotationVectorToHeadPose(values[0], values[1], values[2], tracker, resetCounter)
    }

    /**
     * One instance per HID session. Near vertical the projected nose vector
     * vanishes. Use the twist about world Z of qNow * inverse(qPrevious)
     * instead. A constant earbud mount cancels from that product. Blend back
     * to absolute heading near level to prevent long-term integration drift.
     */
    class HeadingTracker {
        private var last: Rotation? = null
        private var lastPose: HeadPose? = null

        internal fun update(q: Rotation, aim: HeadPose): HeadPose {
            val p = last
            val prev = lastPose
            last = q
            if (p == null || prev == null || aim.resetCounter != prev.resetCounter) {
                lastPose = aim
                return aim
            }
            val dz = q.z * p.w - q.w * p.z - q.x * p.y + q.y * p.x
            val dw = q.w * p.w + q.x * p.x + q.y * p.y + q.z * p.z
            val predicted = prev.yawDeg - Math.toDegrees(2.0 * atan2(dz, dw))
            val pitch = maxOf(abs(prev.pitchDeg), abs(aim.pitchDeg))
            val trust = ((40.0 - pitch) / 20.0).coerceIn(0.0, 1.0)
            val error = MotionEngine.shortestArc(aim.yawDeg - predicted)
            // A reversed projection after crossing the pole is not a real turn.
            val correction = if (abs(error) >= 90.0) 0.0 else trust * error.coerceIn(-1.0, 1.0)
            val pose = aim.copy(yawDeg = MotionEngine.wrap180(predicted + correction))
            lastPose = pose
            return pose
        }
    }

    internal data class Rotation(val w: Double, val x: Double, val y: Double, val z: Double)

    /**
     * Converts raw Android Head Tracker axis-angle rotation vector (radians)
     * into LunaMotion `(yawDeg, pitchDeg)` via proper right-handed Z-X-Y
     * decomposition of the forward aim vector `R * (0, 1, 0)`.
     *
     * Avoiding a reflection (`det = -1`) axis remap keeps world-vertical yaw
     * left-multiplied so earbud mounting roll never leaks into pitch when
     * panning left/right.
     */
    fun rotationVectorToHeadPose(
        vx: Double,
        vy: Double,
        vz: Double,
        tracker: HeadingTracker? = null,
        resetCounter: Int = 0,
    ): HeadPose {
        val angle = sqrt(vx * vx + vy * vy + vz * vz)
        val half = angle * 0.5
        val s = if (angle < EPSILON) 0.5 else sin(half) / angle
        val qw = cos(half)
        val qx = vx * s
        val qy = vy * s
        val qz = vz * s
        // Column 1 of R(q) = R * [0, 1, 0]^T = [-sin(yaw_ccw)*cos(pitch), cos(yaw_ccw)*cos(pitch), sin(pitch)]
        val r01 = 2.0 * (qx * qy - qw * qz)
        val r11 = 1.0 - 2.0 * (qx * qx + qz * qz)
        val r21 = (2.0 * (qy * qz + qw * qx)).coerceIn(-1.0, 1.0)
        // Right turn = -yaw_ccw -> atan2(r01, r11); look up -> asin(r21)
        val yawRad = atan2(r01, r11)
        val pitchRad = asin(r21)
        val aim = HeadPose(
            yawDeg = Math.toDegrees(yawRad),
            pitchDeg = Math.toDegrees(pitchRad),
            resetCounter = resetCounter,
        )
        return tracker?.update(Rotation(qw, qx, qy, qz), aim) ?: aim
    }

    /** Decodes an even-length hexadecimal string into bytes, or null on invalid input. */
    fun decodeHex(hex: String): ByteArray? {
        if (hex.isEmpty() || hex.length % 2 != 0) return null
        val out = ByteArray(hex.length / 2)
        var valid = true
        var i = 0
        while (i < out.size && valid) {
            val hi = hexDigit(hex[i * 2])
            val lo = hexDigit(hex[i * 2 + 1])
            if (hi < 0 || lo < 0) {
                valid = false
            } else {
                out[i] = ((hi shl 4) or lo).toByte()
            }
            i++
        }
        return if (valid) out else null
    }

    private fun hexDigit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    private const val SENSOR_PAGE = 0x20
    private const val USAGE_ROTATION = 0x0544
    private const val USAGE_RESET_COUNTER = 0x0546
    private const val EPSILON = 1e-12
}
