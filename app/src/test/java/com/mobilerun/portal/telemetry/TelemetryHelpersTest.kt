package com.mobilerun.portal.telemetry

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelemetryScrubberTest {
    private fun scrub(text: String, secrets: Collection<String> = emptyList()) =
        TelemetryScrubber.scrub(text, secrets)

    @Test
    fun replacesKnownSecretsAtLeastEightChars() {
        assertEquals("auth [redacted] short", scrub("auth abcdefgh1234 short", listOf("abcdefgh1234", "short")))
    }

    @Test
    fun redactsBearerAndQueryAndPrefixedKeys() {
        assertEquals("Authorization: Bearer [redacted]", scrub("Authorization: Bearer eyJhbGciOi.abc.def"))
        assertEquals("GET /x?token=[redacted]&page=2", scrub("GET /x?token=s3cr3tvalue&page=2"))
        assertEquals("X-Amz-Signature=[redacted]", scrub("X-Amz-Signature=deadbeef"))
        assertEquals("key [redacted] here", scrub("key dr_sk_abcdefgh12345 here"))
        assertEquals("phc [redacted]", scrub("phc phc_ABCDEFGH12345678"))
    }

    @Test
    fun redactsIceCredentialsAndUserInfo() {
        assertEquals("a=ice-pwd:[redacted]\na=ice-ufrag:[redacted]", scrub("a=ice-pwd:abcd1234xyz\na=ice-ufrag:Zq9w"))
        assertEquals("wss://host/path", scrub("wss://user:pass@host/path"))
    }

    @Test
    fun keepsOrdinaryText() {
        val text = "java.net.SocketTimeoutException: timeout after 10000ms (monkey=banana)"
        assertEquals(text, scrub(text))
    }

    @Test
    fun cloudUrlDropsQueryFragmentAndUserInfo() {
        assertEquals(
            "wss://api.mobilerun.ai/v1/providers/personal/join",
            TelemetryScrubber.cloudUrl(" wss://user:pw@api.mobilerun.ai/v1/providers/personal/join?token=abc#x "),
        )
    }
}

class TelemetryLimiterTest {
    @Test
    fun capsPerKeyAndOverallThenResetsAfterWindow() {
        var now = 0L
        val limiter = TelemetryLimiter(maxPerWindow = 4, maxPerKeyPerWindow = 2, windowMs = 1000, nowMs = { now })
        assertTrue(limiter.tryAcquire("a"))
        assertTrue(limiter.tryAcquire("a"))
        assertFalse(limiter.tryAcquire("a"))
        assertTrue(limiter.tryAcquire("b"))
        assertTrue(limiter.tryAcquire())
        assertFalse(limiter.tryAcquire("c"))
        now = 1000
        assertTrue(limiter.tryAcquire("a"))
    }

    @Test
    fun clockGoingBackwardsStartsANewWindow() {
        var now = 5000L
        val limiter = TelemetryLimiter(maxPerWindow = 1, maxPerKeyPerWindow = 1, windowMs = 1000, nowMs = { now })
        assertTrue(limiter.tryAcquire())
        assertFalse(limiter.tryAcquire())
        now = 10
        assertTrue(limiter.tryAcquire())
    }
}

class TelemetryPayloadTest {
    @Test
    fun eventCarriesDistinctIdTimestampAndSkipsNulls() {
        val event = TelemetryPayload.event(
            name = "mobilerun_portal_app_started",
            distinctId = "mrp-install-1",
            properties = mapOf("a" to 1, "b" to null, "nested" to mapOf("x" to listOf(1, 2))),
            uuid = "u-1",
            timestampMs = 0,
        )
        assertEquals("mobilerun_portal_app_started", event.getString("event"))
        assertEquals("1970-01-01T00:00:00Z", event.getString("timestamp"))
        assertEquals("u-1", event.getString("uuid"))
        val props = event.getJSONObject("properties")
        assertEquals("mrp-install-1", props.getString("distinct_id"))
        assertFalse(props.has("b"))
        assertEquals(2, props.getJSONObject("nested").getJSONArray("x").length())
    }

    @Test
    fun batchBodyWrapsEventsWithKey() {
        val body = JSONObject(TelemetryPayload.batchBody("phc_test", listOf(JSONObject().put("event", "e"))))
        assertEquals("phc_test", body.getString("api_key"))
        assertEquals("e", body.getJSONArray("batch").getJSONObject(0).getString("event"))
    }

