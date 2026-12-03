package com.mobilerun.portal.telemetry

import android.app.ActivityManager
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.edit
import com.mobilerun.portal.BuildConfig
import com.mobilerun.portal.auth.DeviceCodeAuthClient
import com.mobilerun.portal.auth.SessionResult
import com.mobilerun.portal.config.ConfigManager
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Usage analytics sent to PostHog. Builds without a PostHog key (debug, forks) send nothing.
 * Every call is a no-op until [init], and never throws into the caller.
 */
object Telemetry {
    private const val TAG = "Telemetry"
    private const val EVENT_PREFIX = "mobilerun_portal_"
    private const val PREFS = "mobilerun_telemetry"

    private const val KEY_ENABLED = "enabled"
    private const val KEY_INTERNAL = "internal_override"
    private const val KEY_INSTALL_ID = "install_id"
    private const val KEY_LAST_VERSION = "last_version"
    private const val KEY_LAST_HEARTBEAT_MS = "last_heartbeat_ms"
    private const val KEY_LAST_EXIT_MS = "last_exit_timestamp_ms"
    private const val KEY_UPDATE_FROM = "in_app_update_from_version"
    private const val KEY_PENDING_CRASH = "pending_crash"
    private const val KEY_OWNER_ID = "owner_id"
    private const val KEY_USER_ID = "user_id"
    internal const val KEY_A11Y_SEEN = "accessibility_seen"

    private const val SCHEMA_VERSION = 1
    private const val APP_VARIANT = "public"
    private const val INSTALL_ID_PREFIX = "mrp-install-"
    private const val FLUSH_INTERVAL_S = 30L
    private const val FLUSH_THRESHOLD = 20
    private const val HEARTBEAT_CHECK_MIN = 60L
    private const val HEARTBEAT_INTERVAL_MS = 24 * 60 * 60 * 1000L
    private const val DAY_MS = 24 * 60 * 60 * 1000L

    private class Runtime(
        val app: Context,
        val prefs: SharedPreferences,
        val executor: ScheduledExecutorService,
        val queue: TelemetryQueue,
        val baseProperties: Map<String, Any?>,
        val firstInstallTimeMs: Long,
        val lastUpdateTimeMs: Long,
    )

    @Volatile
    private var prefs: SharedPreferences? = null

    @Volatile
    private var runtime: Runtime? = null

    private val eventLimiter =
        TelemetryLimiter(maxPerWindow = 300, maxPerKeyPerWindow = 300, nowMs = System::currentTimeMillis)
    private val exceptionLimiter =
        TelemetryLimiter(maxPerWindow = 50, maxPerKeyPerWindow = 3, nowMs = System::currentTimeMillis)

    /** True when this build carries a PostHog key. */
    val compiledIn: Boolean
        get() = BuildConfig.POSTHOG_API_KEY.isNotBlank()

    fun init(context: Context) {
        synchronized(this) {
            if (prefs != null) return
            val app = context.applicationContext
            val telemetryPrefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            prefs = telemetryPrefs
            if (!compiledIn) return
            try {
                installCrashHandler(app, telemetryPrefs)
                val packageInfo = app.packageManager.getPackageInfo(app.packageName, 0)
                val executor = Executors.newSingleThreadScheduledExecutor { task ->
                    Thread(task, "portal-telemetry").apply {
                        isDaemon = true
                        priority = Thread.MIN_PRIORITY
                    }
                }
                val rt = Runtime(
                    app = app,
                    prefs = telemetryPrefs,
                    executor = executor,
                    queue = TelemetryQueue(
                        BuildConfig.POSTHOG_API_KEY,
                        PostHogBatchTransport(BuildConfig.POSTHOG_HOST),
                    ),
                    baseProperties = baseProperties(),
                    firstInstallTimeMs = packageInfo.firstInstallTime,
                    lastUpdateTimeMs = packageInfo.lastUpdateTime,
                )
                runtime = rt
                execute(rt) { onProcessStart(rt) }
                executor.scheduleWithFixedDelay(
                    { safely { rt.queue.flush() } },
                    FLUSH_INTERVAL_S,
                    FLUSH_INTERVAL_S,
                    TimeUnit.SECONDS,
                )
                executor.scheduleWithFixedDelay(
                    { safely { heartbeatIfDue(rt) } },
                    HEARTBEAT_CHECK_MIN,
                    HEARTBEAT_CHECK_MIN,
                    TimeUnit.MINUTES,
                )
            } catch (e: PackageManager.NameNotFoundException) {
                Log.w(TAG, "Telemetry disabled: package info unavailable", e)
            }
        }
    }

