package com.mobilerun.portal.skydive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GeometryTest {
    @Test
    fun overlapIsShareOfTheSmallerBox() {
        val big = Box(0f, 0f, 100f, 100f)
        assertEquals(1f, Geometry.overlap(big, Box(10f, 10f, 20f, 20f)), 0.001f)
        assertEquals(0.5f, Geometry.overlap(big, Box(90f, 0f, 110f, 10f)), 0.001f)
        assertEquals(0f, Geometry.overlap(big, Box(200f, 200f, 210f, 210f)), 0.001f)
    }

    @Test
    fun pathEntersBoxOnlyWhenItCrossesIt() {
        val box = Box(10f, 10f, 20f, 20f)
        assertTrue(Geometry.pathEntersBox(floatArrayOf(0f, 15f, 30f, 15f), 0f, box))
        assertTrue(Geometry.pathEntersBox(floatArrayOf(15f, 15f), 0f, box))
        assertFalse(Geometry.pathEntersBox(floatArrayOf(0f, 0f, 30f, 0f), 2f, box))
        assertTrue(Geometry.pathEntersBox(floatArrayOf(0f, 8f, 30f, 8f), 3f, box))
    }

    @Test
    fun pathsWithinMeasuresSegmentDistance() {
        val a = floatArrayOf(0f, 0f, 100f, 0f)
        assertTrue(Geometry.pathsWithin(a, floatArrayOf(50f, -10f, 50f, 10f), 0f))
        assertTrue(Geometry.pathsWithin(a, floatArrayOf(50f, 5f, 60f, 5f), 5f))
        assertFalse(Geometry.pathsWithin(a, floatArrayOf(50f, 6f, 60f, 6f), 5f))
    }
}
