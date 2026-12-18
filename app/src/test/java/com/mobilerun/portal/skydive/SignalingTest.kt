package com.mobilerun.portal.skydive

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SignalingTest {
    @Test
    fun bodyDescribesTheSession() {
        val body = JSONObject(Signaling.body("v=0\r\nsdp", "medium"))
        val computer = body.getJSONObject("session").getJSONObject("computer")
        assertEquals("skydive", body.getJSONObject("session").getString("type"))
        assertEquals("macos", computer.getString("platform"))
        assertEquals("medium", computer.getString("reasoning_effort"))
        assertEquals("hangup", computer.getJSONArray("command_extensions").getString(0))
        assertEquals("ink", computer.getJSONObject("drawing").getJSONArray("supported").getString(0))
        assertTrue(computer.getJSONObject("timing").getBoolean("client_action_freshness"))
        assertEquals(0, body.getJSONObject("transport").getInt("dcid"))
        assertEquals("v=0\r\nsdp", body.getJSONObject("transport").getString("sdp"))
    }

    @Test
    fun accessDeniedOnlyForEntitlementAnswers() {
        assertTrue(Signaling.refusal(403, "").accessDenied)
        assertTrue(Signaling.refusal(400, "skydive_not_enabled").accessDenied)
        assertTrue(Signaling.refusal(400, "Your account does not have access").accessDenied)
        assertTrue(Signaling.refusal(400, "You don’t have access to Skydive").accessDenied)
        assertFalse(Signaling.refusal(401, "").accessDenied)
        assertTrue(Signaling.refusal(401, "").unauthorized)
        assertFalse(Signaling.refusal(429, "").accessDenied)
        assertFalse(Signaling.refusal(400, "invalid access token").accessDenied)
        assertFalse(Signaling.refusal(400, "unsupported platform").accessDenied)
        assertFalse(Signaling.refusal(400, "<html>access denied</html>").accessDenied)
    }

    @Test
    fun answerIsValidated() {
        val ok = """{"session":{"id":"sess_1"},"transport":{"type":"webrtc","sdp":"v=0\r\n","dcid":0}}"""
        assertEquals("sess_1", Signaling.parseAnswer(ok).sessionId)
        for (bad in listOf(
            """{"session":{"id":""},"transport":{"type":"webrtc","sdp":"v=0"}}""",
            """{"session":{"id":"x"},"transport":{"type":"ws","sdp":"v=0"}}""",
            """{"session":{"id":"x"},"transport":{"type":"webrtc","sdp":"nope"}}""",
            """{"session":{"id":"x"},"transport":{"type":"webrtc","sdp":"v=0","dcid":3}}""",
            "not json",
        )) {
            assertTrue(runCatching { Signaling.parseAnswer(bad) }.exceptionOrNull() is Signaling.Refused)
        }
    }
}
