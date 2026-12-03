package com.mobilerun.portal.telemetry

import android.content.Context
import androidx.core.app.NotificationManagerCompat
import com.mobilerun.portal.config.ConfigManager
import com.mobilerun.portal.service.MobilerunAccessibilityService
import com.mobilerun.portal.state.ConnectionStateManager

/** The Portal events; see docs/telemetry.md. */
object TelemetryEvents {
    fun accessibilityConnected() {
        Telemetry.capture(
            "accessibility_connected",
            mapOf("first_time" to Telemetry.firstTime(Telemetry.KEY_A11Y_SEEN)),
        )
    }

    fun localServerStarted(server: String, port: Int, defaultPort: Int, ok: Boolean) {
        Telemetry.capture(
            "local_server_started",
            mapOf("server" to server, "custom_port" to (port != defaultPort), "ok" to ok),
        )
    }

    fun cloudConnectRequested(config: ConfigManager, method: String) {
        Telemetry.capture(
            "cloud_connect_requested",
            mapOf("method" to method, "credential_type" to credentialType(config)) + cloudUrlProperties(config),
        )
    }

    fun cloudConnected(config: ConfigManager, reconnect: Boolean) {
        Telemetry.capture(
            "cloud_connected",
            mapOf("reconnect" to reconnect, "credential_type" to credentialType(config)) + cloudUrlProperties(config),
        )
    }

    fun cloudStopped(reason: String, wasConnected: Boolean) {
        Telemetry.capture("cloud_stopped", mapOf("reason" to reason, "was_connected" to wasConnected))
    }

    fun signInStarted() = Telemetry.capture("sign_in_started")

    fun signInFinished(outcome: String, errorCode: String? = null) {
        Telemetry.capture("sign_in_finished", mapOf("outcome" to outcome, "error_code" to errorCode))
    }

    fun signedOut(surface: String) {
        Telemetry.capture("signed_out", mapOf("surface" to surface))
        Telemetry.clearAccount()
    }

    fun streamConnected(role: String, concurrentSessions: Int, deviceAudio: Boolean) {
        Telemetry.capture(
            "stream_connected",
            mapOf("role" to role, "concurrent_sessions" to concurrentSessions, "device_audio" to deviceAudio),
        )
    }

    fun streamRejected(role: String, limit: Int) {
        Telemetry.capture("stream_rejected", mapOf("role" to role, "limit" to limit))
    }

    internal fun credentialType(config: ConfigManager): String = when {
        config.cloudSessionActive -> "session"
        config.reverseConnectionServiceKey.isNotBlank() -> "service_key"
        config.reverseConnectionToken.isNotBlank() -> "api_key"
        else -> "none"
    }

    internal fun cloudUrlProperties(config: ConfigManager): Map<String, Any?> {
        val url = config.reverseConnectionUrlOrDefault
        return mapOf(
            "cloud_url" to TelemetryScrubber.cloudUrl(url),
            "official_cloud" to config.isOfficialCloudUrl(url),
        )
    }

    internal fun heartbeatProperties(context: Context): Map<String, Any?> {
        val config = ConfigManager.getInstance(context)
        return mapOf(
            "a11y_connected" to (MobilerunAccessibilityService.getInstance() != null),
            "no_a11y_mode" to config.noA11yMode,
            "local_http_enabled" to config.socketServerEnabled,
            "local_ws_enabled" to config.websocketEnabled,
            "cloud_enabled" to config.reverseConnectionEnabled,
            "cloud_state" to ConnectionStateManager.getState().name.lowercase(),
            "credential_type" to credentialType(config),
            "reconnect_after_restart" to config.reconnectAfterRestartEnabled,
            "keep_awake" to config.keepScreenAwakeEnabled,
            "device_audio" to config.deviceAudioEnabled,
            "sms_gateway" to config.smsGatewayEnabled,
            "sms_cloud" to config.smsCloudEnabled,
            "location_sharing" to config.locationSharingEnabled,
            "stream_session_limit" to config.streamSessionLimit,
            "screen_share_auto_accept" to config.screenShareAutoAcceptEnabled,
            "install_auto_accept" to config.installAutoAcceptEnabled,
            "notifications_enabled" to NotificationManagerCompat.from(context).areNotificationsEnabled(),
        ) + cloudUrlProperties(config)
    }
}
