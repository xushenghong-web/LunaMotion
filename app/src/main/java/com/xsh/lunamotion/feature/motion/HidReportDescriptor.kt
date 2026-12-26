// Kotlin guideline compliant (android-kotlin-standard)
@file:Suppress("MagicNumber")

package com.xsh.lunamotion.feature.motion

/**
 * Minimal HID report-descriptor parser + packed value decoder for the Android
 * Head Tracker profile on Sony headphones (BR/EDR HID / HOGP). Ported from
 * sony-head-tracker's hid_descriptor.cpp plus an item parser for raw Report
 * Descriptor bytes exposed via Linux hidraw (`HIDIOCGRDESC`).
 *
 * Only the subset the head tracker uses is supported: global items
 * (usage page, logical/physical min-max, 4-bit signed unit exponent, report
 * size/id/count), local usages, and main Input/Output/Feature items.
 */
object HidReportDescriptor {

    /** One decoded field of an Input/Output/Feature report. */
    data class HidField(
        val usagePage: Int,
        val usage: Int, // array fields: UsageMin (vector values follow in packed order)
        val reportId: Int,
        val bitSize: Int,
        val reportCount: Int,
        val bitOffset: Int,
        val isInput: Boolean,
        val isData: Boolean,
        val isVariable: Boolean,
        val logicalMin: Int,
        val logicalMax: Int,
        val physicalMin: Int,
        val physicalMax: Int,
        val unitExponent: Int,
    )

    data class ParsedReportMap(
        val fields: List<HidField>,
        val inputReportByteLength: Int,
    )

    // HID report-descriptor state machine mirrors the wire item grammar
    // 1:1 (global/local/main items); the structural suppressions keep the
    // parser a single verifiable block, matching the C++ reference.
    @Suppress(
        "LongMethod",
        "CyclomaticComplexMethod",
        "NestedBlockDepth",
        "ReturnCount",
    )
    fun parse(reportMap: ByteArray): ParsedReportMap {
        val fields = mutableListOf<HidField>()
        val inputBitOffsets = mutableMapOf<Int, Int>()
        var inputBitLength = 0

        var usagePage = 0
        var reportId = 0
        var reportSize = 0
        var reportCount = 0
        var logicalMin = 0
        var logicalMax = 0
        var physicalMin = 0
        var physicalMax = 0
        var unitExponent = 0
        var usages = mutableListOf<Int>()
        var usageIsRange = false
        var usageMin = 0

        var i = 0
        while (i < reportMap.size) {
            val prefix = reportMap[i].toInt() and 0xFF
            val tag = (prefix shr 4) and 0x0F
            val type = (prefix shr 2) and 0x03
            val sizeCode = prefix and 0x03
            val size = intArrayOf(0, 1, 2, 4)[sizeCode]
            var value = 0L
            for (b in 0 until size) {
                if (i + 1 + b < reportMap.size) {
                    value = value or ((reportMap[i + 1 + b].toLong() and 0xFF) shl (8 * b))
                }
            }
            i += 1 + size
            val signed = if (size == 4) value.toInt() else signExtend(value, size)

            when (type) {
                1 -> when (tag) { // global
                    0 -> usagePage = value.toInt()
                    1 -> logicalMin = signed
                    2 -> logicalMax = signed
                    3 -> physicalMin = signed
                    4 -> physicalMax = signed
                    5 -> unitExponent = decodeUnitExponent(value.toInt())
                    7 -> reportSize = value.toInt()
                    8 -> reportId = value.toInt()
                    9 -> reportCount = value.toInt()
                }
                2 -> when (tag) { // local
                    0 -> { // usage (single unsigned, or extended 32-bit page+usage)
                        if (size == 4) {
                            usageIsRange = true
                            usageMin = (value and 0xFFFF).toInt()
                        } else {
                            usageIsRange = false
                            usages.add(value.toInt())
                        }
                    }
                    1 -> { // usage min
                        usageIsRange = true
                        usageMin = value.toInt()
                    }
                    2 -> { // usage max (range already anchored by usageMin)
                        usageIsRange = true
                    }
                }
                0 -> when (tag) { // main: input 8 / output 9 / feature B
                    8, 9, 0x0B -> {
                        val isData = (value and 0x01L) == 0L
                        val isVariable = (value and 0x02L) != 0L
                        val isInput = tag == 8
                        val currentBitOffset = if (isInput) inputBitOffsets[reportId] ?: 0 else 0
                        if (isData && (usages.isNotEmpty() || usageIsRange)) {
                            val fieldUsages = if (usageIsRange) {
                                listOf(usageMin)
                            } else {
                                usages.toList()
                            }
                            fieldUsages.forEach { usage ->
                                fields.add(
                                    HidField(
                                        usagePage = usagePage,
                                        usage = usage,
                                        reportId = reportId,
                                        bitSize = reportSize,
                                        reportCount = reportCount,
                                        bitOffset = currentBitOffset,
                                        isInput = isInput,
                                        isData = isData,
                                        isVariable = isVariable,
                                        logicalMin = logicalMin,
                                        logicalMax = logicalMax,
                                        physicalMin = physicalMin,
                                        physicalMax = physicalMax,
                                        unitExponent = unitExponent,
                                    ),
                                )
                            }
                        }
                        val bits = reportSize * reportCount
                        if (isInput) {
                            val nextOffset = currentBitOffset + bits
                            inputBitOffsets[reportId] = nextOffset
                            val bytesNeeded = (nextOffset + 7) / 8 + if (reportId != 0) 1 else 0
                            if (bytesNeeded > inputBitLength) {
                                inputBitLength = bytesNeeded
                            }
                        }
                        usages = mutableListOf()
                        usageIsRange = false
                    }
                    0x0A -> { // collection start: reset local usages
                        usages = mutableListOf()
                        usageIsRange = false
                    }
                }
            }
        }
        return ParsedReportMap(fields, inputBitLength)
    }

