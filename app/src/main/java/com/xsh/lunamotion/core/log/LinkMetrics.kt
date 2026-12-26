// Kotlin guideline compliant (android-kotlin-standard)
@file:Suppress("MagicNumber")

package com.xsh.lunamotion.core.log

import com.xsh.lunamotion.BuildConfig

/** Debug window counters. No packet contents, credentials or network identifiers. */
internal object LinkMetrics {
    private const val TAG = "LinkMetrics"
    private var start = System.nanoTime()
    private var bytes = 0L
    private var video = 0L
    private var first = 0L
    private var decoded = 0
    private var mergedCount = 0
    private var expiredCount = 0
    private val rx = Samples()
    private val frames = Samples()
    private val display = Samples()
    private val queue = Samples()
    private val motion = Samples()
    private val writes = Samples()
    private val replies = Samples()
    private val parse = Samples()

    fun receive(count: Int) = measure {
        bytes += count
        rx.tick(it)
    }

    fun parsed(since: Long) = measure { parse.add(it - since) }

    fun open() = measure {
        first = it
        frames.reset()
        display.reset()
    }

    fun frame(size: Int) = measure {
        video += size
        if (frames.last == 0L) L.d(TAG, "firstPacketMs=${(it - first) / 1_000_000}")
        frames.tick(it)
    }

    fun output() = measure { decoded++ }

    fun merged() = measure { mergedCount++ }

    fun expired() = measure { expiredCount++ }

    fun shown() = measure {
        if (display.last == 0L && first > 0) L.d(TAG, "firstTextureMs=${(it - first) / 1_000_000}")
        display.tick(it)
    }

    fun writing(created: Long) = measure { if (created != 0L) queue.add(it - created) }

    fun motionFrame(intervalNs: Long) = measure { motion.add(intervalNs) }

    fun written(since: Long) = measure { writes.add(it - since) }

    fun reply(since: Long) = measure { replies.add(it - since) }

    fun report(radio: String) = measure { now ->
        val ms = ((now - start) / 1_000_000).coerceAtLeast(1)
        L.d(
            TAG,
            "$radio ms=$ms tcpKbps=${bytes * 8 / ms} videoKbps=${video * 8 / ms} " +
                "frames=${frames.count} decoded=$decoded shown=${display.count} angles=${queue.count} " +
                "rxMax=${rx.maxMs()} frameMax=${frames.maxMs()} display95=${display.p95()} " +
                "displayMax=${display.maxMs()} queue95=${queue.p95()} queueMax=${queue.maxMs()} " +
                "write95=${writes.p95()} rtt95=${replies.p95()} parse95=${parse.p95()} " +
                "merged=$mergedCount expired=$expiredCount moving=${motion.count} motion95=${motion.p95()}",
        )
        listOf(rx, frames, display, queue, writes, replies, parse, motion).forEach { it.clear() }
        bytes = 0
        video = 0
        decoded = 0
        mergedCount = 0
        expiredCount = 0
        start = now
    }

    private inline fun measure(action: (Long) -> Unit) {
        if (BuildConfig.DEBUG) synchronized(this) { action(System.nanoTime()) }
    }

    /** Durations in fractional milliseconds. Preserve inter-window gaps. */
    private class Samples {
        var count = 0
        var last = 0L
        private var max = 0L
        private val values = LongArray(512)
        private var size = 0

        fun add(ns: Long) {
            max = maxOf(max, ns)
            values[size++ % values.size] = ns
            count++
        }

        fun tick(now: Long) {
            if (last != 0L) add(now - last) else count++
            last = now
        }

        fun reset() {
            last = 0
        }

        fun clear() {
            size = 0
            count = 0
            max = 0
        }

        fun maxMs(): Double = max / 1000L / 1000.0

        fun p95(): Double {
            val n = minOf(values.size, size)
            if (n == 0) return 0.0
            values.sort(0, n)
            return values[(95 * n - 1) / 100] / 1000L / 1000.0
        }
    }
}
