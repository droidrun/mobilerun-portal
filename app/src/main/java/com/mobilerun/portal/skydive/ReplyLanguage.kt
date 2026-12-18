package com.mobilerun.portal.skydive

import java.util.Locale

/** Which language the system voice reads a reply in. */
internal object ReplyLanguage {
    private const val SURE = 0.5f
    /** Short plain text is easy to misjudge, so only a firm guess turns it away from English. */
    private const val FIRM = 0.8f

    /** The most likely language when the guess is confident; plain ASCII text is otherwise read as English. */
    fun pick(guesses: List<Pair<Locale, Float>>, text: String): Locale? {
        val ascii = text.all { it.code < 128 }
        val best = guesses.maxByOrNull { it.second }
        return best?.takeIf { it.second >= if (ascii) FIRM else SURE }?.first ?: Locale.US.takeIf { ascii }
    }

    /** Phonon reads English written without accented letters. */
    fun forPhonon(language: Locale?, text: String) =
        language?.language == "en" && text.none { it.isLetter() && it.code > 127 }
}