    /**
     * Decodes a packed array field from a raw HID input report buffer.
     *
     * When [field].reportId is non-zero, byte 0 of [report] is the Report ID
     * and payload bits start at bit offset 8 + [field].bitOffset.
     */
    fun decodePacked(report: ByteArray, field: HidField): DoubleArray {
        val base = field.bitOffset.toLong() + if (field.reportId != 0) 8 else 0
        val end = base + field.reportCount.toLong() * field.bitSize
        if (field.bitSize !in 1..63 || field.reportCount < 1 || base < 0 || end > report.size * 8L) {
            return DoubleArray(0)
        }
        val mask = (1L shl field.bitSize) - 1
        val sign = if (field.logicalMin < 0) 1L shl (field.bitSize - 1) else 0L
        return DoubleArray(field.reportCount) { index ->
            val offset = base.toInt() + index * field.bitSize
            val shift = offset % 8
            val byteIndex = offset / 8
            val bytes = (field.bitSize + shift + 7) / 8
            var chunk = 0L
            for (b in 0 until minOf(bytes, 8)) {
                chunk = chunk or ((report[byteIndex + b].toLong() and 0xFF) shl (8 * b))
            }
            var raw = chunk ushr shift
            if (bytes > 8) {
                raw = raw or ((report[byteIndex + 8].toLong() and 0xFF) shl (64 - shift))
            }
            val value = ((raw and mask) xor sign) - sign
            descriptorScale(
                value, field.logicalMin, field.logicalMax, field.physicalMin, field.physicalMax, field.unitExponent,
            )
        }
    }

    /** Logical-to-physical scaling with the HID unit exponent. */
    @Suppress("LongParameterList") // mirrors the HID descriptor field tuple
    fun descriptorScale(raw: Long, lmin: Int, lmax: Int, pmin: Int, pmax: Int, exponent: Int): Double {
        if (lmax == lmin || (pmax == 0 && pmin == 0)) return raw.toDouble()
        val fraction = (raw - lmin).toDouble() / (lmax - lmin).toDouble()
        val scaled = pmin + fraction * (pmax - pmin)
        return scaled * pow10(exponent)
    }

    /** HID 1.11 §6.2.2.7: Unit Exponent is a 4-bit signed nibble (0..7, -8..-1). */
    internal fun decodeUnitExponent(rawNibble: Int): Int {
        val nibble = rawNibble and 0x0F
        return if (nibble >= 8) nibble - 16 else nibble
    }

    private fun pow10(exponent: Int): Double {
        var result = 1.0
        repeat(if (exponent >= 0) exponent else -exponent) {
            result = if (exponent >= 0) result * 10.0 else result / 10.0
        }
        return result
    }

    private fun signExtend(value: Long, bytes: Int): Int = when (bytes) {
        0 -> 0
        4 -> value.toInt()
        else -> {
            val bits = bytes * 8
            val sign = 1L shl (bits - 1)
            val mask = (1L shl bits) - 1
            val v = value and mask
            ((v xor sign) - sign).toInt()
        }
    }
}
