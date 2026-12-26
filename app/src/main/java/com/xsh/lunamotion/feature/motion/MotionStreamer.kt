// Kotlin guideline compliant (android-kotlin-standard)
@file:Suppress("MagicNumber")

package com.xsh.lunamotion.feature.motion
import com.xsh.lunamotion.core.device.MotionLink
import com.xsh.lunamotion.core.log.L
import com.xsh.lunamotion.core.log.LinkMetrics
import com.xsh.lunamotion.core.protocol.GimbalAngle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToInt

private const val FRAME_INTERVAL_MS = 33L
private const val IDLE_INTERVAL_MS = 200L

/** Maintain the SET_ANGLE rate ceiling, then wake on motion instead of polling only at 5 Hz. */
internal suspend fun awaitMotionFrame(speed: StateFlow<Double>, idle: Boolean, spentMs: Long) {
    val delayMs = (FRAME_INTERVAL_MS - spentMs).coerceAtLeast(1)
    delay(delayMs)
    val remaining = IDLE_INTERVAL_MS - spentMs - delayMs
    if (idle && remaining > 0) {
        withTimeoutOrNull(remaining) {
            speed.first { it >= MotionEngine.IDLE_SPEED_DEG_PER_SEC }
        }
    }
}

/**
 * Streams SET_ANGLE at 30 Hz (FR-004) from the selected attitude source
 * (二期共识 #3: headphones first, phone fallback). Also owns calibration and
 * the idle downshift: while the dead-zone holds (engine.isIdle) the loop drops
 * to IDLE_INTERVAL_MS so a resting source does not spam the camera.
 */
