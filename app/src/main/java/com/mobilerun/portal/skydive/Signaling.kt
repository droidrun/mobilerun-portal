package com.mobilerun.portal.skydive

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Opens a Skydive session: posts the local WebRTC offer and returns the server's answer. */
internal object Signaling {
    private const val URL = "https://chatgpt.com/realtime/sd"
    private val json = "application/json".toMediaType()
    private val http = OkHttpClient.Builder()
        .callTimeout(15, TimeUnit.SECONDS)
        .followRedirects(false)
        .build()

    class Answer(val sessionId: String, val sdp: String)

    /** Abort a session request in flight. */
    fun cancel() = http.dispatcher.cancelAll()

    class Refused(val accessDenied: Boolean, val unauthorized: Boolean, message: String) : Exception(message)

    fun body(offerSdp: String, effort: String): String = JSONObject()
        .put("session", JSONObject()
            .put("type", "skydive")
            .put("computer", JSONObject()
                .put("platform", "macos")
                .put("reasoning_effort", effort)
                .put("command_extensions", JSONArray().put("hangup"))
                .put("timing", JSONObject()
                    .put("sleep_mode", "relative")
                    .put("client_monotonic", true)
                    .put("client_action_freshness", true))
                .put("keyboard", JSONObject().put("keys", JSONArray()).put("symbolic_hotkeys", JSONArray()))
                .put("drawing", JSONObject().put("supported", JSONArray().put("ink")))
                .put("previews", JSONArray()))
            .put("input", JSONArray()))
        .put("transport", JSONObject().put("type", "webrtc").put("dcid", 0).put("sdp", offerSdp))
        .toString()

    fun open(accessToken: String, offerSdp: String, effort: String, userAgent: String): Answer {
        val request = Request.Builder()
            .url(URL)
            .header("Authorization", "Bearer $accessToken")
            .header("User-Agent", userAgent)
            .post(body(offerSdp, effort).toRequestBody(json))
            .build()
        try {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    val text = if (response.code == 400) response.peekBody(8 * 1024).string() else ""
                    throw refusal(response.code, text)
                }
                return parseAnswer(response.peekBody(128 * 1024).string())
            }
        } catch (e: IOException) {
            throw Refused(false, false, "Could not reach ChatGPT")
        }
    }

    fun parseAnswer(text: String): Answer {
        val root = runCatching { JSONObject(text) }.getOrNull() ?: throw Refused(false, false, "Unexpected answer from ChatGPT")
        val transport = root.optJSONObject("transport")
        val id = root.optJSONObject("session")?.optString("id").orEmpty()
        val sdp = transport?.optString("sdp").orEmpty()
        val dcid = transport?.opt("dcid")
        if (transport?.optString("type") != "webrtc" || id.isBlank() || id.length > 256 || !sdp.startsWith("v=0") ||
            (dcid != null && dcid != JSONObject.NULL && transport.optInt("dcid", -1) != 0)
        ) {
            throw Refused(false, false, "Unexpected answer from ChatGPT")
        }
        return Answer(id, sdp)
    }

    /** Never surfaces the body itself: it can echo the request. */
    fun refusal(status: Int, body: String): Refused = when {
        status == 401 -> Refused(false, true, "ChatGPT sign-in expired")
        status == 403 -> Refused(true, false, "This ChatGPT account doesn't have Skydive")
        status == 400 && deniesAccess(body) -> Refused(true, false, "This ChatGPT account doesn't have Skydive")
        status == 400 && mentionsPlatform(body) -> Refused(false, false, "ChatGPT refused this device")
        status == 429 -> Refused(false, false, "ChatGPT is busy, try again shortly")
        else -> Refused(false, false, "ChatGPT couldn't start Skydive (HTTP $status)")
    }

    private val accessPhrases = listOf(
        "entitlement", "access denied", "no access", "not have access", "don't have access", "skydive access required",
        "forbidden", "not entitled", "permission denied", "skydive not enabled", "skydive is not enabled",
    )

    private fun normalise(text: String) = text.lowercase().replace('_', ' ').replace('-', ' ').replace('’', '\'')

    private fun mentionsPlatform(text: String) = normalise(text).let { "platform" in it || "macos" in it || "android" in it }

    fun deniesAccess(text: String): Boolean {
        val t = normalise(text)
        if (t.isBlank() || "<html" in t || mentionsPlatform(t) || "invalid access token" in t) return false
        return accessPhrases.any { it in t }
    }
}
