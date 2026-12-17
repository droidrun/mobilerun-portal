package com.mobilerun.portal.skydive

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class SkydiveProtocolTest {
    private val sent = LinkedBlockingQueue<JSONObject>()
    private val activated = CountDownLatch(1)
    @Volatile private var ended: String? = null
    private val protocol = SkydiveProtocol(
        InstrumentationRegistry.getInstrumentation().targetContext,
        send = { sent.add(JSONObject(it)) },
        activate = { activated.countDown() },
        end = { outcome, reason -> ended = "$outcome $reason" },
        dispatch = { _, _, done -> done(true) },
        steered = { _, _ -> },
    )

    @After
    fun close() = protocol.close()

    private fun created(id: String) =
        JSONObject().put("type", "session.created").put("session", JSONObject().put("id", id)).toString()

    @Test
    fun voiceSessionActivatesOnSessionCreated() {
        protocol.post("start", JSONObject().put("id", "s1").put("task", "").put("ink", true))
        protocol.post("event", created("s1"))
        assertTrue("activate not called; ended=$ended", activated.await(5, TimeUnit.SECONDS))
        assertNull(ended)
    }

    @Test
    fun typedSessionSubmitsTheTask() {
        protocol.post("start", JSONObject().put("id", "s2").put("task", "Open settings").put("ink", false))
        protocol.post("event", created("s2"))
        val append = generateSequence { sent.poll(5, TimeUnit.SECONDS) }
            .first { it.optString("type") == "input.text.append" }
        assertEquals("Open settings", append.getString("text"))
        assertNull(ended)
    }
}