class MotionStreamer(
    private val scope: CoroutineScope,
    private val link: MotionLink,
    private val phoneSource: AttitudeProvider,
    private val headTrackerSource: AttitudeProvider,
    private val tapMonitor: HeadsetMediaButtonMonitor? = null,
) {
    private val engine = MotionEngine()
    private var streamJob: Job? = null

    /** Label of the source currently in use ("耳机" / "手机"). */
    @Volatile
    var activeSourceLabel: String = phoneSource.label
        private set

    /** Gimbal pose that reads as ZERO in the UI (set at calibration/rebind). */
    @Volatile
    var homeYawDeg: Double = 0.0
        private set

    @Volatile
    var homePitchDeg: Double = 0.0
        private set

    @Volatile
    private var paused = false

    // Each resume, connection or sensor switch needs its own camera readback.
    private var revision = 0L
    private var bound = -1L
    private var tracking = true

    /** Stop angle output without stopping the headset supervisor or capture gestures. */
    @Synchronized
    fun setTracking(enabled: Boolean) {
        tracking = enabled
        revision++
    }

    @Synchronized
    private fun invalidatePose() {
        revision++
    }

    /**
     * Suspends command streaming and sensor sampling while the gimbal
     * recenters and the bias window runs. Without this the 30 Hz loop keeps
     * pushing the OLD offset target, yanking the gimbal away from center
     * between BACK_CENTER and the rebind.
     */
    @Synchronized
    fun pauseForRebind() {
        revision++
        paused = true
        tapMonitor?.setPaused(true)
        if (activeSourceLabel == phoneSource.label) {
            phoneSource.stop()
        }
        L.i(TAG, "stream paused for rebind")
    }

    /** Resumes streaming; the next frame snaps to the rebound zero point. */
    fun resumeFromRebind() {
        if (activeSourceLabel == phoneSource.label) {
            phoneSource.start()
        }
        paused = false
        tapMonitor?.setPaused(activeSourceLabel != headTrackerSource.label)
        L.i(TAG, "stream resumed")
    }

    /** Runs the stationary bias window (call while paused, phone held still). */
    fun runBiasWindow() {
        val provider = selectProvider()
        provider.recalibrateBias()
    }

    /** Pre-warms both attitude sources BEFORE the connection flow finishes
     *  (phone bias window + headset HID supervisor), so streaming starts
     *  immediately on P2 entry and catches headset reconnects automatically. */
    fun warmUpSources() {
        headTrackerSource.start()
        phoneSource.start()
        phoneSource.recalibrateBias()
    }

    fun start() {
        if (streamJob?.isActive == true) return
        // Always run the head-tracker supervisor so taking the earbuds off
        // and putting them back on automatically hot-switches back to headset.
        headTrackerSource.start()
        if (!headTrackerSource.isAvailable) {
            phoneSource.start()
        }
        tapMonitor?.setPaused(!headTrackerSource.isAvailable)
        tapMonitor?.start()
        invalidatePose()
        link.sourceChanged(selectProvider().label)
        streamJob = scope.launch {
            delay(initialWarmupDelayMs())
            var lastFrame = System.nanoTime()
            var lastLog = 0L
            while (isActive) {
                val provider = selectProvider()
                val token = readyRevision(provider)
                if (token == null) {
                    delay(50)
                    lastFrame = System.nanoTime()
                    continue
                }
                val now = System.nanoTime()
                if (!engine.isIdle) LinkMetrics.motionFrame(now - lastFrame)
                val frameDtMs = (now - lastFrame) / NANOS_PER_MS
                lastFrame = now
                val attitude = provider.attitude.value
                val rawSpeed = provider.rawSpeedDegPerSec.value
                val command = engine.update(
                    now, attitude.rotation,
                    MotionEngine.Pose(attitude.yawDeg, attitude.pitchDeg),
                    rawSpeed,
                )
                synchronized(this@MotionStreamer) {
                    if (tracking && !paused && revision == token && isActive) {
                        link.setAngle(command.pitchDeg.toFloat(), command.yawDeg.toFloat())
                    }
                }
                if (now - lastLog >= LOG_INTERVAL_NS) {
                    lastLog = now
                    L.d(
                        TAG,
                        "att yaw=${tenths(attitude.yawDeg)} pitch=${tenths(attitude.pitchDeg)} " +
                            "raw=${tenths(rawSpeed)} idle=${engine.isIdle} cmd yaw=${tenths(command.yawDeg)} " +
                            "pitch=${tenths(command.pitchDeg)} interval=${frameDtMs}ms",
                    )
                }
                val spentMs = (System.nanoTime() - now) / NANOS_PER_MS
                awaitMotionFrame(provider.rawSpeedDegPerSec, engine.isIdle, spentMs)
            }
        }
        L.i(TAG, "motion stream started (30Hz, source=$activeSourceLabel)")
    }

    fun stop() {
        streamJob?.cancel()
        invalidatePose()
        streamJob = null
        tapMonitor?.stop()
        phoneSource.stop()
        headTrackerSource.stop()
        L.i(TAG, "motion stream stopped")
    }

    /** FR-006/FR-009: rebind the offset so "phone now == gimbal at [pose]".
     *  Called after the gimbal settles and the user holds still — the ideal
     *  moment to also re-capture gyro bias. */
    @Synchronized
    fun rebind(pose: GimbalAngle) {
        val provider = selectProvider()
        val att = provider.attitude.value
        calibrateOnSource(pose, provider)
        bound = revision
        L.i(
            TAG,
            "rebind: gimbal yaw=" + "%.1f".format(pose.yaw) + " pitch=" + "%.1f".format(pose.pitch) +
                " mirrored=${engine.isYawMirrored}" +
                " | phone yaw=" + "%.1f".format(att.yawDeg) + " pitch=" + "%.1f".format(att.pitchDeg),
        )
    }

    /** Picks headphones when live, falling back to phone IMU while keeping
     *  the headset supervisor alive for seamless re-attach on wear. */
    private fun selectProvider(): AttitudeProvider {
        if (headTrackerSource.isAvailable) {
            if (activeSourceLabel != headTrackerSource.label) {
                L.i(TAG, "attitude source -> headphones")
                phoneSource.stop()
                headTrackerSource.start()
                activeSourceLabel = headTrackerSource.label
                link.sourceChanged(activeSourceLabel)
                tapMonitor?.setPaused(paused)
                invalidatePose()
            }
            return headTrackerSource
        }
        if (activeSourceLabel != phoneSource.label) {
            L.i(TAG, "attitude source -> phone (head tracker absent)")
            phoneSource.start()
            activeSourceLabel = phoneSource.label
            link.sourceChanged(activeSourceLabel)
            tapMonitor?.setPaused(true)
            invalidatePose()
        }
        return phoneSource
    }

    /** Never fall back to a guessed pose. A delayed reply cannot re-enable a paused stream. */
    private suspend fun readyRevision(provider: AttitudeProvider): Long? {
        val token = synchronized(this) {
            revision.takeIf { tracking && !paused }
        }
        if (token == null || synchronized(this) { bound == token }) return token
        return bindCurrentPose(provider, token)
    }

    private suspend fun bindCurrentPose(provider: AttitudeProvider, token: Long): Long? {
        val pose = link.getAngle()
        if (pose == null) {
            delay(IDLE_INTERVAL_MS)
            return null
        }
        return synchronized(this) {
            if (token != revision || provider !== selectProvider()) return@synchronized null
            calibrateOnSource(pose, provider)
            bound = token
            L.i(
                TAG,
                "bound source=${provider.label} yaw=${pose.yaw} pitch=${pose.pitch} mirrored=${engine.isYawMirrored}",
            )
            token
        }
    }

    private fun calibrateOnSource(pose: GimbalAngle, provider: AttitudeProvider) {
        val attitude = provider.attitude.value
        engine.calibrate(
            attitude.rotation,
            MotionEngine.Pose(attitude.yawDeg, attitude.pitchDeg),
            MotionEngine.Pose(pose.yaw.toDouble(), pose.pitch.toDouble()),
        )
        homeYawDeg = pose.yaw.toDouble()
        homePitchDeg = pose.pitch.toDouble()
    }

    private fun initialWarmupDelayMs(): Long = if (headTrackerSource.isAvailable) {
        HEADSET_START_SETTLE_MS
    } else {
        phoneSource.warmupMs + WARMUP_MARGIN_MS
    }

    private companion object {
        const val TAG = "MotionStreamer"
        const val NANOS_PER_MS = 1_000_000L

        fun tenths(value: Double): Double = (value * 10).roundToInt() / 10.0

        const val LOG_INTERVAL_NS = 250_000_000L
        const val WARMUP_MARGIN_MS = 300L
        const val HEADSET_START_SETTLE_MS = 100L
    }
}
