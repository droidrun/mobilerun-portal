package com.mobilerun.portal.skydive

import java.util.Locale

/** Which language the system voice reads a reply in. */
internal object ReplyLanguage {
    private const val SURE = 0.5f

    /** The most likely language when the guess is confident; plain ASCII text is otherwise read as English. */
    fun pick(guesses: List<Pair<Locale, Float>>, text: String): Locale? =
        guesses.filter { it.second >= SURE }.maxByOrNull { it.second }?.first
            ?: Locale.US.takeIf { text.all { it.code < 128 } }
}
