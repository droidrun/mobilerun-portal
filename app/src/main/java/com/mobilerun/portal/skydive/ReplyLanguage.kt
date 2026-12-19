package com.mobilerun.portal.skydive

import java.text.Normalizer
import java.util.Locale

/** Which voice reads a reply, and in which language. */
internal object ReplyLanguage {
    private const val SURE = 0.5f
    /** Short plain text is easy to misjudge, so only a firm guess turns it away from English. */
    private const val FIRM = 0.8f
    /** How many words of another language an otherwise English reply may hold. */
    private const val FEW_WORDS = 2
    private val SPACES = Regex("\\s+")
    private val MARKS = Regex("\\p{Mn}+")
    /** Letters that stripping accents leaves as they are. */
    private val FOLDS = mapOf(
        'ə' to "a", 'Ə' to "A", 'ı' to "i", 'ø' to "o", 'Ø' to "O", 'ß' to "ss", 'æ' to "ae", 'Æ' to "Ae",
        'œ' to "oe", 'Œ' to "Oe", 'đ' to "d", 'Đ' to "D", 'ł' to "l", 'Ł' to "L", 'þ' to "th", 'Þ' to "Th",
    )

    /** How a reply is read: by Phonon as [phonon] when set, else by the system voice in [language]. */
    data class Reading(val language: Locale?, val phonon: String?)

    /** The most likely language when the guess is confident; text in plain letters is otherwise read as English. */
    fun pick(guesses: List<Pair<Locale, Float>>, text: String): Locale? {
        val plain = !otherLetters(text)
        val best = guesses.maxByOrNull { it.second }
        return best?.takeIf { it.second >= if (plain) FIRM else SURE }?.first ?: Locale.US.takeIf { plain }
    }

    /**
     * Phonon reads English in plain letters. A reply that is English apart from a word or two still goes
     * to it, with those words written plainly, so one name doesn't change the voice of the whole reply.
     * [toLatin] writes other scripts in Latin letters, or returns null when it can't.
     */
    fun reading(text: String, toLatin: (String) -> String?, guesses: (String) -> List<Pair<Locale, Float>>): Reading {
        val language = pick(guesses(text), text)
        val words = text.split(SPACES).filter { it.isNotEmpty() }
        val other = words.filter(::otherLetters)
        val english = language?.language == "en"
        if (other.isEmpty()) return Reading(language, text.takeIf { english })
        if (!english) {
            val rest = words.filterNot(::otherLetters)
            val best = guesses(rest.joinToString(" ")).maxByOrNull { it.second }
            val restIsEnglish = best != null && best.first.language == "en" && best.second >= SURE
            if (other.size > FEW_WORDS || other.size > rest.size || !restIsEnglish) return Reading(language, null)
        }
        return Reading(Locale.US, plain(text, toLatin))
    }

    /** [text] with every letter written as a plain English one, or null when a letter has no such form. */
    fun plain(text: String, toLatin: (String) -> String?): String? {
        var s = strip(text)
        if (otherLetters(s)) s = strip(toLatin(text) ?: return null)
        return s.takeUnless(::otherLetters)
    }

    private fun strip(text: String): String {
        val folded = buildString(text.length) {
            for (c in text) {
                val plain = FOLDS[c]
                if (plain != null) append(plain) else append(c)
            }
        }
        return MARKS.replace(Normalizer.normalize(folded, Normalizer.Form.NFD), "")
    }

    private fun otherLetters(text: String) = text.any { it.isLetter() && it.code > 127 }
}
