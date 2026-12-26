// Kotlin guideline compliant (android-kotlin-standard)
package com.xsh.lunamotion.core.di
import android.app.Application
import com.xsh.lunamotion.core.device.CameraGateway
import com.xsh.lunamotion.core.device.MockCameraRepository
import com.xsh.lunamotion.core.device.RealCameraRepository
import com.xsh.lunamotion.core.log.L
import com.xsh.lunamotion.core.media.AlbumDevice
import com.xsh.lunamotion.core.media.AlbumRepository
import com.xsh.lunamotion.core.media.SampleAlbum
import com.xsh.lunamotion.core.prefs.IdentityStore
import com.xsh.lunamotion.core.wifi.WifiLink
import com.xsh.lunamotion.feature.motion.GyroGravitySource
import com.xsh.lunamotion.feature.motion.HeadTrackerSource
import com.xsh.lunamotion.feature.motion.HeadsetMediaButtonMonitor
import com.xsh.lunamotion.feature.motion.MotionStreamer
import com.xsh.lunamotion.feature.motion.TapFeedbackPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Composition root: every long-lived dependency is created here, lazily,
 * exactly once. Screens obtain ViewModels through factories that read from
 * this container; nothing below the UI layer calls `new` on a repository.
 */
class AppContainer(
    /** Application context for transports that need one (BLE, Wi-Fi, sensors). */
    val app: Application,
    /** Application-wide scope for work that outlives any single screen. */
    val appScope: CoroutineScope,
) {

    // Mock switch for interaction TCs (`am start --ez aad_mock true`, debug
    // only). Must be set BEFORE the first [gateway] access (MainActivity.onCreate).
    @Volatile
    var mockMode: Boolean = false
    var tuneMotion: Boolean = false

    val identityStore by lazy { IdentityStore(app) }
    private val wifiLink by lazy { WifiLink(app) }

    // phone attitude: gyro-integrated yaw + gravity pitch (heading-stable;
    // ROTATION_VECTOR's magnetometer-referenced yaw drifts indoors)
    private val attitudeSource by lazy { GyroGravitySource(app) }
    private val headTrackerSource by lazy { HeadTrackerSource(app) }
    private val tapFeedback by lazy { TapFeedbackPlayer(app) }

    val gateway: CameraGateway by lazy {
        if (mockMode) {
            L.i(TAG, "mock gateway active, live IMU=$tuneMotion")
            MockCameraRepository(appScope) { app.assets.open("monitor.hevc").use { it.readBytes() } }.also { mock ->
                if (tuneMotion) {
                    val mediaMonitor = createMediaButtonMonitor(mock)
                    mock.motionStreamer = MotionStreamer(
                        appScope, mock, attitudeSource, headTrackerSource, mediaMonitor,
                    )
                }
            }
        } else {
            RealCameraRepository(app, appScope, Dispatchers.IO, identityStore, wifiLink)
                .also { repo ->
                    val mediaMonitor = createMediaButtonMonitor(repo)
                    repo.motionStreamer = MotionStreamer(
                        appScope, repo, attitudeSource, headTrackerSource, mediaMonitor,
                    )
                }
        }
    }

    val album by lazy {
        val devices = (gateway as? RealCameraRepository)?.album
            ?: MutableStateFlow<AlbumDevice?>(SampleAlbum(app.assets))
        AlbumRepository(app, devices, Dispatchers.IO)
    }

    private fun createMediaButtonMonitor(gateway: CameraGateway): HeadsetMediaButtonMonitor =
        HeadsetMediaButtonMonitor(
            context = app,
            onSessionActivated = { tapFeedback.primeMediaSessionOnSpeaker() },
        ) { gesture ->
            dispatchHeadsetGesture(gateway, gesture)
        }

    private fun dispatchHeadsetGesture(
        gateway: CameraGateway,
        gesture: HeadsetMediaButtonMonitor.HeadsetGesture,
    ) {
        val recording = gateway.control.value.recording
        when (gesture) {
            HeadsetMediaButtonMonitor.HeadsetGesture.SINGLE -> {
                tapFeedback.play(
                    if (recording) TapFeedbackPlayer.Cue.RECORD_STOP else TapFeedbackPlayer.Cue.RECORD_START,
                )
                gateway.recordToggle()
            }
            HeadsetMediaButtonMonitor.HeadsetGesture.DOUBLE -> {
                if (recording) {
                    L.i(TAG, "headset double-tap ignored while recording")
                } else {
                    tapFeedback.play(TapFeedbackPlayer.Cue.PHOTO)
                    gateway.photo()
                }
            }
            HeadsetMediaButtonMonitor.HeadsetGesture.TRIPLE -> {
                tapFeedback.play(TapFeedbackPlayer.Cue.RECENTER)
                gateway.recenter()
            }
        }
    }

    private companion object {
        const val TAG = "AppContainer"
    }
}
