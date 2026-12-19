package com.mobilerun.portal.skydive

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import androidx.annotation.RequiresApi
import com.mobilerun.portal.BuildConfig
import com.mobilerun.portal.R
import com.mobilerun.portal.service.MobilerunAccessibilityService
import com.mobilerun.portal.ui.MainActivity
import org.json.JSONObject

/** Runs one Skydive session: sign-in token, WebRTC link, the session engine and the on-screen overlay. */
@RequiresApi(Build.VERSION_CODES.R)
class SkydiveService : Service() {
    companion object {
        private const val TAG = "SkydiveService"
        private const val CHANNEL = "skydive"
        private const val NOTIFICATION_ID = 7301
        private const val ACTION_START = "com.mobilerun.portal.skydive.START"
        private const val ACTION_STOP = "com.mobilerun.portal.skydive.STOP"
        private const val ACTION_SAY = "com.mobilerun.portal.skydive.SAY"
        private const val EXTRA_PROJECTION = "projection"
        private const val EXTRA_TEXT = "text"
        private const val MAX_SESSION_MS = 30 * 60_000L
        private val HEADSETS = setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_HEARING_AID,
        )

        @Volatile private var current: SkydiveService? = null

        fun start(context: Context, projection: Intent) {
            context.startForegroundService(Intent(context, SkydiveService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_PROJECTION, projection))
        }

        fun stop(context: Context) {
            if (current == null) return SkydiveState.set(SkydiveState.Phase.Idle)
            context.startService(Intent(context, SkydiveService::class.java).setAction(ACTION_STOP))
        }

        fun say(context: Context, text: String) {
            if (current == null) return
            context.startService(Intent(context, SkydiveService::class.java).setAction(ACTION_SAY).putExtra(EXTRA_TEXT, text))
        }

