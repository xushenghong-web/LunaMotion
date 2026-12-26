// Kotlin guideline compliant (android-kotlin-standard)
package com.xsh.lunamotion.feature.control

import android.app.Activity
import android.view.Surface
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.xsh.lunamotion.R
import com.xsh.lunamotion.core.device.AppPhase
import com.xsh.lunamotion.core.device.ControlState
import com.xsh.lunamotion.core.device.GimbalTarget
import com.xsh.lunamotion.core.log.L
import com.xsh.lunamotion.core.ui.TestTags
import com.xsh.lunamotion.core.ui.theme.LunaMotionTheme
import com.xsh.lunamotion.core.ui.theme.Primary
import com.xsh.lunamotion.core.ui.theme.TextSecondary
import kotlinx.coroutines.delay

/** FR-014..018. Display changes never rebind the motion source. */
@Composable
fun ControlScreen(
    state: ControlUiState,
    formattedTime: String,
    onRecenter: () -> Unit,
    onFlip: () -> Unit,
    onTracking: () -> Unit,
    onZoom: (Double) -> Unit,
    onPhoto: () -> Unit,
    onRecordToggle: () -> Unit,
    onStartMotion: () -> Unit,
    onStopMotion: () -> Unit,
    onMonitorToggle: () -> Unit,
    onAlbum: () -> Unit,
    onSurface: (Surface?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val start by rememberUpdatedState(onStartMotion)
    val stop by rememberUpdatedState(onStopMotion)
    DisposableEffect(state.connected) {
        if (state.connected) start()
        onDispose { stop() }
    }
    ControlContent(
        state, formattedTime, onSurface,
        Controls(onRecenter, onTracking, onZoom, onPhoto, onRecordToggle, onMonitorToggle, onAlbum, onFlip),
        modifier,
    )
}

@Composable
private fun ControlContent(
    state: ControlUiState,
    formattedTime: String,
    onSurface: (Surface?) -> Unit,
    actions: Controls,
    modifier: Modifier = Modifier,
) {
    val overlay = rememberOverlay(state)
    val full = overlay.full
    val exit = {
        L.breadcrumb("btn_exit_full click")
        overlay.shown = false
        overlay.full = false
    }
    BackHandler(enabled = full, onBack = exit)
    if (full) ImmersiveBars()
    BoxWithConstraints(
        modifier.fillMaxSize().testTag(TestTags.PAGE_P2)
            .background(if (full) Color.Black else MaterialTheme.colorScheme.background)
            .safeDrawingPadding().observeTouches(overlay),
    ) {
        val wide = maxWidth > maxHeight
        val compact = !wide && maxHeight < 660.dp
        val top = if (wide || compact) 48.dp else 72.dp
        val panelHeight = if (wide || compact) 256.dp else 372.dp
        val inset = if (wide) 16.dp else 0.dp
        val video = when {
            full -> Modifier
            wide -> Modifier.padding(start = inset, end = 272.dp + inset, top = top, bottom = 8.dp)
            else -> Modifier.padding(top = top, bottom = panelHeight)
        }
        PreviewArea(state, overlay, actions, onSurface, Modifier.matchParentSize().then(video))
        if (!full) {
            StatusRow(state, formattedTime, Modifier.fillMaxWidth().height(top).padding(horizontal = 16.dp))
            val panel = if (wide) {
                Modifier.align(Alignment.TopEnd).padding(top = top, end = inset).width(256.dp)
            } else {
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(panelHeight).padding(horizontal = 16.dp)
            }
            ControlPanel(state, actions, wide || compact, modifier = panel)
        } else if (overlay.shown) {
            OverlayKeys(state, actions, Modifier.align(Alignment.BottomCenter).padding(12.dp, 22.dp))
        }
        if (state.offline) OfflineOverlay()
        if (full) {
            FullHeader(state, formattedTime, exit)
        }
    }
}

@Composable
private fun rememberOverlay(state: ControlUiState): OverlayVisibility {
    val overlay = rememberSaveable(
        saver = Saver(save = { it.full }, restore = { saved -> OverlayVisibility().apply { full = saved } }),
    ) { OverlayVisibility() }
    val live = state.monitor && state.connected && state.preview.picture == Picture.Live
    LaunchedEffect(live) { if (!live) overlay.shown = false }
    LaunchedEffect(overlay.shown, overlay.touch) {
        if (overlay.shown && !overlay.pressed) {
            delay(OVERLAY_TIMEOUT_MS)
            overlay.shown = false
        }
    }
    return overlay
}

@Composable
private fun PreviewArea(
    state: ControlUiState,
    overlay: OverlayVisibility,
    actions: Controls,
    onSurface: (Surface?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val full = overlay.full
    val live = state.monitor && state.connected && state.preview.picture == Picture.Live
    val expand = {
        L.breadcrumb("btn_expand click")
        overlay.full = true
        overlay.shown = false
    }
    Box(modifier) {
        Viewfinder(
            state, full, onSurface, {
                L.breadcrumb("viewfinder click")
                overlay.shown = !overlay.shown
            },
            modifier = Modifier.matchParentSize(),
        )
        if (state.connected && (!full || (overlay.shown && !state.control.recording))) {
            val opacity = if (state.control.recording) 0.55f else 1f
            Box(Modifier.align(Alignment.TopStart).padding(if (full) 10.dp else 6.dp).alpha(opacity)) {
                MonitorIcon(R.drawable.ic_media_album, R.string.album, TestTags.BTN_ALBUM, true, actions.album)
            }
        }
        if (live && !full) {
            Box(Modifier.align(Alignment.TopEnd).padding(6.dp)) {
                MonitorIcon(R.drawable.ic_expand, R.string.monitor_full, TestTags.BTN_EXPAND, true, expand)
            }
        }
        if (live && overlay.shown) {
            ZoomOverlay(state.control.zoom, full, actions.zoom, Modifier.align(Alignment.BottomCenter))
        }
    }
}

private const val OVERLAY_TIMEOUT_MS = 4_000L

private class OverlayVisibility {
    var full by mutableStateOf(false)
    var shown by mutableStateOf(false)
    var touch by mutableIntStateOf(0)
    var pressed = false
}

/** Observe without consuming child events. Holding the zoom thumb suspends the hide timer. */
private fun Modifier.observeTouches(overlay: OverlayVisibility) = pointerInput(overlay) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        overlay.pressed = true
        overlay.touch++
        try {
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
            } while (event.changes.any { it.pressed })
        } finally {
            overlay.pressed = false
            overlay.touch++
        }
    }
}

