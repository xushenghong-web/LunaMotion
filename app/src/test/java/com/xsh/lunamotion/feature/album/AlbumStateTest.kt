// Kotlin guideline compliant (android-kotlin-standard)
@file:Suppress("MagicNumber")

package com.xsh.lunamotion.feature.album

import com.xsh.lunamotion.core.media.Shot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class AlbumStateTest {
    private val files = List(40) { Shot("file$it.jpg", 1, 0, saved = it == 0) }

    @Test
    fun dragAcrossDaysAndReversePreservesEarlierChoices() {
        val base = setOf("file1.jpg", "file39.jpg")
        val expanded = selectedRange(files, base, 5, 33)
        assertEquals(31, expanded.size)
        assertEquals(base + "file5.jpg", selectedRange(files, base, 5, 5))
        assertEquals(base + setOf("file5.jpg", "file4.jpg"), selectedRange(files, base, 5, 4))
        assertEquals(base, selectedRange(files, base, 5, -1))
    }

    @Test
    fun serialQueueSkipsSavedAndDuplicateKeepsManualPause() {
        val paused = Transfer(files[1], percent = 17, paused = true)
        val chosen = files.take(3).map { it.path }.toSet()
        val state = AlbumState(files = files, tasks = listOf(paused), selected = chosen, selecting = true)
        val result = state.enqueue()
        assertEquals(listOf(paused, Transfer(files[2])), result.tasks)
        assertEquals(files[2], result.active?.file)
        assertFalse(result.selecting)
        assertEquals(emptySet<String>(), result.selected)
        assertEquals(result.tasks, result.copy(viewing = files[2].path).enqueue().tasks)
    }
}