    /** The Settings switch and adb route; on by default. */
    var enabled: Boolean
        get() = prefs?.getBoolean(KEY_ENABLED, true) ?: false
        set(value) {
            prefs?.edit { putBoolean(KEY_ENABLED, value) }
            if (!value) runtime?.let { rt -> execute(rt) { rt.queue.clear() } }
        }

    /** Set over adb; null falls back to debug builds counting as internal. */
    var internalOverride: Boolean?
        get() = prefs?.takeIf { it.contains(KEY_INTERNAL) }?.getBoolean(KEY_INTERNAL, false)
        set(value) {
            prefs?.edit { if (value == null) remove(KEY_INTERNAL) else putBoolean(KEY_INTERNAL, value) }
        }

    val isInternal: Boolean
        get() = internalOverride ?: BuildConfig.DEBUG

    val installId: String?
        get() = prefs?.getString(KEY_INSTALL_ID, null)

    fun capture(event: String, properties: Map<String, Any?> = emptyMap()) {
        val rt = runtime ?: return
        if (!enabled) return
        val timestampMs = System.currentTimeMillis()
        execute(rt) { enqueue(rt, event, properties, timestampMs) }
    }

    fun captureException(component: String, error: Throwable, fatal: Boolean = false) {
        val rt = runtime ?: return
        if (!enabled) return
        val timestampMs = System.currentTimeMillis()
        execute(rt) {
            if (!exceptionLimiter.tryAcquire(TelemetryPayload.exceptionKey(component, error))) return@execute
            val properties = TelemetryPayload.exceptionProperties(error, component, fatal) { scrub(rt.app, it) }
            enqueue(rt, "\$exception", properties, timestampMs)
        }
    }

    /** The signed-in account from get-session, so events join with tasks-api's ownerId. */
    fun setAccount(userId: String?, ownerId: String?) {
        val rt = runtime ?: return
        execute(rt) {
            rt.prefs.edit {
                if (userId.isNullOrBlank()) remove(KEY_USER_ID) else putString(KEY_USER_ID, userId)
                if (ownerId.isNullOrBlank()) remove(KEY_OWNER_ID) else putString(KEY_OWNER_ID, ownerId)
            }
        }
    }

    fun clearAccount() = setAccount(null, null)

    /** Reads the account of a new device sign-in session from get-session. */
    fun refreshAccount(sessionToken: String) {
        val rt = runtime ?: return
        if (!enabled) return
        execute(rt) { refreshAccountNow(rt, sessionToken) }
    }

    private fun refreshAccountNow(rt: Runtime, sessionToken: String) {
        val result = DeviceCodeAuthClient().session(sessionToken)
        if (result is SessionResult.Valid) {
            rt.prefs.edit {
                if (result.userId == null) remove(KEY_USER_ID) else putString(KEY_USER_ID, result.userId)
                if (result.ownerId == null) remove(KEY_OWNER_ID) else putString(KEY_OWNER_ID, result.ownerId)
            }
        }
    }

    /** Lets the next app_started tell an in-app update from any other one. */
    fun markInAppUpdateStarted() {
        prefs?.edit(commit = true) { putString(KEY_UPDATE_FROM, BuildConfig.VERSION_NAME) }
    }

