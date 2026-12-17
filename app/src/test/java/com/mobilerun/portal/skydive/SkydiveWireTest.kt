package com.mobilerun.portal.skydive

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer

class SkydiveWireTest {
    @Test
    fun captureSizeKeepsBudgetAndEvenDimensions() {
        assertEquals(540 to 1212, SkydiveVideo.captureSize(1080, 2426))
        assertEquals(1212 to 540, SkydiveVideo.captureSize(2426, 1080))
        assertEquals(540 to 540, SkydiveVideo.captureSize(1080, 1080))
    }

    @Test
    fun accessDenialIsSeparateFromLoginAndTransportErrors() {
        fun denied(code: Int, detail: String = "") =
            SkydiveSignaling.Status(code, detail.byteInputStream()).accessDenied
        assertTrue(denied(403))
        assertTrue(denied(400, "skydive_not_enabled"))
        assertTrue(denied(400, "Your account does not have access"))
        assertTrue(denied(400, "You don't have access to Skydive"))
        assertFalse(denied(401))
        assertFalse(denied(429))
        assertFalse(denied(400, "invalid access token"))
        assertFalse(denied(400, "unsupported platform"))
    }

    @Test
    fun statusNeverEchoesTheServerMessage() {
        val status = SkydiveSignaling.Status(400, "bad field: secret-value".byteInputStream())
        assertFalse(status.category.contains("secret"))
        assertEquals("html", SkydiveSignaling.categorize("<html><body>blocked</body></html>"))
        assertEquals("empty", SkydiveSignaling.Status(400, null).category)
    }

    @Test
    fun timedSampleInsertsSeiBeforeTheFirstSlice() {
        val prefix = byteArrayOf(0, 0, 0, 1, 103, 12, 0, 0, 1, 104, 4)
        val slice = byteArrayOf(0, 0, 0, 1, 101, 99, 11)
        val input = ByteBuffer.wrap(prefix + slice)
        val sample = SkydiveFrames.timedSample(input, 3_950_123_456_789, 0L)
        val bytes = ByteArray(sample.remaining()).also { sample.get(it) }
        assertArrayEquals(prefix + byteArrayOf(0, 0, 0, 1, 6, 5, 40), bytes.copyOf(prefix.size + 7))
        assertArrayEquals(slice, bytes.takeLast(slice.size).toByteArray())
        assertEquals(0, input.position())
        val time = ByteBuffer.wrap(bytes, prefix.size + 5 + 18, 8)
        assertEquals(3950123456L, time.int.toLong() and 0xffffffffL)
        assertEquals(789L, ((time.int.toLong() and 0xffffffffL) * 1000) shr 32)
    }

    @Test
    fun reusedBufferExposesOnlyThisFrame() {
        val storage = ByteBuffer.allocateDirect(4096)
        val prefix = byteArrayOf(0, 0, 1, 101)
        SkydiveFrames.timedSample(ByteBuffer.wrap(prefix + ByteArray(1200) { 49 }), 1050, 18, storage)
        val input = ByteBuffer.wrap(prefix + byteArrayOf(21, 7))
        val fresh = SkydiveFrames.timedSample(input, 2000, 0)
        val reused = SkydiveFrames.timedSample(input, 2000, 0, storage)
        assertEquals(fresh, reused)
        assertTrue(reused.isDirect)
        assertEquals(fresh.remaining(), reused.capacity())
    }

    @Test
    fun offerDescribesTheDesktopClientWithChosenOptions() {
        val offer = SkydiveSignaling.offer("sdp", SkydiveSignaling.Options(ink = false, reasoningEffort = "low"))
        val session = offer.getJSONObject("session")
        assertEquals("skydive", session.getString("type"))
        val computer = session.getJSONObject("computer")
        assertEquals("macos", computer.getString("platform"))
        assertEquals("low", computer.getString("reasoning_effort"))
        assertEquals(0, computer.getJSONObject("drawing").getJSONArray("supported").length())
        assertEquals(0, offer.getJSONObject("transport").getInt("dcid"))
        assertEquals("sdp", offer.getJSONObject("transport").getString("sdp"))

        val ink = SkydiveSignaling.offer("sdp", SkydiveSignaling.Options(ink = true, reasoningEffort = "high"))
        val inkComputer = ink.getJSONObject("session").getJSONObject("computer")
        assertEquals("ink", inkComputer.getJSONObject("drawing").getJSONArray("supported").getString(0))
        assertEquals("high", inkComputer.getString("reasoning_effort"))
    }

    @Test
    fun parseAcceptsOnlyAWebRtcAnswerOnChannelZero() {
        val answer = JSONObject("""{"session":{"id":"a"},"transport":{"type":"webrtc","sdp":"v=0"}}""")
        assertEquals("a", SkydiveSignaling.parse(answer).id)
        answer.getJSONObject("transport").put("dcid", 1)
        assertThrows(IOException::class.java) { SkydiveSignaling.parse(answer) }
        val noSdp = JSONObject("""{"session":{"id":"a"},"transport":{"type":"webrtc","sdp":"x"}}""")
        assertThrows(IOException::class.java) { SkydiveSignaling.parse(noSdp) }
    }
}
