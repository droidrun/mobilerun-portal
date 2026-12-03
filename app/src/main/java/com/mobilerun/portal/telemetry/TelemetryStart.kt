package com.mobilerun.portal.telemetry

/** Pure helpers for app_started. */
internal object TelemetryStart {
    const val FIRST_SEEN = "first_seen"
    const val UPDATED = "updated"
    const val NORMAL = "normal"

    /**
     * With no stored version, Portal ran before telemetry existed only if the package was updated
     * since its first install.
     */
    fun startKind(
        previousVersion: String?,
        currentVersion: String,
        firstInstallTimeMs: Long,
        lastUpdateTimeMs: Long,
    ): String = when {
        previousVersion == null -> if (lastUpdateTimeMs > firstInstallTimeMs) UPDATED else FIRST_SEEN
        previousVersion != currentVersion -> UPDATED
        else -> NORMAL
    }

    /** Names for ApplicationExitInfo.REASON_* codes. */
    fun exitReasonName(reason: Int): String = when (reason) {
        1 -> "exit_self"
        2 -> "signaled"
        3 -> "low_memory"
        4 -> "crash"
        5 -> "crash_native"
        6 -> "anr"
        7 -> "initialization_failure"
        8 -> "permission_change"
        9 -> "excessive_resource_usage"
        10 -> "user_requested"
        11 -> "user_stopped"
        12 -> "dependency_died"
        13 -> "other"
        14 -> "freezer"
        15 -> "package_state_change"
        16 -> "package_updated"
        else -> "unknown"
    }
}
