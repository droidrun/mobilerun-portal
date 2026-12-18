package com.mobilerun.portal.skydive

import org.junit.Assert.assertEquals
import org.junit.Test

class TextEditsTest {
    @Test
    fun deletesWholeCharacters() {
        val emoji = "a\uD83D\uDE00b"
        assertEquals(1, TextEdits.before(emoji, 3))
        assertEquals(3, TextEdits.after(emoji, 1))
        assertEquals(0, TextEdits.before("e\u0301x", 2))
        assertEquals(1, TextEdits.before("abc", 2))
        assertEquals(2, TextEdits.after("abc", 1))
    }

    @Test
    fun staysInsideTheText() {
        assertEquals(0, TextEdits.before("abc", 0))
        assertEquals(3, TextEdits.after("abc", 3))
        assertEquals(0, TextEdits.before("", 0))
    }
}
