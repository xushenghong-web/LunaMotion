// Kotlin guideline compliant (android-kotlin-standard)
@file:Suppress("MagicNumber")

package com.xsh.lunamotion.core.device

import com.xsh.lunamotion.core.protocol.Luna
import com.xsh.lunamotion.core.protocol.Reassembler
import com.xsh.lunamotion.core.protocol.Ucd2
import com.xsh.lunamotion.core.protocol.ZoomProtocol
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SessionWriterTest {
    private var clock = 1L
    private val writes = mutableListOf<ByteArray>()
    private val writer = SessionWriter({ bytes, _ -> writes.add(bytes) }, { it != 99 }, { clock })

    @Test
    fun motionTakesPriorityOverPendingZoom() = runTest {
        writer.enqueue(1, ZoomProtocol.SET, ZoomProtocol.set(7, 3.0))
        writer.angle(byteArrayOf(1))
        backgroundScope.launch { writer.run() }
        runCurrent()
        val parser = Reassembler()
        val codes = writes.flatMap { parser.feed(it) }.mapNotNull { it.plainMessage()?.code }
        assertEquals(listOf(Luna.CMD_GIMBAL_CONTROL, ZoomProtocol.SET), codes)
    }

    @Test
    fun `FR-021 阻塞期间只保留最新目标且有序操作和心跳先发送`() = runTest {
        repeat(120) { writer.angle(byteArrayOf(it.toByte())) }
        writer.enqueue(1, Luna.CMD_PHOTO, byteArrayOf())
        writer.heartbeat()
        writer.enqueue(2, Luna.CMD_RECORD_START, byteArrayOf())
        backgroundScope.launch { writer.run() }
        runCurrent()
        val parser = Reassembler()
        val frames = writes.flatMap { parser.feed(it) }
        assertEquals(listOf(0, 1, 2, 3), frames.map { it.sequence })
        assertEquals(Ucd2.TYPE_HEARTBEAT, frames[1].frameType)
        val commands = frames.mapNotNull { it.plainMessage() }
        assertEquals(listOf(3, 4, 226), commands.map { it.code })
        assertEquals(119, commands.last().body.single().toInt())
    }

    @Test
    fun `FR-021 丢弃超时目标和已失效请求`() = runTest {
        writer.angle(byteArrayOf(5))
        writer.enqueue(99, Luna.CMD_PHOTO, byteArrayOf())
        clock += 100_000_001L
        backgroundScope.launch { writer.run() }
        runCurrent()
        assertEquals(0, writes.size)
        writer.angle(byteArrayOf(6))
        runCurrent()
        assertEquals(1, writes.size)
    }

    @Test
    fun `FR-021 回正和会话关闭清空待发目标`() = runTest {
        writer.angle(byteArrayOf(1))
        writer.clearAngle()
        backgroundScope.launch { writer.run() }
        runCurrent()
        writer.close()
        writer.angle(byteArrayOf(2))
        runCurrent()
        assertEquals(0, writes.size)
    }

    @Test
    fun `FR-021 等待中的写任务已被唤醒但尚未执行时也能撤回角度`() = runTest {
        backgroundScope.launch { writer.run() }
        runCurrent()
        writer.angle(byteArrayOf(1))
        writer.clearAngle()
        runCurrent()
        writer.angle(byteArrayOf(2))
        writer.angle(byteArrayOf(3))
        runCurrent()
        assertEquals(1, writes.size)
        val message = Reassembler().feed(writes.single()).single().plainMessage()
        assertEquals(3, message?.body?.single()?.toInt())
    }

    @Test
    fun `FR-022 单独抖动不降级且同时持续拥塞才暂停并冷却`() {
        val pressure = LinkPressure()
        pressure.observeFrame(10_000L, 0L)
        fun sample(sec: Long, busy: Boolean): Boolean {
            pressure.observeFrame(10_000L + sec * 1_000_000, sec * 1_000_000_000 + 400_000_000)
            if (busy) repeat(4) { pressure.observeQueue(30_000_000L) }
            return pressure.evaluate(sec * 1_000_000_000L)
        }
        assertEquals(false, sample(1, false))
        assertEquals(false, sample(2, true))
        assertEquals(false, sample(3, false))
        assertEquals(false, sample(4, true))
        assertEquals(true, sample(5, true))
        assertEquals(false, sample(6, true))
        assertEquals(false, sample(7, true))
    }
}
