// Kotlin guideline compliant (android-kotlin-standard)
@file:Suppress("MagicNumber")

package com.xsh.lunamotion.core.media

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.xsh.lunamotion.core.log.L
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.util.UUID

/** Publish complete originals only. Partials live outside MediaStore and are scoped to the camera. */
internal class GalleryStore(context: Context) {
    private val resolver = context.contentResolver
    private val root = File(context.filesDir, "album")
    private val index = context.getSharedPreferences("album_copies", Context.MODE_PRIVATE)

    private fun key(serial: String, file: Shot) =
        UUID.nameUUIDFromBytes("$serial|${file.path}|${file.bytes}".encodeToByteArray()).toString()

    private fun partSizeKey(key: String) = "$key:part_bytes"

    private fun savedSizeKey(key: String) = "$key:saved_bytes"

    fun part(serial: String, file: Shot) = File(root, key(serial, file) + ".part")

    fun expectedPartBytes(serial: String, file: Shot): Long =
        index.getLong(partSizeKey(key(serial, file)), 0L)

    fun rememberPartBytes(serial: String, file: Shot, totalBytes: Long) {
        if (totalBytes > 0L) {
            index.edit().putLong(partSizeKey(key(serial, file)), totalBytes).apply()
        }
    }

    fun clearPart(serial: String, file: Shot) {
        index.edit().remove(partSizeKey(key(serial, file))).apply()
        val staging = part(serial, file)
        if (staging.exists() && !staging.delete()) throw IOException("Partial file cleanup failed")
    }

    private fun collection(file: Shot): Uri = if (file.video) {
        MediaStore.Video.Media.EXTERNAL_CONTENT_URI
    } else {
        MediaStore.Images.Media.EXTERNAL_CONTENT_URI
    }

    fun locate(serial: String, file: Shot): Uri? {
        val key = key(serial, file)
        val known = index.getString(key, null)?.let(Uri::parse) ?: return null
        val expectedBytes = index.getLong(savedSizeKey(key), file.bytes)
        return verifiedCopy(known, expectedBytes)
    }

    private fun verifiedCopy(known: Uri, expectedBytes: Long): Uri? {
        val projection = arrayOf(MediaStore.MediaColumns.SIZE)
        return resolver.query(known, projection, null, null, null)?.use { cursor ->
            known.takeIf { expectedBytes > 0 && cursor.moveToFirst() && cursor.getLong(0) == expectedBytes }
        }
    }

    suspend fun publish(serial: String, file: Shot, part: File, expectedBytes: Long) {
        if (part.length() != expectedBytes || expectedBytes <= 0) throw IOException("Incomplete original")
        val key = key(serial, file)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, if (file.video) "video/mp4" else "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/Insta360Download/")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            } else {
                put(MediaStore.MediaColumns.DATA, legacyTarget(file).absolutePath)
            }
        }
        val uri = resolver.insert(collection(file), values) ?: throw IOException("Cannot create gallery item")
        var committed = false
        try {
            copy(part, uri)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                check(resolver.update(uri, values, null, null) == 1) { "Could not publish" }
            }
            check(verifiedCopy(uri, expectedBytes) != null) { "Saved original is missing or incomplete" }
            committed = true
            index.edit()
                .putString(key, uri.toString())
                .putLong(savedSizeKey(key), expectedBytes)
                .remove(partSizeKey(key))
                .apply()
            if (!part.delete()) L.w("GalleryStore", "completed staging file retained")
        } finally {
            if (!committed) resolver.delete(uri, null, null)
        }
    }

    private suspend fun copy(part: File, uri: Uri) {
        val context = currentCoroutineContext()
        val stream = resolver.openOutputStream(uri) ?: throw IOException("Gallery stream unavailable")
        stream.use { out -> part.inputStream().use { input -> streamOriginal(input, out) } }
        context.ensureActive()
    }

    private suspend fun streamOriginal(input: java.io.InputStream, out: java.io.OutputStream) {
        val buffer = ByteArray(128 * 1024)
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = input.read(buffer)
            if (count < 0) break
            out.write(buffer, 0, count)
        }
    }

    @Suppress("DEPRECATION")
    private fun legacyTarget(file: Shot): File {
        val rootDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM)
        val dir = File(rootDir, "Insta360Download")
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Gallery path unavailable")
        val target = File(dir, file.name)
        return if (target.exists()) File(dir, "${System.currentTimeMillis()}_${file.name}") else target
    }
}
