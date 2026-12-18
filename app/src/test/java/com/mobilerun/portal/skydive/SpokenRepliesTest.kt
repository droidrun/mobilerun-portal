package com.mobilerun.portal.skydive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpokenRepliesTest {
    private val s = 1_000_000_000L

    @Test
    fun saysEachReplyOnceInOrder() {
        val r = SpokenReplies()
        assertTrue(r.offer("  Opening\n Settings ", 0))
        assertFalse(r.offer("opening settings", 1 * s))
        assertTrue(r.offer("Done", 2 * s))
        assertEquals("Opening Settings", r.next())
        assertEquals("Done", r.next())
        assertNull(r.next())
    }

    @Test
    fun saysTheSameWordsAgainAfterAWhile() {
        val r = SpokenReplies(repeatNs = 10 * s)
        assertTrue(r.offer("Done", 0))
        assertFalse(r.offer("Done", 9 * s))
        assertTrue(r.offer("Done", 11 * s))
    }

    @Test
    fun dropsTheOldestWhenRepliesPileUp() {
        val r = SpokenReplies(backlog = 2)
        listOf("one", "two", "three").forEach { r.offer(it, 0) }
        assertEquals(listOf("two", "three"), generateSequence { r.next() }.toList())
    }

    @Test
    fun skipsTextWithNothingToSayAndCapsLength() {
        val r = SpokenReplies()
        assertFalse(r.offer("  …  ", 0))
        assertFalse(r.offer("", 0))
        assertTrue(r.offer("a".repeat(1000), 0))
        assertEquals(SpokenReplies.MAX_CHARS, r.next()!!.length)
    }

    @Test
    fun clearForgetsWhatWasWaiting() {
        val r = SpokenReplies()
        r.offer("one", 0)
        r.clear()
        assertNull(r.next())
    }
}
