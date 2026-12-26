// Kotlin guideline compliant (android-kotlin-standard)
@file:Suppress("MagicNumber")

package com.xsh.lunamotion.core.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Luna photography option 53. GET uses mode in field 2, SET uses field 3. */
internal object ZoomProtocol {
    const val SET = 9
    const val GET = 10
    const val MODE_CHANGED = 8275
    const val OPTIONS_CHANGED = 8293
    const val PHOTO_CHANGED = 8334
    private const val ZOOM = 53
    private const val PHOTO_SUB = 40
    private const val VIDEO_SUB = 41
    private const val INACTIVE = 100L
    private const val ABSENT = -1L
    private const val PHOTO = 6
    private const val VIDEO = 7

    fun getMode() = Proto.optionsBody(listOf(PHOTO_SUB, VIDEO_SUB))

    /** A zero submode may be omitted in proto3. The inactive sibling then identifies the mode. */
    fun parseMode(body: ByteArray): Int? {
        val options = Proto.oneBytes(body, 2) ?: return null
        val photo = Proto.oneLong(options, PHOTO_SUB, ABSENT)
        val video = Proto.oneLong(options, VIDEO_SUB, ABSENT)
        return when {
            video != ABSENT && video != INACTIVE -> VIDEO
            photo != ABSENT && photo != INACTIVE -> PHOTO
            video == INACTIVE && photo == ABSENT -> PHOTO
            photo == INACTIVE && video == ABSENT -> VIDEO
            else -> null
        }
    }

    fun get(mode: Int) = Proto.integer(1, ZOOM) + Proto.integer(2, mode)

    fun set(mode: Int, value: Double): ByteArray {
        require(value in 1.0..15.0)
        val number = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putDouble(value).array()
        val options = Proto.tag(ZOOM, Proto.WIRE_FIXED64) + number
        return Proto.integer(1, ZOOM) + Proto.blob(2, options) + Proto.integer(3, mode)
    }

    fun parse(body: ByteArray): Double? {
        val options = Proto.oneBytes(body, 2) ?: return null
        val field = Proto.fields(options).lastOrNull { it.number == ZOOM && it.wire == Proto.WIRE_FIXED64 }
        return field?.bytes?.let { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).double }
            ?.takeIf { it in 1.0..15.0 }
    }
}
