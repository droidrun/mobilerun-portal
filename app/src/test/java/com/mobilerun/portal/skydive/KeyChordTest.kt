package com.mobilerun.portal.skydive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class KeyChordTest {
    @Test
    fun readsDesktopSpellings() {
        assertEquals(KeyChord("enter"), KeyChord.parse(listOf("Return")))
        assertEquals(KeyChord("a", cmd = true), KeyChord.parse(listOf("cmd+a")))
        assertEquals(KeyChord("z", cmd = true, shift = true), KeyChord.parse(listOf("Meta", "Shift", "Z")))
        assertEquals(KeyChord("left", alt = true), KeyChord.parse(listOf("option+ArrowLeft")))
        assertEquals(KeyChord("backspace"), KeyChord.parse(listOf("Delete")))
        assertEquals(KeyChord("forward_delete"), KeyChord.parse(listOf("fn+delete")))
        assertEquals(KeyChord("escape", ctrl = true), KeyChord.parse(listOf("ctrl-esc")))
        assertEquals(KeyChord("page_down"), KeyChord.parse(listOf("PageDown")))
    }

    @Test
    fun printableKeysTypeWhatAKeyboardWould() {
        assertEquals(".", KeyChord.parse(listOf("."))!!.typed)
        assertEquals("@", KeyChord.parse(listOf("@"))!!.typed)
        assertEquals("!", KeyChord.parse(listOf("shift+1"))!!.typed)
        assertEquals("?", KeyChord.parse(listOf("Shift", "/"))!!.typed)
        assertEquals("A", KeyChord.parse(listOf("shift+a"))!!.typed)
        assertEquals("A", KeyChord.parse(listOf("A"))!!.typed)
        assertEquals("a", KeyChord.parse(listOf("a"))!!.typed)
        assertEquals(KeyChord("a", cmd = true), KeyChord.parse(listOf("cmd+A")))
        assertEquals("\"", KeyChord.parse(listOf("shift+'"))!!.typed)
        assertNull(KeyChord.parse(listOf("cmd+a"))!!.typed)
        assertNull(KeyChord.parse(listOf("enter"))!!.typed)
        assertNull(KeyChord.parse(listOf(" "))!!.typed)
    }

    @Test
    fun separatorsCanBeTheKey() {
        assertEquals(KeyChord("-", cmd = true), KeyChord.parse(listOf("cmd+-")))
        assertEquals(KeyChord("+", cmd = true), KeyChord.parse(listOf("cmd++")))
        assertEquals(KeyChord("="), KeyChord.parse(listOf("=")))
        assertEquals(KeyChord("+"), KeyChord.parse(listOf("+")))
        assertEquals(KeyChord("z", ctrl = true, shift = true), KeyChord.parse(listOf("ctrl-shift-z")))
    }

    @Test
    fun modifiersAloneAreNoKey() {
        assertNull(KeyChord.parse(listOf("shift")))
        assertNull(KeyChord.parse(emptyList()))
    }

    @Test
    fun modifierNamesDropSides() {
        assertEquals("cmd", SkydiveSession.modifierName("leftCommand"))
        assertEquals("shift", SkydiveSession.modifierName("rightShift"))
        assertEquals("alt", SkydiveSession.modifierName("option"))
        assertNull(SkydiveSession.modifierName("a"))
    }
}
