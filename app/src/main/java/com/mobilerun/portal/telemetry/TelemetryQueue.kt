package com.mobilerun.portal.telemetry

import org.json.JSONObject

/** In-memory event queue; used from the telemetry thread only. */
internal class TelemetryQueue(
    private val apiKey: String,
    private val transport: TelemetryTransport,
    private val capacity: Int = 500,
    private val batchSize: Int = 50,
    private val maxAttempts: Int = 5,
) {
    private val pending = ArrayDeque<JSONObject>()
    private var failedAttempts = 0

    val size: Int get() = pending.size

    /** Drops the oldest event once full. */
    fun add(event: JSONObject) {
        if (pending.size >= capacity) pending.removeFirst()
        pending.addLast(event)
    }

    fun clear() {
        pending.clear()
        failedAttempts = 0
    }

    /** Sends in batches until the queue is empty or a send has to be retried later. */
    fun flush() {
        while (pending.isNotEmpty()) {
            val batch = pending.take(batchSize)
            when (transport.send(TelemetryPayload.batchBody(apiKey, batch))) {
                SendResult.SENT, SendResult.DROP -> {
                    repeat(batch.size) { pending.removeFirst() }
                    failedAttempts = 0
                }

                SendResult.RETRY -> {
                    failedAttempts++
                    if (failedAttempts >= maxAttempts) {
                        repeat(batch.size) { pending.removeFirst() }
                        failedAttempts = 0
                    }
                    return
                }
            }
        }
    }
}
