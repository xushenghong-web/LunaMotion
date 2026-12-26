// Kotlin guideline compliant (android-kotlin-standard)
@file:Suppress("MagicNumber")

package com.xsh.lunamotion.core.device

import com.xsh.lunamotion.core.protocol.Luna
import com.xsh.lunamotion.core.protocol.Proto
import com.xsh.lunamotion.core.protocol.ZoomProtocol
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ZoomControlTest {
    private fun options(field: Int) = Proto.blob(2, Proto.integer(field, 100))

    @Test
    fun modeAndZoomPackets() {
        assertEquals(7, ZoomProtocol.parseMode(options(40)))
        assertEquals(6, ZoomProtocol.parseMode(options(41)))
        assertNull(ZoomProtocol.parseMode(byteArrayOf()))
        assertNull(ZoomProtocol.parse(options(41)))
        assertArrayEquals(byteArrayOf(8, 53, 16, 6), ZoomProtocol.get(6))
        val packet = byteArrayOf(8, 53, 18, 10, 0xa9.toByte(), 3, 0, 0, 0, 0, 0, 0, 8, 64, 24, 7)
        assertArrayEquals(packet, ZoomProtocol.set(7, 3.0))
        assertEquals(3.0, ZoomProtocol.parse(packet))
    }

    @Test
    fun slowCameraOnlyWritesLatestAndReconcilesRealScale() = runTest {
        val writes = mutableListOf<Double>()
        val shown = mutableListOf<Double?>()
        var actual = 1.8
        var mode = 7
        val control = ZoomControl({ code, body ->
            when (code) {
                Luna.CMD_GET_OPTIONS -> options(if (mode == 7) 40 else 41)
                ZoomProtocol.GET -> {
                    assertArrayEquals(ZoomProtocol.get(mode), body)
                    ZoomProtocol.set(mode, actual)
                }
                ZoomProtocol.SET -> {
                    val value = checkNotNull(ZoomProtocol.parse(body))
                    writes.add(value)
                    delay(100)
                    actual = value.coerceAtMost(12.0)
                    byteArrayOf()
                }
                else -> error("unexpected command")
            }
        }, { shown.add(it) })
        backgroundScope.launch { control.run() }
        runCurrent()
        assertEquals(listOf(1.8), shown)
        control.select(2.0)
        runCurrent()
        for (tick in 21..150) control.select(tick / 10.0)
        assertEquals(15.0, shown.last())
        advanceTimeBy(1500)
        assertEquals(listOf(2.0, 15.0), writes)
        assertEquals(12.0, shown.last())
        mode = 6
        actual = 1.2
        control.select(5.0)
        control.invalidate(true)
        assertNull(shown.last())
        runCurrent()
        assertEquals(1.2, shown.last())
        assertEquals(2, writes.size)
    }
}
