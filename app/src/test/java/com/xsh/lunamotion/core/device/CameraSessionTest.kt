// Kotlin guideline compliant (android-kotlin-standard)
@file:Suppress("MagicNumber")

package com.xsh.lunamotion.core.device

import com.xsh.lunamotion.core.protocol.Luna
import com.xsh.lunamotion.core.protocol.Proto
import com.xsh.lunamotion.core.protocol.Reassembler
import com.xsh.lunamotion.core.protocol.Ucd2
import com.xsh.lunamotion.core.protocol.Ucd2Message
import com.xsh.lunamotion.core.protocol.ZoomProtocol
import com.xsh.lunamotion.core.transport.tcp.TcpTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Loopback only: real reader, writer, reply correlation and connection teardown. */
class CameraSessionTest {
    @Test
    fun recordingOrUnknownStatusBlocksAlbumEntry() = withCamera { session, camera ->
        for (reply in listOf(byteArrayOf(), Proto.blob(1, Proto.integer(1, 1)))) {
            val blocked = async(Dispatchers.IO) {
                try {
                    session.library.access(true)
                    false
                } catch (error: IOException) {
                    !session.library.active && error.message != null
                }
            }
            val status = camera.next()
            assertEquals(Luna.CMD_GET_STATUS, status.code)
            camera.reply(status, reply)
            assertTrue(withTimeout(1_000) { blocked.await() })
        }
    }

    @Test
    fun albumStopsPreviewBeforeEntryAndRestoresShootingMode() = withCamera { session, camera ->
        val preview = async(Dispatchers.IO) { session.preview {} }
        camera.reply(camera.next(), byteArrayOf())
        preview.await()
        val enter = async(Dispatchers.IO) { session.library.access(true) }
        val status = camera.next()
        assertEquals(Luna.CMD_GET_STATUS, status.code)
        camera.reply(status, Proto.blob(1, Proto.integer(1, 0)))
        val stop = camera.next()
        assertEquals(Luna.CMD_LIVE_STOP, stop.code)
        camera.reply(stop, byteArrayOf())
        enter.await()
        val exit = async(Dispatchers.IO) { session.library.access(false) }
        val wake = camera.next()
        assertEquals(Luna.CMD_SET_ACCESS_CAMERA_FILE_STATE, wake.code)
        assertArrayEquals(Luna.wakeGimbalBody(), wake.body)
        camera.reply(wake, byteArrayOf())
        exit.await()
    }

    @Test
    fun flipSendsGimbalControlAction3() = withCamera { session, camera ->
        val flipped = async(Dispatchers.IO) { session.flip() }
        val command = camera.next()
        assertEquals(Luna.CMD_GIMBAL_CONTROL, command.code)
        assertArrayEquals(Luna.gimbalFlipBody(), command.body)
        camera.reply(command, byteArrayOf())
        withTimeout(1_000) { flipped.await() }
    }

    @Test
    fun `FR-021 乱序应答互不串扰且断线立即终止等待`() = withCamera { session, camera ->
        val preview = async(Dispatchers.IO) { session.preview {} }
        val start = camera.next()
        assertEquals(Luna.CMD_LIVE_START, start.code)
        val query = async(Dispatchers.IO) { session.getAngle() }
        val get = camera.next()
        assertEquals(Luna.CMD_GIMBAL_CONTROL, get.code)
        camera.reply(get, Proto.fixed32(3, -4f) + Proto.fixed32(4, 17f))
        assertEquals(17f, withTimeout(1_000) { query.await() }?.yaw)
        assertTrue(preview.isActive)
        camera.reply(start, byteArrayOf())
        preview.await()
        val waiting = async(Dispatchers.IO) {
            try {
                session.photo()
                false
            } catch (error: IOException) {
                error.message != null
            }
        }
        assertEquals(Luna.CMD_PHOTO, camera.next().code)
        camera.disconnect()
        assertTrue(withTimeout(1_000) { waiting.await() })
    }

    @Test
    fun `FR-022 先有画面再迟到开流应答时不重启且不误配停流请求`() = withCamera { session, camera ->
        val received = CompletableDeferred<Long>()
        val start = async(Dispatchers.IO) { session.preview { received.complete(it.timestampUs) } }
        val command = camera.next()
        assertEquals(Luna.CMD_LIVE_START, command.code)
        camera.video()
        assertEquals(77_000L, withTimeout(1_000) { received.await() })
        withTimeout(1_800) { start.await() }
        val stop = async(Dispatchers.IO) { session.preview(null) }
        val stopMessage = camera.next()
        assertEquals(Luna.CMD_LIVE_STOP, stopMessage.code)
        camera.reply(command, byteArrayOf())
        camera.reply(stopMessage, byteArrayOf())
        stop.await()
    }

