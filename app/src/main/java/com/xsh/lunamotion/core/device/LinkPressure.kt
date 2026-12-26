// Kotlin guideline compliant (android-kotlin-standard)
package com.xsh.lunamotion.core.device

import java.io.IOException

/** The player handles this separately from a disconnected camera or codec failure. */
class PreviewCongested : IOException("preview paused to protect motion control")

/** Require sustained control delay AND accumulating video. Camera and phone epochs are independent. */
internal class LinkPressure {
    private var minOffsetUs = Long.MAX_VALUE
    private var backlog = false
    private var slowWrites = 0
    private var delayedReplies = 0
    private var badWindows = 0
    private var resumeGuardNs = Long.MIN_VALUE

    @Synchronized
    fun startStream() {
        minOffsetUs = Long.MAX_VALUE
        badWindows = 0
        delayedReplies = 0
        slowWrites = 0
        backlog = false
    }

    @Synchronized
    fun observeFrame(timestampUs: Long, nowNs: Long) {
        val offset = nowNs / NS_PER_US - timestampUs
        minOffsetUs = minOf(minOffsetUs, offset)
        if (offset - minOffsetUs > BACKLOG_US) backlog = true
    }

    @Synchronized
    fun observeQueue(waitNs: Long) {
        if (waitNs > QUEUE_DELAY_NS) slowWrites++
    }

    @Synchronized
    fun observeReply(elapsedNs: Long) {
        delayedReplies = if (elapsedNs > SLOW_REPLY_NS) delayedReplies + 1 else 0
    }

    @Synchronized
    fun evaluate(nowNs: Long): Boolean {
        val delayed = delayedReplies >= CONSECUTIVE_WINDOWS || slowWrites >= SLOW_WRITE_COUNT
        badWindows = if (nowNs >= resumeGuardNs && delayed && backlog) badWindows + 1 else 0
        slowWrites = 0
        backlog = false
        val pause = badWindows >= CONSECUTIVE_WINDOWS
        if (pause) {
            resumeGuardNs = nowNs + COOLDOWN_NS
            badWindows = 0
        }
        return pause
    }

    private companion object {
        const val NS_PER_US = 1_000
        const val BACKLOG_US = 200_000L
        const val QUEUE_DELAY_NS = 20_000_000L
        const val SLOW_REPLY_NS = 300_000_000L
        const val SLOW_WRITE_COUNT = 3
        const val CONSECUTIVE_WINDOWS = 2
        const val COOLDOWN_NS = 15_000_000_000L
    }
}