@Composable
internal fun ImmersiveBars() {
    val window = (LocalContext.current as? Activity)?.window ?: return
    val view = LocalView.current
    DisposableEffect(window, view) {
        val controller = WindowCompat.getInsetsController(window, view)
        val old = controller.systemBarsBehavior
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            controller.show(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior = old
        }
    }
}

@Composable
private fun StatusRow(state: ControlUiState, time: String, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.size(8.dp).background(Primary, CircleShape).testTag(TestTags.LINK_DOT))
        Text(
            stringResource(if (state.connected) R.string.link_connected else R.string.link_reconnecting),
            Modifier.testTag(TestTags.LINK_TEXT), style = MaterialTheme.typography.titleMedium,
        )
        Text(
            state.control.firmware, Modifier.weight(1f).testTag(TestTags.FW_TEXT),
            color = TextSecondary, fontSize = 12.sp, maxLines = 1,
        )
        if (state.control.recording) RecordTime(time)
    }
}

@Composable
private fun FullHeader(state: ControlUiState, time: String, onExit: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
        if (state.control.recording) RecordTime(time)
        Spacer(Modifier.weight(1f))
        MonitorIcon(R.drawable.ic_exit_full, R.string.monitor_exit, TestTags.BTN_EXIT_FULL, true, onExit)
    }
}

@Composable
private fun RecordTime(time: String) {
    Row(
        Modifier.background(Color(0xFF411E27), RoundedCornerShape(18.dp))
            .padding(horizontal = 9.dp, vertical = 4.dp).testTag(TestTags.REC_PILL),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(8.dp).background(MaterialTheme.colorScheme.error, CircleShape))
        Spacer(Modifier.size(5.dp))
        Text(
            stringResource(R.string.rec_pill_prefix) + time, Modifier.testTag(TestTags.REC_TIME),
            color = Color(0xFFFFABAE), fontSize = 12.sp, lineHeight = 16.sp,
        )
    }
}

@Composable
private fun OfflineOverlay() {
    Box(
        Modifier.fillMaxSize().background(Color(0xD9060A0E)).testTag(TestTags.OFFLINE_OVERLAY),
        contentAlignment = Alignment.Center,
    ) {
        Text(stringResource(R.string.offline_overlay), style = MaterialTheme.typography.titleMedium)
    }
}

@Preview(widthDp = 360, heightDp = 800)
@Composable
private fun ControlConnectedPreview() {
    LunaMotionTheme {
        ControlContent(
            ControlUiState(ControlState(firmware = "v1.2.7"), GimbalTarget(-32.5f, 10.2f), AppPhase.Connected),
            "00:00", {}, Controls({}, {}, {}, {}, {}, {}),
        )
    }
}

@Preview(widthDp = 800, heightDp = 360)
@Composable
private fun ControlOfflinePreview() {
    LunaMotionTheme {
        ControlContent(ControlUiState(phase = AppPhase.Reconnecting), "00:00", {}, Controls({}, {}, {}, {}, {}, {}))
    }
}
