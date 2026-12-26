// Kotlin guideline compliant (android-kotlin-standard)
@file:Suppress("MagicNumber")

package com.xsh.lunamotion.feature.control

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow

/** FR-024. Logarithmic positions are shared by drawing, pointer input and accessibility. */
internal object ZoomScale {
    val major = listOf(1.0, 2.0, 3.0, 6.0, 12.0, 15.0)
    val ticks = ((10..30) + (32..60 step 2) + (65..150 step 5)).map { it / 10.0 }
    private val radii = listOf(0.4, 0.4, 0.4, 0.8, 1.5, 1.5)
    private val span = ln(major.last())
    private val positions = ticks.map { fraction(it) }

    fun fraction(value: Double) = ln(value.coerceIn(1.0, 15.0)) / span

    /** Invert before comparing. Inspect higher presets first so 13.5 belongs to 15. */
    fun tap(fraction: Double): Double? {
        val value = major.last().pow(fraction.coerceIn(0.0, 1.0))
        val index = major.indices.lastOrNull { abs(major[it] - value) <= radii[it] + 1e-6 }
        return index?.let(major::get)
    }

    fun drag(fraction: Double): Double =
        ticks[positions.indices.minBy { abs(positions[it] - fraction) }]
}