    /** True the first time it is called on this install. */
    internal fun firstTime(key: String): Boolean {
        val p = prefs ?: return false
        synchronized(this) {
            if (p.getBoolean(key, false)) return false
            p.edit { putBoolean(key, true) }
            return true
        }
    }

    internal fun scrub(context: Context, text: String): String =
        TelemetryScrubber.scrub(text, secrets(context))

    private fun secrets(context: Context): List<String> = try {
        val config = ConfigManager.getInstance(context)
        listOf(config.authToken, config.reverseConnectionToken, config.reverseConnectionServiceKey)
    } catch (_: Exception) {
        emptyList()
    }

    private fun enqueue(rt: Runtime, event: String, properties: Map<String, Any?>, timestampMs: Long) {
        if (!enabled || !eventLimiter.tryAcquire()) return
        val name = if (event.startsWith("$")) event else EVENT_PREFIX + event
        val all = LinkedHashMap<String, Any?>(rt.baseProperties)
        all.putAll(dynamicProperties(rt, timestampMs))
        all.putAll(properties)
        rt.queue.add(TelemetryPayload.event(name, installId(rt.prefs), all, UUID.randomUUID().toString(), timestampMs))
        if (rt.queue.size >= FLUSH_THRESHOLD) rt.queue.flush()
    }

    private fun onProcessStart(rt: Runtime) {
        restorePendingCrash(rt)
        val config = ConfigManager.getInstance(rt.app)
        if (enabled && config.cloudSessionActive && !rt.prefs.contains(KEY_OWNER_ID)) {
            refreshAccountNow(rt, config.reverseConnectionToken)
        }
        val currentVersion = BuildConfig.VERSION_NAME
        val previousVersion = rt.prefs.getString(KEY_LAST_VERSION, null)
        val kind = TelemetryStart.startKind(
            previousVersion,
            currentVersion,
            rt.firstInstallTimeMs,
            rt.lastUpdateTimeMs,
        )
        val updateFrom = rt.prefs.getString(KEY_UPDATE_FROM, null)
        enqueue(
            rt,
            "app_started",
            mapOf(
                "start_kind" to kind,
                "previous_version" to previousVersion,
                "via_in_app_updater" to (kind == TelemetryStart.UPDATED && updateFrom != null &&
                    (previousVersion == null || updateFrom == previousVersion)),
                "previous_exit" to previousExit(rt),
            ),
            System.currentTimeMillis(),
        )
        rt.prefs.edit {
            putString(KEY_LAST_VERSION, currentVersion)
            remove(KEY_UPDATE_FROM)
        }
        heartbeatIfDue(rt)
        rt.queue.flush()
    }

    private fun heartbeatIfDue(rt: Runtime) {
        if (!enabled) return
        val now = System.currentTimeMillis()
        val last = rt.prefs.getLong(KEY_LAST_HEARTBEAT_MS, 0L)
        if (now - last in 0 until HEARTBEAT_INTERVAL_MS) return
        rt.prefs.edit { putLong(KEY_LAST_HEARTBEAT_MS, now) }
        enqueue(rt, "heartbeat", TelemetryEvents.heartbeatProperties(rt.app), now)
    }

