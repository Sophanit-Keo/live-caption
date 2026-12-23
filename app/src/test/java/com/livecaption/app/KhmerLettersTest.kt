package com.livecaption.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** Khmer that Gemini has written down in Thai letters. */
class KhmerLettersTest {

    /** Checks pairs like "บาท=បាទ". */
    private fun check(pairs: String) = pairs.trim().split(Regex("\\s+")).map { it.split('=') }.let { expected ->
        assertEquals(expected.joinToString(" ") { it[1] }, expected.joinToString(" ") { KhmerLetters.from(it[0]) })
    }

    @Test
    fun knowsWhatDoesNotBelongInKhmer() {
        for (text in listOf("សួស្តី បងប្អូន! YouTube 2026 ២០២៦ ៥០฿ é 😀 π ។\u200B", "", "…")) assertFalse(text, KhmerLetters.foreignIn(text))
        for (text in listOf("សួស្តីครับ", "កา", "ລາວ", "မြန်မာ", "你好", "안녕", "привет", "नमस्ते")) assertTrue(text, KhmerLetters.foreignIn(text))
        assertEquals("សួស្តី ហ្វេសប៊ុក Facebook ៥០฿", KhmerLetters.from("សួស្តី ហ្វេសប៊ុក Facebook ៥០฿"))
    }

    /** The two languages share a lot of words. */
    @Test
    fun manyWordsAreRightAtOnce() = check(
        """
        บาท=បាទ ภาษา=ភាសា เพล=ពេល เวลา=វេលា ประเทศ=ប្រទេស ประชาชน=ប្រជាជន ประธาน=ប្រធាន ประเภท=ប្រភេទ ประกาศ=ប្រកាស
        จับ=ចាប់ ทัน=ទាន់ กัน=កាន់ ช่วย=ជួយ รวม=រួម ควร=គួរ สวน=សួន เรียน=រៀន เกาะ=កោះ เพราะ=ព្រោះ ภัย=ភ័យ ชัย=ជ័យ ตัว=តួ
        กรรม=កម្ម เครื่อง=គ្រឿង เรื่อง=រឿង เกิด=កើត กรณี=ករណី กรม=ក្រម พร=ពរ ผล=ផល ผลิต=ផលិត พรม=ព្រម ตรง=ត្រង ไตร=ត្រៃ
        ไทย=ថៃ เขมร=ខ្មែរ กัมพูชา=កម្ពុជា สวัสดี=សួស្តី ก็=ក៏ อย่าง=យ៉ាង เหตุ=ហេតុ ราช=រាជ ศรี=ស្រី เสร็จ=ស្រេច ๒๕๖๙=២៥៦៩
        """,
    )

    @Test
    fun othersAreSpelledAsTheySound() = check(
        """
        ออกุน=អកុន ปรอเต๊ะ=ប្រតេះ จุมเรียบซัว=ចុមរៀបសួ มากๆ=មាកៗ ตลาด=តលាត จำนวน=ចាំនួន หมา=ម៉ា ให้=ហៃ เขา=ខៅ มือ=មឺ เธอ=ធើ
        ฟ้า=ហ្វា เดือน=ដឿន ครับ=គ្រាប់ โครง=គ្រោង ความ=គ្វាម สีดอก=សីដក แปล=ប្លែ
        """,
    )

    @Test
    fun laoIsReadLikeThai() = check("ລາວ=លាវ ພາສາ=ពាសា ປະເທດ=បះទេត ໒໐=២០")

    /** Gemini doesn't always change the letters between words. */
    @Test
    fun wordsCanHaveLettersOfBoth() {
        assertEquals(
            "ខ្ញុំចង់ទៅ តលាត ព្រឹកនេះ។ ការងារបស់អ្នក ពេល ស្រី",
            KhmerLetters.from("ខ្ញុំចង់ទៅ ตลาด ព្រឹកនេះ។ កา่រងារបស់អ្នក เពល ស្รី"),
        )
        // While a word is still arriving, its first vowel waits for the consonant that it belongs to.
        assertEquals(listOf("", "ព", "ពេ", "ពេល"), listOf("เ", "พ", "เพ", "เพล").map(KhmerLetters::from))
    }

    @Test
    fun nothingThaiIsLeftAndNoKhmerIsLost() {
        val random = Random(1)
        val thai = ('ก'..'ฺ') + ('เ'..'๛')
        val khmer = ('ក'..'៓') + ('០'..'៩')
        val others = "abc 123 ។!?\n".toList()
        val lao = thai.map { it + 0x80 }
        repeat(20_000) {
            val text = List(random.nextInt(12)) { listOf(thai, thai, khmer, others, lao).random(random).random(random) }.joinToString("")
            val result = KhmerLetters.from(text)
            assertFalse("$text -> $result", result.any { it in '\u0E01'..'\u0EFF' && it != '฿' })
            assertEquals("$text: twice", result, KhmerLetters.from(result))
            var rest = result
            for (c in text) if (c in khmer || c in others) rest = rest.substringAfter(c, "$c is missing").also { assertFalse("$text -> $result: $it", "missing" in it) }
        }
    }
}
