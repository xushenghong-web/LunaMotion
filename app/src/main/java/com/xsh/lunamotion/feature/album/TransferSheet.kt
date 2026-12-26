// Kotlin guideline compliant (android-kotlin-standard)
@file:Suppress("MagicNumber")
@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package com.xsh.lunamotion.feature.album

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xsh.lunamotion.R
import com.xsh.lunamotion.core.ui.TestTags
import com.xsh.lunamotion.core.ui.theme.Surface
import com.xsh.lunamotion.core.ui.theme.TextPrimary
import com.xsh.lunamotion.core.ui.theme.TextSecondary

private val TransferGreen = Color(0xFF4BDF9F)

@Composable
internal fun TransferBar(state: AlbumState, open: () -> Unit, modifier: Modifier = Modifier) {
    val task = state.active ?: state.tasks.firstOrNull() ?: return
    val total = state.completed + state.tasks.size
    Column(modifier.fillMaxWidth().background(Color(0xFF142C36))
        .testTag(TestTags.DOWNLOAD_QUEUE).clickable(onClick = open)) {
        LinearProgressIndicator(
            progress = { (state.completed + task.percent / 100f) / total },
            modifier = Modifier.fillMaxWidth().height(2.dp), color = TransferGreen,
        )
        Row(
            Modifier.fillMaxWidth().height(44.dp).padding(horizontal = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(R.drawable.ic_media_queue), null, Modifier.size(18.dp), tint = TransferGreen)
            Text(stringResource(task.status(state)) + "  ${state.completed}/$total", fontSize = 13.sp,
                color = TextPrimary)
            Text(task.file.name, Modifier.weight(1f), color = TextSecondary, fontSize = 11.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("${task.percent}%", color = TransferGreen, fontSize = 12.sp)
            Icon(painterResource(R.drawable.ic_media_up), null, Modifier.size(16.dp), tint = TextPrimary)
        }
    }
}

private fun Transfer.status(state: AlbumState) = when {
    failed -> R.string.album_failed
    paused -> R.string.album_paused
    state.active == this -> R.string.album_running
    else -> R.string.album_waiting
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TransferSheet(state: AlbumState, actions: AlbumActions, modifier: Modifier = Modifier) {
    ModalBottomSheet(
        onDismissRequest = actions.back, modifier = modifier.semantics { testTagsAsResourceId = true },
        containerColor = Surface, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        dragHandle = null,
    ) {
        Row(Modifier.padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.album_queue), Modifier.weight(1f), fontSize = 18.sp, color = TextPrimary)
            MediaIcon(R.drawable.ic_media_down, R.string.album_back, TestTags.QUEUE_CLOSE, actions.back)
        }
        LazyColumn {
            items(state.tasks, key = { it.file.path }) { task ->
                val file = task.file
                Row(Modifier.padding(start = 16.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(file.name, color = TextPrimary, fontSize = 12.sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(stringResource(task.status(state)) + "  ${task.percent}%",
                            color = TextSecondary, fontSize = 12.sp)
                        LinearProgressIndicator(
                            progress = { task.percent / 100f },
                            modifier = Modifier.fillMaxWidth().height(3.dp), color = TransferGreen,
                        )
                    }
                    val resume = task.paused || task.failed
                    MediaIcon(
                        if (resume) R.drawable.ic_media_play else R.drawable.ic_media_pause,
                        if (resume) R.string.album_continue else R.string.album_pause,
                        TestTags.QUEUE_TOGGLE + "_" + file.name, { actions.pause(file) },
                    )
                    MediaIcon(
                        R.drawable.ic_media_close, R.string.album_cancel,
                        TestTags.QUEUE_CANCEL + "_" + file.name, { actions.cancel(file) },
                    )
                }
            }
        }
    }
}
