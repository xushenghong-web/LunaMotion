// Kotlin guideline compliant (android-kotlin-standard)
package com.xsh.lunamotion.feature.motion

import android.content.Context
import android.content.Intent
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.view.KeyEvent
import com.xsh.lunamotion.core.log.L

/**
 * Intercepts WF-1000XM5 native capacitive touch controls delivered over
 * Bluetooth AVRCP via an active Android [MediaSession] (no A2DP audio stream
 * opened, so WF-1000XM5 HID head tracking stays uninterrupted at 25 Hz):
 *  - 1 tap (`PLAY` / `PAUSE` / `PLAY_PAUSE`) -> [HeadsetGesture.SINGLE] (record toggle)
 *  - 2 taps (`MEDIA_NEXT`)                   -> [HeadsetGesture.DOUBLE] (photo)
 *  - 3 taps (`MEDIA_PREVIOUS`)               -> [HeadsetGesture.TRIPLE] (recenter)
 */
class HeadsetMediaButtonMonitor(
    context: Context,
    private val onSessionActivated: () -> Unit = {},
    private val onGesture: (HeadsetGesture) -> Unit,
) {
    enum class HeadsetGesture { SINGLE, DOUBLE, TRIPLE }

    /** Pure-Kotlin keycode mapper + debounce + pause gate (JVM unit-testable). */
    internal class KeyDispatcher(
        private val debounceNs: Long = DEFAULT_DEBOUNCE_NS,
    ) {
        @Volatile
        var paused: Boolean = false

        private var lastAcceptedNs: Long = UNSET_TIME_NS

        fun reset() {
            lastAcceptedNs = UNSET_TIME_NS
        }

        /** Maps a media [keyCode] press (`ACTION_DOWN`) into a [HeadsetGesture], or null if ignored/debounced. */
        fun onKeyDown(keyCode: Int, nowNs: Long): HeadsetGesture? {
            val mapped = if (paused) null else mapKeyCode(keyCode)
            return if (mapped != null && nowNs - lastAcceptedNs >= debounceNs) {
                lastAcceptedNs = nowNs
                mapped
            } else {
                null
            }
        }

        companion object {
            const val DEFAULT_DEBOUNCE_NS = 250_000_000L
            private const val UNSET_TIME_NS = Long.MIN_VALUE / 4L

            fun mapKeyCode(keyCode: Int): HeadsetGesture? = when (keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY,
                KeyEvent.KEYCODE_MEDIA_PAUSE,
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                KeyEvent.KEYCODE_HEADSETHOOK,
                -> HeadsetGesture.SINGLE
                KeyEvent.KEYCODE_MEDIA_NEXT -> HeadsetGesture.DOUBLE
                KeyEvent.KEYCODE_MEDIA_PREVIOUS -> HeadsetGesture.TRIPLE
                else -> null
            }
        }
    }

    private val appContext = context.applicationContext
    private val dispatcher = KeyDispatcher()
    private val lock = Any()
    private var mediaSession: MediaSession? = null
    private var reportedPlaying: Boolean = false

    /** Activates the [MediaSession] to capture Bluetooth AVRCP media keys. */
    fun start() {
        synchronized(lock) {
            if (mediaSession != null) return
            dispatcher.reset()
            reportedPlaying = false
            val session = MediaSession(appContext, SESSION_TAG)
            session.setCallback(createCallback())
            publishPlaybackState(session, playing = false)
            session.isActive = true
            mediaSession = session
            onSessionActivated()
            L.i(TAG, "headset AVRCP media-button session started")
        }
    }

    /** Releases the [MediaSession] so other media apps resume normal AVRCP handling. */
    fun stop() {
        synchronized(lock) {
            val session = mediaSession ?: return
            mediaSession = null
            session.isActive = false
            session.setCallback(null)
            session.release()
            L.i(TAG, "headset AVRCP media-button session stopped")
        }
    }

    /** Suspends gesture dispatch during recenter or when fallen back to phone IMU. */
    fun setPaused(shouldPause: Boolean) {
        dispatcher.paused = shouldPause
    }

    private fun createCallback(): MediaSession.Callback = object : MediaSession.Callback() {
        override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
            val event = extractKeyEvent(mediaButtonIntent)
            val gesture = event?.let { KeyDispatcher.mapKeyCode(it.keyCode) }
            return if (event != null && gesture != null) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    handleKeyCode(event.keyCode)
                }
                L.d(TAG, "avrcp key=${event.keyCode} action=${event.action} mapped=$gesture")
                true
            } else {
                super.onMediaButtonEvent(mediaButtonIntent)
            }
        }

        override fun onPlay() = handleKeyCode(KeyEvent.KEYCODE_MEDIA_PLAY)

        override fun onPause() = handleKeyCode(KeyEvent.KEYCODE_MEDIA_PAUSE)

        override fun onSkipToNext() = handleKeyCode(KeyEvent.KEYCODE_MEDIA_NEXT)

        override fun onSkipToPrevious() = handleKeyCode(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
    }

    private fun handleKeyCode(keyCode: Int) {
        val gesture = dispatcher.onKeyDown(keyCode, System.nanoTime()) ?: return
        if (gesture == HeadsetGesture.SINGLE) {
            syncPlaybackStateForKey(keyCode)
        }
        L.i(TAG, "headset touch recognized: $gesture (keyCode=$keyCode)")
        onGesture(gesture)
    }

    /**
     * WF-1000XM5 alternates AVRCP PLAY (id=68) and PAUSE (id=70) on consecutive
     * single taps, and Qualcomm Avrcp_ext silently drops PAUSE if the session
     * stays in STATE_PAUSED (or PLAY if stuck in STATE_PLAYING). Mirroring the
     * play/pause state keeps every single tap accepted 1:1 without opening A2DP.
     */
    private fun syncPlaybackStateForKey(keyCode: Int) {
        synchronized(lock) {
            val session = mediaSession ?: return
            reportedPlaying = when (keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY -> true
                KeyEvent.KEYCODE_MEDIA_PAUSE -> false
                else -> !reportedPlaying
            }
            publishPlaybackState(session, reportedPlaying)
        }
    }

    private fun publishPlaybackState(session: MediaSession, playing: Boolean) {
        val state = if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        val speed = if (playing) 1f else 0f
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(SUPPORTED_ACTIONS)
                .setState(state, 0L, speed)
                .build(),
        )
    }

    @Suppress("DEPRECATION") // getParcelableExtra(String) needed below API 33
    private fun extractKeyEvent(intent: Intent): KeyEvent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
        } else {
            intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
        }

    private companion object {
        const val TAG = "HeadsetMediaBtn"
        const val SESSION_TAG = "LunaMotionHeadsetControl"
        const val SUPPORTED_ACTIONS =
            PlaybackState.ACTION_PLAY or
                PlaybackState.ACTION_PAUSE or
                PlaybackState.ACTION_PLAY_PAUSE or
                PlaybackState.ACTION_SKIP_TO_NEXT or
                PlaybackState.ACTION_SKIP_TO_PREVIOUS
    }
}
