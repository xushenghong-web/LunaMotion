// Kotlin guideline compliant (android-kotlin-standard)
@file:Suppress("MagicNumber")

package com.xsh.lunamotion.core.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class VideoPacketTest {
    private val config = byteArrayOf(0, 0, 0, 1, 64, 1, 0, 0, 1, 66, 1, 0, 0, 0, 1, 68, 1)
    private val idr = byteArrayOf(0, 0, 1, 38, 1, 42)
    private val video = byteArrayOf(32, 1, 2, 3, 4, 0, 0, 0, 0) + config + idr

    @Test
    fun `FR-014 监看命令与录像独立且开流请求匹配协议样本`() {
        assertEquals(1, Luna.CMD_LIVE_START)
        assertEquals(2, Luna.CMD_LIVE_STOP)
        assertArrayEquals(byteArrayOf(16, 1, 32, -128, -9, 2, 56, 43, 80, 14, 96, 1), Luna.liveStartBody())
    }

    @Test
    fun `FR-015 分片图传与控制粘包按序解析并保留小端时间戳`() {
        val bytes = media(video) + Ucd2.encodePlainFrame(2, Luna.REPLY_OK, 37, byteArrayOf(123))
        val parser = Reassembler()
        val frames = bytes.toList().chunked(7).flatMap { parser.feed(it.toByteArray()) }
        assertEquals(2, frames.size)
        val unit = requireNotNull(VideoPacket.parse(frames.first()))
        assertEquals(0x04030201L * 1000L, unit.timestampUs)
        assertArrayEquals(config, unit.configuration())
        assertEquals(frames.first().raw, unit.bytes)
        assertArrayEquals(config + idr, unit.bytes.copyOfRange(unit.offset, unit.offset + unit.length))
        assertEquals(37, frames.last().plainMessage()?.identifier)
        assertNull(VideoPacket.parse(frames.last()))
    }

    @Test
    fun `FR-018 忽略空包和非视频流`() {
        val parser = Reassembler()
        listOf(0x30, 0x40, 0x85).forEach { type ->
            val data = video.copyOf().apply { this[0] = type.toByte() }
            assertNull(VideoPacket.parse(parser.feed(media(data)).single()))
        }
        for (size in 0..9) {
            assertNull(VideoPacket.parse(parser.feed(media(video.copyOf(size))).single()))
        }
    }

    @Test
    fun `FR-018 校验错误和异常长度不影响后续有效帧`() {
        val bad = media(video).apply { this[lastIndex]++ }
        val invalid = media(video).copyOf(12).apply { fill(-1, 8, 12) }
        val parser = Reassembler()
        val valid = parser.feed(bad + invalid + media(video)).single()
        assertEquals(1, parser.badChecksums)
        assertEquals(1, parser.rejectedHeaders)
        assertArrayEquals(config, VideoPacket.parse(valid)?.configuration())
    }

    @Test
    fun `FR-018 丢帧后仅从携带完整参数集的随机访问帧恢复`() {
        assertNull(VideoPacket(idr, 0).configuration())
        assertNull(VideoPacket(config, 0).configuration())
        assertNull(VideoPacket(config + byteArrayOf(0, 0, 1, 2, 1), 0).configuration())
        assertArrayEquals(config, VideoPacket(config + idr, 0).configuration())
    }

    @Test
    fun `FR-022 快速校验逐位等价并支持重用缓存有效前缀`() {
        val bytes = kotlin.random.Random(23).nextBytes(65_536)
        for (size in listOf(0, 1, 12, 103, 1024, bytes.size)) {
            var expected = -1
            for (i in 0 until size) {
                expected = expected xor (bytes[i].toInt() and 255)
                repeat(32) {
                    expected = (expected shl 1) xor if (expected < 0) 0x04C11DB7 else 0
                }
            }
            assertEquals(expected, Ucd2.checksum(bytes, size))
        }
        val packet = media(video)
        val buffer = packet + packet
        val parser = Reassembler()
        val frame = parser.feed(buffer, packet.size).single()
        buffer.fill(0)
        assertArrayEquals(packet, frame.raw)
    }

    private fun media(payload: ByteArray): ByteArray {
        val data = ByteBuffer.allocate(16 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        data.put(Ucd2.MAGIC).put(1).put(12).put(1).put(0).putInt(payload.size).put(payload)
        data.putInt(Ucd2.checksum(data.array(), data.position()))
        return data.array()
    }
}
