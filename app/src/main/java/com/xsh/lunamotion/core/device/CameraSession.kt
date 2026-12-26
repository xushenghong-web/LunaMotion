// Kotlin guideline compliant (android-kotlin-standard)
// wire-format/math: numeric literals are protocol layout constants
// documented in protocol/ucd2-frame.md — suppress MagicNumber file-wide
@file:Suppress("MagicNumber")

package com.xsh.lunamotion.core.device
import com.xsh.lunamotion.core.log.L
import com.xsh.lunamotion.core.log.LinkMetrics
import com.xsh.lunamotion.core.protocol.CaptureStatus
import com.xsh.lunamotion.core.protocol.DeviceInfo
import com.xsh.lunamotion.core.protocol.Frame
import com.xsh.lunamotion.core.protocol.GimbalAngle
import com.xsh.lunamotion.core.protocol.Luna
import com.xsh.lunamotion.core.protocol.MalformedProtoException
import com.xsh.lunamotion.core.protocol.Proto
import com.xsh.lunamotion.core.protocol.Reassembler
import com.xsh.lunamotion.core.protocol.Ucd2
import com.xsh.lunamotion.core.protocol.Ucd2Message
import com.xsh.lunamotion.core.protocol.VideoPacket
import com.xsh.lunamotion.core.protocol.ZoomProtocol
import com.xsh.lunamotion.core.transport.tcp.TcpTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * One long-lived camera control session over TCP 6666 (UCD2, all plain).
 *
 * Session spine per protocol/ucd2-transport.md: preface → type-5 greeting →
 * heartbeats (2 s) → device info (cmd 8) → authorization check (cmd 39, the
 * identity approved over BLE) → gimbal wake (cmd 118 {1:5}) → capture-status
 * poll (cmd 15, every 2 s) with 8208 push notifications. Ported from
 * host/luna_ctrl/camera.py; the caller wraps it in the reconnect loop.
 */
