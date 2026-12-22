package com.livecaption.app

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipInputStream
import kotlin.coroutines.coroutineContext

/** All of a file has arrived, but not as it should be. */
class DamagedDownloadException(name: String) : IOException("$name arrived damaged, please try again")

/** Downloads and unpacks Vosk speech models into app-private storage. */
object ModelManager {
    private val locks = ConcurrentHashMap<String, Mutex>()

    /** Nothing else gets the model [name] meanwhile: captions may start while the settings are downloading it. */
    suspend fun <T> alone(name: String, block: suspend () -> T): T = locks.getOrPut(name) { Mutex() }.withLock { block() }

    private fun modelsDir(context: Context) = File(context.filesDir, "models")

    fun isInstalled(context: Context, language: SpeechLanguage): Boolean =
        File(modelsDir(context), language.modelName).isDirectory

    /**
     * Returns the model directory, downloading it first if needed.
     * [onProgress] gets 0..100 while downloading, then -1 while unpacking.
     */
    suspend fun ensure(
        context: Context,
        language: SpeechLanguage,
        onProgress: (Int) -> Unit,
    ): File = ensureModel(context, language.modelName, language.url, language.sizeMb, onProgress)

    /** Vosk's speaker model: voiceprints that tell different speakers apart (13 MB, any language). */
    const val SPEAKER_MODEL = "vosk-model-spk-0.4"
    private const val SPEAKER_MODEL_URL = "https://alphacephei.com/vosk/models/$SPEAKER_MODEL.zip"

    suspend fun ensureSpeakerModel(context: Context, onProgress: (Int) -> Unit): File =
        ensureModel(context, SPEAKER_MODEL, SPEAKER_MODEL_URL, sizeMb = 14, onProgress)

    /** Downloads a zipped model from [url] and unpacks it as models/[name]. */
    suspend fun ensureModel(
        context: Context,
        name: String,
        url: String,
        sizeMb: Int,
        onProgress: (Int) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val target = File(modelsDir(context), name)
        if (!target.isDirectory) alone(name) { if (!target.isDirectory) install(context, target, url, sizeMb, onProgress) }
        target
    }

    private suspend fun install(context: Context, target: File, url: String, sizeMb: Int, onProgress: (Int) -> Unit) {
        val name = target.name
        val root = target.parentFile!!.apply { mkdirs() }
        val zip = File(context.cacheDir, "$name.zip")
        val staging = File(root, "$name.tmp")
        try {
            var lastPercent = -1
            downloadFile(url, zip) { done ->
                val percent = (done * 100 / (sizeMb * 1024L * 1024L)).toInt().coerceAtMost(99)
                if (percent != lastPercent) {
                    lastPercent = percent
                    onProgress(percent)
                }
            }
            onProgress(-1)
            staging.deleteRecursively()
            zip.inputStream().use { unzip(it, staging) }
            // Archives contain a single top-level folder holding the model.
            val inner = staging.listFiles()?.singleOrNull { it.isDirectory } ?: staging
            if (!inner.renameTo(target)) throw IOException("Could not install the model")
        } finally {
            zip.delete()
            staging.deleteRecursively()
        }
    }

    /**
     * Downloads [url] to [dest], resuming a previous partial download. Does nothing if
     * [dest] already exists. With [ranges] (ascending, both ends included) only those bytes are
     * fetched; they land at their own place in the file, and the gaps between them take no
     * storage. The fetched bytes must have the checksum [sha256], if given. [onProgress]
     * receives the number of wanted bytes on disk so far.
     */
    suspend fun downloadFile(
        url: String,
        dest: File,
        ranges: List<LongRange> = WHOLE_FILE,
        sha256: String? = null,
        onProgress: (Long) -> Unit,
    ) = withContext(Dispatchers.IO) {
        if (dest.isFile) return@withContext
        val part = File(dest.parentFile, dest.name + ".part")
        RandomAccessFile(part, "rw").use { out ->
            var before = 0L
            for (range in ranges) {
                // Bytes arrive in order, so the file's length tells how far an earlier attempt got.
                val from = maxOf(range.first, out.length())
                if (from <= range.last) {
                    fetch(url, from, range.last, out) { position -> onProgress(before + position - range.first) }
                }
                before += range.last - range.first + 1
            }
        }
        if (sha256 != null && sha256(part, ranges) != sha256) {
            part.delete()
            throw DamagedDownloadException(dest.name)
        }
        if (!part.renameTo(dest)) throw IOException("Could not save ${dest.name}")
    }

    private val WHOLE_FILE = listOf(0L..Long.MAX_VALUE)

    /** Writes bytes [from]..[last] of [url] to the same place in [out]; a [last] beyond the end means "to the end". */
    private suspend fun fetch(url: String, from: Long, last: Long, out: RandomAccessFile, onPosition: (Long) -> Unit) {
        val toEnd = last == Long.MAX_VALUE
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 20_000
        conn.readTimeout = 30_000
        if (from > 0 || !toEnd) conn.setRequestProperty("Range", "bytes=$from-${if (toEnd) "" else last}")
        try {
            var position = when (conn.responseCode) {
                HttpURLConnection.HTTP_PARTIAL -> from
                HttpURLConnection.HTTP_OK -> 0 // The server ignored the range and sends everything: start over.
                416 -> { // Our partial file is not a valid prefix: discard it and fail this attempt.
                    out.setLength(0)
                    throw IOException("Download could not be resumed, please try again")
                }
                else -> throw IOException("Download failed (HTTP ${conn.responseCode})")
            }
            if (position < out.length()) out.setLength(position)
            out.seek(position)
            conn.inputStream.use { input ->
                val buf = ByteArray(64 * 1024)
                var reported = position
                while (true) {
                    coroutineContext.ensureActive()
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    position += n
                    if (position - reported >= 512 * 1024) {
                        reported = position
                        onPosition(position)
                    }
                }
            }
            if (!toEnd && position <= last) throw IOException("The download was cut off, please try again")
        } finally {
            conn.disconnect()
        }
    }

    /** SHA-256 of the bytes in [ranges] of [file], in hexadecimal. */
    private suspend fun sha256(file: File, ranges: List<LongRange>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        RandomAccessFile(file, "r").use { input ->
            val buf = ByteArray(256 * 1024)
            for (range in ranges) {
                input.seek(range.first)
                var left = minOf(range.last, input.length() - 1) - range.first + 1
                while (left > 0) {
                    coroutineContext.ensureActive()
                    val n = input.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
                    if (n < 0) break
                    digest.update(buf, 0, n)
                    left -= n
                }
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun unzip(input: InputStream, destDir: File) {
        destDir.mkdirs()
        val base = destDir.canonicalPath + File.separator
        ZipInputStream(input.buffered()).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val out = File(destDir, entry.name)
                if (!out.canonicalPath.startsWith(base)) throw IOException("Unsafe path in archive: ${entry.name}")
                if (entry.isDirectory) {
                    out.mkdirs()
                } else {
                    out.parentFile?.mkdirs()
                    out.outputStream().use { zis.copyTo(it) }
                }
            }
        }
    }
}
