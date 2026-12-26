// Kotlin guideline compliant (android-kotlin-standard)
package com.xsh.lunamotion.core.device
import com.xsh.lunamotion.core.protocol.GimbalAngle
import com.xsh.lunamotion.core.protocol.VideoPacket
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * UI-facing gateway to the camera: provisioning orchestration, control state,
 * and the motion link. The real implementation drives BLE bootstrap + Wi-Fi
 * join + TCP session; the mock reproduces the UI-SPEC oracle exactly for
 * `am start --ez aad_mock true` (debug builds only).
 */
interface CameraGateway {
    val phase: StateFlow<AppPhase>
    val steps: StateFlow<ProvisionSteps>
    val control: StateFlow<ControlState>
    val target: StateFlow<GimbalTarget>
    val notices: SharedFlow<CameraNotice>

    /** Deliver preview units until cancellation, then stop only the preview. */
    suspend fun stream(sink: (VideoPacket) -> Unit): Nothing

    fun connect()
    fun photo()
    fun recordToggle()
    fun recenter()
    fun flip()
    fun toggleTracking()
    fun setZoom(scale: Double)
    fun startMotion()
    fun stopMotion()
    fun shutdown()
}

/** High-level app phase; P1 shows Idle/Provisioning/Failed, P2 Connected. */
enum class AppPhase { Idle, Provisioning, Connected, Reconnecting, Failed }

enum class StepState { Pending, Active, Done }

/** P1 five-step pipeline state (UI-SPEC s1..s5 via data-when dots). */
data class ProvisionSteps(
    val s1: StepState = StepState.Pending,
    val s2: StepState = StepState.Pending,
    val s3: StepState = StepState.Pending,
    val s4: StepState = StepState.Pending,
    val s5: StepState = StepState.Pending,
    val connecting: Boolean = false,
    val errorKey: String? = null,
) {
    companion object {
        const val STEP_SCAN = 1
        const val STEP_KEYX = 2
        const val STEP_CONFIRM = 3
        const val STEP_WIFI = 4
        const val STEP_TCP = 5
        private const val STEP_DONE = 6

        /**
         * Builds a consistent 5-step snapshot where every step strictly before
         * [step] is [StepState.Done] (cyan), [step] itself is [StepState.Active]
         * (orange), and later steps stay [StepState.Pending].
         */
        fun atStep(step: Int, connecting: Boolean = true, errorKey: String? = null): ProvisionSteps {
            fun stateFor(index: Int): StepState = when {
                index < step -> StepState.Done
                index == step -> StepState.Active
                else -> StepState.Pending
            }
            return ProvisionSteps(
                s1 = stateFor(STEP_SCAN),
                s2 = stateFor(STEP_KEYX),
                s3 = stateFor(STEP_CONFIRM),
                s4 = stateFor(STEP_WIFI),
                s5 = stateFor(STEP_TCP),
                connecting = connecting,
                errorKey = errorKey,
            )
        }

        fun completed(): ProvisionSteps = atStep(STEP_DONE, connecting = false, errorKey = null)
    }
}

/** P2 top-bar + record state; mirrors UI-SPEC states.P2 vars. Link text is
 *  composed from string resources by the UI (connected vs reconnecting). */
data class ControlState(
    val firmware: String = "",
    val recording: Boolean = false,
    val seconds: Long = 0,
    val offline: Boolean = false,
    val sourceLabel: String = "",
    val tracking: Boolean = true,
    val zoom: Double? = null,
    val simulated: Boolean = false,
)

/** Commanded gimbal target shown in the angle card. */
data class GimbalTarget(val yawDeg: Float, val pitchDeg: Float)

/** One-shot user-visible outcomes; ViewModels map them to strings. */
sealed interface CameraNotice {
    data object PhotoTaken : CameraNotice
    data object Recentered : CameraNotice
    data object Flipped : CameraNotice
    data object RecordStarted : CameraNotice
    data object RecordStopped : CameraNotice
}

/** Stable failure keys; strings.xml maps them to user text. */
object FailureKeys {
    const val BLE_SCAN = "err_ble_scan"
    const val BLE_GATT = "err_ble_gatt"
    const val KEY_EXCHANGE = "err_key_exchange"
    const val NEED_CONFIRM = "err_need_confirm"
    const val AUTH_REJECTED = "err_auth_rejected"
    const val NO_CREDENTIALS = "err_no_credentials"
    const val WIFI_CONNECT = "err_wifi_connect"
    const val TCP_CONNECT = "err_tcp_connect"
    const val PERMISSION = "err_permission"
}

/** Motion link used by the motion streamer (real session or mock). */
interface MotionLink {
    fun sourceChanged(label: String)
    fun setAngle(pitch: Float, yaw: Float)
    suspend fun getAngle(): GimbalAngle?
    suspend fun sendRecenter()
}
