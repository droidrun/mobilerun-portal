package com.mobilerun.portal.skydive

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.annotation.StringRes
import com.mobilerun.portal.R
import java.util.concurrent.CopyOnWriteArraySet

/** Live session status for the Portal UI, tile and widget. Updated on the main thread. */
object SkydiveState {
    enum class Phase { CONNECTING, LISTENING, WORKING, REVIEWING }

    data class Live(
        val phase: Phase,
        val voice: Boolean,
        val muted: Boolean,
        val task: String,
        val startedAt: Long,
        val caption: String? = null,
    )

    sealed class End(@StringRes val message: Int) {
        object Finished : End(R.string.skydive_end_finished)
        object Stopped : End(R.string.skydive_end_stopped)
        object TimedOut : End(R.string.skydive_end_timed_out)
        object HandshakeTimedOut : End(R.string.skydive_end_handshake)
        object ConnectionLost : End(R.string.skydive_end_connection_lost)
        object SharingStopped : End(R.string.skydive_end_sharing_stopped)
        object ScreenLocked : End(R.string.skydive_end_screen_locked)
        object ControlsOff : End(R.string.skydive_end_controls_off)
        object AccessDenied : End(R.string.skydive_end_access_denied)
        object SignInRequired : End(R.string.skydive_end_sign_in)
        object Busy : End(R.string.skydive_end_busy)
        class Failed(val detail: String) : End(R.string.skydive_end_failed)

        val failed get() = this !is Finished && this !is Stopped

        fun describe(context: Context): String =
            if (this is Failed && detail.isNotBlank()) context.getString(message) + " (" + detail + ")" else context.getString(message)
    }

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    @Volatile var live: Live? = null
        private set
    @Volatile var lastEnd: End? = null
        private set

    fun addListener(listener: () -> Unit) { listeners.add(listener) }
    fun removeListener(listener: () -> Unit) { listeners.remove(listener) }

    internal fun update(next: Live?) {
        live = next
        if (next != null) lastEnd = null
        notifyListeners()
    }

    internal fun ended(end: End) {
        live = null
        lastEnd = end
        notifyListeners()
    }

    fun clearEnd() {
        if (lastEnd == null) return
        lastEnd = null
        notifyListeners()
    }

    private fun notifyListeners() {
        if (Looper.myLooper() == Looper.getMainLooper()) listeners.forEach { it() }
        else main.post { listeners.forEach { it() } }
    }
}

/** User choices for Skydive sessions. */
object SkydiveSettings {
    private const val PREFS = "mobilerun_skydive"
    val SESSION_MINUTES = intArrayOf(5, 10, 20, 30)
    val REASONING = arrayOf("low", "medium", "high")

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun sessionMinutes(context: Context) = prefs(context).getInt("session_minutes", 10)
    fun setSessionMinutes(context: Context, value: Int) = prefs(context).edit().putInt("session_minutes", value).apply()


    fun reasoning(context: Context) = prefs(context).getString("reasoning", "low") ?: "low"
    fun setReasoning(context: Context, value: String) = prefs(context).edit().putString("reasoning", value).apply()

}
