package com.mobilerun.portal.skydive

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplyLanguageTest {
    @Test
    fun confidentGuessWins() {
        val guesses = listOf(Locale.forLanguageTag("ja") to 0.3f, Locale.KOREAN to 0.9f)
        assertEquals(Locale.KOREAN, ReplyLanguage.pick(guesses, "안녕하세요"))
    }

    @Test
    fun unsureGuessOnAsciiIsEnglish() {
        assertEquals(Locale.US, ReplyLanguage.pick(listOf(Locale.GERMAN to 0.4f), "Done"))
        assertEquals(Locale.US, ReplyLanguage.pick(emptyList(), "Done"))
    }

    @Test
    fun onlyAFirmGuessTurnsPlainTextAwayFromEnglish() {
        val spanish = Locale.forLanguageTag("es")
        assertEquals(spanish, ReplyLanguage.pick(listOf(spanish to 0.9f), "Abre el reloj"))
        assertEquals(Locale.US, ReplyLanguage.pick(listOf(Locale.GERMAN to 0.7f), "Bald fertig"))
    }

    @Test
    fun phononReadsOnlyEnglish() {
        assertTrue(ReplyLanguage.forPhonon(Locale.US, "Opening Settings"))
        assertFalse(ReplyLanguage.forPhonon(Locale.forLanguageTag("es"), "Abre el reloj"))
        assertFalse(ReplyLanguage.forPhonon(Locale.US, "Café is open"))
        assertFalse(ReplyLanguage.forPhonon(null, "Привет"))
    }

    @Test
    fun unsureGuessOnOtherTextKeepsTheDefault() {
        assertNull(ReplyLanguage.pick(listOf(Locale.forLanguageTag("ru") to 0.4f), "Привет"))
    }
}
