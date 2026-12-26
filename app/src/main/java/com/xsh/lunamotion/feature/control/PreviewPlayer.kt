// Kotlin guideline compliant (android-kotlin-standard)
// Timeouts follow the 2 s keyframe interval in protocol/live-view.md.
package com.xsh.lunamotion.feature.control

import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import com.xsh.lunamotion.core.device.CameraGateway
import com.xsh.lunamotion.core.device.PreviewCongested
import com.xsh.lunamotion.core.log.L
import com.xsh.lunamotion.core.log.LinkMetrics
import com.xsh.lunamotion.core.protocol.VideoPacket
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong

/** The UI shows the texture only after a frame has been released for display. */
enum class Picture { Loading, Live, Interrupted }

data class PreviewState(
    val picture: Picture = Picture.Loading,
    val ratio: Float = DEFAULT_RATIO,
) {
    private companion object {
        const val DEFAULT_RATIO = 16f / 9f
    }
}

/** A slow decoder never suspends TCP demultiplexing. Gaps require another independent picture. */
internal class PreviewPlayer(
    private val camera: CameraGateway,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    suspend fun play(surface: Surface, publish: (PreviewState) -> Unit) = withContext(dispatcher) {
        while (currentCoroutineContext().isActive && surface.isValid) {
            var retryMs = RETRY_MS
            try {
                consume(surface, publish)
            } catch (error: PreviewCongested) {
                retryMs = CONGESTION_PAUSE_MS
                L.w(TAG, error.message.orEmpty())
            } catch (error: IOException) {
                L.w(TAG, "preview unavailable", error)
            } catch (error: IllegalStateException) {
                currentCoroutineContext().ensureActive()
                L.w(TAG, "decoder unavailable", error)
            } catch (error: IllegalArgumentException) {
                L.w(TAG, "invalid video format or surface", error)
            }
            publish(PreviewState(Picture.Interrupted))
            delay(retryMs)
        }
    }

    private suspend fun consume(surface: Surface, publish: (PreviewState) -> Unit) = coroutineScope {
        val frames = Channel<Received>(QUEUE_SIZE, BufferOverflow.DROP_OLDEST)
        val latestUs = AtomicLong()
        val producer = launch {
            var index = 0
            camera.stream {
                latestUs.set(it.timestampUs)
                frames.trySend(Received(index++, it, System.nanoTime() / NS_PER_US))
            }
        }
        val decoder = HevcDecoder(surface)
        var next = 0
        var dropped = 0
        var rendered = 0
        val start = System.nanoTime()
        var lastPicture = System.nanoTime()
        var visible = false
        try {
            while (currentCoroutineContext().isActive) {
                // A timeout racing a suspending receive can lose a delivered access unit.
                val frame = frames.tryReceive().getOrNull()
                if (frame != null) {
                    if (frame.index != next) {
                        dropped += frame.index - next
                        decoder.waitForKeyFrame()
                    }
                    next = frame.index + 1
                    decoder.submit(frame.unit, frame.atUs)
                }
                if (decoder.drain(latestUs.get())) {
                    rendered++
                    LinkMetrics.output()
                    lastPicture = System.nanoTime()
                    if (!visible) L.i(TAG, "HEVC output ratio=${decoder.ratio}")
                    visible = true
                    publish(PreviewState(Picture.Live, decoder.ratio))
                }
                val gap = System.nanoTime() - lastPicture
                if (visible && gap > STALE_NS) {
                    visible = false
                    publish(PreviewState(Picture.Interrupted))
                }
                if (next == 0 && gap > NO_PACKET_NS) throw IOException("no video packets")
                if (gap > RESTART_NS) throw IOException("no decoded picture")
                if (frame == null) delay(POLL_MS)
            }
        } finally {
            producer.cancel()
            decoder.close()
            val duration = (System.nanoTime() - start) / NANOS_PER_MS
            L.i(TAG, "preview end: ${duration}ms received=$next rendered=$rendered queueDrops=$dropped")
        }
    }

    private data class Received(val index: Int, val unit: VideoPacket, val atUs: Long)

    private companion object {
        const val TAG = "PreviewPlayer"

        // A Wi-Fi burst can deliver several dependent frames together. Keep the references
        // while catching up, discarding late *output* instead of losing the entire GOP.
        const val QUEUE_SIZE = 12
        const val NANOS_PER_MS = 1_000_000L
        const val POLL_MS = 3L
        const val NO_PACKET_NS = 1_350_000_000L
        const val CONGESTION_PAUSE_MS = 1_400L
        const val STALE_NS = 800_000_000L
        const val RESTART_NS = 3_000_000_000L
        const val RETRY_MS = 250L
    }
}

