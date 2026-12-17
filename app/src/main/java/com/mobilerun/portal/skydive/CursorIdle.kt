package com.mobilerun.portal.skydive

import kotlin.math.PI
import kotlin.math.sin

/** Keep one continuous rocking phase through glides, presses and rapid changes of direction. */
internal class CursorIdle {
    companion object {
        const val PERIOD_MS = 4800L
        private const val FADE_OUT_MS = 150f
        private const val REST_MS = 240L
        private const val FADE_IN_MS = 480f
    }

    private var riseAt = 0L
    private var fallAt = 0L
    private var resumeAt = 0L

    fun reset() {
        resumeAt = 0L
    }

    fun move(now: Long, duration: Long) {
        // Further moves extend the pause without restarting the fade out.
        if (now >= resumeAt) {
            riseAt = resumeAt
            fallAt = now
        }
        resumeAt = maxOf(resumeAt, now + duration + REST_MS)
    }

    fun angle(now: Long): Float {
        // If a move interrupts a fade in, continue that curve while easing it back to zero.
        val strength = if (now >= resumeAt) ease((now - resumeAt) / FADE_IN_MS)
            else ease((now - riseAt) / FADE_IN_MS) * (1f - ease((now - fallAt) / FADE_OUT_MS))
        val phase = (now % PERIOD_MS) * (2 * PI / PERIOD_MS)
        return (strength * (-3.5 * sin(phase) - .75 * sin(2 * phase))).toFloat()
    }

    private fun ease(progress: Float): Float {
        val x = progress.coerceIn(0f, 1f)
        return x * x * (3 - 2 * x)
    }
}
