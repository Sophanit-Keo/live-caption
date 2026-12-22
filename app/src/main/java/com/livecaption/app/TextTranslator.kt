package com.livecaption.app

import android.content.Context
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * A finished caption and its translation, kept as context for the next ones. [parts] is how
 * many finished sentences were merged into [source] (they pile up when translation is slow).
 */
data class TranslatedLine(val source: String, val translation: String, val parts: Int = 1)

/** The service asked us to slow down; try again after [retryAfterMs]. */
class RateLimitedException(val retryAfterMs: Long, message: String) : IOException(message)

interface TextTranslator : AutoCloseable {
    /**
     * Minimum pause between translations of the unfinished sentence, or null to
     * translate finished sentences only.
     */
    val partialIntervalMs: Long?

    /** Unfinished sentences shorter than this are not translated (saves requests). */
    val minPartialWords: Int get() = 1

    /**
     * Whether sentences that had to wait are sent as one request. That saves requests online; the
     * offline models work sentence by sentence and lose words when they get several at once
     * (NLLB, 50 pairs of FLORES-200 sentences: chrF 39.3 together, 40.7 one after the other).
     */
    val mergesSentences: Boolean get() = false

    /** Gets ready to translate (downloads a model, or checks the online service); throws on failure. */
    suspend fun prepare(onStatus: (String) -> Unit)

    /**
     * Translates one caption. [context] holds the most recent finished lines, oldest first, and
     * [voice] is how the speaker sounds; engines may ignore both. A [draft] is of an unfinished
     * sentence and is replaced soon, so speed matters more than polish.
     */
    suspend fun translate(
        text: String,
        context: List<TranslatedLine> = emptyList(),
        voice: VoiceType = VoiceType.UNKNOWN,
        draft: Boolean = false,
    ): String

    override fun close()
}

/** Whether the same request may work a moment later: the connection failed or the service had a hiccup. */
internal fun isTransient(e: Exception) = e is IOException && (e !is GeminiException || e.code >= 500)

/** Offline translation with ML Kit. */
class MlKitTranslator(private val context: Context, private val sourceTag: String, private val targetTag: String) :
    TextTranslator {
    private val client = Translation.getClient(
        TranslatorOptions.Builder().setSourceLanguage(sourceTag).setTargetLanguage(targetTag).build(),
    )

    override val partialIntervalMs = 0L

    override suspend fun prepare(onStatus: (String) -> Unit) {
        // Asked to download a model it has, ML Kit looks for a newer one, and waits for internet to get it.
        if (isInstalled(sourceTag) && isInstalled(targetTag)) return
        onStatus(context.getString(R.string.status_downloading_translation))
        client.downloadModelIfNeeded(DownloadConditions.Builder().build()).await()
    }

    override suspend fun translate(text: String, context: List<TranslatedLine>, voice: VoiceType, draft: Boolean): String =
        client.translate(text).await()

    override fun close() = client.close()

    companion object {
        /** ML Kit has one model per language, of about this size. */
        const val SIZE_MB = 30

        /** The language that needs no model. */
        const val BUILT_IN = "en"

        suspend fun isInstalled(tag: String): Boolean =
            try {
                RemoteModelManager.getInstance().isModelDownloaded(TranslateRemoteModel.Builder(tag).build()).await()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false // Then it can't be used either.
            }

        suspend fun download(tag: String) {
            RemoteModelManager.getInstance()
                .download(TranslateRemoteModel.Builder(tag).build(), DownloadConditions.Builder().build()).await()
        }
    }
}

/** Offline Khmer translation with NLLB-200; downloads the model (about 650 MB) on first use. */
class OfflineKhmerTranslator(private val context: Context, private val sourceTag: String) : TextTranslator {
    private var nllb: NllbTranslator? = null
    private val lock = Mutex()
    private val pacing = DraftPacing()

    /** The sentence in progress is translated too, as often as this phone can manage. */
    override val partialIntervalMs: Long? get() = pacing.intervalMs
    override val minPartialWords = 3

    override suspend fun prepare(onStatus: (String) -> Unit) {
        val source = NllbTranslator.LANGUAGE_CODES[sourceTag]
            ?: throw IllegalArgumentException("Offline Khmer does not support this spoken language")
        download(context) { percent -> onStatus(context.getString(R.string.status_downloading_khmer, percent)) }
        onStatus(context.getString(R.string.status_loading_khmer))
        // Stopped meanwhile, it still finishes loading: under the lock, so that close() frees it afterwards.
        lock.withLock { withContext(Dispatchers.Default) { nllb = NllbTranslator(modelDir(context), graphs(), source) } }
        // The first translation also reads the model from storage: get that over with before captions start.
        repeat(2) { translate(WARM_UP) }
    }

    private fun graphs(): NllbTranslator.Graphs {
        fun read(name: String) = context.assets.open("nllb/$name").use { it.readBytes() }
        return NllbTranslator.Graphs(read("encoder.onnx"), read("decoder.onnx"))
    }

