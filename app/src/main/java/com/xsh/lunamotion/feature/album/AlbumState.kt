// Kotlin guideline compliant (android-kotlin-standard)
package com.xsh.lunamotion.feature.album

import com.xsh.lunamotion.core.media.AlbumDevice
import com.xsh.lunamotion.core.media.Shot

data class Transfer(
    val file: Shot,
    val percent: Int = 0,
    val paused: Boolean = false,
    val failed: Boolean = false,
)

data class AlbumState(
    val visible: Boolean = false,
    val link: AlbumDevice? = null,
    val serial: String? = null,
    val files: List<Shot> = emptyList(),
    val tasks: List<Transfer> = emptyList(),
    val completed: Int = 0,
    val selecting: Boolean = false,
    val selected: Set<String> = emptySet(),
    val viewing: String? = null,
    val queue: Boolean = false,
    val confirm: Set<String> = emptySet(),
    val deleting: Boolean = false,
    val loading: Boolean = false,
    val problem: Int? = null,
) {
    val active: Transfer? get() = tasks.firstOrNull { !it.paused && !it.failed }
    val current: Shot? get() = files.firstOrNull { it.path == viewing }
    val targets: Set<String> get() = viewing?.let { setOf(it) } ?: selected

    fun clearSelection() = copy(selecting = false, selected = emptySet(), confirm = emptySet())

    fun refresh(device: AlbumDevice, items: List<Shot>): AlbumState {
        val index = items.associateBy { it.path }
        val restored = tasks.filter { task ->
            val file = index[task.file.path]
            file != null && file.bytes == task.file.bytes && !file.saved
        }
        return clearSelection().copy(
            link = device, serial = device.serial, files = items, tasks = restored,
            viewing = viewing?.takeIf { it in index }, queue = queue && restored.isNotEmpty(),
            problem = null, loading = false,
        )
    }

    fun enqueue(): AlbumState {
        val existing = tasks.mapTo(mutableSetOf()) { it.file.path }
        val chosen = targets
        val added = files.filter { it.path in chosen && !it.saved && it.path !in existing }
        return clearSelection().copy(
            tasks = tasks + added.map { Transfer(it) },
            completed = if (tasks.isEmpty()) 0 else completed,
        )
    }
}

/** A range is rebuilt against the selection at pointer-down, even when the pointer reverses. */
internal fun selectedRange(files: List<Shot>, base: Set<String>, anchor: Int, end: Int): Set<String> {
    if (anchor !in files.indices || end !in files.indices) return base
    val range = if (anchor <= end) anchor..end else anchor downTo end
    return base + range.map { files[it].path }
}
