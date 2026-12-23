package com.livecaption.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class LanguagesTest {

    private fun target(tag: String) = TargetLanguage.byTag(tag)!!

    @Test
    fun geminiAndTheAppNameLanguagesDifferently() {
        assertEquals("en", languageOf("en"))
        assertEquals("pt", languageOf("pt-BR"))
        assertEquals("zh", languageOf("cmn-Hans-CN"))
        assertEquals("fil", languageOf("tl"))
        assertEquals("he", languageOf("IW"))
    }

    @Test
    fun speechThatNeedsNoTranslationIsRecognized() {
        assertTrue(target("km").isSpokenAs("km"))
        assertTrue(target("km").isSpokenAs("km-KH"))
        assertTrue(target("zh").isSpokenAs("cmn-Hant-TW"))
        assertTrue(target("tl").isSpokenAs("fil-PH"))
        assertTrue(target("no").isSpokenAs("nb"))
        assertTrue(target("pt").isSpokenAs("pt-PT"))
        assertTrue(target("cy").isSpokenAs("cy")) // Gemini Live doesn't speak Welsh.
        assertFalse(target("km").isSpokenAs("en"))
        assertFalse(target("vi").isSpokenAs("km"))
    }

    @Test
    fun anEngineTakesTheChosenLanguageIfItCan() {
        for (engine in TranslationEngine.entries) assertEquals("km", TargetLanguage.chosen("km", engine)?.tag)
        assertEquals("my", TargetLanguage.chosen("my", TranslationEngine.LIVE)?.tag)
        assertNull("the phone can't translate into Burmese", TargetLanguage.chosen("my", TranslationEngine.OFFLINE))
        assertNull(TargetLanguage.chosen("", TranslationEngine.GEMINI))
        assertNull(TargetLanguage.chosen("something else", TranslationEngine.GEMINI))
        for (tag in listOf("", "cy", "something else")) {
            assertEquals("Gemini Live can't do without one", "km", TargetLanguage.chosen(tag, TranslationEngine.LIVE)?.tag)
        }
    }

    @Test
    fun languagesAreListedByNameInThePhonesLanguage() {
        for (locale in listOf(Locale.ENGLISH, Locale.FRENCH)) {
            val offline = TargetLanguage.offeredBy(TranslationEngine.OFFLINE, locale)
            assertNull("captions without translation come first", offline.first())
            val names = offline.drop(1).map { it!!.displayName(locale) }
            assertEquals(names.sorted(), names)
            assertTrue(offline.any { it?.tag == "km" })
            assertFalse(offline.any { it?.tag == "my" })
        }
        val live = TargetLanguage.offeredBy(TranslationEngine.LIVE, Locale.ENGLISH)
        assertFalse(null in live)
        assertEquals(TargetLanguage.LIVE_CODES.size, live.size)
    }
}
