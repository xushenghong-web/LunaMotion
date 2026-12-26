// Kotlin guideline compliant (android-kotlin-standard)
@file:Suppress("MagicNumber")

package com.xsh.lunamotion.feature.motion

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.view.Surface
import com.xsh.lunamotion.core.log.L
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.hypot

/**
 * Sony headphone IMU via Classic Bluetooth HID (`/dev/hidraw*`) with
 * automatic reconnect across ear-removal / Bluetooth HID drops.
 *
 * Lifecycle contract:
 *  - [start] launches a persistent background supervisor thread that owns
 *    `libhidtracker_helper.so` and retries automatically when the headset
 *    briefly drops or is taken off and put back on.
 *  - [isAvailable] is true ONLY while the HID stream is actively connected
 *    (or within the short transient grace window), so [MotionStreamer] never
 *    oscillates between phone and headset when the headset is absent.
 *  - When `/dev/hidraw*` disappears while a compatible headset is bonded, the
 *    supervisor periodically invokes [HidHostReconnectCli] via root
 *    `app_process` to re-attach Android's `BluetoothHidHost` profile.
 */
class HeadTrackerSource(context: Context) : AttitudeProvider {

    private val appContext = context.applicationContext
    private val bluetoothManager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val helperFile = File(appContext.applicationInfo.nativeLibraryDir, HELPER_BINARY_NAME)
    private val apkSourcePath = appContext.applicationInfo.sourceDir

    private val mutableAttitude = MutableStateFlow(AttitudeSource.Attitude(0.0, 0.0, Surface.ROTATION_0))
    override val attitude: StateFlow<AttitudeSource.Attitude> = mutableAttitude.asStateFlow()

    private val mutableRawSpeed = MutableStateFlow(0.0)
    override val rawSpeedDegPerSec: StateFlow<Double> = mutableRawSpeed.asStateFlow()

    private val supervisorRunning = AtomicBoolean(false)
    private val spatialPropChecked = AtomicBoolean(false)

    @Volatile
    private var streamLive: Boolean = false

    @Volatile
    private var graceUntilNanos: Long = 0L

    @Volatile
    private var helperProcess: Process? = null

    @Volatile
    private var supervisorThread: Thread? = null

    @Volatile
    private var rotationField: HidReportDescriptor.HidField? = null

    @Volatile
    private var resetCounterField: HidReportDescriptor.HidField? = null

    private var lastPacketNanos: Long = 0L
    private var heading = HeadTrackerParser.HeadingTracker()
    private var windowStartNs = 0L
    private var windowSamples = 0
    private var solveTimeNs = 0L
    private var hasSample: Boolean = false
    private var lastResetCounter: Int = -1
    private var baseYawOffsetDeg: Double = 0.0
    private var basePitchOffsetDeg: Double = 0.0
    private var smoothedSpeedDegPerSec: Double = 0.0
    private var lastHidReconnectNanos: Long = 0L

    /**
     * True only while the HID stream is actively delivering samples (or inside
     * the brief drop-recovery grace window). Never flips true blindly when
     * `/dev/hidraw*` is absent, preventing periodic phone-IMU reset loops.
     */
    override val isAvailable: Boolean
        get() = streamLive || (supervisorRunning.get() && System.nanoTime() < graceUntilNanos)

    override val label: String get() = "耳机"

    /** Headset reports fused orientation directly — no bias warm-up needed. */
    override val warmupMs: Long get() = 0L

    override fun recalibrateBias() = Unit

    override fun start() {
        if (!supervisorRunning.compareAndSet(false, true)) return
        if (!helperFile.isFile) {
            L.w(TAG, "native helper missing at ${helperFile.absolutePath}")
            supervisorRunning.set(false)
            return
        }
        val worker = Thread({ runSupervisorLoop() }, READER_THREAD_NAME).apply { isDaemon = true }
        supervisorThread = worker
        worker.start()
        L.i(TAG, "HID head tracker supervisor started")
    }

    override fun stop() {
        supervisorRunning.set(false)
        streamLive = false
        graceUntilNanos = 0L
        shutdownProcess()
        supervisorThread?.interrupt()
        supervisorThread = null
        resetSampleState()
    }

