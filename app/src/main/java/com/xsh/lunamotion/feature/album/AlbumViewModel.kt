// Kotlin guideline compliant (android-kotlin-standard)
package com.xsh.lunamotion.feature.album

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.xsh.lunamotion.R
import com.xsh.lunamotion.core.device.CameraGateway
import com.xsh.lunamotion.core.log.L
import com.xsh.lunamotion.core.media.AlbumDevice
import com.xsh.lunamotion.core.media.AlbumRepository
import com.xsh.lunamotion.core.media.Shot
import com.xsh.lunamotion.core.media.mediaResult
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** FR-027..033. Lifecycle, camera identity and user intent gate all file operations. */
class AlbumViewModel(
    private val repository: AlbumRepository,
    private val camera: CameraGateway,
) : ViewModel() {
    private val state = MutableStateFlow(AlbumState())
    val ui = state.asStateFlow()
    internal val actions = AlbumActions(this)
    private val requested = MutableStateFlow(false)
    private val foreground = MutableStateFlow(false)
    private val refresh = MutableStateFlow(0)
    private val messages = Channel<Int>(Channel.BUFFERED)
    val notices = messages.receiveAsFlow()
    private var removal: Job? = null
    private val queues = mutableMapOf<String, List<Transfer>>()

    init {
        viewModelScope.launch {
            combine(requested, foreground, repository.devices, refresh) { open, active, device, revision ->
                Triple(open, device.takeIf { active }, revision)
            }.collectLatest { (open, device) ->
                when {
                    !open -> state.update { it.copy(visible = false, viewing = null, queue = false) }
                    device == null -> state.update { it.copy(problem = R.string.album_offline, loading = false) }
                    state.value.serial?.let { it != device.serial } == true ->
                        state.update { it.copy(problem = R.string.album_other, loading = false) }
                    else -> useCamera(device)
                }
            }
        }
        viewModelScope.launch {
            state.map { it.link to it.active?.file }.distinctUntilChanged().collectLatest { (device, file) ->
                if (device != null && file != null) transfer(device, file)
            }
        }
    }

    fun open() {
        if (camera.control.value.recording) {
            messages.trySend(R.string.stop_record_first)
            return
        }
        val device = repository.devices.value
        if (device == null || requested.value) return
        val previous = state.value
        if (previous.serial != null && previous.serial != device.serial) {
            queues[previous.serial] = previous.tasks
            state.value = AlbumState(serial = device.serial, tasks = queues.remove(device.serial).orEmpty())
        }
        camera.stopMotion()
        state.update { it.copy(visible = true, loading = true, problem = null) }
        requested.value = true
        L.breadcrumb("btn_album click")
    }

    fun foreground(active: Boolean) {
        foreground.value = active
    }

    fun reload() {
        refresh.value++
    }

    private suspend fun useCamera(device: AlbumDevice) {
        state.update { it.copy(loading = true, problem = null) }
        try {
            val result = mediaResult {
                device.access(true)
                repository.catalog(device)
            }
            result.onSuccess { files ->
                state.update { it.refresh(device, files) }
            }.onFailure { error ->
                L.w(TAG, "Could not open camera album", error)
                state.update { it.copy(loading = false, problem = R.string.album_load_failed) }
                if (camera.control.value.recording) {
                    messages.trySend(R.string.stop_record_first)
                    requested.value = false
                }
            }
            awaitCancellation()
        } finally {
            removal?.cancel()
            state.update { it.clearSelection().copy(link = null, deleting = false, loading = true) }
            withContext(NonCancellable) {
                if (repository.devices.value === device) {
                    mediaResult { device.access(false) }.onFailure { L.w(TAG, "Exit media mode failed", it) }
                }
            }
        }
    }

    fun back() {
        val s = state.value
        when {
            s.deleting -> Unit
            s.problem != null -> requested.value = false
            s.confirm.isNotEmpty() -> state.update { it.copy(confirm = emptySet()) }
            s.queue -> state.update { it.copy(queue = false) }
            s.viewing != null -> state.update { it.copy(viewing = null) }
            s.selecting -> state.update { it.clearSelection() }
            else -> requested.value = false
        }
    }

    fun select(paths: Set<String>) = state.update { it.copy(selecting = true, selected = paths) }

    fun view(path: String) {
        state.update { it.copy(viewing = path) }
    }

    fun queue() = state.update { it.copy(queue = it.tasks.isNotEmpty()) }

    fun enqueue() {
        val s = state.value
        if (s.viewing != null && s.tasks.any { it.file.path == s.viewing }) {
            queue()
            return
        }
        state.update { it.enqueue() }
        if (state.value.tasks.size == s.tasks.size) messages.trySend(R.string.album_skipped)
    }

    fun pause(file: Shot) {
        state.update { s ->
            s.copy(tasks = s.tasks.map {
                if (it.file == file) it.copy(paused = !it.paused && !it.failed, failed = false) else it
            })
        }
    }

    fun cancel(file: Shot) {
        val serial = state.value.serial ?: return
        drop(setOf(file.path))
        viewModelScope.launch {
            mediaResult { repository.discard(serial, file) }.onFailure { L.w(TAG, "Cleanup failed", it) }
        }
    }

    private fun drop(paths: Set<String>) {
        state.update { s ->
            val left = s.tasks.filterNot { it.file.path in paths }
            s.copy(tasks = left, queue = s.queue && left.isNotEmpty())
        }
    }

    private suspend fun transfer(device: AlbumDevice, file: Shot) {
        mediaResult {
            repository.save(device, file) { pct ->
                state.update { s ->
                    s.copy(tasks = s.tasks.map { if (it.file == file) it.copy(percent = pct) else it })
                }
            }
        }.onSuccess {
            drop(setOf(file.path))
            state.update { s ->
                val files = s.files.map { if (it.path == file.path) it.copy(saved = true) else it }
                s.copy(files = files, completed = s.completed + 1)
            }
            if (state.value.tasks.isEmpty()) messages.trySend(R.string.album_saved)
        }.onFailure { error ->
            L.w(TAG, "Original download failed", error)
            state.update { s ->
                s.copy(tasks = s.tasks.map { if (it.file == file) it.copy(failed = true) else it })
            }
            messages.trySend(R.string.download_failed)
        }
    }

    fun askDelete() {
        state.update { it.copy(confirm = it.targets) }
    }

    fun confirmDelete() {
        val s = state.value
        val device = s.link ?: return
        if (s.confirm.isEmpty() || s.deleting || repository.devices.value !== device) return
        val originals = s.files.filter { it.path in s.confirm }
        state.update { it.copy(confirm = emptySet(), deleting = true) }
        drop(s.confirm)
        removal = viewModelScope.launch {
            val result = mediaResult {
                for (file in originals) repository.remove(device, file)
            }
            result.onFailure { L.w(TAG, "Delete interrupted", it) }
            verifyRemoval(device, s)
        }
    }

    private suspend fun verifyRemoval(device: AlbumDevice, before: AlbumState) {
        val loaded = mediaResult { repository.catalog(device) }
        if (device !== state.value.link) return
        loaded.onSuccess { files ->
            val remaining = files.filter { it.path in before.confirm }
            val index = before.files.indexOf(before.current)
            state.update { current ->
                val next = current.refresh(device, files)
                val viewed = if (index < 0) null else files.getOrNull(index.coerceAtMost(files.lastIndex))?.path
                next.copy(viewing = next.viewing ?: viewed, deleting = false)
            }
            messages.trySend(if (remaining.isEmpty()) R.string.album_deleted else R.string.delete_failed)
        }.onFailure {
            L.w(TAG, "Delete verification failed", it)
            messages.trySend(R.string.delete_failed)
            reload()
        }
    }

    suspend fun image(device: AlbumDevice, file: Shot, full: Boolean) = repository.image(device, file, full)

    suspend fun movie(device: AlbumDevice, file: Shot) = mediaResult { repository.movie(device, file) }
        .onFailure { L.w(TAG, "Movie open failed", it) }.getOrNull()

    private companion object {
        const val TAG = "AlbumViewModel"
    }
}