    @Test
    fun exceptionPropertiesScrubAndListCauses() {
        val error = IllegalStateException("token=abcdef123", RuntimeException("inner"))
        val props = TelemetryPayload.exceptionProperties(error, "cloud", fatal = true) {
            TelemetryScrubber.scrub(it, emptyList())
        }
        assertEquals("token=[redacted]", props["error_message"])
        assertEquals("fatal", props["\$exception_level"])
        val list = TelemetryPayload.propertiesJson(props).getJSONArray("\$exception_list")
        assertEquals(2, list.length())
        assertEquals("java.lang.IllegalStateException", list.getJSONObject(0).getString("type"))
        assertFalse(list.getJSONObject(0).getJSONObject("mechanism").getBoolean("handled"))
        val frame = list.getJSONObject(0).getJSONObject("stacktrace").getJSONArray("frames").getJSONObject(0)
        assertTrue(frame.getBoolean("in_app"))
    }

    @Test
    fun exceptionKeyIsStableForSameThrowSite() {
        fun boom() = IllegalStateException("x")
        assertEquals(TelemetryPayload.exceptionKey("c", boom()), TelemetryPayload.exceptionKey("c", boom()))
        assertTrue(TelemetryPayload.exceptionKey("c", boom()).startsWith("c|java.lang.IllegalStateException|com.mobilerun."))
    }
}

class TelemetryQueueTest {
    private class FakeTransport(var results: ArrayDeque<SendResult>) : TelemetryTransport {
        val bodies = mutableListOf<String>()
        override fun send(body: String): SendResult {
            bodies += body
            return results.removeFirstOrNull() ?: SendResult.SENT
        }
    }

    private fun event(i: Int) = JSONObject().put("event", "e$i")

    @Test
    fun dropsOldestWhenFullAndSendsInBatches() {
        val transport = FakeTransport(ArrayDeque())
        val queue = TelemetryQueue("k", transport, capacity = 5, batchSize = 2)
        (1..7).forEach { queue.add(event(it)) }
        assertEquals(5, queue.size)
        queue.flush()
        assertEquals(0, queue.size)
        assertEquals(3, transport.bodies.size)
        assertEquals("e3", JSONObject(transport.bodies[0]).getJSONArray("batch").getJSONObject(0).getString("event"))
    }

    @Test
    fun retryKeepsEventsUntilMaxAttempts() {
        val transport = FakeTransport(ArrayDeque(List(3) { SendResult.RETRY }))
        val queue = TelemetryQueue("k", transport, maxAttempts = 3)
        queue.add(event(1))
        queue.flush()
        queue.flush()
        assertEquals(1, queue.size)
        queue.flush()
        assertEquals(0, queue.size)
    }

    @Test
    fun dropRemovesBatchAndContinues() {
        val transport = FakeTransport(ArrayDeque(listOf(SendResult.DROP)))
        val queue = TelemetryQueue("k", transport, batchSize = 1)
        queue.add(event(1))
        queue.add(event(2))
        queue.flush()
        assertEquals(0, queue.size)
        assertEquals(2, transport.bodies.size)
    }
}

class TelemetryStartTest {
    @Test
    fun startKind() {
        assertEquals(TelemetryStart.FIRST_SEEN, TelemetryStart.startKind(null, "1.0", 100, 100))
        assertEquals(TelemetryStart.UPDATED, TelemetryStart.startKind(null, "1.0", 100, 200))
        assertEquals(TelemetryStart.UPDATED, TelemetryStart.startKind("0.9", "1.0", 100, 200))
        assertEquals(TelemetryStart.NORMAL, TelemetryStart.startKind("1.0", "1.0", 100, 200))
    }

    @Test
    fun exitReasonNames() {
        assertEquals("crash", TelemetryStart.exitReasonName(4))
        assertEquals("anr", TelemetryStart.exitReasonName(6))
        assertEquals("unknown", TelemetryStart.exitReasonName(99))
    }
}

class PostHogBatchTransportTest {
    @Test
    fun resultForStatusCodes() {
        assertEquals(SendResult.SENT, PostHogBatchTransport.resultFor(200))
        assertEquals(SendResult.RETRY, PostHogBatchTransport.resultFor(429))
        assertEquals(SendResult.RETRY, PostHogBatchTransport.resultFor(503))
        assertEquals(SendResult.DROP, PostHogBatchTransport.resultFor(400))
        assertEquals(SendResult.DROP, PostHogBatchTransport.resultFor(401))
    }
}
