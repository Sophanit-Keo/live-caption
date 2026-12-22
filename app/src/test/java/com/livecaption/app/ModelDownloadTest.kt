package com.livecaption.app

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlin.random.Random

/** Downloading model files: whole or in parts, resuming, and noticing damage. */
class ModelDownloadTest {

    @get:Rule val folder = TemporaryFolder()

    private val content = Random(1).nextBytes(3_000_000)
    private val ranges = listOf(0L..99_999L, 2_000_000L..2_899_999L)
    private val wanted = content.copyOfRange(0, 100_000) + content.copyOfRange(2_000_000, 2_900_000)
    private var supportsRanges = true
    private val requested = mutableListOf<String?>()
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")
                requested += range
                if (range == null || !supportsRanges) return MockResponse().setBody(Buffer().write(content))
                val (from, to) = range.removePrefix("bytes=").split('-')
                val start = from.toInt()
                if (start >= content.size) return MockResponse().setResponseCode(416)
                val end = to.toIntOrNull()?.coerceAtMost(content.size - 1) ?: (content.size - 1)
                return MockResponse().setResponseCode(206).setBody(Buffer().write(content, start, end - start + 1))
            }
        }
        server.start()
    }

    @After
    fun tearDown() = server.shutdown()

    private val dest get() = File(folder.root, "model.onnx")
    private val part get() = File(folder.root, "model.onnx.part")

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun download(ranges: List<LongRange>? = null, sha256: String? = null): List<Long> = runBlocking {
        val progress = mutableListOf<Long>()
        val url = server.url("/model.onnx").toString()
        if (ranges == null) ModelManager.downloadFile(url, dest, sha256 = sha256) { progress += it }
        else ModelManager.downloadFile(url, dest, ranges, sha256) { progress += it }
        progress
    }

    private fun assertRangesArrived() {
        val file = dest.readBytes()
        for (r in ranges) {
            val (from, to) = r.first.toInt() to r.last.toInt() + 1
            assertArrayEquals(content.copyOfRange(from, to), file.copyOfRange(from, to))
        }
    }

    @Test
    fun downloadsAWholeFile() {
        download(sha256 = sha256(content))
        assertArrayEquals(content, dest.readBytes())
        assertFalse(part.exists())
        download() // Already there: nothing more is requested.
        assertEquals(1, requested.size)
    }

    @Test
    fun resumesAWholeFile() {
        part.writeBytes(content.copyOf(1_234_567))
        download(sha256 = sha256(content))
        assertEquals(listOf<String?>("bytes=1234567-"), requested)
        assertArrayEquals(content, dest.readBytes())
    }

    @Test
    fun partsLandWhereTheyBelongAndNothingElseIsFetched() {
        val progress = download(ranges, sha256(wanted))
        assertEquals(listOf<String?>("bytes=0-99999", "bytes=2000000-2899999"), requested)
        assertEquals(2_900_000L, dest.length())
        assertRangesArrived()
        assertTrue(dest.readBytes().copyOfRange(100_000, 2_000_000).all { it == 0.toByte() })
        assertTrue(progress.toString(), progress.isNotEmpty() && progress.all { it in 1..wanted.size })
    }

    @Test
    fun resumesInTheMiddleOfAPart() {
        // An interrupted download by an older version of the app has everything up to here.
        part.writeBytes(content.copyOf(2_500_000))
        download(ranges, sha256(wanted))
        assertEquals(listOf<String?>("bytes=2500000-2899999"), requested)
        assertRangesArrived()
    }

    @Test
    fun aServerThatIgnoresRangesStillWorks() {
        supportsRanges = false
        part.writeBytes(ByteArray(50_000) { 1 })
        download(ranges, sha256(wanted))
        assertEquals(1, requested.size)
        assertRangesArrived()
    }

    @Test
    fun aDamagedDownloadIsNotInstalled() {
        val e = assertThrows(IOException::class.java) { download(ranges, sha256(content)) }
        assertTrue(e.message, e.message!!.contains("damaged"))
        assertFalse(dest.exists())
        assertFalse(part.exists()) // The next attempt starts from scratch.
    }
}