private const val NS_PER_US = 1_000L
private const val US_PER_MS = 1_000L

/** One codec per continuous group of pictures. Dynamically pace output, never queue stale pictures. */
private class HevcDecoder(private val surface: Surface) {
    private var codec: MediaCodec? = null
    private val info = MediaCodec.BufferInfo()
    private val timing = VideoTiming()
    private var needsKeyFrame = true
    var ratio = WIDTH.toFloat() / HEIGHT
        private set

    fun waitForKeyFrame() {
        close()
        codec = null
        needsKeyFrame = true
    }

    fun submit(unit: VideoPacket, atUs: Long) {
        timing.arrived(unit.timestampUs, atUs)
        if (needsKeyFrame) {
            val config = unit.configuration() ?: return
            if (codec == null) start(config)
            needsKeyFrame = false
        }
        val active = checkNotNull(codec)
        val index = active.dequeueInputBuffer(INPUT_WAIT_US)
        if (index < 0) throw IOException("decoder input stalled")
        val buffer = checkNotNull(active.getInputBuffer(index)) { "no decoder input" }
        buffer.clear()
        if (unit.length > buffer.remaining()) throw IOException("access unit exceeds codec buffer")
        buffer.put(unit.bytes, unit.offset, unit.length)
        active.queueInputBuffer(index, 0, unit.length, unit.timestampUs, 0)
    }

    private fun start(config: ByteArray) {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, WIDTH, HEIGHT)
        format.setByteBuffer("csd-0", ByteBuffer.wrap(config))
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }
        val decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_HEVC)
        codec = decoder
        decoder.configure(format, surface, null, 0)
        decoder.start()
    }

    @Suppress("ReturnCount") // Unconfigured codec and empty output require no release.
    suspend fun drain(latestUs: Long): Boolean {
        val active = codec ?: return false
        var index = active.dequeueOutputBuffer(info, 0)
        while (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            val format = active.outputFormat
            val width = format.dimension("crop-right", "crop-left", MediaFormat.KEY_WIDTH)
            val height = format.dimension("crop-bottom", "crop-top", MediaFormat.KEY_HEIGHT)
            if (width > 0 && height > 0) ratio = width.toFloat() / height
            index = active.dequeueOutputBuffer(info, 0)
        }
        if (index < 0) return false
        val wait = timing.delayUs(info.presentationTimeUs, latestUs, System.nanoTime() / NS_PER_US)
        if (wait >= US_PER_MS) delay(wait / US_PER_MS)
        active.releaseOutputBuffer(index, wait >= 0)
        if (wait >= 0) timing.rendered(System.nanoTime() / NS_PER_US)
        return wait >= 0
    }

    private fun MediaFormat.dimension(end: String, start: String, fallback: String): Int =
        if (containsKey(end) && containsKey(start)) getInteger(end) - getInteger(start) + 1 else getInteger(fallback)

    fun close() {
        codec?.release()
        codec = null
    }

    private companion object {
        const val WIDTH = 1280
        const val HEIGHT = 720
        const val MAX_INPUT = 1024 * 1024
        const val INPUT_WAIT_US = 30_000L
    }
}
