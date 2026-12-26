// Kotlin guideline compliant (android-kotlin-standard)
@file:Suppress("MagicNumber")
@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package com.xsh.lunamotion.feature.album

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.xsh.lunamotion.R
import com.xsh.lunamotion.core.ui.TestTags
import com.xsh.lunamotion.core.ui.theme.Background
import com.xsh.lunamotion.core.ui.theme.Primary
import com.xsh.lunamotion.core.ui.theme.Surface
import com.xsh.lunamotion.core.ui.theme.TextPrimary

/** P3 and P4 share a single back stack, grid position, and transfer queue. */
@Composable
internal fun AlbumScreen(state: AlbumState, actions: AlbumActions, modifier: Modifier = Modifier) {
    val grid = rememberLazyGridState()
    val download = rememberDownload(actions.enqueue)
    var clean by remember(state.viewing != null) { mutableStateOf(false) }
    val back = {
        if (clean) clean = false else actions.back()
    }
    BackHandler(onBack = back)
    val tag = if (state.viewing == null) TestTags.PAGE_P3 else TestTags.PAGE_P4
    Box(modifier.fillMaxSize().background(if (state.viewing == null) Background else Color.Black)
        .testTag(tag).safeDrawingPadding()) {
        val link = state.link
        if (link != null) {
            Column(Modifier.fillMaxSize()) {
                val area = Modifier.weight(1f).fillMaxWidth()
                val current = state.current
                if (current == null) {
                    AlbumGrid(state, actions, link, grid, area)
                } else {
                    Viewer(state, actions, current, link, clean, { clean = !clean }, area)
                }
                if (!clean) {
                    if (state.selecting || current != null) MediaActions(state, download, actions.askDelete)
                    TransferBar(state, actions.queue)
                }
            }
        }
        AlbumLayers(state, actions)
    }
}

internal class AlbumActions(vm: AlbumViewModel) {
    val enqueue = vm::enqueue
    val askDelete = vm::askDelete
    val back = vm::back
    val reload = vm::reload
    val select = vm::select
    val view = vm::view
    val queue = vm::queue
    val pause = vm::pause
    val cancel = vm::cancel
    val confirm = vm::confirmDelete
    val image = vm::image
    val movie = vm::movie
}

@Composable
private fun rememberDownload(enqueue: () -> Unit): () -> Unit {
    val context = LocalContext.current
    val permission = Manifest.permission.WRITE_EXTERNAL_STORAGE
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) enqueue() else Toast.makeText(context, R.string.album_permission, Toast.LENGTH_SHORT).show()
    }
    return {
        if (Build.VERSION.SDK_INT > 28 ||
            ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
        ) {
            enqueue()
        } else {
            launcher.launch(permission)
        }
    }
}

@Composable
private fun AlbumLayers(state: AlbumState, actions: AlbumActions) {
    if (state.queue && state.link != null) TransferSheet(state, actions)
    if (state.confirm.isNotEmpty()) ConfirmDelete(state, actions)
    if (state.loading || state.deleting || state.problem != null) {
        Box(Modifier.fillMaxSize().background(Background), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (state.problem == null) {
                    CircularProgressIndicator(color = Primary)
                    if (state.deleting) Text(stringResource(R.string.album_deleting), color = TextPrimary)
                } else {
                    Text(stringResource(state.problem), color = TextPrimary)
                    TextButton(actions.reload, Modifier.testTag(TestTags.ALBUM_RECOVER)) {
                        Text(stringResource(R.string.album_recover))
                    }
                }
                if (!state.deleting) {
                    TextButton(actions.back, Modifier.testTag(TestTags.LEAVE_ALBUM)) {
                        Text(stringResource(R.string.album_return))
                    }
                }
            }
        }
    }
}

@Composable
private fun ConfirmDelete(state: AlbumState, actions: AlbumActions) {
    val missing = state.files.count { it.path in state.confirm && !it.saved }
    val jobs = state.tasks.count { it.file.path in state.confirm }
    AlertDialog(
        onDismissRequest = actions.back,
        modifier = Modifier.semantics { testTagsAsResourceId = true }.testTag(TestTags.DIALOG_DELETE_MEDIA),
        containerColor = Color(0xFF202C39),
        title = { Text(stringResource(R.string.album_confirm_title), fontSize = 17.sp, color = TextPrimary) },
        text = {
            Text(
                stringResource(R.string.album_confirm_desc, state.confirm.size, missing, jobs),
                color = TextPrimary, fontSize = 14.sp,
            )
        },
        confirmButton = {
            TextButton(actions.confirm, Modifier.testTag(TestTags.DELETE_MEDIA_CONFIRM)) {
                Text(stringResource(R.string.album_confirm), color = Color(0xFFFF7779))
            }
        },
        dismissButton = {
            TextButton(actions.back, Modifier.testTag(TestTags.DELETE_MEDIA_CANCEL)) {
                Text(stringResource(R.string.album_cancel), color = TextPrimary)
            }
        },
    )
}

@Composable
private fun MediaActions(state: AlbumState, download: () -> Unit, delete: () -> Unit) {
    val single = state.viewing != null
    val queued = single && state.tasks.any { it.file.path == state.viewing }
    val saved = state.current?.saved == true
    val label = when {
        queued -> R.string.album_view_queue
        saved -> R.string.album_saved_label
        else -> R.string.album_download
    }
    val icon = when {
        queued -> R.drawable.ic_media_queue
        saved -> R.drawable.ic_media_check
        else -> R.drawable.ic_media_download
    }
    val enabled = state.targets.isNotEmpty()
    Row(Modifier.fillMaxWidth().background(Surface).height(50.dp)) {
        val dl = if (single) TestTags.DOWNLOAD_THIS else TestTags.DOWNLOAD_SELECTED
        val del = if (single) TestTags.DELETE_THIS else TestTags.DELETE_SELECTED
        TextButton(download, Modifier.weight(1f).testTag(dl), enabled = enabled && !saved) {
            Icon(painterResource(icon), null, Modifier.size(21.dp))
            Text(stringResource(label), Modifier.padding(start = 6.dp))
        }
        TextButton(delete, Modifier.weight(1f).testTag(del), enabled = enabled) {
            val color = Color(0xFFFF7477).copy(alpha = if (enabled) 1f else 0.42f)
            Icon(painterResource(R.drawable.ic_media_trash), null, Modifier.size(21.dp), tint = color)
            Text(stringResource(R.string.album_delete), Modifier.padding(start = 6.dp), color = color)
        }
    }
}

@Composable
internal fun MediaIcon(drawable: Int, label: Int, tag: String, click: () -> Unit, modifier: Modifier = Modifier) {
    IconButton(onClick = click, modifier = modifier.testTag(tag)) {
        Icon(painterResource(drawable), stringResource(label), Modifier.size(21.dp), tint = TextPrimary)
    }
}
