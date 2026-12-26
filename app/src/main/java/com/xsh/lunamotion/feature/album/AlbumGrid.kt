// Kotlin guideline compliant (android-kotlin-standard)
@file:Suppress("MagicNumber")

package com.xsh.lunamotion.feature.album

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xsh.lunamotion.R
import com.xsh.lunamotion.core.media.AlbumDevice
import com.xsh.lunamotion.core.media.Shot
import com.xsh.lunamotion.core.media.mediaTime
import com.xsh.lunamotion.core.ui.TestTags
import com.xsh.lunamotion.core.ui.theme.OnPrimary
import com.xsh.lunamotion.core.ui.theme.Primary
import com.xsh.lunamotion.core.ui.theme.Surface
import com.xsh.lunamotion.core.ui.theme.TextPrimary
import com.xsh.lunamotion.core.ui.theme.TextSecondary
import kotlinx.coroutines.delay

@Composable
internal fun AlbumGrid(
    state: AlbumState,
    actions: AlbumActions,
    link: AlbumDevice,
    grid: LazyGridState,
    modifier: Modifier = Modifier,
) {
    val days = remember(state.files) { state.files.groupBy { it.date } }
    val order = remember(state.selected) { state.selected.withIndex().associate { it.value to it.index + 1 } }
    val jobs = remember(state.tasks) { state.tasks.associateBy { it.file.path } }
    BoxWithConstraints(modifier) {
        val wide = maxWidth > maxHeight
        Column(Modifier.fillMaxSize()) {
            AlbumTitle(state, actions, wide)
            if (days.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(stringResource(R.string.album_empty), color = TextSecondary)
                }
            }
            LazyVerticalGrid(
                GridCells.Fixed(if (wide) 6 else 3),
                state = grid,
                modifier = Modifier.fillMaxSize().padding(horizontal = 3.dp).testTag(TestTags.ALBUM_GRID)
                    .rangeInput(grid, state, actions),
                horizontalArrangement = Arrangement.spacedBy(3.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                days.forEach { (date, group) ->
                    item(key = date, span = { GridItemSpan(maxLineSpan) }) {
                        Row(Modifier.padding(horizontal = 10.dp, vertical = 4.dp)) {
                            Text(group.first().day, Modifier.padding(end = 9.dp), color = TextPrimary,
                                fontSize = 13.sp, fontWeight = FontWeight.Bold)
                            Text(stringResource(R.string.album_count, group.size), color = TextSecondary,
                                fontSize = 11.sp)
                        }
                    }
                    items(group, key = { it.path }) { file ->
                        val number = order[file.path]
                        val mark = if (state.selecting) number ?: 0 else null
                        Tile(file, link, actions, mark, jobs[file.path]) {
                            when {
                                !state.selecting -> actions.view(file.path)
                                number == null -> actions.select(state.selected + file.path)
                                else -> actions.select(state.selected - file.path)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AlbumTitle(state: AlbumState, actions: AlbumActions, wide: Boolean) {
    Row(
        Modifier.fillMaxWidth().height(if (wide) 48.dp else 52.dp).padding(end = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MediaIcon(R.drawable.ic_media_back, R.string.album_back, TestTags.ALBUM_BACK, actions.back)
        val title = if (state.selecting) {
            stringResource(R.string.album_selected, state.selected.size)
        } else {
            stringResource(R.string.album)
        }
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
            Text(title, color = TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            if (!state.selecting) {
                Text(stringResource(R.string.album_count, state.files.size), Modifier.padding(start = 7.dp),
                    color = TextSecondary, fontSize = 12.sp)
            }
        }
        TextButton(
            { if (state.selecting) actions.back() else actions.select(emptySet()) },
            Modifier.testTag(TestTags.SELECT_MODE),
            colors = ButtonDefaults.textButtonColors(containerColor = Primary.copy(0.16f)),
        ) {
            val label = if (state.selecting) R.string.album_cancel else R.string.album_select
            Text(stringResource(label), color = Primary)
        }
    }
}

private class RangeDrag(val files: List<Shot>, val grid: LazyGridState) {
    private val indices = files.withIndex().associate { it.value.path to it.index }
    private var base = emptySet<String>()
    private var anchor = -1
    var position by mutableStateOf<Offset?>(null)
        private set

    private fun nearest(point: Offset): Int {
        val item = grid.layoutInfo.visibleItemsInfo.filter { it.key as? String in indices }.minByOrNull {
            val center = Offset(it.offset.x + it.size.width / 2f, it.offset.y + it.size.height / 2f)
            (center - point).getDistanceSquared()
        }
        return indices[item?.key as? String] ?: -1
    }

    fun start(point: Offset, selected: Set<String>, actions: AlbumActions) {
        base = selected
        anchor = nearest(point)
        move(point, actions)
    }

    fun move(point: Offset, actions: AlbumActions) {
        position = point
        if (anchor >= 0) actions.select(selectedRange(files, base, anchor, nearest(point)))
    }

    fun stop() {
        position = null
    }
}

@Composable
private fun Modifier.rangeInput(grid: LazyGridState, state: AlbumState, actions: AlbumActions): Modifier {
    val selected by rememberUpdatedState(state.selected)
    val drag = remember(grid, state.files) { RangeDrag(state.files, grid) }
    val edge = with(androidx.compose.ui.platform.LocalDensity.current) { 48.dp.toPx() }
    LaunchedEffect(drag, drag.position != null) {
        while (drag.position != null) {
            val point = drag.position ?: break
            val delta = when {
                point.y < edge -> -edge / 7f
                point.y > grid.layoutInfo.viewportEndOffset - edge -> edge / 7f
                else -> 0f
            }
            if (delta != 0f && grid.scrollBy(delta) != 0f) drag.move(point, actions)
            delay(16)
        }
    }
    return pointerInput(drag) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val press = awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
            drag.start(press.position, selected, actions)
            try {
                // After a long press take the gesture before the grid's scroll handler sees movement.
                do {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.firstOrNull() ?: break
                    change.consume()
                    drag.move(change.position, actions)
                } while (change.pressed)
            } finally {
                drag.stop()
            }
        }
    }
}

@Composable
private fun Tile(
    file: Shot,
    link: AlbumDevice,
    actions: AlbumActions,
    mark: Int?,
    task: Transfer?,
    click: () -> Unit,
) {
    var image by remember(link, file.path) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(link, file.path) { image = actions.image(link, file, false) }
    Box(
        Modifier.aspectRatio(1f).background(Surface).testTag(TestTags.ALBUM_ITEM + "_" + file.name)
            .clickable(onClick = click),
    ) {
        image?.let { Image(it.asImageBitmap(), file.name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
        if (file.video) {
            Text(
                "▶  " + mediaTime(file.seconds),
                Modifier.align(Alignment.BottomEnd).padding(5.dp).background(Color.Black.copy(0.62f), CircleShape)
                    .padding(horizontal = 7.dp, vertical = 2.dp),
                fontSize = 11.sp, color = Color.White,
            )
        }
        val selected = mark != null && mark > 0
        if (selected) Box(Modifier.fillMaxSize().background(Primary.copy(0.23f)).border(2.dp, Primary))
        val color = when {
            selected -> Primary
            mark == null && file.saved -> Color(0xFF38CD94)
            else -> Color.Black.copy(0.56f)
        }
        Box(
            Modifier.align(Alignment.TopEnd).padding(6.dp).size(24.dp).background(color, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Mark(mark, task, file.saved)
        }
    }
}

@Composable
private fun Mark(mark: Int?, task: Transfer?, saved: Boolean) {
    val green = Color(0xFF4BDF9F)
    when {
        mark == 0 -> Box(Modifier.fillMaxSize().border(1.dp, Color.White, CircleShape))
        mark != null -> Text(mark.toString(), fontSize = 12.sp, color = OnPrimary)
        saved -> Icon(painterResource(R.drawable.ic_media_check), null, Modifier.size(16.dp), tint = OnPrimary)
        task != null -> CircularProgressIndicator(
            progress = { task.percent / 100f }, modifier = Modifier.size(19.dp), color = green,
            strokeWidth = 2.dp, trackColor = Color.White.copy(0.35f),
        )
        else -> Icon(painterResource(R.drawable.ic_media_download), null, Modifier.size(15.dp), tint = Color.White)
    }
}
