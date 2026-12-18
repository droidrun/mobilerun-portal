package com.mobilerun.portal.skydive

import java.text.BreakIterator

/** Where Backspace and Forward Delete stop: always a whole character, never half an emoji. */
internal object TextEdits {
    fun before(text: String, at: Int): Int {
        if (at <= 0) return 0
        val i = BreakIterator.getCharacterInstance().apply { setText(text) }
        return i.preceding(at.coerceAtMost(text.length)).takeIf { it != BreakIterator.DONE } ?: 0
    }

    fun after(text: String, at: Int): Int {
        if (at >= text.length) return text.length
        val i = BreakIterator.getCharacterInstance().apply { setText(text) }
        return i.following(at.coerceAtLeast(0)).takeIf { it != BreakIterator.DONE } ?: text.length
    }
}