    private fun resetSampleState() {
        heading = HeadTrackerParser.HeadingTracker()
        rotationField = null
        resetCounterField = null
        lastPacketNanos = 0L
        hasSample = false
        lastResetCounter = -1
        smoothedSpeedDegPerSec = 0.0
    }

    private fun findBondedHeadset(): BluetoothDevice? {
        val adapter = bluetoothManager.adapter
        return if (adapter == null || !adapter.isEnabled) {
            null
        } else {
            try {
                adapter.bondedDevices.orEmpty().firstOrNull { device ->
                    val upper = device.name?.uppercase().orEmpty()
                    HEADSET_NAME_HINTS.any { hint -> upper.contains(hint) }
                }
            } catch (error: SecurityException) {
                L.w(TAG, "BLUETOOTH_CONNECT missing while checking bonded headsets: ${error.message}")
                null
            }
        }
    }

    private fun ensureSpatialAudioProperty() {
        if (!spatialPropChecked.compareAndSet(false, true)) return
        runRootCommand(SPATIAL_PROP_CMD, PROP_CMD_TIMEOUT_MS, "resetprop")
        L.i(TAG, "ensured persist.bluetooth.spatial_audio_support=true")
    }

    /** Returns true when a reconnect was actually dispatched this cycle. */
    private fun maybeTriggerHidHostReconnect(): Boolean {
        val now = System.nanoTime()
        val headset = if (now - lastHidReconnectNanos >= HID_RECONNECT_INTERVAL_NS) {
            findBondedHeadset()
        } else {
            null
        }
        return if (headset == null) {
            false
        } else {
            lastHidReconnectNanos = now
            val cliClass = HidHostReconnectCli::class.java.name
            val cmd = "CLASSPATH=$apkSourcePath /system/bin/app_process / $cliClass ${headset.address}"
            L.i(TAG, "requesting BluetoothHidHost reconnect for ${headset.address}")
            runRootCommand(cmd, HID_RECONNECT_TIMEOUT_MS, "hid-reconnect")
            true
        }
    }

    private fun runRootCommand(command: String, timeoutMs: Long, label: String) {
        try {
            val proc = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()
            val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            val output = readLimitedOutput(proc)
            if (!finished) {
                proc.destroy()
                L.w(TAG, "su $label timed out after ${timeoutMs}ms: $output")
            } else {
                val exitCode = proc.exitValue()
                if (exitCode == 0) {
                    L.d(TAG, "su $label ok")
                } else {
                    L.w(TAG, "su $label exited $exitCode: $output")
                }
            }
        } catch (error: IOException) {
            L.w(TAG, "su $label failed: ${error.message}")
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            L.d(TAG, "su $label interrupted: ${error.message}")
        }
    }

    private fun readLimitedOutput(proc: Process): String = try {
        val stream = proc.inputStream
        val available = stream.available().coerceAtMost(MAX_CMD_OUTPUT_BYTES)
        if (available <= 0) {
            ""
        } else {
            val buf = ByteArray(available)
            val n = stream.read(buf)
            if (n > 0) String(buf, 0, n, Charsets.UTF_8).trim() else ""
        }
    } catch (_: IOException) {
        ""
    }

    private fun runSupervisorLoop() {
        ensureSpatialAudioProperty()
        var fastRetriesLeft = 0
        while (supervisorRunning.get()) {
            val wasLive = runSingleHelperSession()
            if (!supervisorRunning.get()) break
            if (wasLive) {
                // Headset was streaming and just dropped (transient glitch or
                // ear removal): keep grace window briefly and retry rapidly so
                // 0.4 s auto-reconnections are caught before Sony's 2.8 s idle
                // HID sleep timeout.
                graceUntilNanos = System.nanoTime() + TRANSIENT_GRACE_NS
                fastRetriesLeft = FAST_RETRY_COUNT
            }
            if (fastRetriesLeft > 0) {
                fastRetriesLeft--
                sleepQuietly(FAST_RETRY_DELAY_MS)
            } else {
                streamLive = false
                graceUntilNanos = 0L
                val reconnected = maybeTriggerHidHostReconnect()
                if (reconnected) {
                    // Poll every 500 ms for ~2 s after HID connect so /dev/hidraw0
                    // is opened well before Sony's 2.8 s idle HID disconnect timeout.
                    fastRetriesLeft = POST_RECONNECT_RETRY_COUNT
                    sleepQuietly(FAST_RETRY_DELAY_MS)
                } else {
                    sleepQuietly(ABSENT_POLL_DELAY_MS)
                }
            }
        }
        streamLive = false
        graceUntilNanos = 0L
    }

