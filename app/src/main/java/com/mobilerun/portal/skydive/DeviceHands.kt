package com.mobilerun.portal.skydive

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.ViewConfiguration
import android.view.WindowManager
import androidx.annotation.RequiresApi
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.hypot

/**
 * [Device] on a real phone: gestures through the accessibility service, text through [Typist],
 * drawing through [SkydiveOverlay]. Called on the session thread; results are posted back there.
 */
@RequiresApi(Build.VERSION_CODES.R)
internal class DeviceHands(
    private val service: AccessibilityService,
    private val overlay: SkydiveOverlay,
    private val session: Handler,
) : Device {
    private val main = Handler(Looper.getMainLooper())
    private val typist = Typist(service)
    private val wm = service.getSystemService(WindowManager::class.java)!!
    private val keyguard = service.getSystemService(KeyguardManager::class.java)
    private val slop = ViewConfiguration.get(service).scaledTouchSlop.toFloat()
    private var stroke: GestureDescription.StrokeDescription? = null
    private var strokeX = 0f
    private var strokeY = 0f

    override val width get() = wm.maximumWindowMetrics.bounds.width()
    override val height get() = wm.maximumWindowMetrics.bounds.height()

    private val turn = AtomicInteger()
    private fun back(done: (Outcome) -> Unit): (Outcome) -> Unit = { o -> session.post { done(o) } }

    private fun clampX(x: Float) = x.coerceIn(0f, width - 1f)
    private fun clampY(y: Float) = y.coerceIn(0f, height - 1f)

    /** Never act on Portal itself, permission or install screens, or a locked phone. */
    override fun canControl(): Boolean {
        if (keyguard?.isKeyguardLocked == true) return false
        val pkg = service.rootInActiveWindow?.packageName?.toString() ?: return true
        return pkg !in BLOCKED
    }

    override fun pointer(x: Float, y: Float, press: Boolean) {
        main.post { overlay.movePointer(x, y, press) }
    }

    override fun hidePointer() {
        main.post { overlay.hidePointer() }
    }

    override fun interrupted() {
        turn.incrementAndGet()
    }

    /**
     * Gestures reach the screen a little later, on the main thread. By then the turn may have moved on or a
     * protected screen opened: refuse them then, except a lift that ends a touch already down.
     */
    private fun dispatch(gesture: GestureDescription, path: FloatArray, lifting: Boolean = false, done: (Outcome) -> Unit) =
        inject(gesture, path, lifting, back(done))

    /** Like [dispatch], but [reply] runs on the main thread, which outlives the session worker. */
    private fun inject(gesture: GestureDescription, path: FloatArray, lifting: Boolean, reply: (Outcome) -> Unit) {
        val at = turn.get()
        main.post {
            overlay.clearWay(path[0], path[1], path[path.size - 2], path[path.size - 1]) { open ->
                // A lift still goes through after Stop: it only releases a touch that is already down.
                if (!open && !lifting) return@clearWay reply(Outcome.REFUSED)
                if (!lifting && (turn.get() != at || !canControl())) {
                    overlay.gestureDone()
                    return@clearWay reply(Outcome.REFUSED)
                }
                val ok = service.dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(g: GestureDescription) {
                        overlay.gestureDone()
                        reply(Outcome.DONE)
                    }

                    override fun onCancelled(g: GestureDescription) {
                        overlay.gestureDone()
                        reply(Outcome.REFUSED)
                    }
                }, main)
                if (!ok) {
                    overlay.gestureDone()
                    reply(Outcome.REFUSED)
                }
            }
        }
    }

    /** Ends exactly at (x2, y2): a continued stroke must start where the previous one ended. */
    private fun line(x1: Float, y1: Float, x2: Float, y2: Float) = Path().apply {
        moveTo(x1, y1)
        if (x1 != x2 || y1 != y2) lineTo(x2, y2)
    }

    override fun tap(x: Float, y: Float, holdMs: Long, done: (Outcome) -> Unit) {
        val cx = clampX(x)
        val cy = clampY(y)
        val s = GestureDescription.StrokeDescription(Path().apply { moveTo(cx, cy) }, 0, holdMs)
        dispatch(GestureDescription.Builder().addStroke(s).build(), floatArrayOf(cx, cy), done = done)
    }

    override fun touchDown(x: Float, y: Float, done: (Outcome) -> Unit) {
        val cx = clampX(x)
        val cy = clampY(y)
        val s = GestureDescription.StrokeDescription(line(cx, cy, cx, cy), 0, 40, true)
        stroke = s
        strokeX = cx
        strokeY = cy
        dispatch(GestureDescription.Builder().addStroke(s).build(), floatArrayOf(cx, cy), done = done)
    }

    override fun touchMove(x: Float, y: Float, done: (Outcome) -> Unit) {
        val previous = stroke ?: return done(Outcome.INVALID)
        val cx = clampX(x)
        val cy = clampY(y)
        val ms = (hypot(cx - strokeX, cy - strokeY) / 3f).toLong().coerceIn(32, 400)
        val s = previous.continueStroke(line(strokeX, strokeY, cx, cy), 0, ms, true)
        val from = floatArrayOf(strokeX, strokeY, cx, cy)
        stroke = s
        strokeX = cx
        strokeY = cy
        dispatch(GestureDescription.Builder().addStroke(s).build(), from, done = done)
    }

    override fun touchUp(done: (Outcome) -> Unit) {
        val previous = stroke ?: return done(Outcome.REFUSED)
        stroke = null
        val s = previous.continueStroke(line(strokeX, strokeY, strokeX, strokeY), 0, 20, false)
        dispatch(GestureDescription.Builder().addStroke(s).build(), floatArrayOf(strokeX, strokeY), lifting = true, done = done)
    }

    /** Lets go of the drag in progress, if any; its lift runs on the main thread, so shutdown can't drop it. */
    override fun touchCancel() {
        if (stroke != null) touchUp { }
    }

    /** A swipe that stops before lifting, so content moves by the distance instead of flinging. */
    override fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, done: (Outcome) -> Unit) {
        // Keep clear of the edges, where swipes become system gestures.
        val top = height * 0.06f
        val bottom = height * 0.92f
        val left = width * 0.04f
        val right = width * 0.96f
        var sx = x1
        var sy = y1
        var ex = x2
        var ey = y2
        fun shift(lo: Float, hi: Float, a: Float, b: Float): Float = when {
            minOf(a, b) < lo -> lo - minOf(a, b)
            maxOf(a, b) > hi -> hi - maxOf(a, b)
            else -> 0f
        }
        val shiftY = shift(top, bottom, sy, ey)
        val shiftX = shift(left, right, sx, ex)
        sy += shiftY; ey += shiftY; sx += shiftX; ex += shiftX
        // The first touch slop of movement starts the scroll without moving content.
        val length = hypot(ex - sx, ey - sy)
        if (length > 0) {
            val extra = slop / length
            sx -= (ex - sx) * extra
            sy -= (ey - sy) * extra
            sx = sx.coerceIn(left, right)
            sy = sy.coerceIn(top, bottom)
        }
        val ms = (hypot(ex - sx, ey - sy) / 2.5f).toLong().coerceIn(180, 600)
        val move = GestureDescription.StrokeDescription(line(sx, sy, ex, ey), 0, ms, true)
        val settle = move.continueStroke(line(ex, ey, ex, ey), 0, 160, false)
        val reply = back(done)
        val path = floatArrayOf(sx, sy, ex, ey)
        // The lift is chained on the main thread, so it still happens if the session ends mid-swipe.
        inject(GestureDescription.Builder().addStroke(move).build(), path, lifting = false) { outcome ->
            if (outcome != Outcome.DONE) return@inject reply(outcome)
            inject(GestureDescription.Builder().addStroke(settle).build(), floatArrayOf(ex, ey), lifting = true, reply)
        }
    }

    /** Checked on the main thread right before typing: same turn, overlay up, and a screen we may act on. */
    private fun mayAct(at: Int) = !overlay.closed && turn.get() == at && canControl()

    override fun type(text: String, done: (Outcome) -> Unit) {
        val at = turn.get()
        main.post {
            val o = if (!mayAct(at)) Outcome.REFUSED else runCatching { typist.type(text) }.getOrDefault(Outcome.REFUSED)
            session.post { done(o) }
        }
    }

    override fun key(chord: KeyChord, done: (Outcome) -> Unit) {
        val at = turn.get()
        main.post {
            val o = if (!mayAct(at)) Outcome.REFUSED else runCatching { typist.key(chord) }.getOrDefault(Outcome.REFUSED)
            // Let the app apply the key before the next picture counts as fresh.
            session.postDelayed({ done(o) }, if (o == Outcome.DONE) 30 else 0)
        }
    }

    override fun stroke(points: FloatArray, color: Int, width: Float) {
        main.post { overlay.annotations.stroke(points, color, width) }
    }

    override fun note(text: String, x: Float, y: Float, color: Int, size: Float) {
        main.post { overlay.annotations.note(text, x, y, color, size) }
    }

    override fun erase(points: FloatArray, width: Float) {
        main.post { overlay.annotations.erase(points, width) }
    }

    override fun clearInk() {
        main.post { overlay.annotations.clear() }
    }

    override fun banner(text: String) {
        main.post { overlay.banner(text) }
    }

    companion object {
        val BLOCKED = setOf(
            "com.mobilerun.portal",
            "com.android.permissioncontroller", "com.google.android.permissioncontroller",
            "com.android.packageinstaller", "com.google.android.packageinstaller",
        )
    }
}
