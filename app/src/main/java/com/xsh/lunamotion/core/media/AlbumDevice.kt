// Kotlin guideline compliant (android-kotlin-standard)
@file:Suppress("MagicNumber")

package com.xsh.lunamotion.core.media

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Network
import com.xsh.lunamotion.core.protocol.Nv12Thumbnail
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** One instance per authorized connection. Never look up a replacement link for an in-flight action. */
interface AlbumDevice {
    val serial: String
    suspend fun access(enabled: Boolean)
    suspend fun list(): List<Shot>
    suspend fun thumbnail(file: Shot): Bitmap?
    suspend fun remove(file: Shot)
    fun connect(path: String): HttpURLConnection
}

internal class CameraAlbum(
    override val serial: String,
    private val network: Network,
    private val switch: suspend (Boolean) -> Unit,
    private val exchange: suspend (Int, ByteArray) -> ByteArray,
) : AlbumDevice {
    private val thumbnailLock = Mutex()

    override suspend fun access(enabled: Boolean) = switch(enabled)

    override suspend fun list() = AlbumProtocol.files(exchange(AlbumProtocol.LIST, byteArrayOf()))

    override suspend fun thumbnail(file: Shot): Bitmap? = thumbnailLock.withLock {
        val raw = exchange(AlbumProtocol.THUMB, AlbumProtocol.thumbnail(file))
        Nv12Thumbnail.decode(raw)?.let { Bitmap.createBitmap(it.argb, it.width, it.height, Bitmap.Config.ARGB_8888) }
    }

    override suspend fun remove(file: Shot) {
        AlbumProtocol.checkDeleted(exchange(AlbumProtocol.DELETE, AlbumProtocol.uri(file)))
    }

    override fun connect(path: String): HttpURLConnection {
        if (!path.startsWith("/storage_") || path.contains("..")) throw IOException("Invalid media path")
        val url = URL("http://192.168.42.1$path")
        return (network.openConnection(url) as HttpURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = 4_000
            readTimeout = 15_000
            useCaches = false
            setRequestProperty("Accept-Encoding", "identity")
        }
    }
}

/** Debug only. No HTTP, MediaStore writes or destructive commands. */
internal class SampleAlbum(private val assets: AssetManager) : AlbumDevice {
    override val serial = "sample"
    private val removed = mutableSetOf<String>()
    override suspend fun access(enabled: Boolean) = Unit
    override suspend fun list(): List<Shot> {
        val data = assets.open("album/catalog.json").bufferedReader().use { JSONArray(it.readText()) }
        return List(data.length()) { index ->
            val row = data.getJSONObject(index)
            Shot(
                "/storage_internal/DCIM/Camera01/" + row.getString("name"), row.getLong("size") * 1_000_000,
                if (row.getLong("seconds") > 0) 8L else 0L, row.getInt("id"), row.getBoolean("saved"),
            )
        }.filterNot { it.path in removed }
    }
    override suspend fun thumbnail(file: Shot): Bitmap? =
        assets.open("album/${file.sample}.jpg").use { BitmapFactory.decodeStream(it) }

    override suspend fun remove(file: Shot) {
        removed.add(file.path)
    }
    override fun connect(path: String): HttpURLConnection = throw IOException("Sample media is offline")
}