    override suspend fun translate(text: String, context: List<TranslatedLine>, voice: VoiceType, draft: Boolean): String =
        lock.withLock {
            withContext(Dispatchers.Default) {
                val translator = nllb ?: return@withContext ""
                val start = System.nanoTime()
                val khmer = translator.translate(text, if (draft) 1 else NllbTranslator.BEAMS) { !isActive }
                pacing.record((System.nanoTime() - start) / 1_000_000)
                TextTidy.khmer(khmer)
            }
        }

    override fun close() {
        // A cancelled translation may still be busy with its last word: free the model after that.
        CoroutineScope(Dispatchers.Default).launch {
            lock.withLock {
                nllb?.close()
                nllb = null
            }
        }
    }

    /** A published model file: the [ranges] of it that are needed, and their checksum. */
    private class ModelFile(val path: String, val ranges: List<LongRange>, val sha256: String) {
        val bytes = ranges.sumOf { it.last - it.first + 1 }
        fun on(context: Context) = File(modelDir(context), path.substringAfterLast('/'))
    }

    companion object {
        const val SIZE_MB = 650

        private fun modelDir(context: Context) = File(context.filesDir, "nllb")

        fun isInstalled(context: Context): Boolean = FILES.all { it.on(context).isFile }

        /** Downloads what is missing of the model; [onProgress] gets the percentage of all of it. */
        suspend fun download(context: Context, onProgress: (Int) -> Unit) = ModelManager.alone("nllb") {
            modelDir(context).mkdirs()
            val total = FILES.sumOf { it.bytes }
            var before = 0L
            for (file in FILES) {
                val base = before
                ModelManager.downloadFile("$BASE_URL/${file.path}", file.on(context), file.ranges, file.sha256) { done ->
                    onProgress(((base + done) * 100 / total).toInt())
                }
                before += file.bytes
            }
        }

        private const val WARM_UP = "Welcome everyone, and thank you for watching."

        /**
         * The revision is fixed because the graphs in the app's assets point to exact places in
         * these files. `tools/nllb_graphs.py` prints the ranges and checksums; the gap in the
         * encoder is a second copy of the vocabulary table (262 MB).
         */
        private const val BASE_URL =
            "https://huggingface.co/Xenova/nllb-200-distilled-600M/resolve/261c31d1a5732c67cdd16d80e8d6088507c7ccea"
        private val FILES = listOf(
            ModelFile(
                NllbTranslator.TOKENIZER_FILE, listOf(0L..17_331_223),
                "8ac789ad7dabea44d41537822d48c516ba358374c51813e2cba78c006e150c94",
            ),
            ModelFile(
                "onnx/${NllbTranslator.ENCODER_FILE}", listOf(0L..5_133_917, 267_489_000L..419_045_748),
                "446dd5306850d7452f94798bd5ad41137c69b4d47c9edfd0898104039c4721c6",
            ),
            ModelFile(
                "onnx/${NllbTranslator.DECODER_FILE}", listOf(0L..475_496_524),
                "34465732b1efda20eed3aded2056c6c7937446fe6854cace3aa0914e822ae7f0",
            ),
        )
    }
}

/**
 * How often a phone can afford to translate the sentence in progress, from how long its
 * translations take. Phones differ widely, so this is measured rather than assumed.
 */
class DraftPacing {
    private var typicalMs: Double? = null

    fun record(ms: Long) {
        typicalMs = typicalMs?.let { it + (ms - it) * SMOOTHING } ?: ms.toDouble()
    }

    /** Pause between drafts: they take at most a third of the time. Null on phones too slow for drafts. */
    val intervalMs: Long?
        get() = typicalMs?.takeIf { it <= SLOWEST_MS }?.let { maxOf(MIN_INTERVAL_MS, (it * 3).toLong()) }

    private companion object {
        const val SMOOTHING = 0.3
        const val SLOWEST_MS = 1_500.0
        const val MIN_INTERVAL_MS = 1_000L
    }
}

/**
 * Online translation with the Gemini API, using the user's own API key. Sends the last few
 * finished captions as context so names, pronouns and terms stay consistent.
 */
