// Kotlin guideline compliant (android-kotlin-standard)
@file:Suppress("MagicNumber")

package com.xsh.lunamotion.core.media

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

class MediaDownloaderTest {
    @get:Rule
    val folder = TemporaryFolder()

    private class Reply(val status: Int, val range: String, val data: String) :
        HttpURLConnection(URL("http://localhost/test")) {
        override fun getResponseCode() = status
        override fun getHeaderField(name: String?) = range
        override fun getInputStream() = data.byteInputStream()
        override fun getContentLengthLong() = data.length.toLong()
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
    }

    @Test
    fun appendOnlyAtCorrectOffset() {
        val partial = folder.newFile().apply { writeText("abc") }
        val reply = Reply(206, "bytes 3-5/6", "def")
        val result = runBlocking { MediaDownloader { reply }.download("test", partial, 6) { _, _ -> } }
        assertEquals("bytes=3-", reply.getRequestProperty("Range"))
        assertEquals(3L, result.resumedFromBytes)
        assertEquals("abcdef", partial.readText())
    }

    @Test
    fun serverIgnoringRangeRestartsFromZero() {
        val partial = folder.newFile().apply { writeText("bad") }
        val reply = Reply(200, "", "abcdef")
        val result = runBlocking { MediaDownloader { reply }.download("test", partial, 6) { _, _ -> } }
        assertEquals(0L, result.resumedFromBytes)
        assertEquals("abcdef", partial.readText())
    }

    @Test
    fun rejectChangedLengthOrWrongOffsetBeforeAppending() {
        val partial = folder.newFile().apply { writeText("abc") }
        for (range in listOf("bytes 1-5/6", "bytes 3-5/99")) {
            val reply = Reply(206, range, "def")
            assertThrows(IOException::class.java) {
                runBlocking { MediaDownloader { reply }.download("test", partial, 6) { _, _ -> } }
            }
        }
        assertEquals("abc", partial.readText())
    }

    @Test
    fun firstDownloadWithUnknownExpectedSizeAcceptsServerLengthAndReportsTotal() {
        val partial = folder.newFile()
        val reply = Reply(200, "", "0123456789")
        var reportedTotal = 0L
        val result = runBlocking {
            MediaDownloader { reply }.download(
                url = "test",
                partFile = partial,
                expectedSize = 0L,
                onTotal = { reportedTotal = it },
            ) { _, _ -> }
        }
        assertEquals(10L, reportedTotal)
        assertEquals(10L, result.totalBytes)
        assertEquals("0123456789", partial.readText())
    }

    @Test
    fun resumeAfterRecordingServerTotalRejectsChangedServerLength() {
        val partial = folder.newFile().apply { writeText("0123") }
        val okReply = Reply(206, "bytes 4-9/10", "456789")
        val result = runBlocking {
            MediaDownloader { okReply }.download("test", partial, 10L) { _, _ -> }
        }
        assertEquals(10L, result.totalBytes)
        assertEquals("0123456789", partial.readText())

        val changedPartial = folder.newFile().apply { writeText("0123") }
        val changedReply = Reply(206, "bytes 4-11/12", "456789ab")
        assertThrows(IOException::class.java) {
            runBlocking { MediaDownloader { changedReply }.download("test", changedPartial, 10L) { _, _ -> } }
        }
        assertEquals("0123", changedPartial.readText())
    }
}
