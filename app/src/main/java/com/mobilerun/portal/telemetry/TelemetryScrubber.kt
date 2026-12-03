package com.mobilerun.portal.telemetry

/** Removes secrets from text that leaves the device. Everything else is kept as is. */
internal object TelemetryScrubber {
    const val REDACTED = "[redacted]"

    private const val MIN_SECRET_LENGTH = 8
    private val bearer = Regex("(?i)(bearer\\s+)[A-Za-z0-9._~+/=-]{8,}")
    private val queryOrHeaderSecret = Regex(
        "(?i)\\b(token|access_token|refresh_token|api[_-]?key|key|secret|password|signature|sig|" +
            "x-amz-signature|x-amz-credential|x-amz-security-token|x-goog-signature|x-goog-credential)" +
            "([=:]\\s*)([^&\\s\"',;]+)",
    )
    private val prefixedKey = Regex("\\b(dr_sk_|mr_sk_|phc_)[A-Za-z0-9_-]{8,}")
    private val iceCredential = Regex("(?im)(a=ice-(ufrag|pwd):)\\S+")
    private val urlUserInfo = Regex("(?i)\\b([a-z][a-z0-9+.-]*://)[^/@\\s]+@")

    fun scrub(text: String, secrets: Collection<String>): String {
        var out = text
        secrets.asSequence()
            .filter { it.length >= MIN_SECRET_LENGTH }
            .sortedByDescending { it.length }
            .forEach { out = out.replace(it, REDACTED) }
        out = bearer.replace(out) { it.groupValues[1] + REDACTED }
        out = queryOrHeaderSecret.replace(out) { it.groupValues[1] + it.groupValues[2] + REDACTED }
        out = prefixedKey.replace(out, REDACTED)
        out = iceCredential.replace(out) { it.groupValues[1] + REDACTED }
        out = urlUserInfo.replace(out) { it.groupValues[1] }
        return out
    }

    /** The cloud URL without user info, query or fragment, which may carry credentials. */
    fun cloudUrl(url: String): String {
        val withoutQuery = url.trim().substringBefore('#').substringBefore('?')
        return urlUserInfo.replace(withoutQuery) { it.groupValues[1] }
    }
}
