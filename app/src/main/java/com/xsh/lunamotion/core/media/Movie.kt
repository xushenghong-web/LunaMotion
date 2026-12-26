// Kotlin guideline compliant (android-kotlin-standard)
@file:Suppress("MagicNumber")
@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.xsh.lunamotion.core.media

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection

/** Local original, then proxy and finally the original via the camera Wi-Fi interface. */
class Movie(private val local: Uri?, private val device: AlbumDevice, private val file: Shot) {
    private val paths = listOfNotNull(local, file.proxy?.let(::remote), remote(file.path))

    fun source(context: Context, attempt: Int): MediaSource? {
        val uri = paths.getOrNull(attempt) ?: return null
        val factory = if (uri.scheme == "http") {
            DataSource.Factory { CameraStream(device) }
        } else {
            DefaultDataSource.Factory(context)
        }
        return ProgressiveMediaSource.Factory(factory).createMediaSource(MediaItem.fromUri(uri))
    }

    private fun remote(path: String) = Uri.parse("http://192.168.42.1$path")
}

private class CameraStream(private val device: AlbumDevice) : BaseDataSource(true) {
    private var connection: HttpURLConnection? = null
    private var input: InputStream? = null
    private var location: Uri? = null

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val path = dataSpec.uri.path ?: throw IOException("No camera media path")
        val http = device.connect(path)
        connection = http
        if (dataSpec.position > 0) http.setRequestProperty("Range", "bytes=${dataSpec.position}-")
        val code = http.responseCode
        if (code != 206 && (dataSpec.position > 0 || code != 200)) throw IOException("Media response $code")
        location = dataSpec.uri
        input = http.inputStream
        transferStarted(dataSpec)
        return http.contentLengthLong
    }

    override fun getUri(): Uri? = location

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val count = input?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT
        if (count > 0) bytesTransferred(count)
        return count
    }

    override fun close() {
        try {
            input?.close()
        } finally {
            if (input != null) transferEnded()
            input = null
            connection?.disconnect()
            connection = null
            location = null
        }
    }
}
