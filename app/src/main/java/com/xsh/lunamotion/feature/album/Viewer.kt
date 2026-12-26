// Kotlin guideline compliant (android-kotlin-standard)
@file:Suppress("MagicNumber")

package com.xsh.lunamotion.feature.album

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xsh.lunamotion.R
import com.xsh.lunamotion.core.media.AlbumDevice
import com.xsh.lunamotion.core.media.Shot
import com.xsh.lunamotion.core.ui.TestTags
import com.xsh.lunamotion.core.ui.theme.Primary
import com.xsh.lunamotion.core.ui.theme.TextPrimary
import com.xsh.lunamotion.core.ui.theme.TextSecondary
import com.xsh.lunamotion.feature.control.ImmersiveBars
import kotlin.math.abs

@Composable
internal fun Viewer(
    state: AlbumState,
    actions: AlbumActions,
    current: Shot,
    link: AlbumDevice,
    clean: Boolean,
    toggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (clean) ImmersiveBars()
    val index = state.files.indexOf(current)
    val move: (Int) -> Unit = { step -> state.files.getOrNull(index + step)?.let { actions.view(it.path) } }
    val zoom = remember(current.path) { PhotoZoom() }
    Column(modifier) {
        if (!clean) ViewerTitle(current, index + 1, state.files.size, actions.back)
        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
            if (current.video) {
                VideoViewer(link, current, actions, clean, state.confirm.isNotEmpty() || state.queue || state.deleting)
            } else {
                PhotoViewer(link, current, actions, zoom)
            }
            Box(Modifier.fillMaxSize().testTag(TestTags.MEDIA_STAGE).gestures(zoom, toggle, move))
            if (!clean) ViewerButtons(index, state.files.lastIndex, current.video, zoom, move)
        }
    }
}

@Composable
private fun ViewerTitle(file: Shot, number: Int, count: Int, back: () -> Unit) {
    Row(Modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
        MediaIcon(R.drawable.ic_media_back, R.string.album_back, TestTags.VIEWER_BACK, back)
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
            Text("${file.day}  ${file.time}", fontSize = 14.sp, color = TextPrimary)
            val size = android.text.format.Formatter.formatShortFileSize(
                androidx.compose.ui.platform.LocalContext.current, file.bytes,
            )
            Text("${file.name} · $size", fontSize = 10.sp, color = TextSecondary,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text("$number / $count", Modifier.padding(horizontal = 12.dp), fontSize = 13.sp, color = TextPrimary)
    }
}

private class PhotoZoom {
    var scale by mutableFloatStateOf(1f)
    var offset by mutableStateOf(Offset.Zero)
    var viewport = IntSize.Zero
    var photo = IntSize.Zero

    fun change(factor: Float, delta: Offset = Offset.Zero) {
        if (photo.width == 0 || viewport.width == 0) return
        scale = (scale * factor).coerceIn(1f, 5f)
        val fit = minOf(viewport.width.toFloat() / photo.width, viewport.height.toFloat() / photo.height)
        val x = ((photo.width * fit * scale - viewport.width) / 2f).coerceAtLeast(0f)
        val y = ((photo.height * fit * scale - viewport.height) / 2f).coerceAtLeast(0f)
        offset = Offset((offset.x + delta.x).coerceIn(-x, x), (offset.y + delta.y).coerceIn(-y, y))
    }
}

@Composable
private fun Modifier.gestures(zoom: PhotoZoom, toggle: () -> Unit, move: (Int) -> Unit): Modifier {
    val onTap by androidx.compose.runtime.rememberUpdatedState(toggle)
    val onMove by androidx.compose.runtime.rememberUpdatedState(move)
    return pointerInput(zoom) {
        awaitEachGesture {
            val start = awaitFirstDown()
            var multi = zoom.scale > 1f
            var dragged = false
            var delta: Offset
            do {
                val event = awaitPointerEvent()
                delta = event.changes.first().position - start.position
                multi = multi || event.changes.size > 1
                dragged = dragged || delta.getDistance() > viewConfiguration.touchSlop || event.changes.size > 1
                if (multi) zoom.change(event.calculateZoom(), event.calculatePan())
                event.changes.forEach { it.consume() }
            } while (event.changes.any { it.pressed })
            if (!dragged) {
                onTap()
            } else if (!multi && abs(delta.x) > maxOf(42.dp.toPx(), abs(delta.y))) {
                onMove(if (delta.x > 0) -1 else 1)
            }
        }
    }
}

@Composable
private fun PhotoViewer(link: AlbumDevice, current: Shot, actions: AlbumActions, zoom: PhotoZoom) {
    var busy by remember(current.path) { mutableStateOf(true) }
    var image by remember(link, current.path) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(link, current.path) {
        image = actions.image(link, current, true)
        busy = false
    }
    val photo = image
    when {
        photo != null -> Box(Modifier.fillMaxSize().clipToBounds()) {
            Image(
                photo.asImageBitmap(), current.name,
                Modifier.fillMaxSize().onSizeChanged {
                    zoom.photo = IntSize(photo.width, photo.height)
                    zoom.viewport = it
                    zoom.change(1f)
                }.graphicsLayer {
                    scaleX = zoom.scale
                    scaleY = zoom.scale
                    translationX = zoom.offset.x
                    translationY = zoom.offset.y
                },
            )
        }
        busy -> CircularProgressIndicator(color = Primary)
        else -> Text(stringResource(R.string.album_media_error), color = TextSecondary)
    }
}

@Composable
private fun ViewerButtons(index: Int, last: Int, video: Boolean, zoom: PhotoZoom, move: (Int) -> Unit) {
    Box(Modifier.fillMaxSize().padding(6.dp)) {
        val circle = Modifier.background(Color.Black.copy(0.45f), CircleShape)
        if (index > 0) {
            MediaIcon(R.drawable.ic_media_back, R.string.album_previous, TestTags.PREV_MEDIA,
                { move(-1) }, circle.align(Alignment.CenterStart))
        }
        if (index < last) {
            MediaIcon(R.drawable.ic_media_next, R.string.album_next, TestTags.NEXT_MEDIA,
                { move(1) }, circle.align(Alignment.CenterEnd))
        }
        if (!video) {
            Row(circle.align(Alignment.BottomCenter), verticalAlignment = Alignment.CenterVertically) {
                MediaIcon(R.drawable.ic_media_minus, R.string.album_zoom_out, TestTags.SCALE_DOWN,
                    { zoom.change(0.5f) })
                Text("${(zoom.scale * 10).toInt() / 10f}×", color = TextPrimary, fontSize = 13.sp)
                MediaIcon(R.drawable.ic_media_plus, R.string.album_zoom_in, TestTags.SCALE_UP, { zoom.change(2f) })
            }
        }
    }
}