    private fun previousExit(rt: Runtime): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val activityManager = rt.app.getSystemService(ActivityManager::class.java) ?: return null
        val latest = try {
            activityManager.getHistoricalProcessExitReasons(rt.app.packageName, 0, 1).firstOrNull()
        } catch (_: Exception) {
            null
        } ?: return null
        val lastReported = rt.prefs.getLong(KEY_LAST_EXIT_MS, 0L)
        if (latest.timestamp <= lastReported) return null
        rt.prefs.edit { putLong(KEY_LAST_EXIT_MS, latest.timestamp) }
        return TelemetryStart.exitReasonName(latest.reason)
    }

    private fun installId(p: SharedPreferences): String {
        p.getString(KEY_INSTALL_ID, null)?.let { return it }
        val id = INSTALL_ID_PREFIX + UUID.randomUUID()
        p.edit { putString(KEY_INSTALL_ID, id) }
        return id
    }

    private fun baseProperties(): Map<String, Any?> = mapOf(
        "\$app_name" to "mobilerun-portal",
        "\$lib" to "mobilerun-portal-android",
        "\$lib_version" to BuildConfig.VERSION_NAME,
        "\$process_person_profile" to false,
        "\$geoip_disable" to true,
        "\$os" to "Android",
        "\$os_version" to Build.VERSION.RELEASE,
        "schema_version" to SCHEMA_VERSION,
        "identity_kind" to "installation",
        "run_id" to UUID.randomUUID().toString(),
        "app_version" to BuildConfig.VERSION_NAME,
        "app_build" to BuildConfig.VERSION_CODE,
        "app_variant" to APP_VARIANT,
        "android_sdk" to Build.VERSION.SDK_INT,
        "device_manufacturer" to Build.MANUFACTURER,
        "device_model" to Build.MODEL,
        "is_emulator" to isEmulator(),
    )

    private fun dynamicProperties(rt: Runtime, nowMs: Long): Map<String, Any?> = mapOf(
        "is_internal" to isInternal,
        "device_id" to try {
            ConfigManager.getInstance(rt.app).deviceID
        } catch (_: Exception) {
            null
        },
        "owner_id" to rt.prefs.getString(KEY_OWNER_ID, null),
        "user_id" to rt.prefs.getString(KEY_USER_ID, null),
        "install_age_days" to ((nowMs - rt.firstInstallTimeMs) / DAY_MS).coerceAtLeast(0),
    )

    private fun isEmulator(): Boolean =
        Build.FINGERPRINT.startsWith("generic") ||
            Build.FINGERPRINT.contains("emulator") ||
            Build.HARDWARE == "ranchu" ||
            Build.HARDWARE == "goldfish" ||
            Build.PRODUCT.contains("sdk")

    /** Written synchronously, since the process is about to die; sent on the next start. */
    private fun installCrashHandler(app: Context, p: SharedPreferences) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                if (p.getBoolean(KEY_ENABLED, true)) {
                    val properties = TelemetryPayload.exceptionProperties(error, "uncaught", fatal = true) {
                        scrub(app, it)
                    } + ("thread" to thread.name)
                    val pending = JSONObject()
                        .put("timestamp_ms", System.currentTimeMillis())
                        .put("properties", TelemetryPayload.propertiesJson(properties))
                    p.edit(commit = true) { putString(KEY_PENDING_CRASH, pending.toString()) }
                }
            } catch (_: Throwable) {
                // Never mask the original crash.
            }
            previous?.uncaughtException(thread, error)
        }
    }

    private fun restorePendingCrash(rt: Runtime) {
        val raw = rt.prefs.getString(KEY_PENDING_CRASH, null) ?: return
        rt.prefs.edit { remove(KEY_PENDING_CRASH) }
        try {
            val pending = JSONObject(raw)
            val json = pending.getJSONObject("properties")
            val properties = json.keys().asSequence().associateWith { json.get(it) }
            enqueue(rt, "\$exception", properties, pending.getLong("timestamp_ms"))
        } catch (e: Exception) {
            Log.w(TAG, "Dropping unreadable pending crash", e)
        }
    }

    private fun execute(rt: Runtime, task: () -> Unit) {
        try {
            rt.executor.execute { safely(task) }
        } catch (_: RejectedExecutionException) {
            // Shutting down.
        }
    }

    private inline fun safely(task: () -> Unit) {
        try {
            task()
        } catch (e: Exception) {
            Log.w(TAG, "Telemetry task failed", e)
        }
    }
}
