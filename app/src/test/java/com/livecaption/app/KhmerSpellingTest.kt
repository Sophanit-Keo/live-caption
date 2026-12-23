package com.livecaption.app

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Gemini Live writes down Khmer with Thai letters in it. */
@OptIn(ExperimentalCoroutinesApi::class)
class KhmerSpellingTest {

    /** What Gemini's text model was asked (the caption, and what was said), when, and what it answers. */
    private val asked = mutableListOf<Pair<String, String>>()
    private val askedAt = mutableListOf<Long>()
    private val answers = HashMap<String, String>()
    private val problems = ArrayDeque<Exception>()
    private val reported = mutableListOf<Exception>()
    private var corrected = 0

    private fun TestScope.spelling(latencyMs: Long = 700) = KhmerSpelling(
        backgroundScope,
        clock = { testScheduler.currentTime },
        correct = { caption, said ->
            asked += caption to said
            askedAt += testScheduler.currentTime
            delay(latencyMs)
            problems.removeFirstOrNull()?.let { throw it }
            answers[caption] ?: throw IOException("Nobody expected this: $caption")
        },
        onCorrected = { corrected++ },
        onProblem = { reported += it },
    )

    private fun TestScope.pass(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    /** What the captions show while [pieces] arrive, one every [everyMs]. */
    private fun TestScope.write(spelling: KhmerSpelling, vararg pieces: String, everyMs: Long = 300): String {
        var text = ""
        for (piece in pieces) {
            spelling.append(piece)
            text += piece
            val shown = spelling.shown(text)
            assertFalse("$piece -> $shown", KhmerLetters.foreignIn(shown))
            pass(everyMs)
        }
        return text
    }

    @Test
    fun aFinishedSentenceIsSpelledRightAMomentLater() = runTest {
        answers["ខ្ញុំចង់ទៅ ตลาด ព្រឹកនេះ។"] = "ខ្ញុំចង់ទៅ ផ្សារ ព្រឹកនេះ។"
        val spelling = spelling()
        spelling.heard("I want to go")
        spelling.heard(" to the market this morning.")
        val text = write(spelling, "ខ្ញុំចង់", "ទៅ ตลา", "ด ព្រឹក", "នេះ។", everyMs = 100)
        assertEquals("by its sound at first", "ខ្ញុំចង់ទៅ តលាត ព្រឹកនេះ។", spelling.shown(text))
        assertEquals("ខ្ញុំចង់ទៅ ตลาด ព្រឹកនេះ។" to "I want to go to the market this morning.", asked.single())
        assertEquals("nobody has to wait for the end of a pause", 300L, askedAt.single())
        assertEquals(0, corrected)
        pass(700)
        assertEquals("ខ្ញុំចង់ទៅ ផ្សារ ព្រឹកនេះ។", spelling.shown(text))
        assertEquals(1, corrected)

        // The same mistake again is no question any more.
        spelling.append(" ")
        spelling.append("ខ្ញុំចង់ទៅ ตลาด ព្រឹកនេះ។")
        pass(5_000)
        assertEquals("ខ្ញុំចង់ទៅ ផ្សារ ព្រឹកនេះ។ ខ្ញុំចង់ទៅ ផ្សារ ព្រឹកនេះ។", spelling.shown("$text $text"))
        assertEquals(1, asked.size)
    }

    @Test
    fun khmerAndNamesNeedNoCorrection() = runTest {
        val spelling = spelling()
        val text = write(spelling, "សួស្តី", " YouTube", " ២០២៦។ ", "Facebook 5 ដុល្លារ។")
        spelling.endSentence()
        pass(5_000)
        assertEquals(text, spelling.shown(text))
        assertEquals(0, asked.size)
    }

    @Test
    fun aPauseIsEnoughToCorrectWhatThereIs() = runTest {
        answers["บาท ខ្ញុំ"] = "បាទ ខ្ញុំ"
        val spelling = spelling()
        write(spelling, "บาท", " ខ្ញុំ", everyMs = 200)
        pass(500)
        assertEquals("the voice may go on", 0, asked.size)
        pass(100)
        assertEquals(1, asked.size)
        pass(700)
        assertEquals("បាទ ខ្ញុំ ទៅ", spelling.shown("บาท ខ្ញុំ ទៅ"))

        // The rest of the sentence begins with a new word: there is nothing to correct.
        write(spelling, " ទៅ", "ផ្ទះ។", " ")
        pass(5_000)
        assertEquals(1, asked.size)
    }

    @Test
    fun aWordThatWasCutInTwoIsCorrectedAgain() = runTest {
        answers["ខ្ញុំធ្វើ กา"] = "ខ្ញុំធ្វើ ការ" // Gemini finishes the word by itself.
        answers["ខ្ញុំធ្វើ กาងារ។"] = "ខ្ញុំធ្វើ ការងារ។"
        val spelling = spelling()
        spelling.append("ខ្ញុំធ្វើ กา")
        pass(1_600)
        assertEquals("ខ្ញុំធ្វើ ការ", spelling.shown("ខ្ញុំធ្វើ กา"))
        write(spelling, "ងារ។")
        pass(1_000)
        assertEquals(listOf("ខ្ញុំធ្វើ กา", "ខ្ញុំធ្វើ กาងារ។"), asked.map { it.first })
        assertEquals("ខ្ញុំធ្វើ ការងារ។", spelling.shown("ខ្ញុំធ្វើ กาងារ។"))
    }

    @Test
    fun aLongSentenceIsCorrectedBeforeItEnds() = runTest {
        val spelling = spelling()
        val beginning = "เพล នេះ មួយ ពីរ បី បួន ប្រាំ ប្រាំមួយ ប្រាំពីរ"
        answers[beginning] = "ពេលនេះ មួយ ពីរ បី បួន ប្រាំ ប្រាំមួយ ប្រាំពីរ"
        answers["ប្រាំបួន บาท។"] = "ប្រាំបួន បាត។"
        val pieces = arrayOf("เพล", " នេះ", " មួយ", " ពីរ", " បី", " បួន", " ប្រាំ", " ប្រាំមួយ", " ប្រាំពីរ", " ប្រាំ")
        val text = write(spelling, *pieces, everyMs = 350)
        assertEquals("whole words only", listOf(beginning), asked.map { it.first })
        pass(500)
        assertEquals(answers[beginning] + " ប្រាំ", spelling.shown(text))
        val all = text + write(spelling, "បួន", " บาท។", " ")
        pass(5_000)
        assertEquals("only the rest", listOf(beginning, "ប្រាំបួន บาท។"), asked.map { it.first })
        assertEquals("ពេលនេះ មួយ ពីរ បី បួន ប្រាំ ប្រាំមួយ ប្រាំពីរ ប្រាំបួន បាត។", spelling.shown(all.trim()))
    }

    @Test
    fun theLastWordOfALongSentenceIsCorrectedToo() = runTest {
        answers["บาท ១ ២ ៣"] = "បាទ ១ ២ ៣"
        answers["เพล"] = "ពេល"
        val spelling = spelling()
        val text = write(spelling, "บาท", " ១", " ២", " ៣", " เพล", everyMs = 750) // And then nothing more.
        pass(5_000)
        assertEquals(listOf("บาท ១ ២ ៣", "เพล"), asked.map { it.first })
        assertEquals("បាទ ១ ២ ៣ ពេល", spelling.shown(text))
    }

    @Test
    fun finishedSentencesComeBeforeUnfinishedOnes() = runTest {
        val spelling = spelling()
        fun word(first: Char, i: Int) = "${first + i / 10}${first + i % 10}"
        repeat(60) { i -> // Ten sentences a minute.
            val beginning = "${word('ก', i)} នេះ"
            val whole = "$beginning ${word('ฐ', i)}។"
            answers[beginning] = "[$i]"
            answers[whole] = "[$i whole]"
            write(spelling, beginning, everyMs = 2_000) // Long enough to ask for this much of it.
            write(spelling, whole.removePrefix(beginning), " ", everyMs = 2_000)
            assertEquals("[$i whole]", spelling.shown(whole))
        }
        assertTrue("as long as there are enough requests left", asked.take(4).any { !it.first.endsWith("។") })
        val later = asked.map { it.first }.drop(10)
        assertEquals(emptyList<String>(), later.filterNot { it.endsWith("។") })
    }

    @Test
    fun theNewestSentenceComesFirstAfterALimit() = runTest {
        for (word in listOf("หนึ่ง", "สอง", "สาม", "สี่")) answers["$word។"] = "$word។".let(KhmerLetters::from)
        val spelling = spelling()
        problems += RateLimitedException(20_000, "Quota")
        spelling.append("หนึ่ง។")
        pass(1_000)
        for (word in listOf("สอง", "สาม", "สี่")) {
            spelling.append(" $word។")
            pass(1_000)
        }
        assertEquals("the limit is respected", 1, asked.size)
        assertTrue(reported.single() is RateLimitedException)
        pass(20_000)
        assertEquals(listOf("หนึ่ง។", "สี่។", "สาม។", "สอง។", "หนึ่ง។"), asked.map { it.first })
        assertTrue(askedAt[1] >= 20_700)
    }

    @Test
    fun noMoreRequestsThanAFreeKeyAllows() = runTest {
        val spelling = spelling()
        repeat(100) { i ->
            answers["บาท $i។"] = "បាទ $i។"
            spelling.append("บาท $i។ ")
            pass(1_200)
        }
        val inAnyMinute = askedAt.maxOf { from -> askedAt.count { it in from until from + 60_000 } }
        assertEquals(12, inAnyMinute)
        assertTrue("${askedAt.size}", askedAt.size in 24..36)
    }

    @Test
    fun aKeyThatIsRefusedIsNotAskedAgain() = runTest {
        val spelling = spelling()
        problems += GeminiException(403, "Your key can't use this model.")
        write(spelling, "บาท។", " ", "เพล។", " ")
        pass(5_000)
        assertEquals(1, asked.size)
        assertEquals("បាទ។ ពេល។", spelling.shown("บาท។ เพล។"))
    }

    @Test
    fun aSentenceThatFailedGetsOneMoreTry() = runTest {
        val spelling = spelling()
        problems += IOException("timeout")
        answers["บาท។"] = "បាទ!"
        answers["ตลาด។"] = "ផ្សារ។"
        write(spelling, "บาท។", " ", "ตลาด។", " ")
        pass(5_000)
        assertEquals("the newest first", listOf("บาท។", "ตลาด។", "บาท។"), asked.map { it.first })
        assertEquals("បាទ! ផ្សារ។", spelling.shown("บาท។ ตลาด។"))
        assertEquals(2, corrected)

        problems += List(3) { IOException("timeout") }
        write(spelling, "เพล។", " ")
        spelling.endSentence()
        pass(60_000)
        assertEquals("but not for ever", 5, asked.size)
        assertEquals("ពេល។", spelling.shown("เพล។"))
    }

    @Test
    fun whatIsWrittenDownIsCorrectedLater() = runTest {
        answers["บาท។"] = "បាទ។"
        answers["ตลาด។"] = "ផ្សារ។"
        val spelling = spelling()
        val line = "សួស្តី។ บาท។ ตลาด។"
        val versions = mutableListOf(spelling.shown(line))
        write(spelling, "សួស្តី។ ", "บาท។ ", "ตลาด។", everyMs = 0)
        spelling.keep(line) { versions += it }
        spelling.keep("សួស្តី។") { versions += "It was right." }
        spelling.endSentence()
        pass(5_000)
        assertEquals("only what is new", listOf("សួស្តី។ បាទ។ តលាត។", "សួស្តី។ បាទ។ ផ្សារ។"), versions)

        write(spelling, "បាទ។")
        assertEquals(2, versions.size)
    }

    /** A line of the transcript can end in the middle of a sentence, and even of a word. */
    @Test
    fun whatIsWrittenDownIsCorrectedAlthoughItWasCut() = runTest {
        answers["ខ្ញុំទៅ ตลา"] = "ខ្ញុំទៅ ផ្សា"
        answers["ខ្ញុំទៅ ตลาดថ្មី។"] = "ខ្ញុំទៅ ផ្សារថ្មី។"
        val spelling = spelling()
        val versions = mutableListOf<String>()
        write(spelling, "ខ្ញុំទៅ ตลา", everyMs = 0)
        spelling.keep("ខ្ញុំទៅ ตลา") { versions += it }
        write(spelling, "ดថ្មី។")
        pass(5_000)
        assertEquals(listOf("ខ្ញុំទៅ ផ្សា"), versions)
        assertEquals("ខ្ញុំទៅ ផ្សារថ្មី។", spelling.shown("ខ្ញុំទៅ ตลาดថ្មី។"))
    }

    @Test
    fun aLongPauseEndsTheSentence() = runTest {
        answers["บาท"] = "បាទ"
        answers["เพล"] = "ពេល"
        val spelling = spelling()
        write(spelling, "บาท", everyMs = SentenceBuffer.RESET_AFTER_MS + 1)
        write(spelling, "เพล", everyMs = 2_000)
        assertEquals("each by itself", listOf("บาท", "เพล"), asked.map { it.first })
        assertEquals("បាទ ពេល", spelling.shown("บาท เพล"))
    }

    /** Whatever the answer is, the same caption isn't asked again and again. */
    @Test
    fun anAnswerInOtherLettersIsAccepted() = runTest {
        answers["ชื่อ 你好។"] = "ឈ្មោះ 你好។"
        val spelling = spelling()
        for (piece in listOf("ชื่อ 你好។", " ")) {
            spelling.append(piece)
            pass(1_000)
        }
        spelling.endSentence()
        pass(5_000)
        assertEquals(1, asked.size)
        assertEquals("ឈ្មោះ 你好។", spelling.shown("ชื่อ 你好។"))
    }

    @Test
    fun aShortWordIsNotReplacedInsideOfOthers() = runTest {
        answers["ก"] = "ក"
        answers["กก។"] = "KK។"
        val spelling = spelling()
        spelling.append("ก")
        pass(2_000)
        assertEquals("only at the beginning of a word", "ខក ក", spelling.shown("ខก ก"))
        spelling.append("ก។")
        pass(2_000)
        assertEquals("the longer one knows more", "KK។", spelling.shown("กก។"))
    }

    @Test
    fun onlyTheSameCaptionIsAnAnswer() {
        val caption = "ខ្ញុំចង់ទៅ ตลาด។"
        assertEquals("ខ្ញុំចង់ទៅផ្សារ។", KhmerCorrector.tidy("\"ខ្ញុំចង់ទៅផ្សារ។\"\n", caption))
        assertEquals("ខ្ញុំចង់ទៅផ្សារ។", KhmerCorrector.tidy("ខ្ញុំចង់ទៅផ្សារ", caption))
        assertEquals("in one line", "ខ្ញុំចង់ ទៅផ្សារ។", KhmerCorrector.tidy("ខ្ញុំចង់\n  ទៅផ្សារ។", caption))
        assertEquals("an unfinished sentence stays one", "ខ្ញុំចង់ទៅផ្សារ", KhmerCorrector.tidy("ខ្ញុំចង់ទៅផ្សារ។", "ខ្ញុំចង់ទៅ ตลาด"))
        assertEquals("no Thai letters, whatever comes", "ខ្ញុំចង់ទៅតលាត។", KhmerCorrector.tidy("ខ្ញុំចង់ទៅตลาด។", caption))
        assertNull("not Khmer", KhmerCorrector.tidy("I want to go.", caption))
        assertNull("not the same", KhmerCorrector.tidy("ខ្ញុំ", caption))
        assertNull("an explanation", KhmerCorrector.tidy("នេះជាចំណងជើងដែលបានកែ៖ ខ្ញុំចង់ទៅផ្សារ។ ពាក្យ ตลาด គឺជាភាសាថៃ។", caption))
    }
}
