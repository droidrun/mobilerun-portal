package com.mobilerun.portal.skydive

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArraySet

/** What Skydive is doing right now, for the card, tile and notification. Listeners run on the main thread. */
internal object SkydiveState {
    sealed class Phase {
        object Idle : Phase()
        object Connecting : Phase()
        data class Live(val muted: Boolean) : Phase()
        data class Ended(val message: String, val accessDenied: Boolean) : Phase()
    }

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<(Phase) -> Unit>()

    @Volatile var phase: Phase = Phase.Idle
        private set

    val running get() = phase is Phase.Connecting || phase is Phase.Live

    /** A ChatGPT sign-in is waiting for the browser or exchanging its code; outlives any one screen. */
    @Volatile var signingIn = false
        private set

    fun setSigningIn(value: Boolean) {
        signingIn = value
        main.post { listeners.forEach { it(phase) } }
    }

    fun set(next: Phase) {
        phase = next
        main.post { listeners.forEach { it(next) } }
    }

    fun observe(listener: (Phase) -> Unit) {
        listeners += listener
        main.post { listener(phase) }
    }

    fun forget(listener: (Phase) -> Unit) {
        listeners -= listener
    }

    // --- Options -----------------------------------------------------------------------------------

    private const val PREFS = "mobilerun_skydive"
    val EFFORTS = listOf("low", "medium", "high")

    fun effort(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("effort", "low")?.takeIf { it in EFFORTS } ?: "low"

    fun setEffort(context: Context, value: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("effort", value).apply()
    }

    /** Read replies aloud. When off they are only shown. */
    fun speakReplies(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("speak_replies", true)

    fun setSpeakReplies(context: Context, value: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("speak_replies", value).apply()
    }

    /** Leave the microphone open while a reply is read aloud, relying on the phone's echo cancellation. */
    fun keepListening(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("keep_listening", true)

    fun setKeepListening(context: Context, value: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("keep_listening", value).apply()
    }
}