@Suppress("TooManyFunctions") // Single session owns TCP transport, preview, media access and gimbal commands.
class CameraSession(
    private val identity: String,
    private val transport: TcpTransport,
    private val io: CoroutineDispatcher,
    private val callbacks: Callbacks = Callbacks(),
    private val expectedSerial: String = "",
) {
    /** Session phases reported during [runOnce]; Connected is the steady state. */
    enum class Phase { Connecting, Greeting, Authorizing, WakingGimbal, Connected }

    data class Callbacks(
        val onPhase: (Phase) -> Unit = {},
        val onConnected: (DeviceInfo) -> Unit = {},
        val onStatus: (CaptureStatus) -> Unit = {},
        val onZoom: ((Double?) -> Unit)? = null,
    )

    private val scope = CoroutineScope(SupervisorJob() + io)

    // Command 11 returns uncompressed NV12 thumbnails (up to 1920 x 960).
    private val parser = Reassembler(4 * 1024 * 1024)
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<Ucd2Message>>()
    private val failed = CompletableDeferred<IOException>()
    private val pressure = LinkPressure()
    private val previewCommands = Mutex()
    internal val zoom = callbacks.onZoom?.let { display ->
        ZoomControl({ code, body -> request(code, body).body }) { value ->
            if (!failed.isCompleted) display(value)
        }
    }
    private val statusRevision = AtomicLong()
    private val writer = SessionWriter(
        send = { bytes, created ->
            if (created != 0L) pressure.observeQueue(System.nanoTime() - created)
            transport.send(bytes, created)
        },
        pending = pending::containsKey,
    )
    private val greeting = CompletableDeferred<Unit>()

    @Volatile
    private var videoSink: ((VideoPacket) -> Unit)? = null

    @Volatile
    private var receivedVideo = false

    @Volatile
    private var connected = false

    @Volatile
    private var holding = false

    /** Camera-side capture status snapshot (recording flag + seconds). */
    @Volatile
    var captureStatus: CaptureStatus = CaptureStatus(0, 0)
        private set

    /** Push-only capture-status updates for the UI. */
    private val mutableStatus = MutableSharedFlow<CaptureStatus>(extraBufferCapacity = FLOW_BUFFER)
    val statusEvents: SharedFlow<CaptureStatus> = mutableStatus

    private val preface = byteArrayOf(
        0x11, 0x00, 0x00, 0x00, 0x06, 0x00, 0x00, 0xaf.toByte(), 0xfa.toByte(),
        0xaf.toByte(), 0xfa.toByte(), 0xaf.toByte(), 0xfa.toByte(), 0xaf.toByte(),
        0xfa.toByte(), 0xaf.toByte(), 0xfa.toByte(),
    )

    /** One attempt. No worker, socket or request map is reused by the next connection. */
    suspend fun runOnce(): Nothing = withContext(io) {
        try {
            callbacks.onPhase(Phase.Connecting)
            transport.connect()
            transport.send(preface)
            worker { receiveLoop() }
            worker { writer.run() }
            worker { watchdog() }
            withTimeoutOrNull(GREETING_TIMEOUT_MS) { greeting.await() }
                ?: throw IOException("TCP greeting timeout")
            // Enqueue the initial heartbeat before authorize() so wire order is deterministic.
            writer.heartbeat()
            worker { heartbeatLoop() }
            val info = authorize()
            refreshStatus()
            connected = true
            failedIfClosed()
            callbacks.onPhase(Phase.Connected)
            callbacks.onConnected(info)
            worker { pollStatusLoop() }
            zoom?.let { worker { it.run() } }
            throw failed.await()
        } finally {
            close()
        }
    }

    private suspend fun authorize(): DeviceInfo {
        callbacks.onPhase(Phase.Authorizing)
        val options = Luna.getOptionsBody(listOf(Luna.OPT_MODEL, Luna.OPT_FIRMWARE, Luna.OPT_SERIAL))
        val info = Luna.parseDeviceReply(request(Luna.CMD_GET_OPTIONS, options, AUTHORIZE_TIMEOUT_MS).body)
            ?: throw IOException("Device info reply missing")
        require(MODEL_PREFIX in info.model) { "Unexpected model: ${info.model}" }
        require(expectedSerial.isEmpty() || info.serial == expectedSerial) { "BLE and TCP camera mismatch" }
        val status = Luna.parseAuthorizationStatus(
            request(Luna.CMD_CHECK_AUTHORIZATION, Luna.checkAuthBody(identity), AUTHORIZE_TIMEOUT_MS).body,
        )
        require(status == AUTH_STATUS_OK) { "authorization failed (status $status)" }
        callbacks.onPhase(Phase.WakingGimbal)
        request(Luna.CMD_SET_ACCESS_CAMERA_FILE_STATE, Luna.wakeGimbalBody(), AUTHORIZE_TIMEOUT_MS)
        return info
    }

    private fun worker(block: suspend () -> Unit) = scope.launch {
        try {
            block()
        } catch (error: IOException) {
            fail(error)
        } catch (error: MalformedProtoException) {
            fail(IOException("malformed camera response", error))
        }
    }

    private suspend fun watchdog() {
        while (true) {
            delay(WATCHDOG_MS)
            if (transport.writeStalled(System.nanoTime())) throw IOException("camera write stalled")
        }
    }

    private fun fail(error: IOException) {
        if (failed.complete(error)) {
            connected = false
            greeting.completeExceptionally(error)
            pending.values.forEach { it.completeExceptionally(error) }
        }
    }

    private fun failedIfClosed() {
        if (failed.isCompleted) throw IOException("camera session closed")
    }

    fun close() {
        fail(IOException("camera session stopped"))
        connected = false
        videoSink = null
        scope.cancel()
        writer.close()
        transport.disconnect()
    }

    /** A first video packet is also evidence of success on firmware with a late ACK. */
    suspend fun preview(sink: ((VideoPacket) -> Unit)?): Unit = previewCommands.withLock {
        if (!connected) throw IOException("preview session closed")
        if (library.active) {
            if (sink == null) return@withLock
            throw IOException("album is active")
        }
        videoSink = sink
        if (sink != null) {
            receivedVideo = false
            LinkMetrics.open()
            pressure.startStream()
            exchange(Luna.CMD_LIVE_START, Luna.liveStartBody())
        } else if (exchange(Luna.CMD_LIVE_STOP, ByteArray(0)) == null) {
            // A missing stop reply can leave the camera transmitting at full rate.
            // Retry once before allowing the next start. Never retry capture commands.
            request(Luna.CMD_LIVE_STOP, ByteArray(0))
        }
    }

    internal val library = Library()

    internal inner class Library {
        @Volatile
        var active = false
            private set

        /** Serialize entry with preview stop, including the late cleanup from the departing screen. */
        suspend fun access(enabled: Boolean): Unit = previewCommands.withLock {
            if (!connected || active == enabled) return@withLock
            if (enabled) {
                if (!refreshStatus() || captureStatus.recording) throw IOException("Camera not ready for album")
                if (videoSink != null) {
                    videoSink = null
                    request(Luna.CMD_LIVE_STOP, byteArrayOf())
                }
            }
            active = true
            try {
                L.d(TAG, "album state enabled=$enabled")
                if (!enabled) {
                    // Entering cmd 118 {1:1} locks capture on fw v1.2.7 until a new session;
                    // only restore shooting view on exit.
                    request(Luna.CMD_SET_ACCESS_CAMERA_FILE_STATE, Luna.wakeGimbalBody())
                }
                active = enabled
                if (!enabled) zoom?.invalidate(modeChanged = true)
            } finally {
                // If a transition is interrupted, recover a known shooting state via reconnect.
                if (!enabled && active) fail(IOException("camera did not exit album"))
            }
        }

        suspend fun exchangeMedia(code: Int, body: ByteArray): ByteArray {
            if (!active || !connected || captureStatus.recording) throw IOException("album unavailable")
            return request(code, body).body
        }
    }

    /** Only pause the preview after multiple congested windows; limit repeated restarts. */
    suspend fun monitorPressure(): Nothing {
        while (true) {
            delay(PRESSURE_WINDOW_MS)
            failedIfClosed()
            if (pressure.evaluate(System.nanoTime())) throw PreviewCongested()
        }
    }

    @Synchronized
    fun holdTargets(hold: Boolean) {
        holding = hold
        if (hold) writer.clearAngle()
    }

    suspend fun photo() {
        failedIfClosed()
        request(Luna.CMD_PHOTO, ByteArray(0))
    }

    suspend fun recordStart() {
        failedIfClosed()
        request(Luna.CMD_RECORD_START, Luna.recordStartBody())
        refreshStatus()
    }

    suspend fun recordStop() {
        failedIfClosed()
        request(Luna.CMD_RECORD_STOP, Luna.recordStopBody())
        refreshStatus()
    }

    suspend fun recenter() {
        failedIfClosed()
        request(Luna.CMD_GIMBAL_CONTROL, Luna.gimbalRecenterBody())
    }

    suspend fun flip() {
        failedIfClosed()
        request(Luna.CMD_GIMBAL_CONTROL, Luna.gimbalFlipBody())
    }

    /** Readback pose; grf 0 means on-target, 1 means travelling/unreachable. */
    suspend fun getAngle(): GimbalAngle? {
        failedIfClosed()
        return Luna.parseGimbalAngleReply(
            request(Luna.CMD_GIMBAL_CONTROL, Luna.gimbalGetAngleBody()).body,
        )
    }

    /** Fire-and-forget SET_ANGLE for the 30 Hz motion stream. */
    @Synchronized
    fun setAngle(pitch: Float, yaw: Float) {
        if (!connected || holding || library.active) return
        writer.angle(Luna.gimbalSetAngleBody(pitch, yaw))
    }

    private suspend fun refreshStatus(): Boolean {
        val revision = statusRevision.incrementAndGet()
        val status = Luna.parseCaptureStatus(request(Luna.CMD_GET_STATUS, ByteArray(0)).body)
        synchronized(statusRevision) {
            if (status != null && revision == statusRevision.get() && !failed.isCompleted) {
                if (connected && captureStatus.recording != status.recording) zoom?.invalidate(modeChanged = false)
                captureStatus = status
                callbacks.onStatus(status)
                mutableStatus.tryEmit(status)
            }
        }
        return status != null
    }

    // ---- wire --------------------------------------------------------------

    private suspend fun receiveLoop() = transport.readLoop { chunk, count ->
        val started = System.nanoTime()
        val batch = parser.feed(chunk, count)
        LinkMetrics.parsed(started)
        for (frame in batch) {
            when (frame.frameType) {
                Ucd2.TYPE_MEDIA -> deliverMedia(frame)
                Ucd2.TYPE_HEARTBEAT -> greeting.complete(Unit)
                Ucd2.TYPE_MESSAGE -> onMessage(frame)
            }
        }
    }

    private fun deliverMedia(frame: Frame) {
        val sink = videoSink ?: return
        VideoPacket.parse(frame)?.let {
            receivedVideo = true
            LinkMetrics.frame(it.length)
            pressure.observeFrame(it.timestampUs, System.nanoTime())
            sink(it)
        }
    }

    private fun onMessage(frame: Frame) {
        val message = frame.plainMessage() ?: return
        when (message.code) {
            ZoomProtocol.MODE_CHANGED -> zoom?.invalidate(modeChanged = true)
            ZoomProtocol.OPTIONS_CHANGED, ZoomProtocol.PHOTO_CHANGED -> zoom?.invalidate(modeChanged = false)
        }
        if (message.code == Luna.NOTIFY_LIVE_FORMAT) L.d(TAG, "camera notified preview format")
        if (message.code == Luna.NOTIFY_CAPTURE_STOPPED) {
            val reason = Proto.oneLong(message.body, 1, -1L)
            L.w(TAG, "camera capture stopped notification: err=$reason")
        }
        val waiting = pending[message.identifier]
        if (waiting != null && !waiting.isCompleted &&
            (message.code == Luna.REPLY_OK || message.code == Luna.REPLY_REJECTED)
        ) {
            waiting.complete(message)
        } else if (message.code == Luna.NOTIFY_CAPTURE_STATUS) {
            val status = Luna.parseCaptureStatus(message.body)
            synchronized(statusRevision) {
                if (status != null && !failed.isCompleted) {
                    statusRevision.incrementAndGet()
                    if (captureStatus.recording != status.recording) zoom?.invalidate(modeChanged = false)
                    captureStatus = status
                    callbacks.onStatus(status)
                    mutableStatus.tryEmit(status)
                }
            }
        }
    }

    private suspend fun heartbeatLoop() {
        while (true) {
            delay(HEARTBEAT_INTERVAL_MS)
            writer.heartbeat()
        }
    }

    private suspend fun pollStatusLoop() {
        // A single lost status response does not invalidate an otherwise live video/control session.
        var missed = 0
        while (connected) {
            delay(HEARTBEAT_INTERVAL_MS)
            if (!connected || pending.isNotEmpty()) continue
            try {
                refreshStatus()
                missed = 0
            } catch (error: IOException) {
                missed++
                if (!connected || missed >= MAX_MISSED_POLLS) throw error
                L.w(TAG, "status poll missed ($missed): ${error.message}")
            }
        }
    }

    private suspend fun request(code: Int, body: ByteArray, timeoutMs: Long = timeoutFor(code)): Ucd2Message =
        exchange(code, body, timeoutMs) ?: throw IOException("missing reply for command $code")

    private suspend fun exchange(code: Int, body: ByteArray, timeoutMs: Long = timeoutFor(code)): Ucd2Message? {
        val identifier = writer.nextId()
        val deferred = CompletableDeferred<Ucd2Message>()
        pending[identifier] = deferred
        val since = System.nanoTime()
        try {
            failedIfClosed()
            writer.enqueue(identifier, code, body)
            val reply = withTimeoutOrNull(timeoutMs) { deferred.await() }
            val elapsed = System.nanoTime() - since
            if (code == Luna.CMD_GET_STATUS) pressure.observeReply(elapsed)
            if (code == Luna.CMD_LIVE_START || code == Luna.CMD_LIVE_STOP) {
                L.d(TAG, "preview cmd=$code reply=${reply?.code} ms=${elapsed / 1_000_000}")
            }
            if (reply == null) {
                if (code == Luna.CMD_LIVE_STOP || (code == Luna.CMD_LIVE_START && receivedVideo)) {
                    return null
                }
                throw IOException("command $code timed out")
            }
            LinkMetrics.reply(since)
            if (reply.code != Luna.REPLY_OK) throw IOException("camera rejected command $code")
            return reply
        } finally {
            pending.remove(identifier)
        }
    }

    private companion object {
        fun timeoutFor(code: Int): Long = when (code) {
            Luna.CMD_LIVE_START -> 1_200L
            Luna.CMD_LIVE_STOP -> 500L
            ZoomProtocol.GET, ZoomProtocol.SET -> 900L
            Luna.CMD_GET_STATUS -> HEARTBEAT_INTERVAL_MS
            else -> REQUEST_TIMEOUT_MS
        }

        const val TAG = "CameraSession"
        const val GREETING_TIMEOUT_MS = 5_000L
        const val AUTHORIZE_TIMEOUT_MS = 3_500L
        const val REQUEST_TIMEOUT_MS = 8_000L
        const val HEARTBEAT_INTERVAL_MS = 2_000L
        const val MAX_MISSED_POLLS = 3
        const val AUTH_STATUS_OK = 0L
        const val WATCHDOG_MS = 250L
        const val PRESSURE_WINDOW_MS = 1_000L
        const val FLOW_BUFFER = 32
    }
}

/** Model check prefix used by the TCP side (camera.py uses a substring check). */
const val MODEL_PREFIX = "Luna Ultra"