    @Test
    fun `FR-022 停流无应答且相机仍在发流时只补停一次并排在下一次开流前`() = withCamera { session, camera ->
        val stop = async(Dispatchers.IO) { session.preview(null) }
        val original = camera.next()
        assertEquals(Luna.CMD_LIVE_STOP, original.code)
        camera.video()
        val restart = async(Dispatchers.IO) { session.preview {} }
        val retry = camera.next()
        assertEquals(Luna.CMD_LIVE_STOP, retry.code)
        assertTrue(original.identifier != retry.identifier)
        camera.reply(original, byteArrayOf())
        camera.reply(retry, byteArrayOf())
        stop.await()
        val open = camera.next()
        assertEquals(Luna.CMD_LIVE_START, open.code)
        camera.reply(open, byteArrayOf())
        restart.await()
    }

    @Test
    fun `FR-022 开流被拒绝后控制通道仍可查询角度`() = withCamera { session, camera ->
        val started = async(Dispatchers.IO) {
            try {
                session.preview {}
                true
            } catch (error: IOException) {
                assertTrue(error.message.orEmpty().contains("rejected"))
                false
            }
        }
        camera.reply(camera.next(), byteArrayOf(), Luna.REPLY_REJECTED)
        assertEquals(false, started.await())
        val query = async(Dispatchers.IO) { session.getAngle() }
        camera.reply(camera.next(), Proto.fixed32(3, -20f) + Proto.fixed32(4, 1f))
        assertEquals(-20f, query.await()?.pitch)
    }

    @Test
    fun zoomReadbackAndModeChangeDoNotWriteOrBlockMotion() {
        val updates = Channel<Double?>(Channel.UNLIMITED)
        withCamera(onZoom = { updates.trySend(it) }) { session, camera ->
            val mode = camera.next()
            assertEquals(Luna.CMD_GET_OPTIONS, mode.code)
            camera.reply(mode, Proto.blob(2, Proto.integer(40, 100)))
            val video = camera.next()
            assertEquals(ZoomProtocol.GET, video.code)
            assertArrayEquals(ZoomProtocol.get(7), video.body)
            camera.reply(video, ZoomProtocol.set(7, 2.5))
            assertEquals(2.5, withTimeout(1_000) { updates.receive() })
            checkNotNull(session.zoom).select(15.0)
            val zoom = camera.next()
            assertEquals(ZoomProtocol.SET, zoom.code)
            assertArrayEquals(ZoomProtocol.set(7, 15.0), zoom.body)
            assertEquals(15.0, withTimeout(1_000) { updates.receive() })
            session.setAngle(1f, 2f)
            assertEquals(Luna.CMD_GIMBAL_CONTROL, camera.next().code)
            camera.reply(zoom, Proto.integer(1, 53))
            val verify = camera.next()
            assertEquals(ZoomProtocol.GET, verify.code)
            camera.reply(verify, ZoomProtocol.set(7, 15.0))
            assertEquals(15.0, withTimeout(1_000) { updates.receive() })
            camera.reply(verify, byteArrayOf(), ZoomProtocol.MODE_CHANGED)
            assertEquals(null, withTimeout(1_000) { updates.receive() })
            val changed = camera.next()
            assertEquals(Luna.CMD_GET_OPTIONS, changed.code)
            camera.reply(changed, Proto.blob(2, Proto.integer(41, 100)))
            val photo = camera.next()
            assertEquals(ZoomProtocol.GET, photo.code)
            assertArrayEquals(ZoomProtocol.get(6), photo.body)
            camera.reply(photo, ZoomProtocol.set(6, 1.0))
            assertEquals(1.0, withTimeout(1_000) { updates.receive() })
        }
    }

