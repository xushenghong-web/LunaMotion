// Kotlin guideline compliant (android-kotlin-standard)
@file:Suppress("MagicNumber")

package com.xsh.lunamotion.core.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.LruCache
import com.xsh.lunamotion.core.log.L
import com.xsh.lunamotion.core.protocol.MalformedProtoException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

internal suspend fun <T> mediaResult(block: suspend () -> T): Result<T> = try {
    Result.success(block())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: IOException) {
    Result.failure(failure)
} catch (failure: MalformedProtoException) {
    Result.failure(failure)
} catch (failure: SecurityException) {
    Result.failure(failure)
} catch (failure: android.database.sqlite.SQLiteException) {
    Result.failure(failure)
} catch (failure: IllegalArgumentException) {
    Result.failure(failure)
} catch (failure: IllegalStateException) {
    Result.failure(failure)
}

class AlbumRepository(
    private val app: Context,
    val devices: StateFlow<AlbumDevice?>,
    private val io: CoroutineDispatcher,
) {
    private val store = GalleryStore(app)
    private val samples = ConcurrentHashMap.newKeySet<String>()
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val thumbnails = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }

    suspend fun catalog(device: AlbumDevice): List<Shot> = withContext(io) {
        if (device.serial.isBlank()) throw IOException("Camera identity unavailable")
        device.list().map { file ->
            currentCoroutineContext().ensureActive()
            val saved = if (file.sample != 0) {
                file.saved || file.path in samples
            } else {
                mediaResult { store.locate(device.serial, file) }.onFailure {
                    L.w("Album", "Cannot check local copy", it)
                }.getOrNull() != null
            }
            file.copy(saved = saved)
        }
    }

    suspend fun image(device: AlbumDevice, file: Shot, original: Boolean): Bitmap? = withContext(io) {
        val key = "${device.serial}:${file.path}:${file.bytes}"
        val cached = thumbnails.get(key)
        if (!original && cached != null) return@withContext cached
        val result = mediaResult {
            if (original && file.sample == 0) {
                photo(device, file)
            } else {
                device.thumbnail(file) ?: if (!file.video) photo(device, file) else null
            }
        }.onFailure { L.w("Album", "Image load failed", it) }.getOrNull()
        if (!original && result != null) thumbnails.put(key, result)
        result ?: cached
    }

    private fun photo(device: AlbumDevice, file: Shot): Bitmap? {
        val local = if (file.saved) store.locate(device.serial, file) else null
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        fun read(): Bitmap? {
            if (local != null) {
                return app.contentResolver.openInputStream(local)?.use { BitmapFactory.decodeStream(it, null, options) }
            }
            val connection = device.connect(file.path)
            return try {
                connection.inputStream.use { BitmapFactory.decodeStream(it, null, options) }
            } finally {
                connection.disconnect()
            }
        }
        read()
        options.inJustDecodeBounds = false
        options.inSampleSize = 1
        while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 4096) {
            options.inSampleSize *= 2
        }
        return read()
    }

    suspend fun movie(device: AlbumDevice, file: Shot): Movie = withContext(io) {
        val local = when {
            file.sample > 0 -> Uri.parse("asset:///album/${file.sample}.mp4")
            file.saved -> store.locate(device.serial, file)
            else -> null
        }
        Movie(local, device, file)
    }

    suspend fun save(device: AlbumDevice, file: Shot, progress: (Int) -> Unit) = withContext(io) {
        locks.getOrPut(file.path) { Mutex() }.withLock {
            if (file.sample > 0) {
                simulate(file, progress)
            } else {
                download(device, file, progress)
            }
        }
    }

    private val simulatedProgress = ConcurrentHashMap<String, Int>()

    private suspend fun simulate(file: Shot, progress: (Int) -> Unit) {
        for (step in (simulatedProgress[file.path] ?: 0) until 100) {
            delay(if (file.video) 270L else 120L)
            simulatedProgress[file.path] = step
            progress(step)
        }
        samples.add(file.path)
        simulatedProgress.remove(file.path)
    }

    private suspend fun download(device: AlbumDevice, file: Shot, progress: (Int) -> Unit) {
        if (store.locate(device.serial, file) != null) return
        val part = store.part(device.serial, file)
        if (file.bytes <= 0) throw IOException("Unknown original size")
        var expected = store.expectedPartBytes(device.serial, file)
        if ((expected <= 0L || part.length() > expected) && part.exists()) {
            store.clearPart(device.serial, file)
            expected = 0L
        }
        if (expected <= 0L || part.length() != expected) {
            val result = MediaDownloader(io, device::connect).download(
                url = file.path,
                partFile = part,
                expectedSize = expected,
                onTotal = { total -> store.rememberPartBytes(device.serial, file, total) },
            ) { bytes, total ->
                progress(MediaDownloader.percentOf(bytes, total).coerceIn(0, 99))
            }
            expected = result.totalBytes
        }
        currentCoroutineContext().ensureActive()
        store.publish(device.serial, file, part, expected)
    }

    suspend fun discard(serial: String, file: Shot) = withContext(io) {
        locks.getOrPut(file.path) { Mutex() }.withLock {
            simulatedProgress.remove(file.path)
            store.clearPart(serial, file)
        }
    }

    suspend fun remove(device: AlbumDevice, file: Shot) = withContext(io) {
        discard(device.serial, file)
        currentCoroutineContext().ensureActive()
        if (devices.value !== device) throw IOException("Camera changed")
        device.remove(file)
        thumbnails.remove("${device.serial}:${file.path}:${file.bytes}")
    }
}
