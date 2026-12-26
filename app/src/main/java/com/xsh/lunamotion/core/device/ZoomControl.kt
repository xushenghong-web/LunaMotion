// Kotlin guideline compliant (android-kotlin-standard)
package com.xsh.lunamotion.core.device

import com.xsh.lunamotion.core.log.L
import com.xsh.lunamotion.core.protocol.Luna
import com.xsh.lunamotion.core.protocol.MalformedProtoException
import com.xsh.lunamotion.core.protocol.ZoomProtocol
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import kotlin.math.abs

/**
 * One worker per TCP connection. Only the latest unsent scale survives a slow ACK.
 * The UI previews a selected value immediately, then reconciles with the lens after its ramp.
 */
internal class ZoomControl(
    private val exchange: suspend (Int, ByteArray) -> ByteArray,
    private val display: (Double?) -> Unit,
) {
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var mode: Int? = null
    private var generation = 0L
    private var pending: Double? = null
    private var lastWritten: Double? = null

    @Synchronized
    fun select(value: Double) {
        require(value in 1.0..MAX_ZOOM)
        pending = value
        display(value)
        wake.trySend(Unit)
    }

    @Synchronized
    fun invalidate(modeChanged: Boolean) {
        if (modeChanged) {
            generation++
            mode = null
            pending = null
            lastWritten = null
            display(null)
        }
        wake.trySend(Unit)
    }

    suspend fun run() {
        wake.trySend(Unit)
        while (true) {
            wake.receive()
            val epoch = synchronized(this) { generation }
            try {
                sync(epoch)
            } catch (error: IOException) {
                failed(epoch, error)
            } catch (error: MalformedProtoException) {
                failed(epoch, error)
            }
        }
    }

    private suspend fun sync(epoch: Long) {
        val active = synchronized(this) { mode } ?: ZoomProtocol.parseMode(
            exchange(Luna.CMD_GET_OPTIONS, ZoomProtocol.getMode()),
        ) ?: throw IOException("unknown shooting mode")
        val target = synchronized(this) {
            if (epoch != generation) return
            mode = active
            pending.also { pending = null }
        }
        if (target != null) {
            exchange(ZoomProtocol.SET, ZoomProtocol.set(active, target))
            synchronized(this) {
                if (epoch == generation) lastWritten = target
            }
            // Bound request frequency independently of pointer sampling.
            delay(WRITE_GAP_MS)
            wake.trySend(Unit)
            return
        }
        verify(epoch, active)
    }

    private suspend fun verify(epoch: Long, active: Int) {
        val written = synchronized(this) { lastWritten }
        if (written != null && interrupted(SETTLE_MS)) return
        var actual = read(active)
        if (written != null && actual != null && abs(actual - written) > EPSILON) {
            if (interrupted(RECHECK_MS)) return
            actual = read(active)
        }
        synchronized(this) {
            if (epoch != generation || pending != null) return@synchronized
            lastWritten = null
            display(actual)
            L.d(TAG, "readback mode=$active zoom=$actual requested=$written")
        }
    }

    private suspend fun read(active: Int): Double? =
        ZoomProtocol.parse(exchange(ZoomProtocol.GET, ZoomProtocol.get(active)))

    private suspend fun interrupted(ms: Long): Boolean {
        val interrupted = withTimeoutOrNull(ms) { wake.receive() } != null
        if (interrupted) wake.trySend(Unit)
        return interrupted
    }

    @Synchronized
    private fun failed(epoch: Long, error: Exception) {
        L.w(TAG, "zoom sync failed: ${error.message}")
        if (epoch != generation) return
        lastWritten = null
        if (pending == null || mode == null) {
            pending = null
            display(null)
        }
    }

    private companion object {
        const val TAG = "ZoomControl"
        const val MAX_ZOOM = 15.0
        const val WRITE_GAP_MS = 32L
        const val SETTLE_MS = 450L
        const val RECHECK_MS = 600L
        const val EPSILON = 0.05
    }
}
