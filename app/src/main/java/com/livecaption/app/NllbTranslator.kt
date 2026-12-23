package com.livecaption.app

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.concurrent.CancellationException

/**
 * Offline translation into Khmer with Meta's NLLB-200 (distilled 600M, 8-bit quantized) running
 * on ONNX Runtime. Not thread-safe: call [translate] from one thread at a time.
 *
 * The two [graphs] are small files that come with the app and describe the model; its weights are
 * read from the published model files in [modelDir] (see `tools/nllb_graphs.py`, which makes them).
 * They give the same words as the published graphs but skip a step that converted the whole
 * vocabulary table to 32-bit for every word: about 0.5 s instead of 9 s per sentence, and 0.6 GB
 * of memory instead of 3.9 GB (100 FLORES-200 sentences, 4-core x86).
 *
 * [beams] > 1 decodes with beam search: it keeps that many candidate translations and
 * returns the most likely complete one, which is more accurate than always taking the
 * single most likely next word (greedy decoding, [beams] = 1). See [BEAMS].
 */
class NllbTranslator(
    modelDir: File,
    graphs: Graphs,
    targetLanguage: String = LANGUAGE_CODES.getValue("km"),
    threads: Int = 4,
    private val beams: Int = BEAMS,
) : AutoCloseable {

    /** Contents of `encoder.onnx` and `decoder.onnx` from the app's assets. */
    class Graphs(val encoder: ByteArray, val decoder: ByteArray)

    // The manifest already takes out what would send reports to Microsoft; this is the library's own switch.
    private val env = OrtEnvironment.getEnvironment().apply { setTelemetry(false) }
    private val tokenizer = NllbTokenizer.load(File(modelDir, TOKENIZER_FILE))
    private val encoder: OrtSession
    private val decoder: OrtSession
    private val targetId = tokenizer.languageId(targetLanguage).toLong()

    /** The decoder's memory of the words so far, e.g. `past.0.key`. */
    private val pastNames: List<String>

    init {
        fun open(graph: ByteArray, configure: OrtSession.SessionOptions.() -> Unit = {}): OrtSession =
            OrtSession.SessionOptions().use { options ->
                options.setIntraOpNumThreads(threads)
                options.addConfigEntry("session.model_external_initializers_file_folder_path", modelDir.path)
                // ONNX Runtime has separate, young code for the matrix unit (SME) of the newest phones,
                // which has crashed on some of them. Without it, they calculate like all other phones.
                options.addConfigEntry("mlas.disable_kleidiai", "1")
                options.configure()
                env.createSession(graph, options)
            }
        // The encoder runs once per sentence, so its weights are used as they are in the file. A copy
        // arranged for speed, as the decoder has, would save 0.03 s per sentence and cost 170 MB.
        encoder = open(graphs.encoder) { addConfigEntry("session.disable_prepacking", "1") }
        decoder = try {
            open(graphs.decoder)
        } catch (e: Exception) {
            encoder.close()
            throw e
        }
        pastNames = decoder.inputNames.filter { it.startsWith(PAST) }
    }

    /**
     * Translates [text] from [sourceLanguage], one of [LANGUAGE_CODES]. [cancelled] is asked before
     * every word; when it says yes, the work stops with a [CancellationException].
     */
    fun translate(
        text: String,
        sourceLanguage: String,
        beams: Int = this.beams,
        cancelled: () -> Boolean = { false },
    ): String {
        val words = tokenizer.encode(text)
        if (words.isEmpty()) return ""
        val input = longArrayOf(tokenizer.languageId(sourceLanguage).toLong()) + words.take(MAX_INPUT_TOKENS).map { it.toLong() } + tokenizer.eos.toLong()
        val maxNewTokens = minOf(MAX_OUTPUT_TOKENS, words.size * 3 + 10)
        val tokens = longTensor(input, 1).use { ids ->
            encoder.run(mapOf("input_ids" to ids)).use { source ->
                longTensor(allowedTokens(text, words), null).use { extra ->
                    val sentence = source.associate { (name, value) -> name to value as OnnxTensor }
                    search(sentence + ("extra_ids" to extra), maxNewTokens, beams, cancelled)
                }
            }
        }
        return tokenizer.decode(tokens)
    }

    /**
     * The decoder chooses among Khmer, digits, punctuation and short Latin pieces. To these the
     * sentence adds its own words, so that names can be copied: as heard, and with capitals,
     * because speech recognition writes everything in lower case.
     */
    private fun allowedTokens(text: String, words: IntArray): LongArray {
        val allowed = sortedSetOf(tokenizer.eos)
        words.filterTo(allowed, tokenizer::isLatin)
        for (word in text.split(' ')) {
            if (word.none { it.isLetter() }) continue
            tokenizer.encode(word.replaceFirstChar { it.uppercase() }).filterTo(allowed, tokenizer::isLatin)
            tokenizer.encode(word.uppercase()).filterTo(allowed, tokenizer::isLatin)
        }
        return LongArray(allowed.size).also { ids -> allowed.forEachIndexed { i, id -> ids[i] = id.toLong() } }
    }

    /** One candidate translation: its tokens so far, their total log-probability, and the row it grew from. */
    private class Hypothesis(val tokens: List<Int>, val score: Double, val row: Int)

    /**
     * Beam search over [width] candidates, run as one batch so that each step reads the
     * model's weights once for all of them. Finished candidates are compared by their
     * average log-probability per token, so short endings are not unfairly favoured.
     */
    private fun search(
        sentence: Map<String, OnnxTensor>,
        maxNewTokens: Int,
        width: Int,
        cancelled: () -> Boolean,
    ): List<Int> {
        var alive = listOf(Hypothesis(emptyList(), 0.0, 0))
        val finished = ArrayList<Pair<List<Int>, Double>>()
        val nothing = OnnxTensor.createTensor(env, FloatBuffer.allocate(0), longArrayOf(1, HEADS, 0, HEAD_SIZE))
        var previous: OrtSession.Result? = null
        try {
            var next = longArrayOf(tokenizer.eos.toLong(), targetId)
            while (alive.first().tokens.size < maxNewTokens) {
                if (cancelled()) throw CancellationException("Translation cancelled")
                val last = previous
                val result = longTensor(next, alive.size).use { input ->
                    longTensor(LongArray(alive.size) { alive[it].row.toLong() }, null).use { rows ->
                        val feeds = HashMap<String, OnnxTensor>(sentence)
                        feeds["input_ids"] = input
                        feeds["beam"] = rows
                        for (name in pastNames) {
                            feeds[name] = if (last == null) nothing
                            else last.get(name.replace(PAST, PRESENT)).get() as OnnxTensor
                        }
                        decoder.run(feeds)
                    }
                }
                previous = result
                last?.close()

                val ids = (result.get("top_ids").get() as OnnxTensor).longBuffer
                val scores = (result.get("top_scores").get() as OnnxTensor).floatBuffer
                val perRow = ids.remaining() / alive.size
                val candidates = alive.flatMapIndexed { row, hypothesis ->
                    (0 until perRow).map { i ->
                        Candidate(row, ids.get(row * perRow + i).toInt(), hypothesis.score + scores.get(row * perRow + i))
                    }
                }
                val extended = advance(alive.map { it.tokens }, candidates, width, tokenizer.eos, finished)
                if (extended.isEmpty() || finished.size >= width) break
                alive = extended.map { Hypothesis(alive[it.row].tokens + it.token, it.score, it.row) }
                next = LongArray(alive.size) { alive[it].tokens.last().toLong() }
            }
        } finally {
            previous?.close()
            nothing.close()
        }
        return finished.maxByOrNull { it.second }?.first
            ?: alive.maxByOrNull { it.score / it.tokens.size.coerceAtLeast(1) }!!.tokens
    }

    /** A tensor of [rows] equal rows, or a plain list when [rows] is null. */
    private fun longTensor(values: LongArray, rows: Int?): OnnxTensor = OnnxTensor.createTensor(
        env, LongBuffer.wrap(values),
        if (rows == null) longArrayOf(values.size.toLong()) else longArrayOf(rows.toLong(), (values.size / rows).toLong()),
    )

    override fun close() {
        encoder.close()
        decoder.close()
    }

    /** Continuing row [row] with [token] gives a total log-probability of [score]. */
    internal data class Candidate(val row: Int, val token: Int, val score: Double)

    companion object {
        /**
         * One step of beam search: the best [width] ways to continue, out of [candidates].
         * Completed translations go to [finished] with their average score. A greedy search
         * ([width] = 1) that starts repeating itself ends there; with more candidates, the
         * repeating one is dropped and the others carry on.
         */
        internal fun advance(
            rows: List<List<Int>>,
            candidates: List<Candidate>,
            width: Int,
            eos: Int,
            finished: MutableList<Pair<List<Int>, Double>>,
        ): List<Candidate> {
            val next = ArrayList<Candidate>(width)
            for ((rank, candidate) in candidates.sortedByDescending { it.score }.withIndex()) {
                val tokens = rows[candidate.row]
                if (candidate.token == eos) {
                    // Like Hugging Face's beam search, only an ending that ranks among the top beams counts.
                    if (rank < width && tokens.isNotEmpty()) finished += tokens to candidate.score / (tokens.size + 1)
                    if (width == 1) break
                    continue
                }
                val extended = tokens + candidate.token
                val cut = loopCut(extended)
                if (cut != null) {
                    if (width > 1) continue
                    finished += extended.take(cut) to candidate.score / extended.size
                    break
                }
                next += candidate
                if (next.size == width) break
            }
            return next
        }

        /**
         * Greedy decoding can get stuck repeating itself ("… the the the …"). If the end of
         * [tokens] is such a loop, returns the length to cut back to (keeping one copy); else null.
         * Words that legitimately appear twice, or a single doubled word, are left alone.
         */
        fun loopCut(tokens: List<Int>): Int? {
            val n = tokens.size
            for (period in 1..MAX_LOOP_PERIOD) {
                val copies = if (period < 3) 3 else 2
                if (n < period * copies) continue
                val looping = (1 until copies).all { r ->
                    (0 until period).all { k -> tokens[n - 1 - k] == tokens[n - 1 - k - r * period] }
                }
                if (looping) return n - (copies - 1) * period
            }
            return null
        }

        /**
         * Candidate translations the app keeps. On 100 caption-length FLORES-200 sentences
         * (English → Khmer, given lowercase and unpunctuated like speech-recognition output)
         * two scored chrF 45.0 against 43.1 for greedy decoding, better in 996 of 1,000
         * resampled test sets, for about 15% more time per sentence. Four were no better.
         */
        const val BEAMS = 2

        const val TOKENIZER_FILE = "tokenizer.json"
        const val ENCODER_FILE = "encoder_model_quantized.onnx"
        const val DECODER_FILE = "decoder_model_merged_quantized.onnx"

        private const val PAST = "past."
        private const val PRESENT = "present."
        private const val MAX_INPUT_TOKENS = 120
        private const val MAX_OUTPUT_TOKENS = 160
        private const val HEADS = 16L
        private const val HEAD_SIZE = 64L
        private const val MAX_LOOP_PERIOD = 10

        /** ML Kit / ISO language tag → NLLB language code, for every speech language the app offers. */
        val LANGUAGE_CODES = mapOf(
            "ar" to "arb_Arab", "ca" to "cat_Latn", "cs" to "ces_Latn", "de" to "deu_Latn",
            "en" to "eng_Latn", "eo" to "epo_Latn", "es" to "spa_Latn", "fa" to "pes_Arab",
            "fr" to "fra_Latn", "gu" to "guj_Gujr", "hi" to "hin_Deva", "it" to "ita_Latn",
            "ja" to "jpn_Jpan", "ka" to "kat_Geor", "km" to "khm_Khmr", "ko" to "kor_Hang",
            "nl" to "nld_Latn", "pl" to "pol_Latn", "pt" to "por_Latn", "ru" to "rus_Cyrl",
            "te" to "tel_Telu", "tr" to "tur_Latn", "uk" to "ukr_Cyrl", "vi" to "vie_Latn",
            "zh" to "zho_Hans",
        )
    }
}
