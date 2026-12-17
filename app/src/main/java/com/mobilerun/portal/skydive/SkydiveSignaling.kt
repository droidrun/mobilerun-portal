package com.mobilerun.portal.skydive

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import javax.net.ssl.HttpsURLConnection

/** One fresh session offer. Neither the peer nor a tool can supply the URL, headers, model or credentials. */
internal class SkydiveSignaling(
    private val token: (refresh: Boolean) -> String,
    private val clock: () -> Long,
    private val budgetMs: Int,
    private val cleanup: Executor,
    private val userAgent: String,
) : AutoCloseable {
    data class Answer(val id: String, val sdp: String)

    data class Options(val ink: Boolean, val reasoningEffort: String)

    class Status(val code: Int, detail: InputStream?) : IOException("Skydive HTTP $code") {
        val category: String = category(code, detail)
        val accessDenied get() = code == 403 || (code == 400 && category == "entitlement")
    }

    @Volatile private var closed = false
    @Volatile private var pending: HttpsURLConnection? = null

    private fun remaining(deadline: Long): Int {
        val ms = deadline - clock()
        if (closed || ms <= 0) throw IOException("Skydive ended")
        return ms.toInt()
    }

    fun answer(sdp: String, options: Options): Answer = try {
        exchange(sdp, options, refresh = false)
    } catch (e: Status) {
        if (e.code != 401 || closed) throw e
        exchange(sdp, options, refresh = true)
    }

    private fun exchange(sdp: String, options: Options, refresh: Boolean): Answer {
        val deadline = clock() + budgetMs
        val body = offer(sdp, options).toString().toByteArray(StandardCharsets.UTF_8)
        val credential = token(refresh)
        if (credential.isBlank()) throw IOException("Sign-in required")
        remaining(deadline)
        val request = URL(ENDPOINT).openConnection() as HttpsURLConnection
        pending = request
        try {
            request.instanceFollowRedirects = false
            request.useCaches = false
            request.connectTimeout = remaining(deadline)
            request.readTimeout = remaining(deadline)
            request.requestMethod = "POST"
            request.doOutput = true
            request.setFixedLengthStreamingMode(body.size)
            request.setRequestProperty("User-Agent", userAgent)
            request.setRequestProperty("Content-Type", "application/json")
            request.setRequestProperty("Authorization", "Bearer $credential")
            request.outputStream.use { it.write(body) }
            request.readTimeout = remaining(deadline)
            val status = request.responseCode
            if (status / 100 != 2) throw Status(status, if (status == 400) request.errorStream else null)
            return parse(JSONObject(request.inputStream.use { readLimited(it, 131_072) }))
        } finally {
            pending = null
            request.disconnect()
        }
    }

    override fun close() {
        closed = true
        val request = pending ?: return
        try { cleanup.execute { request.disconnect() } } catch (_: RejectedExecutionException) {}
    }

    companion object {
        const val ENDPOINT = "https://chatgpt.com/realtime/sd"
        // Android offers are not accepted by the service yet; present as the desktop client.
        private const val PLATFORM = "macos"

        fun offer(sdp: String, options: Options): JSONObject {
            val drawing = JSONArray()
            if (options.ink) drawing.put("ink")
            val computer = JSONObject().put("platform", PLATFORM)
                .put("reasoning_effort", options.reasoningEffort)
                .put("command_extensions", JSONArray().put("hangup"))
                .put("timing", JSONObject().put("sleep_mode", "relative")
                    .put("client_monotonic", true).put("client_action_freshness", true))
                .put("keyboard", JSONObject().put("keys", JSONArray()).put("symbolic_hotkeys", JSONArray()))
                .put("drawing", JSONObject().put("supported", drawing))
                .put("previews", JSONArray())
            return JSONObject()
                .put("session", JSONObject().put("type", "skydive").put("computer", computer).put("input", JSONArray()))
                .put("transport", JSONObject().put("type", "webrtc").put("dcid", 0).put("sdp", sdp))
        }

        fun parse(body: JSONObject): Answer {
            val session = body.getJSONObject("session")
            val transport = body.getJSONObject("transport")
            val id = session.opt("id") as? String
            val sdp = transport.opt("sdp") as? String
            val dcid = transport.opt("dcid")
            if (transport.opt("type") != "webrtc" || (dcid != null && dcid != 0) ||
                id.isNullOrBlank() || id.length > 256 || sdp == null || !sdp.startsWith("v=0")
            ) throw IOException("Invalid Skydive answer")
            return Answer(id, sdp)
        }

        // Report only local constants. A validation message can echo any part of the request.
        internal fun category(code: Int, detail: InputStream?): String {
            if (code == 401 || code == 403) return "access"
            if (code != 400) return ""
            if (detail == null) return "empty"
            return try {
                val message = detail.use { readLimited(it, 8192) }.lowercase(Locale.ROOT)
                categorize(message)
            } catch (_: IOException) {
                "unreadable"
            }
        }

        internal fun categorize(message: String): String {
            if (message.isBlank()) return "empty"
            if (message.contains("<html")) return "html"
            if (message.contains("platform") || message.contains("macos") || message.contains("android")) return "platform"
            val words = message.replace('_', ' ').replace('-', ' ')
            val entitlement = listOf("entitlement", "access denied", "no access", "not have access", "n’t have access",
                "n't have access", "skydive access required", "forbidden", "not entitled", "permission denied",
                "skydive not enabled", "skydive is not enabled")
            if (entitlement.any { words.contains(it) }) return "entitlement"
            val access = listOf("permission", "access", "unauthorized", "not allowed", "unsupported client",
                "not enabled", "authorization")
            if (access.any { message.contains(it) }) return "access"
            if (message.contains("sdp") || message.contains("webrtc")) return "transport"
            for (field in listOf("keyboard", "command_extensions", "timing", "reasoning_effort", "drawing", "previews",
                "model", "audio", "video", "transport", "computer", "input", "session")) {
                if (message.contains(field)) return field
            }
            if (message.contains("missing") || message.contains("required") || message.contains("validation")) return "schema"
            return if (message.trimStart().startsWith("{")) "json" else "other"
        }
    }
}

internal fun readLimited(input: InputStream, limit: Int): String {
    val out = java.io.ByteArrayOutputStream()
    val chunk = ByteArray(4096)
    while (true) {
        val n = input.read(chunk)
        if (n < 0) break
        if (out.size() + n > limit) throw IOException("Oversized response")
        out.write(chunk, 0, n)
    }
    return out.toString("UTF-8")
}