    @Test
    fun `FR-013 首包cmd8超时快速失败后新TCP会话可正常建立`() = runBlocking {
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            val transport1 = TcpTransport("127.0.0.1", server.localPort)
            val session1 = CameraSession("test", transport1, Dispatchers.IO, CameraSession.Callbacks(), "demo")
            val attempt1 = async(Dispatchers.IO) {
                try {
                    session1.runOnce()
                    ""
                } catch (error: IOException) {
                    error.message.orEmpty()
                }
            }
            server.accept().use { peer1 ->
                peer1.soTimeout = 5_000
                val preface = ByteArray(17)
                java.io.DataInputStream(peer1.getInputStream()).readFully(preface)
                peer1.getOutputStream().write(Ucd2.heartbeatPacket(0))
                val parser = Reassembler()
                val seenFrames = mutableListOf<com.xsh.lunamotion.core.protocol.Frame>()
                val buffer = ByteArray(64)
                while (seenFrames.size < 2) {
                    val read = peer1.getInputStream().read(buffer)
                    assertTrue(read > 0)
                    seenFrames.addAll(parser.feed(buffer, read))
                }
                assertEquals(Ucd2.TYPE_HEARTBEAT, seenFrames[0].frameType)
                assertEquals(1, seenFrames[0].sequence)
                assertEquals(Luna.CMD_GET_OPTIONS, seenFrames[1].plainMessage()?.code)
                assertEquals(2, seenFrames[1].sequence)
                // Deliberately withhold reply to verify bounded fast timeout (< 4.5s).
                val failureMessage = withTimeout(4_500) { attempt1.await() }
                assertTrue(failureMessage.contains("command 8 timed out"))
            }

            val ready = CompletableDeferred<Unit>()
            val transport2 = TcpTransport("127.0.0.1", server.localPort)
            val session2 = CameraSession(
                "test",
                transport2,
                Dispatchers.IO,
                CameraSession.Callbacks(onConnected = { ready.complete(Unit) }),
                "demo",
            )
            val attempt2 = async(Dispatchers.IO) {
                try {
                    session2.runOnce()
                } catch (_: IOException) {
                    // Expected on peer2 close.
                }
            }
            server.accept().use { peer2 ->
                peer2.soTimeout = 4_000
                Camera(peer2).connect()
                withTimeout(2_000) { ready.await() }
            }
            withTimeout(1_000) { attempt2.await() }
        }
    }

    private fun withCamera(
        onZoom: ((Double?) -> Unit)? = null,
        test: suspend CoroutineScope.(CameraSession, Camera) -> Unit,
    ) = runBlocking {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 4_000
            val ready = CompletableDeferred<Unit>()
            val transport = TcpTransport("127.0.0.1", server.localPort)
            val session = CameraSession(
                "test", transport, Dispatchers.IO,
                CameraSession.Callbacks(onConnected = { ready.complete(Unit) }, onZoom = onZoom), "demo",
            )
            val running = async(Dispatchers.IO) {
                try {
                    session.runOnce()
                } catch (error: IOException) {
                    error.message
                }
            }
            server.accept().use { peer ->
                peer.soTimeout = 4_000
                val camera = Camera(peer)
                camera.connect()
                withTimeout(2_000) { ready.await() }
                test(session, camera)
            }
            assertTrue(withTimeout(1_000) { running.await() }?.contains("closed") == true)
        }
    }

    private class Camera(private val peer: Socket) {
        private val parser = Reassembler()
        private val messages = ArrayDeque<Ucd2Message>()
        private val input = peer.getInputStream()
        private val output = peer.getOutputStream()

        fun connect() {
            val preface = ByteArray(17)
            java.io.DataInputStream(input).readFully(preface)
            output.write(Ucd2.heartbeatPacket(0))
            val info = Proto.blob(Luna.OPT_MODEL, "Luna Ultra".encodeToByteArray()) +
                Proto.blob(Luna.OPT_SERIAL, "demo".encodeToByteArray())
            reply(next(), Proto.blob(2, info))
            reply(next(), Proto.integer(1, 0))
            reply(next(), byteArrayOf())
            reply(next(), Proto.blob(1, Proto.integer(1, 0)))
        }

        fun next(): Ucd2Message {
            val buffer = ByteArray(13)
            while (messages.isEmpty()) {
                val n = input.read(buffer)
                check(n > 0)
                messages.addAll(parser.feed(buffer, n).mapNotNull { it.plainMessage() })
            }
            return messages.removeFirst()
        }

        fun video() {
            val data = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN)
            data.put(Ucd2.MAGIC).put(1).put(12).put(1).put(0).putInt(14)
            data.put(32).putLong(77).put(byteArrayOf(0, 0, 1, 38, 1))
            data.putInt(Ucd2.checksum(data.array(), data.position()))
            output.write(data.array())
        }

        fun disconnect() = peer.shutdownOutput()

        fun reply(command: Ucd2Message, data: ByteArray, code: Int = Luna.REPLY_OK) {
            output.write(Ucd2.encodePlainFrame(2, code, command.identifier, data))
        }
    }
}
