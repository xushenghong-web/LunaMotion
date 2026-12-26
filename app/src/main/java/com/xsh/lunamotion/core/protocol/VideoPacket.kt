// Kotlin guideline compliant (android-kotlin-standard)
@file:Suppress("MagicNumber")

package com.xsh.lunamotion.core.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** One HEVC Annex B access unit. The first nine bytes belong to the Luna media header. */
class VideoPacket(
    val bytes: ByteArray,
    val timestampUs: Long,
    val offset: Int = 0,
    val length: Int = bytes.size - offset,
) {

    /** Locate a self-contained random access point. See protocol/live-view.md, "Per frame". */
    fun configuration(): ByteArray? {
        var start = -1
        var mask = 0
        var pos = offset
        while (pos + 4 < offset + length) {
            if (bytes[pos] != 0.toByte() || bytes[pos + 1] != 0.toByte() || bytes[pos + 2] != 1.toByte()) {
                pos++
                continue
            }
            val nal = (bytes[pos + 3].toInt() shr 1) and 63
            val prefix = if (pos > offset && bytes[pos - 1] == 0.toByte()) pos - 1 else pos
            if (nal == 32) start = prefix
            if (nal in 32..34) mask = mask or (1 shl (nal - 32))
            if (nal in 0..31) return if (nal in 16..21 && mask == 7) bytes.copyOfRange(start, prefix) else null
            pos += 4
        }
        return null
    }

    companion object {
        /** Ignore IMU, shutter, tracking data and empty/truncated packets. */
        fun parse(frame: Frame): VideoPacket? {
            // The reassembler already owns a stable copy. Exclude header and checksum without recopying.
            val data = frame.raw
            val start = frame.headerLength
            val size = data.size - start - 4
            if (frame.frameType != Ucd2.TYPE_MEDIA || size < 14 || data[start] != 0x20.toByte()) return null
            val ms = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).getLong(start + 1)
            return VideoPacket(data, ms * 1000L, start + 9, size - 9)
        }
    }
}
