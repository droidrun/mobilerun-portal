package com.mobilerun.portal.telemetry

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

internal enum class SendResult { SENT, RETRY, DROP }

internal fun interface TelemetryTransport {
    fun send(body: String): SendResult
}

/** Posts to PostHog's /batch/ endpoint. 4xx other than 429 are dropped, since a retry would fail again. */
internal class PostHogBatchTransport(
    host: String,
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build(),
) : TelemetryTransport {
    private val url = host.trimEnd('/') + "/batch/"

    override fun send(body: String): SendResult = try {
        val request = Request.Builder()
            .url(url)
            .post(body.toRequestBody(JSON))
            .build()
        http.newCall(request).execute().use { response -> resultFor(response.code) }
    } catch (_: IOException) {
        SendResult.RETRY
    } catch (_: IllegalArgumentException) {
        SendResult.DROP
    }

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()

        fun resultFor(code: Int): SendResult = when {
            code in 200..299 -> SendResult.SENT
            code == 429 || code >= 500 -> SendResult.RETRY
            else -> SendResult.DROP
        }
    }
}
