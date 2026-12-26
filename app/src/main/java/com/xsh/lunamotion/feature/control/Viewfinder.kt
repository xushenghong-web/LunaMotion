// Kotlin guideline compliant (android-kotlin-standard)
package com.xsh.lunamotion.feature.control

import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleStartEffect
import com.xsh.lunamotion.R
import com.xsh.lunamotion.core.ui.TestTags
import com.xsh.lunamotion.core.ui.theme.TextSecondary

/** Keep the texture in the same composition slot across layout changes. */
@Composable
internal fun Viewfinder(
    state: ControlUiState,
    full: Boolean,
    onSurface: (Surface?) -> Unit,
    onTap: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val view = LocalView.current
    var active by remember { mutableStateOf(false) }
    val running = state.monitor && state.connected
    LifecycleStartEffect(running) {
        active = running
        view.keepScreenOn = running
        onStopOrDispose {
            active = false
            view.keepScreenOn = false
        }
    }
    val available = running && active && state.preview.picture == Picture.Live
    val label = stringResource(if (full) R.string.monitor_controls else R.string.zoom_toggle)
    Box(
        modifier.background(Color.Black).testTag(TestTags.VIEWFINDER)
            .clickable(enabled = available || full, onClickLabel = label, onClick = onTap),
        contentAlignment = Alignment.Center,
    ) {
        if (active && running) {
            // Real video is zoomed optically/digitally by the camera. Scale only the mock sample.
            val scale = if (state.control.simulated) state.control.zoom?.toFloat() ?: 1f else 1f
            VideoTexture(state.preview.ratio, scale, onSurface)
        }
        if (!available) {
            val status = when {
                !state.monitor -> R.string.monitor_off
                !active -> R.string.monitor_paused
                state.preview.picture == Picture.Interrupted -> R.string.monitor_retry
                else -> R.string.monitor_loading
            }
            Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
                Text(stringResource(status), Modifier.testTag(TestTags.STREAM_STATUS), color = TextSecondary)
            }
        }
    }
}

@Composable
private fun VideoTexture(ratio: Float, scale: Float, onSurface: (Surface?) -> Unit) {
    val notify by rememberUpdatedState(onSurface)
    val listener = remember { TextureListener { notify(it) } }
    DisposableEffect(listener) { onDispose { listener.detach() } }
    val transform = if (scale == 1f) {
        Modifier
    } else {
        Modifier.graphicsLayer { clip = true }.graphicsLayer {
            scaleX = scale
            scaleY = scale
        }
    }
    AndroidView(
        factory = { context -> TextureView(context).apply { surfaceTextureListener = listener } },
        modifier = Modifier.aspectRatio(ratio).then(transform),
    )
}

private class TextureListener(private val notify: (Surface?) -> Unit) : TextureView.SurfaceTextureListener {
    private var output: Surface? = null

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        output = Surface(texture)
        notify(output)
    }

    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit

    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = com.xsh.lunamotion.core.log.LinkMetrics.shown()

    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        detach()
        return true
    }

    fun detach() {
        val current = output ?: return
        output = null
        notify(null)
        current.release()
    }
}
