package com.mobilerun.portal.telemetry

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

/** Builds PostHog capture events and /batch/ bodies. */
internal object TelemetryPayload {
    private const val MAX_FRAMES = 50
    private const val MAX_CAUSES = 4
    private const val MAX_MESSAGE_LENGTH = 2000
    private const val IN_APP_PREFIX = "com.mobilerun."

    fun event(
        name: String,
        distinctId: String,
        properties: Map<String, Any?>,
        uuid: String,
        timestampMs: Long,
    ): JSONObject {
        val props = propertiesJson(properties)
        props.put("distinct_id", distinctId)
        return JSONObject()
            .put("event", name)
            .put("properties", props)
            .put("timestamp", Instant.ofEpochMilli(timestampMs).toString())
            .put("uuid", uuid)
    }

    /** Null values are left out. */
    fun propertiesJson(properties: Map<String, Any?>): JSONObject =
        JSONObject().also { obj ->
            properties.forEach { (key, value) -> if (value != null) obj.put(key, toJson(value)) }
        }

    fun batchBody(apiKey: String, events: List<JSONObject>): String =
        JSONObject()
            .put("api_key", apiKey)
            .put("batch", JSONArray(events))
            .toString()

    fun exceptionProperties(
        error: Throwable,
        component: String,
        fatal: Boolean,
        scrub: (String) -> String,
    ): Map<String, Any?> {
        val message = error.message?.let { scrub(it).take(MAX_MESSAGE_LENGTH) }
        val exceptions = causeChain(error).map { item ->
            mapOf(
                "type" to item.javaClass.name,
                "value" to (item.message?.let { scrub(it).take(MAX_MESSAGE_LENGTH) } ?: ""),
                "mechanism" to mapOf("handled" to !fatal, "synthetic" to false),
                "stacktrace" to mapOf(
                    "type" to "raw",
                    "frames" to item.stackTrace.take(MAX_FRAMES).map(::frame),
                ),
            )
        }
        return mapOf(
            "\$exception_list" to exceptions,
            "\$exception_level" to if (fatal) "fatal" else "error",
            "component" to component,
            "error_type" to error.javaClass.name,
            "error_message" to message,
            "fatal" to fatal,
        )
    }

    /** Groups repeats of one error for rate limiting: component, type and first in-app frame. */
    fun exceptionKey(component: String, error: Throwable): String {
        val frame = error.stackTrace.firstOrNull { it.className.startsWith(IN_APP_PREFIX) }
            ?: error.stackTrace.firstOrNull()
        return "$component|${error.javaClass.name}|${frame?.className}.${frame?.methodName}:${frame?.lineNumber}"
    }

    private fun causeChain(error: Throwable): List<Throwable> {
        val chain = mutableListOf<Throwable>()
        var current: Throwable? = error
        while (current != null && chain.size < MAX_CAUSES && current !in chain) {
            chain += current
            current = current.cause
        }
        return chain
    }

    private fun frame(element: StackTraceElement): Map<String, Any?> = mapOf(
        "platform" to "java",
        "module" to element.className,
        "function" to element.methodName,
        "filename" to element.fileName,
        "lineno" to element.lineNumber.takeIf { it >= 0 },
        "in_app" to element.className.startsWith(IN_APP_PREFIX),
    )

    private fun toJson(value: Any): Any = when (value) {
        is Map<*, *> -> JSONObject().also { obj ->
            value.forEach { (k, v) -> if (k != null && v != null) obj.put(k.toString(), toJson(v)) }
        }
        is Iterable<*> -> JSONArray().also { array -> value.forEach { if (it != null) array.put(toJson(it)) } }
        is JSONObject, is JSONArray, is String, is Boolean, is Int, is Long, is Double -> value
        is Float -> value.toDouble()
        is Number -> value.toLong()
        is Enum<*> -> value.name.lowercase()
        else -> value.toString()
    }
}
