package com.mobilerun.portal.skydive

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityWindowInfo
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.mobilerun.portal.R
import com.mobilerun.portal.service.MobilerunAccessibilityService
import com.mobilerun.portal.skydive.SkydiveState.End
import com.mobilerun.portal.skydive.SkydiveState.Phase
import com.mobilerun.portal.ui.MainActivity
import org.json.JSONObject

/** One Skydive session: screen sharing, the WebRTC call and input on the user's behalf. */
@RequiresApi(Build.VERSION_CODES.R)
class SkydiveService : Service(), SkydiveOverlays.Controls {
    companion object {
        const val ACTION_START = "com.mobilerun.portal.skydive.START"
        const val ACTION_STOP = "com.mobilerun.portal.skydive.STOP"
        const val ACTION_MUTE = "com.mobilerun.portal.skydive.MUTE"
        const val ACTION_STEER = "com.mobilerun.portal.skydive.STEER"
        const val EXTRA_PROJECTION = "projection"
        const val EXTRA_TASK = "task"
        const val EXTRA_GO_HOME = "go_home"
        const val EXTRA_TEXT = "text"
        const val REMOTE_INPUT = "skydive_steer"
        private const val CHANNEL = "skydive_session"
        private const val NOTIFICATION_ID = 4107
        private const val TAG = "SkydiveService"
        private const val HANDSHAKE_MS = 15_000
        private const val HOLD_MS = 10_000L
        private const val ANNOUNCEMENT_MS = 6_500L
        private const val WORKING_IDLE_MS = 2_500L

        @Volatile var active: SkydiveService? = null
            private set

        fun stop(context: Context) {
            if (active == null) return
            context.startService(Intent(context, SkydiveService::class.java).setAction(ACTION_STOP))
        }

        /** Sends a typed instruction to the running session. */
        fun steer(context: Context, text: String) {
            if (active == null || text.isBlank()) return
            context.startService(Intent(context, SkydiveService::class.java).setAction(ACTION_STEER).putExtra(EXTRA_TEXT, text))
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val deadline = Runnable { end(End.HandshakeTimedOut) }
    private val idle = Runnable { if (phase == Phase.WORKING && voice) setPhase(Phase.LISTENING) }
    private val started = SystemClock.elapsedRealtime()
    private val startedWall = System.currentTimeMillis()
    private lateinit var ax: AccessibilityService
    private lateinit var screen: Rect
    private var overlays: SkydiveOverlays? = null
    private var gesture: SkydiveGesture? = null
    private var peer: SkydivePeer? = null
    private var target: SkydiveTarget.Target? = null
    private var task = ""
    private var serial = 0L
    private var w = 0
    private var h = 0
    private var frames = 0
    private var phase = Phase.CONNECTING
    private var caption: String? = null
    private var ending = false
    @Volatile var generation = -1L
        private set
    override val voice get() = task.isEmpty()
    private var mutedState = false
    override val muted get() = mutedState
    internal val handshakeMs = HANDSHAKE_MS
    internal val userAgent by lazy {
        val version = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "unknown"
        "MobilerunPortal/$version (Android ${Build.VERSION.RELEASE})"
    }

    private val locked = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = end(End.ScreenLocked)
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                if (active === this) end(End.Stopped) else stopSelf()
                return START_NOT_STICKY
            }
            ACTION_MUTE -> {
                if (active === this) toggleMute()
                return START_NOT_STICKY
            }
            ACTION_STEER -> {
                val text = intent.getStringExtra(EXTRA_TEXT)
                    ?: RemoteInput.getResultsFromIntent(intent)?.getCharSequence(REMOTE_INPUT)?.toString()
                if (active === this && !text.isNullOrBlank()) steerNow(text.trim())
                if (active === this) notifyStatus()
                return START_NOT_STICKY
            }
        }
        if (active != null || intent == null) return START_NOT_STICKY
        @Suppress("DEPRECATION")
        val projection = intent.getParcelableExtra<Intent>(EXTRA_PROJECTION)
        val access = MobilerunAccessibilityService.getInstance()
        task = intent.getStringExtra(EXTRA_TASK)?.trim().orEmpty()
        if (projection == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        createChannel()
        val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
            if (voice) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        try {
            startForeground(NOTIFICATION_ID, notification(), types)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not start the foreground session", e)
            SkydiveState.ended(End.Failed("foreground"))
            stopSelf()
            return START_NOT_STICKY
        }
        active = this
        if (access == null) {
            end(End.ControlsOff)
            return START_NOT_STICKY
        }
        ax = access
        mutedState = false
        ContextCompat.registerReceiver(this, locked, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED)
        publish()
        try {
            screen = Rect(ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds)
            val ui = SkydiveOverlays(ax, ANNOUNCEMENT_MS, this).also { overlays = it }
            gesture = SkydiveGesture(ax, screen, ui, HOLD_MS)
            SkydiveTile.refresh(this)
            SkydiveWidget.refresh(this)
            if (intent.getBooleanExtra(EXTRA_GO_HOME, true)) ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            val options = SkydiveSignaling.Options(ink = true, reasoningEffort = SkydiveSettings.reasoning(this))
            peer = SkydivePeer(this, task, projection, captureSize(), options).also {
                if (muted) it.setMuted(true)
                it.start()
            }
            main.postDelayed(deadline, HANDSHAKE_MS.toLong())
            main.postDelayed({ end(End.TimedOut) }, SkydiveSettings.sessionMinutes(this) * 60_000L)
        } catch (e: Exception) {
            Log.w(TAG, "Could not start Skydive", e)
            end(End.Failed("start"))
        }
        return START_NOT_STICKY
    }