        /** Portal's accessibility service went away: nothing can be controlled any more. */
        fun accessibilityLost() {
            current?.let { s -> s.worker.post { s.finish(s.getString(R.string.skydive_error_accessibility), false, userStop = false) } }
        }
    }

    private val thread = HandlerThread("Skydive").apply { start() }
    private val worker = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    private val pictures = Pictures()
    private var peer: SkydivePeer? = null
    @Volatile private var session: SkydiveSession? = null
    private var overlay: SkydiveOverlay? = null
    private var a11y: AccessibilityService? = null
    private var muted = false
    private var voice: SkydiveVoice? = null
    private var speaking = false
    private var onSpeaker = false
    @Volatile private var finished = false
    @Volatile private var cancelled = false
    @Volatile private var destroyed = false
    private var started = false
    private var wobble: Runnable? = null
    private var pictureW = 0
    private var pictureH = 0
    private var foregroundPkg: String? = null
    private var lastNudgeNs = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                if (!started) stopSelf()
                cancelled = true
                if (started && session == null) abandonSetup()
                worker.post { finish(null, false, userStop = true) }
            }
            ACTION_SAY -> {
                val text = intent.getStringExtra(EXTRA_TEXT).orEmpty()
                worker.post {
                    if (session?.say(text) != true) main.post { Toast.makeText(this, R.string.skydive_say_busy, Toast.LENGTH_SHORT).show() }
                }
            }
            ACTION_START -> begin(intent)
        }
        return START_NOT_STICKY
    }

    private fun begin(intent: Intent) {
        if (started) {
            // The previous session is still shutting down: keep the foreground promise, then ask again once it has gone.
            if (finished || cancelled) {
                goForeground()
                main.postDelayed({ startForegroundService(intent) }, 400)
            }
            return
        }
        started = true
        current = this
        goForeground()
        SkydiveState.set(SkydiveState.Phase.Connecting)
        val projection = intent.getParcelableExtra<Intent>(EXTRA_PROJECTION)
        val service = MobilerunAccessibilityService.getInstance()
        if (projection == null || service == null) {
            worker.post { finish(getString(R.string.skydive_error_accessibility), false, userStop = false) }
            return
        }
        a11y = service
        val view = SkydiveOverlay(service, onStop = { stop(this) }, onToggleMic = ::toggleMic, onType = ::openSay)
        overlay = view
        view.show()
        view.setStatus(getString(R.string.skydive_connecting))
        view.setMic(true, muted)
        worker.post { connect(service, view, projection) }
    }

    private fun goForeground() = startForeground(NOTIFICATION_ID, notification(getString(R.string.skydive_connecting)),
        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)

    /** Stop while connecting: the worker may be waiting on the network, so let go of the screen right away. */
    private fun abandonSetup() {
        Signaling.cancel()
        overlay?.close()
        overlay = null
        SkydiveState.set(SkydiveState.Phase.Idle)
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun connect(service: AccessibilityService, view: SkydiveOverlay, projection: Intent) {
        try {
            var token = ChatGptAccount.accessToken(this)
            if (SkydiveState.speakReplies(this)) PhononModel.fetch(this)
            voice = SkydiveVoice(this) { on -> worker.post { speaking = on; applyMic() } }
            val link = SkydivePeer(this, true, projection, pictures, peerEvents)
            peer = link
            val offer = link.offer()
            if (cancelled) return
            val effort = SkydiveState.effort(this)
            val ua = "MobilerunPortal/${BuildConfig.VERSION_NAME} (Android ${Build.VERSION.RELEASE})"
            val answer = try {
                Signaling.open(token.access, offer, effort, ua)
            } catch (e: Signaling.Refused) {
                if (!e.unauthorized) throw e
                token = ChatGptAccount.accessToken(this, force = true)
                Signaling.open(token.access, offer, effort, ua)
            }
            if (cancelled) return
            link.answer(answer.sdp)
            val s = SkydiveSession(true, answer.sessionId, pictures, DeviceHands(service, view, worker), sessionLink)
            session = s
            s.start(null)
        } catch (e: Exception) {
            when {
                cancelled -> finish(null, false, userStop = true)
                e is Signaling.Refused -> finish(e.message, e.accessDenied, userStop = false)
                e is ChatGptAccount.SignInError -> finish(e.message, false, userStop = false)
                else -> {
                    Log.w(TAG, "Couldn't start", e)
                    finish(e.message ?: getString(R.string.skydive_error_generic), false, userStop = false)
                }
            }
        }
    }

    private val sessionLink = object : Link {
        override fun send(message: JSONObject): Boolean {
            val ok = peer?.send(message.toString()) == true
            if (!ok && !finished) worker.post { finish(getString(R.string.skydive_error_connection), false, userStop = false) }
            return ok
        }

        override fun activated() {
            useSpeaker()
            val service = a11y ?: return
            Log.i(TAG, "Session live")
            val size = service.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
            val (w, h) = SkydivePeer.pictureSize(size.width(), size.height())
            pictureW = w
            pictureH = h
            if (service.rootInActiveWindow?.packageName == packageName) service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            peer?.startCapture(w, h)
            applyMic()
            SkydiveState.set(SkydiveState.Phase.Live(muted))
            update(getString(if (muted) R.string.skydive_muted else R.string.skydive_listening))
            worker.post(watch)
            worker.postDelayed({ finish(getString(R.string.skydive_error_time_limit), false, userStop = false) }, MAX_SESSION_MS)
        }

        override fun ended(message: String?, accessDenied: Boolean) {
            worker.post { finish(message, accessDenied, userStop = false) }
        }

        override fun nowNs() = System.nanoTime()

        override fun after(ms: Long, block: () -> Unit): () -> Unit {
            val r = Runnable(block)
            worker.postDelayed(r, ms)
            return { worker.removeCallbacks(r) }
        }

        override fun log(line: String) {
            Log.d(TAG, line)
        }

        override fun reply(text: String) {
            if (SkydiveState.speakReplies(this@SkydiveService)) voice?.say(text)
        }

        override fun answering(typed: Boolean) {
            // With the microphone paused the user can't speak over a reply, so a quiet spell means nothing.
            if (typed || SkydiveState.keepListening(this@SkydiveService)) voice?.hush()
        }

        override fun wantFrame() {
            lastNudgeNs = System.nanoTime()
            main.post { overlay?.nudge() }
        }
    }

    private val peerEvents = object : SkydivePeer.Events {
        override fun onMessage(text: String) {
            worker.post { session?.onMessage(text) }
        }

        override fun onLinkLost(reason: String) {
            worker.post {
                Log.w(TAG, reason)
                finish(getString(R.string.skydive_error_connection), false, userStop = false)
            }
        }

        override fun onLinkWobble(down: Boolean) {
            worker.post {
                wobble?.let(worker::removeCallbacks)
                wobble = null
                if (down) {
                    val r = Runnable { finish(getString(R.string.skydive_error_connection), false, userStop = false) }
                    wobble = r
                    worker.postDelayed(r, 8_000)
                }
            }
        }

        override fun onCaptureStopped() {
            worker.post { finish(getString(R.string.skydive_error_share_stopped), false, userStop = false) }
        }
    }

    /** Keeps fresh pictures coming, follows the keyboard, rotation and app switches. */
    private val watch = object : Runnable {
        override fun run() {
            if (finished) return
            val service = a11y ?: return
            val s = session ?: return
            val now = System.nanoTime()
            val p = peer
            if (p != null) {
                val quiet = now - p.lastFrameNs > 450_000_000L
                val owed = !pictures.hasFresh() && now - pictures.freshAfter > 80_000_000L
                if ((quiet || owed) && now - lastNudgeNs > 140_000_000L) {
                    lastNudgeNs = now
                    main.post { overlay?.nudge() }
                }
            }
            val size = service.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
            val (w, h) = SkydivePeer.pictureSize(size.width(), size.height())
            if (w != pictureW || h != pictureH) {
                pictureW = w
                pictureH = h
                p?.resize(w, h)
                s.windowChanged()
            }
            val windows = runCatching { service.windows }.getOrDefault(emptyList())
            val ime = windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            val keyboardTop = ime?.let { android.graphics.Rect().also(it::getBoundsInScreen).top }
            main.post { overlay?.keyboardTop(keyboardTop) }
            val pkg = windows.firstOrNull { it.isActive && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }?.root?.packageName?.toString()
            if (pkg != null && pkg != packageName) {
                if (foregroundPkg != null && pkg != foregroundPkg) s.windowChanged()
                foregroundPkg = pkg
            }
            worker.postDelayed(this, 150)
        }
    }

    private fun toggleMic() {
        worker.post {
            muted = !muted
            applyMic()
            if (SkydiveState.phase is SkydiveState.Phase.Live) {
                SkydiveState.set(SkydiveState.Phase.Live(muted))
                update(getString(if (muted) R.string.skydive_muted else R.string.skydive_listening))
            }
            main.post { overlay?.setMic(true, muted) }
        }
    }

    /** Voice chat plays through the earpiece by default: use the loudspeaker, unless a headset is there. */
    private fun useSpeaker() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val audio = getSystemService(AudioManager::class.java) ?: return
        val devices = audio.availableCommunicationDevices
        if (audio.communicationDevice?.type != AudioDeviceInfo.TYPE_BUILTIN_EARPIECE || devices.any { it.type in HEADSETS }) return
        val speaker = devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER } ?: return
        onSpeaker = audio.setCommunicationDevice(speaker)
    }

    /** The microphone rests while a reply is read aloud if the user chose to pause it. */
    private fun applyMic() {
        val on = !muted && !(speaking && !SkydiveState.keepListening(this))
        peer?.setMicOn(on)
        Log.d(TAG, "Mic ${if (on) "on" else "off"}${if (speaking) " (speaking)" else ""}")
    }

    private fun openSay() {
        startActivity(Intent(this, SkydiveSayActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION))
    }

    private fun update(status: String) {
        main.post { overlay?.setStatus(status) }
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification(status))
    }

    /** Ends the session once; safe from any path. Runs on the worker thread. */
    private fun finish(message: String?, accessDenied: Boolean, userStop: Boolean) {
        if (finished) return
        finished = true
        worker.removeCallbacksAndMessages(null)
        // That may have dropped onDestroy's quit: the thread must still end.
        if (destroyed) thread.quitSafely()
        if (userStop) session?.stop() else session?.end(null, false)
        voice?.close()
        voice = null
        if (onSpeaker && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) getSystemService(AudioManager::class.java)?.clearCommunicationDevice()
        onSpeaker = false
        peer?.close()
        peer = null
        session = null
        main.post {
            overlay?.close()
            overlay = null
            SkydiveState.set(if (message == null) SkydiveState.Phase.Idle else SkydiveState.Phase.Ended(message, accessDenied))
            if (message != null && !userStop) Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        destroyed = true
        worker.post {
            if (!finished) finish(null, false, userStop = true)
            thread.quitSafely()
        }
        if (current === this) current = null
        super.onDestroy()
    }

    private fun notification(text: String): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager?.getNotificationChannel(CHANNEL) == null) {
            manager?.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.skydive_channel), NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, SkydiveService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_skydive)
            .setContentTitle(getString(R.string.skydive_notification_title))
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.skydive_stop), stop).build())
            .build()
    }
}
