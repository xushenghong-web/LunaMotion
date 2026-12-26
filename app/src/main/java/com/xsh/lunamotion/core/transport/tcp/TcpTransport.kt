// Kotlin guideline compliant (android-kotlin-standard)
package com.xsh.lunamotion.core.transport.tcp

import com.xsh.lunamotion.core.log.L
import com.xsh.lunamotion.core.log.LinkMetrics
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.SocketFactory

/** Single-use transport. Each connection owns its reader, writer and network-bound socket. */
class TcpTransport(
    private val host: String,
    private val port: Int,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val factory: SocketFactory = SocketFactory.getDefault(),
) {
    @Volatile
    private var socket: Socket? = null

    @Volatile
    private var writeStart = 0L

    suspend fun connect() = withContext(io) {
        val s = factory.createSocket()
        socket = s
        s.tcpNoDelay = true
        s.soTimeout = READ_TIMEOUT_MS
        s.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
        L.d(TAG, "camera TCP connected")
    }

    /** Consume synchronously before the next read reuses [buffer]. No lossy byte queue. */
    suspend fun readLoop(consume: (buffer: ByteArray, count: Int) -> Unit): Unit = withContext(io) {
        val input = requireSocket().getInputStream()
        val buffer = ByteArray(READ_BUFFER)
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = input.read(buffer)
            if (count < 0) throw EOFException("camera closed TCP")
            LinkMetrics.receive(count)
            consume(buffer, count)
        }
    }

    /** Called by the session writer only. A separate watchdog can close a blocked write. */
    fun send(payload: ByteArray, created: Long = 0L) {
        val output = requireSocket().getOutputStream()
        val since = System.nanoTime()
        writeStart = since
        try {
            LinkMetrics.writing(created)
            output.write(payload)
            LinkMetrics.written(since)
        } finally {
            writeStart = 0L
        }
    }

    fun writeStalled(nowNs: Long): Boolean {
        val start = writeStart
        return start != 0L && nowNs - start >= WRITE_TIMEOUT_NS
    }

    private fun requireSocket(): Socket = socket ?: throw IOException("camera socket closed")

    fun disconnect() {
        val s = socket ?: return
        socket = null
        try {
            s.close()
        } catch (error: IOException) {
            L.w(TAG, "close failed", error)
        }
    }

    private companion object {
        const val TAG = "TcpTransport"
        const val CONNECT_TIMEOUT_MS = 6_000

        // Allow three heartbeat periods even when the camera is not streaming.
        const val READ_TIMEOUT_MS = 6_000
        const val WRITE_TIMEOUT_NS = 2_000_000_000L
        const val READ_BUFFER = 65_536
    }
}
