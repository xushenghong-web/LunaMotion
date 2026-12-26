// Kotlin guideline compliant (android-kotlin-standard)
@file:Suppress("MagicNumber")

package com.xsh.lunamotion.feature.motion

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** JVM unit tests for WF-1000XM5 AVRCP media-button mapping, debounce, and pause gate. */
class HeadsetMediaButtonMonitorTest {

    @Test
    fun `AVRCP 播放暂停下一曲上一曲正确映射到单双三击`() {
        assertEquals(
            HeadsetMediaButtonMonitor.HeadsetGesture.SINGLE,
            HeadsetMediaButtonMonitor.KeyDispatcher.mapKeyCode(KeyEvent.KEYCODE_MEDIA_PLAY),
        )
        assertEquals(
            HeadsetMediaButtonMonitor.HeadsetGesture.SINGLE,
            HeadsetMediaButtonMonitor.KeyDispatcher.mapKeyCode(KeyEvent.KEYCODE_MEDIA_PAUSE),
        )
        assertEquals(
            HeadsetMediaButtonMonitor.HeadsetGesture.SINGLE,
            HeadsetMediaButtonMonitor.KeyDispatcher.mapKeyCode(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE),
        )
        assertEquals(
            HeadsetMediaButtonMonitor.HeadsetGesture.DOUBLE,
            HeadsetMediaButtonMonitor.KeyDispatcher.mapKeyCode(KeyEvent.KEYCODE_MEDIA_NEXT),
        )
        assertEquals(
            HeadsetMediaButtonMonitor.HeadsetGesture.TRIPLE,
            HeadsetMediaButtonMonitor.KeyDispatcher.mapKeyCode(KeyEvent.KEYCODE_MEDIA_PREVIOUS),
        )
        assertNull(HeadsetMediaButtonMonitor.KeyDispatcher.mapKeyCode(KeyEvent.KEYCODE_VOLUME_UP))
    }

    @Test
    fun `250ms 防抖拦截重复按键且过期后恢复响应`() {
        val dispatcher = HeadsetMediaButtonMonitor.KeyDispatcher(debounceNs = 250_000_000L)
        assertEquals(
            HeadsetMediaButtonMonitor.HeadsetGesture.DOUBLE,
            dispatcher.onKeyDown(KeyEvent.KEYCODE_MEDIA_NEXT, 1_000_000_000L),
        )
        assertNull(dispatcher.onKeyDown(KeyEvent.KEYCODE_MEDIA_NEXT, 1_100_000_000L))
        assertEquals(
            HeadsetMediaButtonMonitor.HeadsetGesture.TRIPLE,
            dispatcher.onKeyDown(KeyEvent.KEYCODE_MEDIA_PREVIOUS, 1_300_000_000L),
        )
    }

    @Test
    fun `归零暂停期间屏蔽按键并在恢复后正常触发`() {
        val dispatcher = HeadsetMediaButtonMonitor.KeyDispatcher()
        dispatcher.paused = true
        assertNull(dispatcher.onKeyDown(KeyEvent.KEYCODE_MEDIA_PLAY, 1_000_000_000L))

        dispatcher.paused = false
        assertEquals(
            HeadsetMediaButtonMonitor.HeadsetGesture.SINGLE,
            dispatcher.onKeyDown(KeyEvent.KEYCODE_MEDIA_PLAY, 1_050_000_000L),
        )
    }
}
