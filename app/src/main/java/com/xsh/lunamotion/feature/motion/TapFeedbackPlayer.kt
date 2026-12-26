// Kotlin guideline compliant (android-kotlin-standard)
// audio-synthesis: PCM sample rate, tone frequencies, and haptic timings are signal constants
@file:Suppress("MagicNumber")

package com.xsh.lunamotion.feature.motion

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import com.xsh.lunamotion.core.log.L
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

/**
 * Blind-operation feedback for headset tap gestures: distinct phone haptics
 * paired with subtle tones explicitly routed to the phone's built-in speaker.
 *
 * Never routes audio over Bluetooth A2DP: on WF-1000XM5, playing a short A2DP
 * clip triggers `AVDTP SUSPEND` ~1.4 s later, which causes the headset
 * firmware to halt HID head-tracker reporting.
 */
class TapFeedbackPlayer(context: Context) {

    enum class Cue { RECORD_START, RECORD_STOP, PHOTO, RECENTER }

    private data class ToneStep(val startHz: Double, val endHz: Double, val durationMs: Int, val gapAfterMs: Int = 0)

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "TapFeedbackAudio").apply { isDaemon = true }
    }

    /** Plays distinct phone haptics and built-in-speaker chime asynchronously. */
    fun play(cue: Cue) {
        vibrate(cue)
        executor.execute { playSpeakerCue(cue) }
    }

    /**
     * Plays a 20 ms zero-amplitude silent frame exclusively on the phone's
     * built-in speaker (`USAGE_MEDIA` + `setPreferredDevice(speaker)`) so
     * Android's MediaSessionService promotes our active MediaSession to #1
     * for Bluetooth AVRCP buttons without ever waking Bluetooth A2DP.
     */
    fun primeMediaSessionOnSpeaker() {
        executor.execute {
            val speaker = findBuiltInSpeaker() ?: return@execute
            val silentSamples = ShortArray((SAMPLE_RATE_HZ * SILENT_PRIME_MS) / 1000)
            playPcmOnSpeaker(speaker, silentSamples, AudioAttributes.USAGE_MEDIA)
        }
    }

    private fun vibrate(cue: Cue) {
        try {
            val vibrator = obtainVibrator() ?: return
            if (!vibrator.hasVibrator()) return
            val effect = when (cue) {
                Cue.RECORD_START -> VibrationEffect.createOneShot(80L, 230)
                Cue.RECORD_STOP -> VibrationEffect.createWaveform(
                    longArrayOf(0L, 55L, 60L, 55L),
                    intArrayOf(0, 220, 0, 220),
                    -1,
                )
                Cue.PHOTO -> VibrationEffect.createOneShot(45L, 200)
                Cue.RECENTER -> VibrationEffect.createWaveform(
                    longArrayOf(0L, 45L, 45L, 45L, 45L, 75L),
                    intArrayOf(0, 220, 0, 220, 0, 240),
                    -1,
                )
            }
            vibrator.vibrate(effect)
        } catch (error: SecurityException) {
            L.d(TAG, "vibration skipped (permission): ${error.message}")
        } catch (error: IllegalStateException) {
            L.d(TAG, "vibration skipped: ${error.message}")
        }
    }

    @Suppress("DEPRECATION") // VibratorManager requires API 31+; fallback covers API 28..30
    private fun obtainVibrator(): Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        (appContext.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
    } else {
        appContext.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }

    private fun findBuiltInSpeaker(): AudioDeviceInfo? =
        audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            ?.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }

    private fun playSpeakerCue(cue: Cue) {
        // Strictly require built-in speaker so we NEVER wake Bluetooth A2DP on WF-1000XM5.
        val speaker = findBuiltInSpeaker() ?: return
        val steps = when (cue) {
            Cue.RECORD_START -> listOf(ToneStep(784.0, 1175.0, 120))
            Cue.RECORD_STOP -> listOf(ToneStep(880.0, 587.0, 140))
            Cue.PHOTO -> listOf(ToneStep(1046.0, 1046.0, 55, gapAfterMs = 45), ToneStep(1318.0, 1318.0, 60))
            Cue.RECENTER -> listOf(
                ToneStep(659.0, 659.0, 55, gapAfterMs = 35),
                ToneStep(880.0, 880.0, 55, gapAfterMs = 35),
                ToneStep(1175.0, 1175.0, 75),
            )
        }
        val pcm = synthesizeSteps(steps)
        playPcmOnSpeaker(speaker, pcm, AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
    }

    private fun playPcmOnSpeaker(speaker: AudioDeviceInfo, pcm: ShortArray, usage: Int) {
        val byteLen = pcm.size * 2
        val minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(byteLen)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(usage)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE_HZ)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(minBuf)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        try {
            if (!track.setPreferredDevice(speaker)) {
                L.d(TAG, "speaker route unavailable; skipping audio cue to protect Bluetooth HID")
                return
            }
            track.write(pcm, 0, pcm.size)
            track.play()
            val playDurationMs = (pcm.size * 1000L) / SAMPLE_RATE_HZ + PLAYBACK_TAIL_MS
            Thread.sleep(playDurationMs)
        } catch (error: IllegalStateException) {
            L.d(TAG, "audio cue playback failed: ${error.message}")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            try {
                track.stop()
            } catch (_: IllegalStateException) {
                // Track may not have started playing.
            }
            track.release()
        }
    }

    private fun synthesizeSteps(steps: List<ToneStep>): ShortArray {
        val totalSamples = steps.sumOf { ((it.durationMs + it.gapAfterMs) * SAMPLE_RATE_HZ) / 1000 }
        val out = ShortArray(totalSamples)
        var offset = 0
        for (step in steps) {
            val count = (step.durationMs * SAMPLE_RATE_HZ) / 1000
            val fade = min(count / 5, FADE_SAMPLES).coerceAtLeast(1)
            var phase = 0.0
            for (i in 0 until count) {
                val u = i.toDouble() / count.coerceAtLeast(1)
                val freq = step.startHz + (step.endHz - step.startHz) * u
                phase += 2.0 * PI * freq / SAMPLE_RATE_HZ
                val env = when {
                    i < fade -> i.toDouble() / fade
                    i > count - fade -> (count - i).toDouble() / fade
                    else -> 1.0
                }
                val sample = sin(phase) * AMPLITUDE * env
                out[offset + i] = (sample * Short.MAX_VALUE).toInt().toShort()
            }
            offset += count + (step.gapAfterMs * SAMPLE_RATE_HZ) / 1000
        }
        return out
    }

    private companion object {
        const val TAG = "TapFeedback"
        const val SAMPLE_RATE_HZ = 22_050
        const val FADE_SAMPLES = 220
        const val AMPLITUDE = 0.45
        const val PLAYBACK_TAIL_MS = 40L
        const val SILENT_PRIME_MS = 25
    }
}
