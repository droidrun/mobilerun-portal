package com.mobilerun.portal.skydive

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReplyLanguageTest {
    private val spanish = Locale.forLanguageTag("es")
    private val turkish = Locale.forLanguageTag("tr")
    private val azerbaijani = Locale.forLanguageTag("az")

    private fun reading(text: String, vararg guesses: Pair<String, Pair<Locale, Float>>): ReplyLanguage.Reading {
        val known = guesses.toMap()
        return ReplyLanguage.reading(text, { null }) { listOfNotNull(known[it]) }
    }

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
        assertEquals(spanish, ReplyLanguage.pick(listOf(spanish to 0.9f), "Abre el reloj"))
        assertEquals(Locale.US, ReplyLanguage.pick(listOf(Locale.GERMAN to 0.7f), "Bald fertig"))
    }

    @Test
    fun punctuationSaysNothingAboutTheLanguage() {
        assertEquals(Locale.US, ReplyLanguage.pick(listOf(Locale.GERMAN to 0.7f), "I’m on it…"))
    }

    @Test
    fun unsureGuessOnOtherTextKeepsTheDefault() {
        assertNull(ReplyLanguage.pick(listOf(Locale.forLanguageTag("ru") to 0.4f), "Привет"))
    }

    @Test
    fun phononReadsOnlyEnglish() {
        assertEquals(ReplyLanguage.Reading(Locale.US, "Opening Settings"), reading("Opening Settings"))
        assertEquals(ReplyLanguage.Reading(spanish, null), reading("Abre el reloj", "Abre el reloj" to (spanish to 0.95f)))
        assertEquals(ReplyLanguage.Reading(null, null), reading("Привет"))
    }

    @Test
    fun aWordOrTwoOfAnotherLanguageKeepsPhonon() {
        val text = "I opened Bakı Kart for you"
        assertEquals(
            ReplyLanguage.Reading(Locale.US, "I opened Baki Kart for you"),
            reading(text, text to (Locale.ENGLISH to 0.7f)),
        )
        // Even when the whole reply is hard to place, as long as the rest is clearly English.
        val short = "Opening Səbail now"
        assertEquals(
            ReplyLanguage.Reading(Locale.US, "Opening Sabail now"),
            reading(short, short to (azerbaijani to 0.6f), "Opening now" to (Locale.ENGLISH to 0.8f)),
        )
    }

    @Test
    fun aReplyInAnotherLanguageKeepsItsOwnVoice() {
        val reply = "Tamam, açıyorum"
        assertEquals(ReplyLanguage.Reading(turkish, null), reading(reply, reply to (turkish to 0.9f)))
        // More foreign words than a name or two.
        val mixed = "Gələn həftə görüşərik my friend"
        assertEquals(
            ReplyLanguage.Reading(azerbaijani, null),
            reading(mixed, mixed to (azerbaijani to 0.8f), "my friend" to (Locale.ENGLISH to 0.9f)),
        )
    }

    @Test
    fun plainLetters() {
        assertEquals("Aliaga Vahid, Icarisahar", ReplyLanguage.plain("Əliağa Vahid, İçərişəhər") { null })
        assertEquals("Cafe Strasse — oeuvre", ReplyLanguage.plain("Café Straße — œuvre") { null })
        assertEquals("Privet", ReplyLanguage.plain("Привет") { "Privet" })
        assertNull(ReplyLanguage.plain("Привет") { null })
    }
}
