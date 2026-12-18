package com.mobilerun.portal.skydive

import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

internal data class Box(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width get() = right - left
    val height get() = bottom - top
    fun grow(by: Float) = Box(left - by, top - by, right + by, bottom + by)
    fun contains(x: Float, y: Float) = x in left..right && y in top..bottom
}

/** Hit tests on flat x,y point lists. One point is a dot; more points form a polyline. */
internal object Geometry {
    /** Share of the smaller box covered by the intersection, 0..1. */
    fun overlap(a: Box, b: Box): Float {
        val w = min(a.right, b.right) - max(a.left, b.left)
        val h = min(a.bottom, b.bottom) - max(a.top, b.top)
        if (w <= 0f || h <= 0f) return 0f
        val smaller = min(a.width * a.height, b.width * b.height)
        return if (smaller <= 0f) 0f else (w * h / smaller).coerceAtMost(1f)
    }

    fun pathEntersBox(points: FloatArray, reach: Float, box: Box): Boolean {
        val area = box.grow(reach)
        return segments(points).any { (ax, ay, bx, by) -> clips(ax, ay, bx, by, area) }
    }

    fun pathsWithin(a: FloatArray, b: FloatArray, limit: Float): Boolean {
        val other = segments(b).toList()
        return segments(a).any { s -> other.any { t -> distance(s, t) <= limit } }
    }

    private class Segment(val ax: Float, val ay: Float, val bx: Float, val by: Float) {
        operator fun component1() = ax
        operator fun component2() = ay
        operator fun component3() = bx
        operator fun component4() = by
    }

    private fun segments(p: FloatArray): Sequence<Segment> = when {
        p.size < 2 -> emptySequence()
        p.size < 4 -> sequenceOf(Segment(p[0], p[1], p[0], p[1]))
        else -> (0 until p.size - 3 step 2).asSequence().map { Segment(p[it], p[it + 1], p[it + 2], p[it + 3]) }
    }

    // Parametric clipping of the segment against the box: some part must remain inside.
    private fun clips(ax: Float, ay: Float, bx: Float, by: Float, box: Box): Boolean {
        var enter = 0f
        var exit = 1f
        val dx = bx - ax
        val dy = by - ay
        val edges = floatArrayOf(-dx, ax - box.left, dx, box.right - ax, -dy, ay - box.top, dy, box.bottom - ay)
        for (i in 0 until 8 step 2) {
            val p = edges[i]
            val q = edges[i + 1]
            if (p == 0f) {
                if (q < 0f) return false
            } else {
                val r = q / p
                if (p < 0f) enter = max(enter, r) else exit = min(exit, r)
                if (enter > exit) return false
            }
        }
        return true
    }

    private fun cross(ox: Float, oy: Float, ax: Float, ay: Float, bx: Float, by: Float) =
        (ax - ox) * (by - oy) - (ay - oy) * (bx - ox)

    private fun pointToSegment(px: Float, py: Float, s: Segment): Float {
        val dx = s.bx - s.ax
        val dy = s.by - s.ay
        val lengthSq = dx * dx + dy * dy
        val t = if (lengthSq == 0f) 0f else (((px - s.ax) * dx + (py - s.ay) * dy) / lengthSq).coerceIn(0f, 1f)
        return hypot(px - (s.ax + t * dx), py - (s.ay + t * dy))
    }

    private fun distance(s: Segment, t: Segment): Float {
        val d1 = cross(t.ax, t.ay, t.bx, t.by, s.ax, s.ay)
        val d2 = cross(t.ax, t.ay, t.bx, t.by, s.bx, s.by)
        val d3 = cross(s.ax, s.ay, s.bx, s.by, t.ax, t.ay)
        val d4 = cross(s.ax, s.ay, s.bx, s.by, t.bx, t.by)
        if ((d1 > 0) != (d2 > 0) && (d3 > 0) != (d4 > 0)) return 0f
        return minOf(
            pointToSegment(s.ax, s.ay, t), pointToSegment(s.bx, s.by, t),
            pointToSegment(t.ax, t.ay, s), pointToSegment(t.bx, t.by, s),
        )
    }
}
