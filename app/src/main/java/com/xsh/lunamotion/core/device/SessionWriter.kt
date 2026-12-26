// Kotlin guideline compliant (android-kotlin-standard)
package com.xsh.lunamotion.core.device

import com.xsh.lunamotion.core.log.LinkMetrics
import com.xsh.lunamotion.core.protocol.Luna
import com.xsh.lunamotion.core.protocol.Ucd2
import com.xsh.lunamotion.core.protocol.ZoomProtocol
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Single writer per connection. A slow socket can hold only one pending absolute target.
 * Reliable messages stay ordered and take priority over the replaceable target.
 */
internal class SessionWriter(
    private val send: (ByteArray, Long) -> Unit,
    private val pending: (Int) -> Boolean,
    private val clock: () -> Long = System::nanoTime,
) {
    private data class Command(val id: Int, val code: Int, val body: ByteArray, val created: Long = 0)

    private val commands = Channel<Command>(COMMAND_CAPACITY)
    private val zoom = Channel<Command>(Channel.CONFLATED)

    // A channel may hand a value to a suspended receiver before that receiver is scheduled.
    // Conflate wake-ups only, and take the latest angle when the writer actually executes.
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val target = AtomicReference<Command?>()
    private val ids = AtomicInteger()
    private var sequence = 0

    @Volatile
    private var closed = false

    fun nextId(): Int = ids.updateAndGet { it % MAX_ID + 1 }

    fun enqueue(id: Int, code: Int, body: ByteArray) {
        // The single zoom worker only issues one request at a time.
        val channel = if (code == ZoomProtocol.SET || code == ZoomProtocol.GET) zoom else commands
        if (!channel.trySend(Command(id, code, body)).isSuccess) {
            throw IOException("session writer closed or full")
        }
    }

    fun heartbeat() = enqueue(0, 0, ByteArray(0))

    fun angle(body: ByteArray) {
        val previous = target.getAndSet(Command(nextId(), Luna.CMD_GIMBAL_CONTROL, body, clock()))
        if (previous != null) LinkMetrics.merged()
        if (!wake.trySend(Unit).isSuccess) clearAngle()
    }

    fun clearAngle() {
        target.set(null)
    }

    suspend fun run() {
        while (!closed && currentCoroutineContext().isActive) {
            val command = select<Command?> {
                commands.onReceiveCatching { it.getOrNull() }
                wake.onReceiveCatching { target.getAndSet(null) }
                zoom.onReceiveCatching { it.getOrNull() }
            } ?: continue
            if (!closed && valid(command)) {
                // First UCD2 frame must carry sequence 1, never 0: camera silently drops sequence 0.
                val seq = ++sequence and SEQUENCE_MASK
                val packet = if (command.id == 0) {
                    Ucd2.heartbeatPacket(seq)
                } else {
                    Ucd2.encodePlainFrame(seq, command.code, command.id, command.body)
                }
                send(packet, command.created)
            }
        }
    }

    private fun valid(command: Command): Boolean {
        if (command.created == 0L) return command.id == 0 || pending(command.id)
        val age = clock() - command.created
        val expired = age > MAX_ANGLE_AGE_NS
        if (expired) LinkMetrics.expired()
        return !expired
    }

    fun close() {
        closed = true
        commands.cancel()
        zoom.cancel()
        wake.cancel()
        clearAngle()
    }

    private companion object {
        const val COMMAND_CAPACITY = 16
        const val MAX_ID = 0x3FFFFFFE
        const val SEQUENCE_MASK = 0xFF
        const val MAX_ANGLE_AGE_NS = 100_000_000L
    }
}
