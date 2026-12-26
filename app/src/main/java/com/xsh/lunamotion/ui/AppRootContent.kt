// Kotlin guideline compliant (android-kotlin-standard)
package com.xsh.lunamotion.ui
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.xsh.lunamotion.R
import com.xsh.lunamotion.core.device.AppPhase
import com.xsh.lunamotion.core.device.CameraNotice
import com.xsh.lunamotion.core.di.AppContainer
import com.xsh.lunamotion.core.log.L
import com.xsh.lunamotion.feature.album.AlbumScreen
import com.xsh.lunamotion.feature.album.AlbumViewModel
import com.xsh.lunamotion.feature.connect.ConnectScreen
import com.xsh.lunamotion.feature.connect.ConnectViewModel
import com.xsh.lunamotion.feature.control.ControlScreen
import com.xsh.lunamotion.feature.control.ControlViewModel

/**
 * Page host: P1 connect flow ↔ P2 control, plus the snackbar that renders
 * one-shot [CameraNotice]s (UI-SPEC `toast` actions). Breadcrumbs mirror the
 * prototype engine format (`<el> <on>` / `page <P>`).
 */
@Composable
fun AppRootContent(
    container: AppContainer,
    ensurePermissions: (onGranted: () -> Unit) -> Unit,
    modifier: Modifier = Modifier,
    connectViewModel: ConnectViewModel = viewModel(
        factory = remember {
            viewModelFactory { initializer { ConnectViewModel(container.gateway) } }
        },
    ),
    controlViewModel: ControlViewModel = viewModel(
        factory = remember {
            viewModelFactory { initializer { ControlViewModel(container.gateway) } }
        },
    ),
    album: AlbumViewModel = viewModel(
        factory = remember { viewModelFactory { initializer { AlbumViewModel(container.album, container.gateway) } } },
    ),
) {
    val media by album.ui.collectAsStateWithLifecycle()
    val screens = rememberSaveableStateHolder()
    val connectState by connectViewModel.uiState.collectAsStateWithLifecycle()
    val showControl = connectState.phase in setOf(AppPhase.Connected, AppPhase.Reconnecting)
    val snackbar = rememberNotices(showControl, album::foreground, album.notices, controlViewModel.notices)

    Box(modifier) {
        if (showControl && media.visible) {
            AlbumScreen(media, album.actions)
        } else if (showControl) {
            screens.SaveableStateProvider("P2") {
                val state by controlViewModel.uiState.collectAsStateWithLifecycle()
                ControlScreen(
                    state = state,
                    formattedTime = controlViewModel.formatSeconds(state.control.seconds),
                    onSurface = controlViewModel::onSurface,
                    onAlbum = album::open,
                    onMonitorToggle = controlViewModel::onMonitorToggle,
                    onRecenter = {
                        L.breadcrumb("btn_recenter click")
                        controlViewModel.onRecenter()
                    },
                    onFlip = {
                        L.breadcrumb("btn_flip click")
                        controlViewModel.onFlip()
                    },
                    onZoom = controlViewModel::onZoom,
                    onTracking = {
                        L.breadcrumb("btn_tracking toggle")
                        controlViewModel.onTracking()
                    },
                    onPhoto = {
                        L.breadcrumb("btn_photo click")
                        controlViewModel.onPhoto()
                    },
                    onRecordToggle = {
                        L.breadcrumb("btn_record click")
                        controlViewModel.onRecordToggle()
                    },
                    onStartMotion = controlViewModel::onStartMotion,
                    onStopMotion = controlViewModel::onStopMotion,
                )
            }
        } else {
            ConnectScreen(
                state = connectState,
                onConnect = {
                    L.breadcrumb("btn_connect click")
                    ensurePermissions { connectViewModel.onConnect() }
                },
            )
        }
        SnackbarHost(snackbar, Modifier.align(androidx.compose.ui.Alignment.Center))
    }
}

private fun CameraNotice.message() = when (this) {
    CameraNotice.PhotoTaken -> R.string.toast_photo_done
    CameraNotice.Recentered -> R.string.toast_recenter_done
    CameraNotice.Flipped -> R.string.toast_flip_done
    CameraNotice.RecordStarted -> R.string.toast_record_started
    CameraNotice.RecordStopped -> R.string.toast_record_stopped
}

@Composable
private fun rememberNotices(
    showControl: Boolean,
    foreground: (Boolean) -> Unit,
    messages: kotlinx.coroutines.flow.Flow<Int>,
    notices: kotlinx.coroutines.flow.Flow<CameraNotice>,
): SnackbarHostState {
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    LifecycleStartEffect(Unit) {
        foreground(true)
        onStopOrDispose { foreground(false) }
    }
    LaunchedEffect(Unit) {
        messages.collect { snackbar.showSnackbar(context.getString(it)) }
    }

    LaunchedEffect(showControl) { L.breadcrumb("page ${if (showControl) "P2" else "P1"}") }

    LaunchedEffect(Unit) {
        notices.collect { notice ->
            if (notice != CameraNotice.RecordStarted && notice != CameraNotice.RecordStopped) {
                snackbar.showSnackbar(context.getString(notice.message()))
            }
        }
    }

    return snackbar
}
