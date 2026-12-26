// Kotlin guideline compliant (android-kotlin-standard)
@file:Suppress("ImportOrdering")

package com.xsh.lunamotion.core.device
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.net.Network
import com.xsh.lunamotion.BuildConfig
import com.xsh.lunamotion.core.log.LinkMetrics
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.xsh.lunamotion.core.log.L
import com.xsh.lunamotion.core.prefs.IdentityStore
import com.xsh.lunamotion.core.protocol.GimbalAngle
import com.xsh.lunamotion.core.protocol.VideoPacket
import com.xsh.lunamotion.core.transport.ble.BleCandidate
import com.xsh.lunamotion.core.transport.ble.BleException
import com.xsh.lunamotion.core.transport.ble.BleProvisioner
import com.xsh.lunamotion.core.transport.ble.ScannerHandle
import com.xsh.lunamotion.core.transport.tcp.TcpTransport
import com.xsh.lunamotion.core.wifi.WifiLink
import com.xsh.lunamotion.feature.motion.MotionEngine
import com.xsh.lunamotion.feature.motion.MotionStreamer
import com.xsh.lunamotion.core.media.AlbumDevice
import com.xsh.lunamotion.core.media.CameraAlbum
import java.io.IOException
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * Real gateway: BLE bootstrap (identity approval + Wi-Fi credentials) → join
 * camera AP → TCP session with auto-reconnect. Covers FR-001..FR-008, FR-013.
 * The motion engine (feature/motion) drives [setAngle] at 30 Hz once installed
 * by the container.
 */
