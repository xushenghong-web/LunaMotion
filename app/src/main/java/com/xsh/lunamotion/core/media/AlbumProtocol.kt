// Kotlin guideline compliant (android-kotlin-standard)
@file:Suppress("MagicNumber")

package com.xsh.lunamotion.core.media

import com.xsh.lunamotion.core.protocol.Proto
import java.io.IOException
import java.util.Locale

data class Shot(
    val path: String,
    val bytes: Long,
    val seconds: Long,
    val sample: Int = 0,
    val saved: Boolean = false,
) {
    val name = path.substringAfterLast('/')
    val video = name.endsWith(".mp4", true)
    val date = name.substringAfter('_').substringBefore('_')
    val day = if (date.length == 8) "${date.substring(4, 6)}月${date.takeLast(2)}日" else date
    val time = name.split('_').getOrNull(2).orEmpty().take(4).chunked(2).joinToString(":")
    val proxy = if (video && name.startsWith("VID_")) {
        path.substringBeforeLast('/') + "/LRV_" + name.substringAfter('_').substringBeforeLast('.') + ".lrv"
    } else {
        null
    }
}

fun mediaTime(seconds: Long): String = String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60)

/** FR-028/033. Only original camera files are targets. A proxy is never listed or deleted separately. */
internal object AlbumProtocol {
    const val LIST = 38
    const val THUMB = 11
    const val DELETE = 12
    private val cameraFile = Regex(
        """/storage_[a-zA-Z0-9_]+/DCIM/[a-zA-Z0-9_-]+/[A-Za-z0-9_-]+\.(mp4|jpg|jpeg)""",
        RegexOption.IGNORE_CASE,
    )

    fun files(body: ByteArray): List<Shot> = Proto.fields(body).asSequence()
        .filter { it.number == 1 && it.wire == Proto.WIRE_LEN }
        .mapNotNull { entry ->
            val path = Proto.oneBytes(entry.bytes, 1)?.decodeToString() ?: return@mapNotNull null
            if (!cameraFile.matches(path) || path.substringAfterLast('/').startsWith("LRV_")) return@mapNotNull null
            val meta = Proto.oneBytes(entry.bytes, 2) ?: byteArrayOf()
            Shot(path, Proto.oneLong(meta, 9), Proto.oneLong(meta, 10))
        }
        .distinctBy { it.path }
        .sortedByDescending { it.name.substringAfter('_') }
        .toList()

    fun uri(file: Shot): ByteArray {
        if (!cameraFile.matches(file.path)) throw IOException("Invalid camera path")
        return Proto.blob(1, file.path.encodeToByteArray())
    }

    fun thumbnail(file: Shot) = uri(file) + Proto.integer(2, 2)

    fun checkDeleted(response: ByteArray) {
        if (Proto.fields(response).any { it.number == 1 && it.bytes.isNotEmpty() }) {
            throw IOException("Camera reported undeleted files")
        }
    }
}
