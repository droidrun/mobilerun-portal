package com.mobilerun.portal.skydive

/**
 * Which replies are read aloud, in order. The same words are said once even when ChatGPT shows them
 * twice, and when replies pile up faster than they can be said, the oldest unsaid ones are dropped.
 */
internal class SpokenReplies(
    private val repeatNs: Long = 10_000_000_000,
    private val backlog: Int = 2,
) {
    private val said = ArrayDeque<Pair<String, Long>>()
    private val pending = ArrayDeque<String>()

    /** Queues [text] unless it has nothing to say or was just said. */
    @Synchronized
    fun offer(text: String, nowNs: Long): Boolean {
        val words = text.replace(SPACES, " ").trim().take(MAX_CHARS)
        if (words.none { it.isLetterOrDigit() }) return false
        val key = words.lowercase()
        said.removeAll { nowNs - it.second > repeatNs }
        if (said.any { it.first == key }) return false
        said.addLast(key to nowNs)
        pending.addLast(words)
        while (pending.size > backlog) pending.removeFirst()
        return true
    }

    @Synchronized
    fun next(): String? = pending.removeFirstOrNull()

    @Synchronized
    fun clear() = pending.clear()

    companion object {
        const val MAX_CHARS = 600
        private val SPACES = Regex("\\s+")
    }
}
