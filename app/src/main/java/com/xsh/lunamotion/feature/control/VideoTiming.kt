// Kotlin guideline compliant (android-kotlin-standard)
@file:Suppress("MagicNumber")

package com.xsh.lunamotion.feature.control

/**
 * All intervals are microseconds. Camera timestamps and the phone's monotonic clock
 * have unrelated origins. Observe deltas and bound the EXTRA delay, never subtract epochs.
 */
internal class VideoTiming {
    private var previousPts = Long.MIN_VALUE
    private var period = 33_333L
    private var lastRender = Long.MIN_VALUE
    private var baseOffset = Long.MAX_VALUE

    /** Remember the fastest observed path. Slowly forget clock drift over long sessions. */
    fun arrived(pts: Long, receivedUs: Long) {
        val delta = pts - previousPts
        if (previousPts == Long.MIN_VALUE || delta !in 1..1_000_000) {
            baseOffset = receivedUs - pts
            lastRender = Long.MIN_VALUE
        } else {
            if (delta in 15_000..250_000) period = delta
            baseOffset = minOf(receivedUs - pts, baseOffset + delta / 1_000)
        }
        previousPts = pts
    }

    /** Negative means discard this decoded output. Catch up in display-sized steps after bursts. */
    fun delayUs(pts: Long, latest: Long, nowUs: Long): Long {
        val lag = maxOf(latest - pts, nowUs - pts - baseOffset)
        val budget = (period * 4).coerceIn(120_000L, 300_000L)
        if (lastRender == Long.MIN_VALUE) return 0
        val spacing = when {
            period > 80_000 -> 0L
            lag > period -> 17_000L
            lag > period / 2 -> period * 3 / 4
            else -> period
        }
        return if (lag > budget) -1 else (lastRender + spacing - nowUs).coerceIn(0L, period)
    }

    fun rendered(nowUs: Long) {
        lastRender = nowUs
    }
}
