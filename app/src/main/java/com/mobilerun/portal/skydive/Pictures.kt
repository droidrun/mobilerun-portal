package com.mobilerun.portal.skydive

/**
 * The pictures sent to the server, so a command can be checked against the picture it was chosen from.
 * A picture is fresh when it was captured after the last input settled: anything older shows a screen
 * that may no longer exist. Thread-safe: the encoder registers, the session reads.
 */
internal class Pictures(
    private val keepNs: Long = 30_000_000_000,
    private val cap: Int = 1024,
    private val settleNs: Long = 60_000_000,
) {
    class Picture(val stamp: Long, val width: Int, val height: Int, val captureNs: Long, val generation: Int)

    private val list = ArrayDeque<Picture>()
    private var freshAfterNs = Long.MIN_VALUE
    private var lastStamp = Long.MIN_VALUE

    @get:Synchronized
    var generation = 0
        private set

    @get:Synchronized
    var lastCaptureNs = Long.MIN_VALUE
        private set

    @Synchronized
    fun add(stamp: Long, width: Int, height: Int, captureNs: Long) {
        if (stamp <= lastStamp) return
        lastStamp = stamp
        lastCaptureNs = maxOf(lastCaptureNs, captureNs)
        list.addLast(Picture(stamp, width, height, captureNs, generation))
        // Long enough for a slow reply to still find the picture it was planned on.
        while (list.size > cap || (list.isNotEmpty() && list.first().captureNs < lastCaptureNs - keepNs)) list.removeFirst()
    }

    @Synchronized
    fun find(stamp: Long): Picture? = list.lastOrNull { it.stamp == stamp }?.takeIf { it.generation == generation }

    @Synchronized
    fun newest(): Picture? = list.lastOrNull()?.takeIf { it.generation == generation }

    @Synchronized
    fun isFresh(p: Picture) = p.generation == generation && p.captureNs >= freshAfterNs

    /** A real input finished at [atNs]: every picture captured before it settled is out of date. */
    @Synchronized
    fun inputDone(atNs: Long) {
        freshAfterNs = maxOf(freshAfterNs, atNs + settleNs)
    }

    /** True once a picture captured after the last input has arrived. */
    @Synchronized
    fun hasFresh() = lastCaptureNs >= freshAfterNs

    @get:Synchronized
    val freshAfter get() = freshAfterNs

    /** The screen changed in a way pictures cannot show (another window, rotation): forget them all. */
    @Synchronized
    fun newGeneration() {
        generation++
        list.clear()
    }
}