@Suppress("TooManyFunctions") // CameraGateway and MotionLink share the same session lifecycle.
class RealCameraRepository(
    private val context: Context,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val identityStore: IdentityStore,
    private val wifiLink: WifiLink,
) : CameraGateway, MotionLink {

    private val provisioner = BleProvisioner(context)

    private val mutablePhase = MutableStateFlow(AppPhase.Idle)
    override val phase: StateFlow<AppPhase> = mutablePhase.asStateFlow()

    private val mutableSteps = MutableStateFlow(ProvisionSteps())
    override val steps: StateFlow<ProvisionSteps> = mutableSteps.asStateFlow()

    private val mutableControl = MutableStateFlow(ControlState())
    private val mutableAlbum = MutableStateFlow<AlbumDevice?>(null)
    val album: StateFlow<AlbumDevice?> = mutableAlbum.asStateFlow()
    override val control: StateFlow<ControlState> = mutableControl.asStateFlow()

    private val mutableTarget = MutableStateFlow(GimbalTarget(0f, 0f))
    override val target: StateFlow<GimbalTarget> = mutableTarget.asStateFlow()

    private val mutableNotices = MutableSharedFlow<CameraNotice>(extraBufferCapacity = 16)
    override val notices: SharedFlow<CameraNotice> = mutableNotices

    private val actions = Mutex()

    @Volatile
    private var session: CameraSession? = null
    private var connectJob: Job? = null
    private val stopped = java.util.concurrent.atomic.AtomicBoolean(true)

    /** MotionStreamer installed by the container once constructed. */
    var motionStreamer: MotionStreamer? = null

    override fun connect() {
        if (connectJob?.isActive == true) return
        stopped.set(false)
        mutablePhase.value = AppPhase.Provisioning
        // Pre-warm the IMU (bias window ~2-3 s) NOW: BLE provisioning takes
        // 20-40 s, so by the time TCP is up the source is ready — no dead
        // yaw for the first seconds after connecting.
        motionStreamer?.warmUpSources()
        connectJob = scope.launch(io) { runProvisioning() }
    }

    override suspend fun stream(sink: (VideoPacket) -> Unit): Nothing {
        val current = session ?: throw IOException("no preview session")
        try {
            current.preview(sink)
            current.monitorPressure()
        } finally {
            withContext(NonCancellable) {
                try {
                    current.preview(null)
                } catch (error: IOException) {
                    L.w(TAG, "preview stop failed", error)
                }
            }
        }
    }

    /** Capture the session at the button press, never replay an action after reconnect. */
    private fun operate(action: suspend (CameraSession) -> Unit) {
        val current = session ?: return
        if (mutablePhase.value != AppPhase.Connected) return
        scope.launch(io, start = CoroutineStart.UNDISPATCHED) {
            actions.withLock {
                if (current === session && mutablePhase.value == AppPhase.Connected && !current.library.active) {
                    suspendRunCatching { action(current) }
                        .onFailure { L.w(TAG, "camera action failed: ${it.message}") }
                }
            }
        }
    }

    override fun photo() = operate { current ->
        current.photo()
        mutableNotices.emit(CameraNotice.PhotoTaken)
    }

    override fun recordToggle() {
        val recording = mutableControl.value.recording
        operate { current ->
            if (recording == mutableControl.value.recording) {
                if (recording) current.recordStop() else current.recordStart()
                mutableNotices.emit(if (recording) CameraNotice.RecordStopped else CameraNotice.RecordStarted)
            }
        }
    }

    override fun recenter() = operate { doRecenter(it) }

    override fun flip() = operate { doFlip(it) }

    @Synchronized
    override fun toggleTracking() {
        if (mutablePhase.value != AppPhase.Connected) return
        val enabled = !mutableControl.value.tracking
        motionStreamer?.setTracking(enabled)
        session?.holdTargets(!enabled)
        mutableControl.update { it.copy(tracking = enabled) }
        L.i(TAG, "tracking=$enabled")
    }

    override fun setZoom(scale: Double) {
        if (mutablePhase.value == AppPhase.Connected) session?.zoom?.select(scale)
    }

    override fun startMotion() {
        session?.holdTargets(!mutableControl.value.tracking)
        motionStreamer?.start()
    }

    override fun stopMotion() {
        motionStreamer?.stop()
        session?.holdTargets(true)
    }

    override fun shutdown() {
        stopped.set(true)
        connectJob?.cancel()
        motionStreamer?.stop()
        session?.close()
        wifiLink.release()
        mutablePhase.value = AppPhase.Idle
    }

    // ---- MotionLink ---------------------------------------------------------

    override fun setAngle(pitch: Float, yaw: Float) {
        if (!mutableControl.value.tracking || mutablePhase.value != AppPhase.Connected) return
        session?.setAngle(pitch, yaw)
        // UI shows the command RELATIVE to the home pose (recenter/rebind
        // sets home), per the user contract: recenter reads 0/0, right-turn
        // yaw positive, top-edge-down pitch negative.
        val homeYaw = motionStreamer?.homeYawDeg ?: 0.0
        val homePitch = motionStreamer?.homePitchDeg ?: 0.0
        val relYaw = MotionEngine.wrap180(yaw.toDouble() - homeYaw)
        val relPitch = MotionEngine.wrap180(pitch.toDouble() - homePitch)
        mutableTarget.value = GimbalTarget(relYaw.toFloat(), relPitch.toFloat())
    }

    override fun sourceChanged(label: String) {
        mutableControl.update { it.copy(sourceLabel = label) }
    }

    override suspend fun getAngle(): GimbalAngle? {
        val current = session ?: return null
        return suspendRunCatching { current.getAngle() }
            .onFailure { L.w(TAG, "angle readback failed: ${it.message}") }
            .getOrNull()?.takeIf { current === session }
    }

    override suspend fun sendRecenter() = session?.recenter() ?: Unit

    // ---- provisioning pipeline (FR-001..FR-003) ------------------------------

    private suspend fun runProvisioning() {
        mutableSteps.value = ProvisionSteps.atStep(ProvisionSteps.STEP_SCAN)
        val outcome = suspendRunCatching {
            val candidate = scanForCamera()
            mutableSteps.value = ProvisionSteps.atStep(ProvisionSteps.STEP_KEYX)
            val device = bluetoothDevice(candidate.address)
            val result = provisioner.provision(device, identityStore.identity) { stage -> onProvisionStage(stage) }
            identityStore.saveCredentials(result.wifi.ssid, result.wifi.password, result.device.firmware)
            mutableSteps.value = ProvisionSteps.atStep(ProvisionSteps.STEP_TCP)
            runSessionLoop(result.device.serial, candidate.address)
        }
        outcome.onFailure { error ->
            if (error is CancellationException) throw error
            fail(mapFailureKey(error), error)
        }
    }

    private fun onProvisionStage(stage: BleProvisioner.Stage) {
        val step = when (stage) {
            BleProvisioner.Stage.GREETING, BleProvisioner.Stage.KEY_EXCHANGE -> ProvisionSteps.STEP_KEYX
            BleProvisioner.Stage.AWAITING_APPROVAL -> ProvisionSteps.STEP_CONFIRM
            BleProvisioner.Stage.WIFI_CREDENTIALS -> ProvisionSteps.STEP_WIFI
        }
        mutableSteps.value = ProvisionSteps.atStep(step)
    }

    private suspend fun scanForCamera(durationMs: Long = SCAN_DURATION_MS): BleCandidate {
        val candidates = withTimeout(durationMs + SCAN_TIMEOUT_SLACK_MS) {
            suspendCancellableCoroutine<List<BleCandidate>> { continuation ->
                val handle = ScannerHandle(context, durationMs) { found ->
                    if (continuation.isActive) continuation.resume(found)
                }
                continuation.invokeOnCancellation { handle.finish() }
            }
        }
        L.i(TAG, "BLE scan found ${candidates.size} candidate(s)")
        return candidates.firstOrNull() ?: throw BleException("no BE80 advertiser found")
    }

    private class RetryState {
        var retryMs: Long = FIRST_RETRY_MS
        var initialAttempts: Int = 0
        var tcpFailsOnNet: Int = 0
        var wifiFails: Int = 0
        var lastBleWakeAt: Int = 0

        fun resetAfterConnected() {
            retryMs = FIRST_RETRY_MS
            tcpFailsOnNet = 0
            wifiFails = 0
            lastBleWakeAt = 0
        }
    }

    /** TCP session + reconnect loop (FR-013); runs until [shutdown] or failure. */
    private suspend fun runSessionLoop(serial: String, bleAddress: String? = null) {
        val credentials = checkNotNull(identityStore.credentials()) { "No Wi-Fi credentials" }
        mutableControl.update { it.copy(firmware = credentials.firmware.orEmpty()) }
        var currentSerial = serial
        val retry = RetryState()
        while (!stopped.get()) {
            val activeCreds = identityStore.credentials() ?: credentials
            val reconnecting = mutableSteps.value.s5 == StepState.Done
            val forceRejoin = retry.tcpFailsOnNet >= MAX_TCP_FAILS_ON_SAME_NET
            var stepError: Throwable? = null
            suspendRunCatching {
                val network = acquireNetwork(activeCreds, reconnecting, forceRejoin)
                runConnected(network, currentSerial)
            }.onFailure { error ->
                if (error is IllegalArgumentException) throw error
                stepError = error
                L.w(TAG, "session interrupted: ${error.message}")
            }
            if (stopped.get()) return
            if (!reconnecting) {
                handleInitialFailure(retry, stepError)
            } else {
                handleReconnectPause(retry, stepError, bleAddress)?.let { currentSerial = it }
            }
        }
    }

    private suspend fun acquireNetwork(
        credentials: IdentityStore.SavedCredentials,
        reconnecting: Boolean,
        forceRejoin: Boolean,
    ): Network {
        val cached = if (forceRejoin) null else wifiLink.network.value
        return cached ?: wifiLink.connectToCameraAp(
            ssid = credentials.ssid,
            password = credentials.password,
            timeoutMs = if (reconnecting) RECONNECT_JOIN_TIMEOUT_MS else INITIAL_JOIN_TIMEOUT_MS,
            allowExisting = !forceRejoin,
        )
    }

    private suspend fun handleInitialFailure(retry: RetryState, error: Throwable?) {
        retry.initialAttempts++
        if (error is WifiLink.WifiJoinException) {
            wifiLink.release()
        } else {
            retry.tcpFailsOnNet++
            if (retry.tcpFailsOnNet >= MAX_TCP_FAILS_ON_SAME_NET) wifiLink.release()
        }
        if (retry.initialAttempts >= INITIAL_CONNECT_ATTEMPTS) {
            if (error is WifiLink.WifiJoinException) throw error
            throw BleException("tcp session never connected", error)
        }
        delay(if (error is WifiLink.WifiJoinException) WIFI_RETRY_DELAY_MS else INITIAL_RETRY_MS)
    }

    private suspend fun handleReconnectPause(
        retry: RetryState,
        error: Throwable?,
        bleAddress: String?,
    ): String? {
        if (mutablePhase.value == AppPhase.Connected) retry.resetAfterConnected()
        mutablePhase.value = AppPhase.Reconnecting
        mutableControl.update { it.copy(offline = true, zoom = null) }
        var refreshedSerial: String? = null
        if (error is WifiLink.WifiJoinException) {
            wifiLink.release()
            retry.wifiFails++
            delay(maxOf(retry.retryMs, WIFI_RETRY_DELAY_MS))
            if (retry.wifiFails - retry.lastBleWakeAt >= WIFI_FAILS_BEFORE_BLE_WAKE) {
                retry.lastBleWakeAt = retry.wifiFails
                refreshedSerial = tryBleWake(bleAddress)
            }
        } else {
            retry.wifiFails = 0
            retry.tcpFailsOnNet++
            if (retry.tcpFailsOnNet >= MAX_TCP_FAILS_ON_SAME_NET) wifiLink.release()
            delay(retry.retryMs)
        }
        retry.retryMs = minOf(retry.retryMs * 2, MAX_RETRY_MS)
        return refreshedSerial
    }

    private suspend fun tryBleWake(preferredAddress: String?): String? {
        L.i(TAG, "attempting BLE wake/refresh after repeated Wi-Fi unavailable")
        val outcome = suspendRunCatching {
            val address = scanForCamera(BLE_WAKE_SCAN_MS).address
            val device = bluetoothDevice(address)
            val result = provisioner.provision(device, identityStore.identity)
            identityStore.saveCredentials(result.wifi.ssid, result.wifi.password, result.device.firmware)
            mutableControl.update { it.copy(firmware = result.device.firmware) }
            L.i(TAG, "BLE wake refreshed AP=${result.wifi.ssid}")
            result.device.serial
        }.onFailure { error ->
            if (error !is SecurityException && error !is BleException && error !is IllegalArgumentException) {
                L.w(TAG, "BLE wake failed: ${error.message}")
            } else {
                L.d(TAG, "BLE wake unavailable (preferred=$preferredAddress): ${error.message}")
            }
        }
        return outcome.getOrNull()
    }

    /** Keep a valid DHCP lease across TCP failures. Each socket belongs to just one attempt. */
    private suspend fun runConnected(network: Network, serial: String): Unit = coroutineScope {
        val tcp = TcpTransport(HOST, PORT, io, network.socketFactory)
        val current = CameraSession(identityStore.identity, tcp, io, sessionCallbacks(network), serial)
        session = current
        val watcher = launch {
            wifiLink.network.first { it != network }
            current.close()
        }
        val metrics = launch {
            while (BuildConfig.DEBUG) {
                delay(METRICS_PERIOD_MS)
                LinkMetrics.report(wifiLink.radioStats())
            }
        }
        try {
            current.runOnce()
        } finally {
            mutableAlbum.value = null
            session = null
            watcher.cancel()
            metrics.cancel()
        }
    }

    private fun sessionCallbacks(network: Network) = CameraSession.Callbacks(
        onConnected = { info ->
            val library = checkNotNull(session).library
            mutableAlbum.value = CameraAlbum(
                info.serial, network,
                switch = { enabled -> actions.withLock { library.access(enabled) } },
                exchange = library::exchangeMedia,
            )
            mutableControl.update { it.copy(firmware = info.firmware, offline = false, zoom = null) }
            mutablePhase.value = AppPhase.Connected
            mutableSteps.value = ProvisionSteps.completed()
            L.i(TAG, "connected: ${info.model} fw ${info.firmware}")
        },
        onZoom = { scale -> mutableControl.update { it.copy(zoom = scale) } },
        onStatus = { status ->
            mutableControl.update { it.copy(recording = status.recording, seconds = status.seconds) }
        },
    )

    // ---- recenter (FR-006 / FR-009) -----------------------------

    private suspend fun doRecenter(current: CameraSession) {
        val streamed = motionStreamer
        // 1. UI feedback FIRST: recenter reads 0/0 immediately (user contract)
        mutableTarget.value = GimbalTarget(0f, 0f)
        // 2. stop streaming: the 30 Hz loop would keep pushing the old offset
        //    target and yank the gimbal off center
        current.holdTargets(true)
        streamed?.pauseForRebind()
        try {
            val outcome = suspendRunCatching { current.recenter() }
            outcome.onFailure { L.w(TAG, "recenter failed: ${it.message}") }
            if (outcome.isFailure) return
            // 3. brief settle wait — BACK_CENTER lands in ~1 s
            delay(RECENTER_SETTLE_MS)
            // 4. rebind to CENTER (0,0): BACK_CENTER semantics = home at level;
            //    bias window runs passively in the sensor callback (no freeze)
            if (session !== current) return
            streamed?.runBiasWindow()
            streamed?.rebind(GimbalAngle(GRF_ON_TARGET, 0f, 0f, 0f))
            mutableTarget.value = GimbalTarget(0f, 0f)
            mutableNotices.emit(CameraNotice.Recentered)
        } finally {
            synchronized(this) { current.holdTargets(!mutableControl.value.tracking) }
            streamed?.resumeFromRebind()
        }
    }

    private suspend fun doFlip(current: CameraSession) {
        val streamed = motionStreamer
        current.holdTargets(true)
        streamed?.pauseForRebind()
        try {
            val outcome = suspendRunCatching { current.flip() }
            outcome.onFailure { L.w(TAG, "flip failed: ${it.message}") }
            if (outcome.isSuccess) {
                val settled = awaitFlipSettle(current)
                if (session !== current) return
                if (settled != null) {
                    streamed?.rebind(settled)
                    mutableTarget.value = GimbalTarget(0f, 0f)
                }
                mutableNotices.emit(CameraNotice.Flipped)
            }
        } finally {
            synchronized(this) { current.holdTargets(!mutableControl.value.tracking) }
            streamed?.resumeFromRebind()
        }
    }

    private suspend fun awaitFlipSettle(current: CameraSession): GimbalAngle? {
        delay(FLIP_INITIAL_WAIT_MS)
        var lastPose: GimbalAngle? = null
        var stableReads = 0
        var polls = 0
        while (polls < FLIP_MAX_POLLS && session === current) {
            polls++
            val pose = suspendRunCatching { current.getAngle() }.getOrNull()
            if (pose != null) {
                stableReads = if (isPoseSettled(lastPose, pose)) stableReads + 1 else 0
                lastPose = pose
                if (stableReads >= FLIP_STABLE_READS) break
            }
            delay(FLIP_POLL_MS)
        }
        return lastPose ?: suspendRunCatching { current.getAngle() }.getOrNull()
    }

    private fun isPoseSettled(previous: GimbalAngle?, current: GimbalAngle): Boolean {
        if (previous == null) return false
        val dyaw = kotlin.math.abs(MotionEngine.wrap180((current.yaw - previous.yaw).toDouble()))
        val dpitch = kotlin.math.abs(current.pitch - previous.pitch)
        return dyaw < FLIP_SETTLE_DEG && dpitch < FLIP_SETTLE_DEG
    }

    // ---- helpers --------------------------------------------------------------

    private inline fun <T> suspendRunCatching(block: () -> T): Result<T> =
        runCatching(block).onFailure { if (it is CancellationException) throw it }

    private fun fail(key: String, error: Throwable) {
        L.w(TAG, "provisioning failed ($key): ${error.message}")
        motionStreamer?.stop()
        mutableSteps.value = mutableSteps.value.copy(connecting = false, errorKey = key)
        mutablePhase.value = AppPhase.Failed
        wifiLink.release()
    }

    private fun mapFailureKey(error: Throwable): String = when {
        error is SecurityException -> FailureKeys.PERMISSION
        error is WifiLink.WifiJoinException -> FailureKeys.WIFI_CONNECT
        "no BE80 advertiser" in (error.message ?: "") -> FailureKeys.BLE_SCAN
        "scheme 3" in (error.message ?: "") -> FailureKeys.KEY_EXCHANGE
        "authorization failed" in (error.message ?: "") -> FailureKeys.AUTH_REJECTED
        "Wi-Fi credentials" in (error.message ?: "") -> FailureKeys.NO_CREDENTIALS
        "Unexpected model" in (error.message ?: "") -> FailureKeys.BLE_GATT
        "tcp session never connected" in (error.message ?: "") -> FailureKeys.TCP_CONNECT
        error is BleException -> FailureKeys.BLE_GATT
        else -> FailureKeys.TCP_CONNECT
    }

    @SuppressLint("MissingPermission") // permission flow is owned by the caller (FR-001)
    private fun bluetoothDevice(address: String) =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager)
            .adapter.getRemoteDevice(address)

    private companion object {
        const val TAG = "CameraRepo"
        const val METRICS_PERIOD_MS = 5_000L
        const val INITIAL_CONNECT_ATTEMPTS = 4
        const val INITIAL_RETRY_MS = 800L
        const val FIRST_RETRY_MS = 1_000L
        const val MAX_RETRY_MS = 5_000L
        const val WIFI_RETRY_DELAY_MS = 2_500L
        const val MAX_TCP_FAILS_ON_SAME_NET = 2
        const val WIFI_FAILS_BEFORE_BLE_WAKE = 3
        const val INITIAL_JOIN_TIMEOUT_MS = 45_000L
        const val RECONNECT_JOIN_TIMEOUT_MS = 20_000L
        const val HOST = "192.168.42.1"
        const val PORT = 6666
        const val SCAN_DURATION_MS = 20_000L
        const val BLE_WAKE_SCAN_MS = 4_500L
        const val SCAN_TIMEOUT_SLACK_MS = 5_000L
        const val GRF_ON_TARGET = 0L

        /** BACK_CENTER mechanical settle time before rebinding. */
        const val RECENTER_SETTLE_MS = 1_000L

        /** Gimbal 180-degree flip settle polling bounds. */
        const val FLIP_INITIAL_WAIT_MS = 800L
        const val FLIP_POLL_MS = 200L
        const val FLIP_MAX_POLLS = 14
        const val FLIP_STABLE_READS = 2
        const val FLIP_SETTLE_DEG = 1.0
    }
}
