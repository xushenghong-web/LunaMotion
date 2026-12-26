// Kotlin guideline compliant (android-kotlin-standard)
@file:Suppress("MagicNumber")

package com.xsh.lunamotion.feature.motion

import com.xsh.lunamotion.core.device.MotionLink
import com.xsh.lunamotion.core.log.L
import com.xsh.lunamotion.core.protocol.GimbalAngle
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TrackingTest {
    private class Source(override val label: String, override var isAvailable: Boolean) : AttitudeProvider {
        override val attitude = MutableStateFlow(AttitudeSource.Attitude(0.0, 0.0, 0))
        override fun start() = Unit
        override fun stop() = Unit
    }

    private class Camera : MotionLink {
        val targets = mutableListOf<Pair<Float, Float>>()
        var pose: GimbalAngle? = GimbalAngle(0, 0f, 2f, 4f)
        override fun sourceChanged(label: String) = Unit
        override fun setAngle(pitch: Float, yaw: Float) {
            targets.add(pitch to yaw)
        }
        override suspend fun getAngle(): GimbalAngle? {
            val value = pose
            delay(50)
            return value
        }
        override suspend fun sendRecenter() = Unit
    }

    @Test
    fun disableSurvivesRestartAndSourceSwitchThenBindsFreshPose() = runTest {
        // No Android logcat on the local JVM.
        val priority = L::class.java.getDeclaredField("minPriority").apply { isAccessible = true }
        val saved = priority.getInt(L)
        priority.setInt(L, Int.MAX_VALUE)
        val camera = Camera()
        val headset = Source("耳机", false)
        val stream = MotionStreamer(backgroundScope, camera, Source("手机", true), headset)
        try {
            stream.start()
            advanceTimeBy(600)
            assertEquals(2f to 4f, camera.targets.first())
            stream.setTracking(false)
            camera.targets.clear()
            headset.isAvailable = true
            advanceTimeBy(700)
            stream.stop()
            stream.start()
            advanceTimeBy(700)
            assertEquals("耳机", stream.activeSourceLabel)
            assertTrue(camera.targets.isEmpty())
            stream.setTracking(true)
            advanceTimeBy(30)
            stream.setTracking(false)
            advanceTimeBy(400)
            camera.pose = null
            stream.setTracking(true)
            advanceTimeBy(600)
            assertTrue(camera.targets.isEmpty())
            headset.attitude.value = AttitudeSource.Attitude(80.0, -32.0, 0)
            camera.pose = GimbalAngle(0, 0f, -5f, 19f)
            advanceTimeBy(500)
            assertEquals(-5f to 19f, camera.targets.first())
        } finally {
            stream.stop()
            priority.setInt(L, saved)
        }
    }
}