class GeminiTranslator(
    private val apiKey: String,
    private val sourceName: String,
    private val target: TargetLanguage,
    private val baseUrl: String = Gemini.BASE_URL,
    private val connectingMessage: String = "",
    private val style: TranslationStyle = TranslationStyle(),
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) : TextTranslator {

    private var model = MODELS.first()

    /** Steps in when [model] is out of quota or overloaded: limits are counted per model. */
    private var backup: Gemini.Model? = null

    /** [model] is out of quota until then. */
    private var restingUntil = Long.MIN_VALUE

    // Free keys allow only a limited number of requests per minute: finished sentences come
    // first, and the sentence in progress is translated only when it is long. In 47 minutes of
    // read English this took 18 requests a minute, and its first words were translated 2.8 seconds
    // after they began (median). A draft every 5 seconds from 6 words on took 21, for 2.0 seconds.
    override val partialIntervalMs: Long? = 6_000L
    override val minPartialWords = 10
    override val mergesSentences = true

    val modelId: String get() = model.id

    /** Picks the first model this key can use; a wrong key fails here, before captions start. */
    override suspend fun prepare(onStatus: (String) -> Unit) {
        if (connectingMessage.isNotEmpty()) onStatus(connectingMessage)
        model = Gemini.withFallback(MODELS) { candidate ->
            try {
                request(candidate, "Hello", emptyList(), VoiceType.UNKNOWN)
            } catch (e: RateLimitedException) {
                "" // The key works; it is only out of quota for the moment.
            }
        }.first
        backup = MODELS.dropWhile { it.id != model.id }.getOrNull(1)
    }

    override suspend fun translate(text: String, context: List<TranslatedLine>, voice: VoiceType, draft: Boolean): String {
        val problem = if (clock() < restingUntil) {
            RateLimitedException(restingUntil - clock(), "Gemini rate limit reached")
        } else {
            try {
                return request(model, text, context, voice)
            } catch (e: RateLimitedException) {
                restingUntil = clock() + e.retryAfterMs
                e
            } catch (e: GeminiException) {
                if (e.code < 500) throw e
                e
            }
        }
        // Drafts are not worth the backup's quota.
        val second = backup?.takeUnless { draft } ?: throw problem
        return try {
            request(second, text, context, voice)
        } catch (e: RateLimitedException) {
            // Neither works now: report the one that comes back first.
            throw if (problem is RateLimitedException && problem.retryAfterMs > e.retryAfterMs) e else problem
        } catch (e: GeminiException) {
            if (e.code < 500) backup = null // This key can't use it.
            throw problem
        }
    }

    private suspend fun request(choice: Gemini.Model, text: String, context: List<TranslatedLine>, voice: VoiceType): String =
        Gemini.generate(baseUrl, apiKey, choice, buildRequest(choice, text, context, voice), CAPTION_TIMEOUT_MS)

    internal fun buildRequest(
        choice: Gemini.Model,
        text: String,
        context: List<TranslatedLine>,
        voice: VoiceType = VoiceType.UNKNOWN,
    ): String {
        val targetName = target.englishName
        val instruction = buildString {
            append("You are a professional interpreter writing live subtitles. ")
            append("Translate speech from $sourceName into $targetName. ")
            append("The captions come from automatic speech recognition, so they may lack punctuation, ")
            append("break sentences in odd places, or contain misheard words: infer what the speaker most ")
            append("likely meant, using the earlier captions as context. ")
            append("Reply with only the $targetName translation of the caption after \"Translate this caption:\" - ")
            append("natural, fluent, everyday $targetName with correct punctuation, and no quotes, notes or alternatives. ")
            append("Keep names, numbers and brands accurate. ")
            append("If the caption is an unfinished sentence, translate it as an unfinished sentence. ")
            append("If you are told how the speaker sounds, use the polite words and forms such a person would use.")
            if (style.topic.isNotBlank()) append(" The speech comes from: ${style.topic.trim()}.")
            val rules = style.rules()
            if (rules.isNotEmpty()) append(' ').append(rules)
            if (style.terms.isNotEmpty()) append(" Speech recognition often misspells these terms: recognize them by their sound.")
            if (target.tag == TargetLanguage.KHMER) {
                append(" Write in Khmer script. Do not put spaces between Khmer words; use spaces only ")
                append("where Khmer writing normally separates phrases.")
            }
        }
        val userText = buildString {
            if (context.isNotEmpty()) {
                append("Earlier captions, for context only (do not translate them again):\n")
                for (line in context) append(line.source).append(" => ").append(line.translation).append('\n')
                append('\n')
            }
            when (voice) {
                VoiceType.MAN -> append("The speaker sounds like a man.\n")
                VoiceType.WOMAN -> append("The speaker sounds like a woman.\n")
                VoiceType.CHILD -> append("The speaker sounds like a child.\n")
                VoiceType.UNKNOWN -> Unit
            }
            append("Translate this caption:\n").append(text)
        }
        return Gemini.requestBody(choice, instruction, userText)
    }

    override fun close() = Unit

    companion object {
        /** A caption that takes longer than this is asked for again. */
        private const val CAPTION_TIMEOUT_MS = 10_000L

        /**
         * Tried in order. 3.5 Flash-Lite is Google's low-latency model for translation and thinks
         * minimally by default; the Flash alias is a fallback for keys without access to it, and
         * steps in when Flash-Lite is out of quota.
         */
        val MODELS = listOf(
            Gemini.Model("gemini-3.5-flash-lite", null),
            Gemini.Model("gemini-flash-latest", "low"),
        )
    }
}
