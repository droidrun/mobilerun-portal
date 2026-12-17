package com.mobilerun.portal.skydive

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PicturesTest {
    @Test
    fun picturesBeforeAnInputGoStale() {
        val p = Pictures(settleNs = 10)
        p.add(1, 540, 1158, 100)
        val before = p.find(1)!!
        assertTrue(p.isFresh(before))
        p.inputDone(200)
        assertFalse(p.isFresh(before))
        assertFalse(p.hasFresh())
        p.add(2, 540, 1158, 205)
        assertFalse(p.isFresh(p.find(2)!!))
        p.add(3, 540, 1158, 215)
        assertTrue(p.isFresh(p.find(3)!!))
        assertTrue(p.hasFresh())
    }

    @Test
    fun ignoresRepeatedStampsAndForgetsOldGenerations() {
        val p = Pictures(keep = 2)
        p.add(5, 1, 1, 1)
        p.add(5, 2, 2, 2)
        assertTrue(p.find(5)!!.width == 1)
        p.add(6, 1, 1, 3)
        p.add(7, 1, 1, 4)
        assertNull(p.find(5))
        p.newGeneration()
        assertNull(p.find(7))
        p.add(8, 1, 1, 5)
        assertNotNull(p.find(8))
    }
}