    internal fun connected() {
        if (active !== this) return
        main.removeCallbacks(deadline)
        overlays?.connected(voice)
        setPhase(if (voice) Phase.LISTENING else Phase.WORKING)
        observe()
        Log.i(TAG, "Connected in ${SystemClock.elapsedRealtime() - started} ms")
    }

    private fun captureSize() = SkydiveVideo.captureSize(screen.width(), screen.height())

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::screen.isInitialized) observe()
    }

    /** Called by Portal's accessibility service for every event. */
    fun onAccessibilityEvent(event: AccessibilityEvent) {
        when (event.eventType) {
            AccessibilityEvent.TYPE_TOUCH_INTERACTION_START -> {
                // The user's own touch takes over from any input in flight.
                interruptInput()
                observe()
            }
            AccessibilityEvent.TYPE_WINDOWS_CHANGED, AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_VIEW_FOCUSED, AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED,
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> observe()
        }
    }

    fun observe() {
        if (active !== this || !::ax.isInitialized) return
        val bounds = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
        val resized = bounds != screen
        val next = runCatching { SkydiveTarget.resolve(ax) }.getOrNull()
        val keyboard = runCatching { ax.windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } }.getOrNull()
        overlays?.keyboardTop(keyboard?.let { Rect().also(it::getBoundsInScreen).top })
        if (!resized && target == next) return
        if (resized) {
            // The gesture mapper shares this Rect. Invalidate old coordinates.
            screen.set(bounds)
            w = 0
            h = 0
            peer?.resize(captureSize())
        }
        overlays?.targetChanged(next != null)
        target = next
        interruptInput()
    }

    private fun interruptInput() {
        generation = if (target == null) -1L else ++serial
        gesture?.cancel()
        peer?.interrupt()
    }

    internal fun frame(epoch: Long, stamp: Long, width: Int, height: Int): Boolean {
        if (active !== this || epoch != generation || epoch < 0) return false
        // The encoder can still hold a picture from the previous orientation.
        if ((width > height) != (screen.width() > screen.height())) return false
        if (w != 0 && (w != width || h != height)) {
            end(End.Failed("Video resolution changed"))
            return false
        }
        w = width
        h = height
        if (++frames == 1) Log.i(TAG, "First picture ${w}x$h in ${SystemClock.elapsedRealtime() - started} ms")
        return true
    }

    internal fun dispatch(method: String, p: JSONObject, done: (Boolean) -> Unit) {
        if (active !== this) return done(false)
        if (method == "drag" && p.optString("phase") == "cancel") {
            gesture?.cancel(p.optLong("gesture_id", -1))
            return done(true)
        }
        observe()
        val window = target ?: return done(false)
        if (p.optLong("input_window", -1) != generation || w == 0) return done(false)
        if (method == "press_key" || method == "type_text") overlays?.dismissGreeting()
        try {
            when (method) {
                "skydive_label" -> {
                    val text = p.getString("text")
                    caption = text
                    publish()
                    done(overlays?.announce(text) == true)
                }
                "skydive_ink" -> {
                    Log.d(TAG, "Ink: ${if (p.optBoolean("clear")) "clear" else if (p.has("text")) "text" else "${p.optJSONArray("xy")?.length()?.div(2)} points"}")
                    done(overlays?.draw(p, w, h) == true)
                }
                "type_text" -> done(SkydiveEditor.apply(ax, window, p, p.getString("text")))
                "press_key" -> done(pressKey(window, p))
                else -> gesture!!.apply(method, p, w, h, done)
            }
        } catch (_: Exception) {
            done(false)
        }
    }

    private fun pressKey(window: SkydiveTarget.Target, p: JSONObject): Boolean =
        when (p.getString("key").lowercase()) {
            "back", "esc", "escape", "browser_back", "browserback", "alt+left" ->
                ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            "spotlight" -> {
                val home = packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
                val pkg = home?.activityInfo?.packageName
                if (pkg == null) false else {
                    ax.startActivity(Intent(Intent.ACTION_ALL_APPS).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    true
                }
            }
            else -> SkydiveEditor.apply(ax, window, p, null)
        }

    /** UI-only view of service events (status and safety review). Any thread. */
    internal fun observeEvent(data: String) {
        val event = runCatching { JSONObject(data) }.getOrNull() ?: return
        val type = event.optString("type")
        if (type == "computer.commands") {
            val updates = event.optJSONArray("updates")
            val ready = (0 until (updates?.length() ?: 0)).mapNotNull { i ->
                updates?.optJSONObject(i)?.takeIf { it.optString("op") == "ready" }?.optJSONObject("command")?.optString("type")
            }
            if (ready.isNotEmpty()) Log.d(TAG, "Commands: ${ready.joinToString()}")
        } else if (type != "telemetry.frame") Log.d(TAG, "Event: $type")
        main.post {
            if (active !== this) return@post
            when (type) {
                "computer.safety.started" -> {
                    overlays?.review(true)
                    setPhase(Phase.REVIEWING)
                }
                "computer.safety.finished" -> {
                    overlays?.review(false)
                    setPhase(Phase.WORKING)
                }
                "computer.commands" -> if (phase != Phase.REVIEWING) {
                    setPhase(Phase.WORKING)
                    main.removeCallbacks(idle)
                    main.postDelayed(idle, WORKING_IDLE_MS)
                }
            }
        }
    }

    private fun steerNow(text: String) {
        peer?.steer(text.take(8192))
        overlays?.announce(getString(R.string.skydive_you_said, text))
    }

    internal fun steered(ok: Boolean, reason: String) {
        if (active !== this || ok) return
        Log.i(TAG, "Typed instruction not sent: $reason")
        Toast.makeText(this, R.string.skydive_steer_failed, Toast.LENGTH_SHORT).show()
    }

    private fun setPhase(next: Phase) {
        if (phase == next) return
        phase = next
        publish()
    }

    private fun publish() {
        if (active !== this) return
        SkydiveState.update(SkydiveState.Live(phase, voice, muted, task, startedWall, caption))
        notifyStatus()
    }

    // SkydiveOverlays.Controls
    override fun stop() = end(End.Stopped)

    override fun toggleMute() {
        if (!voice) return
        mutedState = !mutedState
        peer?.setMuted(mutedState)
        overlays?.refreshControls()
        publish()
    }

    override fun type() {
        startActivity(Intent(this, SkydiveSteerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun end(reason: End) {
        if (active !== this || ending) return
        ending = true
        active = null
        SkydiveTarget.binding = null
        generation = -1
        main.removeCallbacksAndMessages(null)
        gesture?.cancel()
        runCatching { unregisterReceiver(locked) }
        peer?.close()
        val pillShown = runCatching {
            reason == End.TimedOut && overlays?.showEndPill(getString(reason.message)) == true
        }.getOrDefault(false)
        if (!pillShown) runCatching { overlays?.close() }
        SkydiveState.ended(reason)
        SkydiveTile.refresh(this)
        SkydiveWidget.refresh(this)
        if (reason.failed && !pillShown) Toast.makeText(this, reason.describe(this), Toast.LENGTH_LONG).show()
        if (reason == End.AccessDenied || reason == End.SignInRequired) {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        val detail = (reason as? End.Failed)?.detail?.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
        Log.i(TAG, "Session ended: ${reason.javaClass.simpleName}$detail after $frames usable frames")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        end(End.Stopped)
        super.onDestroy()
    }

    private fun createChannel() {
        getSystemService(NotificationManager::class.java)!!.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.skydive_channel), NotificationManager.IMPORTANCE_LOW),
        )
    }

    private fun service(action: String, code: Int, mutable: Boolean = false) = PendingIntent.getService(
        this, code, Intent(this, SkydiveService::class.java).setAction(action),
        PendingIntent.FLAG_UPDATE_CURRENT or if (mutable) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_IMMUTABLE,
    )

    private fun notifyStatus() {
        if (active !== this) return
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification())
    }

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        val status = getString(when (phase) {
            Phase.CONNECTING -> R.string.skydive_status_connecting
            Phase.LISTENING -> if (muted) R.string.skydive_status_muted else R.string.skydive_status_listening
            Phase.WORKING -> R.string.skydive_status_working
            Phase.REVIEWING -> R.string.skydive_status_reviewing
        })
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_skydive_cursor_small)
            .setContentTitle(getString(R.string.skydive_notification_title))
            .setContentText(caption ?: status)
            .setSubText(status)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setUsesChronometer(true)
            .setWhen(startedWall)
            .addAction(Notification.Action.Builder(null, getString(R.string.skydive_stop), service(ACTION_STOP, 1)).build())
        if (voice) builder.addAction(Notification.Action.Builder(null,
            getString(if (muted) R.string.skydive_unmute else R.string.skydive_mute), service(ACTION_MUTE, 2)).build())
        val reply = RemoteInput.Builder(REMOTE_INPUT).setLabel(getString(R.string.skydive_type_hint)).build()
        builder.addAction(Notification.Action.Builder(null, getString(R.string.skydive_type),
            service(ACTION_STEER, 3, mutable = true)).addRemoteInput(reply).build())
        return builder.build()
    }
}
