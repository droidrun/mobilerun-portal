package com.mobilerun.portal.telemetry

/** Caps events per hour overall and per key, so a loop of identical errors cannot flood PostHog. */
internal class TelemetryLimiter(
    private val maxPerWindow: Int,
    private val maxPerKeyPerWindow: Int,
    private val windowMs: Long = 60 * 60 * 1000L,
    private val nowMs: () -> Long,
) {
    private var windowStart = Long.MIN_VALUE
    private var total = 0
    private val perKey = HashMap<String, Int>()

    @Synchronized
    fun tryAcquire(key: String? = null): Boolean {
        val now = nowMs()
        if (windowStart == Long.MIN_VALUE || now - windowStart !in 0 until windowMs) {
            windowStart = now
            total = 0
            perKey.clear()
        }
        if (total >= maxPerWindow) return false
        if (key != null) {
            val used = perKey[key] ?: 0
            if (used >= maxPerKeyPerWindow) return false
            perKey[key] = used + 1
        }
        total++
        return true
    }
}
