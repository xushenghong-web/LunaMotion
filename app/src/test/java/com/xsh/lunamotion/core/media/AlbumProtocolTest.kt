// Kotlin guideline compliant (android-kotlin-standard)
@file:Suppress("MagicNumber")

package com.xsh.lunamotion.core.media

import com.xsh.lunamotion.core.protocol.Proto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class AlbumProtocolTest {
    private val folder = "/storage_internal/DCIM/Camera01/"
    private val video = folder + "VID_20261221_115904_00_002.mp4"
    private val photo = folder + "IMG_20261220_130201_00_001.jpg"

    private fun entry(path: String): ByteArray {
        val metadata = Proto.integer(9, 1234) + Proto.integer(10, 45)
        return Proto.blob(1, Proto.blob(1, path.encodeToByteArray()) + Proto.blob(2, metadata))
    }

    @Test
    fun catalogGroupsProxiesAndSortsOriginals() {
        val proxy = folder + "LRV_20261221_115904_00_002.lrv"
        val files = AlbumProtocol.files(entry(photo) + entry(proxy) + entry(video) + entry(photo))
        assertEquals(listOf(video, photo), files.map { it.path })
        assertEquals(proxy, files.first().proxy)
        assertEquals(1234L, files.first().bytes)
        assertEquals("00:45", mediaTime(files.first().seconds))
        assertEquals("11:59", files.first().time)
        assertEquals(2L, Proto.oneLong(AlbumProtocol.thumbnail(files.first()), 2))
    }

    @Test
    fun onlyCameraOriginalsCanBeDeleted() {
        val invalid = Shot(folder + "../other.mp4", 10, 1)
        assertEquals(emptyList<Shot>(), AlbumProtocol.files(entry(invalid.path)))
        assertThrows(IOException::class.java) { AlbumProtocol.uri(invalid) }
        val original = Shot(video, 1234, 45)
        val uri = AlbumProtocol.uri(original)
        assertEquals(video, Proto.oneBytes(uri, 1)?.decodeToString())
        assertThrows(IOException::class.java) { AlbumProtocol.checkDeleted(uri) }
        AlbumProtocol.checkDeleted(byteArrayOf())
    }
}
