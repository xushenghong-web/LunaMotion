// Kotlin guideline compliant (android-kotlin-standard)
package com.xsh.lunamotion.feature.control
import android.view.Surface
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.xsh.lunamotion.core.device.AppPhase
import com.xsh.lunamotion.core.device.CameraGateway
import com.xsh.lunamotion.core.device.CameraNotice
import com.xsh.lunamotion.core.device.ControlState
import com.xsh.lunamotion.core.device.GimbalTarget
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** P2 UI state: control status + displayed target + connectivity. */
data class ControlUiState(
    val control: ControlState = ControlState(),
    val target: GimbalTarget = GimbalTarget(0f, 0f),
    val phase: AppPhase = AppPhase.Idle,
    val monitor: Boolean = true,
    val preview: PreviewState = PreviewState(),
) {
    val offline: Boolean get() = control.offline || phase == AppPhase.Reconnecting
    val connected: Boolean get() = phase == AppPhase.Connected && !offline
}

class ControlViewModel(private val gateway: CameraGateway) : ViewModel() {

    private val player = PreviewPlayer(gateway)
    private val surface = MutableStateFlow<Surface?>(null)
    private val enabled = MutableStateFlow(true)
    private val preview = MutableStateFlow(PreviewState())

    val uiState: StateFlow<ControlUiState> =
        combine(gateway.control, gateway.target, gateway.phase, enabled, preview) { control, target, phase, on, video ->
            ControlUiState(control, target, phase, on, video)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(SUBSCRIBE_STOP_MS), ControlUiState())

    /** One-shot outcomes from the gateway (photo/recenter/record...). */
    val notices: SharedFlow<CameraNotice> = gateway.notices

    init {
        viewModelScope.launch {
            combine(gateway.phase, enabled, surface) { phase, on, target ->
                if (phase == AppPhase.Provisioning) enabled.value = true
                target.takeIf { phase == AppPhase.Connected && on }
            }.distinctUntilChanged().collectLatest { target ->
                preview.value = PreviewState()
                if (target != null) player.play(target) { preview.value = it }
            }
        }
    }

    fun onSurface(target: Surface?) {
        surface.value = target
    }

    fun onMonitorToggle() {
        enabled.value = !enabled.value
    }

    fun onRecenter() = gateway.recenter()

    fun onFlip() = gateway.flip()

    fun onTracking() = gateway.toggleTracking()

    fun onZoom(scale: Double) = gateway.setZoom(scale)

    fun onPhoto() = gateway.photo()

    fun onRecordToggle() = gateway.recordToggle()

    fun onStartMotion() = gateway.startMotion()

    fun onStopMotion() = gateway.stopMotion()

    /** "MM:SS" for the record pill (UI-SPEC rec_time). */
    fun formatSeconds(seconds: Long): String {
        val clamped = seconds.coerceAtLeast(0)
        return "%02d:%02d".format(clamped / SECONDS_PER_MINUTE, clamped % SECONDS_PER_MINUTE)
    }

    private companion object {
        const val SUBSCRIBE_STOP_MS = 5_000L
        const val SECONDS_PER_MINUTE = 60L
    }
}
