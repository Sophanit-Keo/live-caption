package com.livecaption.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CancellationException

/**
 * Runs the real NLLB model with the graphs from the app's assets. Skipped unless NLLB_DIR points
 * at a directory with tokenizer.json and the two .onnx files the app downloads (about 650 MB,
 * not kept in the repo).
 */
class NllbModelTest {
    private companion object {
        const val ENGLISH = "eng_Latn"
    }

    private val dir = File(System.getProperty("nllb.dir").orEmpty())

    private fun translator(beams: Int = NllbTranslator.BEAMS): NllbTranslator {
        val assets = File("src/main/assets/nllb")
        val graphs = NllbTranslator.Graphs(File(assets, "encoder.onnx").readBytes(), File(assets, "decoder.onnx").readBytes())
        return NllbTranslator(dir, graphs, beams = beams)
    }

    @Test
    fun tokenizerMatchesReferenceIds() {
        assumeTrue(File(dir, NllbTranslator.TOKENIZER_FILE).isFile)
        val tokenizer = NllbTokenizer.load(File(dir, NllbTranslator.TOKENIZER_FILE))
        // Expected ids come from the Hugging Face `tokenizers` library on the same file.
        File(dir, "reference.tsv").takeIf { it.isFile }?.forEachLine { line ->
            val (text, ids) = line.split('\t')
            assertArrayEquals(text, ids.split(' ').map { it.toInt() }.toIntArray(), tokenizer.encode(text))
        }
        assertTrue(tokenizer.languageId("khm_Khmr") > 0)
    }

    @Test
    fun translatesEnglishIntoKhmerScript() {
        assumeTrue(File(dir, NllbTranslator.DECODER_FILE).isFile)
        for (beams in listOf(1, NllbTranslator.BEAMS)) {
            translator(beams).use { translator ->
                for (text in listOf("Hello how are you today.", "The weather is very nice and i want to go to the market.")) {
                    val start = System.nanoTime()
                    val result = translator.translate(text, ENGLISH)
                    println("NLLB beams=$beams [${(System.nanoTime() - start) / 1_000_000} ms] $text -> $result")
                    assertTrue(result, result.count { it in 'ក'..'៿' } > result.length / 2)
                }
            }
        }
    }

    /** Captions can change to another spoken language without loading the model again. */
    @Test
    fun oneModelTranslatesFromAnyLanguage() {
        assumeTrue(File(dir, NllbTranslator.DECODER_FILE).isFile)
        translator().use { translator ->
            fun khmer(text: String, tag: String) = translator.translate(text, NllbTranslator.LANGUAGE_CODES.getValue(tag))
            val fromEnglish = khmer("Thank you very much, my friend.", "en")
            val sentences = mapOf("fr" to "Merci beaucoup, mon ami.", "zh" to "非常感谢你，我的朋友。", "vi" to "Cảm ơn bạn rất nhiều, bạn của tôi.")
            for ((tag, sentence) in sentences) {
                val result = khmer(sentence, tag)
                println("NLLB $tag: $sentence -> $result")
                assertTrue("$tag: $result", "អរគុណ" in result) // "Thank you"
            }
            assertEquals(fromEnglish, khmer("Thank you very much, my friend.", "en"))
        }
    }

    /** Names and numbers from the sentence survive, although the model only considers Khmer words. */
    @Test
    fun keepsNamesAndNumbers() {
        assumeTrue(File(dir, NllbTranslator.DECODER_FILE).isFile)
        translator().use { translator ->
            val result = translator.translate("Netflix and youtube raised their prices by 15 percent in 2026.", ENGLISH)
            println("NLLB names: $result")
            assertTrue(result, "Netflix" in result && result.contains("YouTube", ignoreCase = true))
            val digits = result.map { if (it in '០'..'៩') '0' + (it - '០') else it }.joinToString("")
            assertTrue(result, "15" in digits && "2026" in digits)
        }
    }

    @Test
    fun stopsWhenCancelled() {
        assumeTrue(File(dir, NllbTranslator.DECODER_FILE).isFile)
        translator().use { translator ->
            var words = 0
            assertThrows(CancellationException::class.java) {
                translator.translate("The weather is very nice and i want to go to the market.", ENGLISH) { ++words > 3 }
            }
            assertEquals(4, words)
            assertTrue(translator.translate("Thank you.", ENGLISH).isNotEmpty()) // Still works afterwards.
        }
    }

    /**
     * Translates `source.txt` (one sentence per line) into `kotlin.txt`, to compare with the
     * Python reference implementation or a test set.
     */
    @Test
    fun translatesATestSet() {
        val source = File(dir, "source.txt")
        assumeTrue(source.isFile && File(dir, NllbTranslator.DECODER_FILE).isFile)
        translator().use { translator ->
            val lines = source.readLines()
            val start = System.nanoTime()
            File(dir, "kotlin.txt").writeText(lines.joinToString("\n") { translator.translate(it, ENGLISH) })
            println("NLLB test set: ${(System.nanoTime() - start) / 1_000_000 / lines.size} ms per sentence")
        }
    }
}