    /** Runs one helper process session; returns true if valid samples were received. */
    private fun runSingleHelperSession(): Boolean {
        resetSampleState()
        val process = startHelperProcess() ?: return false
        helperProcess = process
        var receivedValidStream = false
        try {
            BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).use { reader ->
                receivedValidStream = drainReader(reader)
            }
        } catch (error: IOException) {
            if (supervisorRunning.get()) {
                L.w(TAG, "helper stream IO error: ${error.message}")
            }
        } finally {
            shutdownProcess()
            streamLive = false
        }
        return receivedValidStream
    }

    private fun drainReader(reader: BufferedReader): Boolean {
        var sawStream = false
        var keepGoing = true
        var line = reader.readLine()
        while (supervisorRunning.get() && line != null && keepGoing) {
            val outcome = handleHelperLine(line)
            if (outcome == LineOutcome.STREAMING) {
                sawStream = true
            } else if (outcome == LineOutcome.FATAL) {
                keepGoing = false
            }
            if (keepGoing) {
                line = reader.readLine()
            }
        }
        return sawStream
    }

    private fun startHelperProcess(): Process? = try {
        ProcessBuilder("su", "-c", helperFile.absolutePath)
            .redirectErrorStream(true)
            .start()
    } catch (error: IOException) {
        L.w(TAG, "failed to launch su helper: ${error.message}")
        null
    }

    private enum class LineOutcome { CONTINUE, STREAMING, FATAL }

    @Suppress("ReturnCount") // explicit per-message-type handling
    private fun handleHelperLine(line: String): LineOutcome = when (val msg = HeadTrackerParser.parseLine(line)) {
        is HeadTrackerParser.HelperMessage.Ready -> {
            L.i(TAG, "connected HID head tracker: ${msg.deviceName} (${msg.marker})")
            LineOutcome.CONTINUE
        }
        is HeadTrackerParser.HelperMessage.Descriptor -> {
            val field = HeadTrackerParser.findRotationField(msg.bytes)
            if (field == null) {
                L.w(TAG, "rotation vector field (0x0020:0x0544) missing in descriptor")
                LineOutcome.FATAL
            } else {
                rotationField = field
                resetCounterField = HeadTrackerParser.findResetCounterField(msg.bytes)
                L.i(
                    TAG,
                    "descriptor parsed: reportId=${field.reportId} bits=${field.bitSize}x${field.reportCount} " +
                        "exp=${field.unitExponent}",
                )
                LineOutcome.CONTINUE
            }
        }
        is HeadTrackerParser.HelperMessage.Report -> {
            if (onInputReport(msg.bytes)) {
                streamLive = true
                graceUntilNanos = 0L
                LineOutcome.STREAMING
            } else {
                LineOutcome.CONTINUE
            }
        }
        is HeadTrackerParser.HelperMessage.Error -> {
            if (msg.reason != "no_head_tracker_hidraw") {
                L.w(TAG, "helper error: ${msg.reason}")
            }
            LineOutcome.FATAL
        }
        HeadTrackerParser.HelperMessage.Ignored -> {
            if (line.isNotBlank()) L.d(TAG, "helper: $line")
            LineOutcome.CONTINUE
        }
    }

    private fun onInputReport(report: ByteArray): Boolean {
        val now = System.nanoTime()
        val rawPose = rotationField?.let {
            HeadTrackerParser.decodeReport(report, it, resetCounterField, heading)
        } ?: return false
        val prev = mutableAttitude.value
        val frameReset = !hasSample || rawPose.resetCounter != lastResetCounter
        if (frameReset) {
            windowStartNs = now
            windowSamples = 0
            solveTimeNs = 0L
            baseYawOffsetDeg = MotionEngine.wrap180(prev.yawDeg - rawPose.yawDeg)
            basePitchOffsetDeg = prev.pitchDeg - rawPose.pitchDeg
            lastResetCounter = rawPose.resetCounter
            lastPacketNanos = now
            hasSample = true
            smoothedSpeedDegPerSec = 0.0
            mutableRawSpeed.value = 0.0
        } else {
            val yawDeg = MotionEngine.wrap180(rawPose.yawDeg + baseYawOffsetDeg)
            val pitchDeg = rawPose.pitchDeg + basePitchOffsetDeg
            val dtSec = ((now - lastPacketNanos) / NANOS_PER_SEC).coerceIn(MIN_DT_SEC, MAX_DT_SEC)
            val dYaw = MotionEngine.shortestArc(yawDeg - prev.yawDeg)
            val dPitch = pitchDeg - prev.pitchDeg
            val instantSpeed = hypot(dYaw, dPitch) / dtSec
            smoothedSpeedDegPerSec += SPEED_EMA_ALPHA * (instantSpeed - smoothedSpeedDegPerSec)
            lastPacketNanos = now
            mutableAttitude.value = AttitudeSource.Attitude(yawDeg, pitchDeg, Surface.ROTATION_0)
            mutableRawSpeed.value = smoothedSpeedDegPerSec
            recordTiming(now)
        }
        return true
    }

    private fun recordTiming(startNs: Long) {
        solveTimeNs += System.nanoTime() - startNs
        windowSamples++
        val elapsed = startNs - windowStartNs
        if (elapsed >= TIMING_WINDOW_NS) {
            val rate = windowSamples * NANOS_PER_SEC / elapsed
            val meanUs = solveTimeNs / windowSamples / NS_PER_US
            L.d(TAG, "HID samples=$windowSamples hz=$rate decodeToPublishUs=$meanUs")
            windowSamples = 0
            windowStartNs = startNs
            solveTimeNs = 0L
        }
    }

    private fun shutdownProcess() {
        val proc = helperProcess ?: return
        helperProcess = null
        try {
            proc.outputStream.close()
        } catch (error: IOException) {
            L.d(TAG, "helper stdin close ignored: ${error.message}")
        }
        try {
            if (!proc.waitFor(GRACEFUL_STOP_MS, TimeUnit.MILLISECONDS)) {
                proc.destroy()
            }
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            L.d(TAG, "helper stop wait interrupted: ${error.message}")
            proc.destroy()
        }
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            L.d(TAG, "supervisor sleep interrupted: ${error.message}")
        }
    }

    private companion object {
        const val TAG = "HeadTrackerSource"
        const val HELPER_BINARY_NAME = "libhidtracker_helper.so"
        const val READER_THREAD_NAME = "HeadTrackerHidSupervisor"
        const val SPATIAL_PROP_CMD = "resetprop persist.bluetooth.spatial_audio_support true"
        const val PROP_CMD_TIMEOUT_MS = 2_000L
        const val HID_RECONNECT_TIMEOUT_MS = 4_000L
        const val GRACEFUL_STOP_MS = 350L
        const val FAST_RETRY_COUNT = 3
        const val POST_RECONNECT_RETRY_COUNT = 4
        const val FAST_RETRY_DELAY_MS = 500L
        const val TRANSIENT_GRACE_NS = 2_000_000_000L
        const val ABSENT_POLL_DELAY_MS = 2_500L
        const val HID_RECONNECT_INTERVAL_NS = 5_000_000_000L
        const val MAX_CMD_OUTPUT_BYTES = 512
        const val NANOS_PER_SEC = 1_000_000_000.0
        const val TIMING_WINDOW_NS = 5_000_000_000L
        const val NS_PER_US = 1_000L
        const val MIN_DT_SEC = 0.04
        const val MAX_DT_SEC = 0.5
        const val SPEED_EMA_ALPHA = 0.35

        val HEADSET_NAME_HINTS = listOf("XM5", "XM6", "ULT", "LINKBUDS", "WH-", "WF-")
    }
}
