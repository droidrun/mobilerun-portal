package com.mobilerun.portal.skydive

import android.accessibilityservice.AccessibilityService
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.mobilerun.portal.R
import kotlin.math.roundToInt

/**
 * Everything Skydive draws on screen: a pointer, the model's annotations, a status line and a small
 * control bar. Only the control bar takes touches, and it steps aside when the model touches under it.
 * Main thread only.
 */
@androidx.annotation.RequiresApi(android.os.Build.VERSION_CODES.R)
internal class SkydiveOverlay(
    private val service: AccessibilityService,
    private val onStop: () -> Unit,
    private val onToggleMic: () -> Unit,
    private val onType: () -> Unit,
) {
    private val wm = service.getSystemService(WindowManager::class.java)!!
    private val density = service.resources.displayMetrics.density
    private val main = Handler(Looper.getMainLooper())
    private val insets = wm.maximumWindowMetrics.windowInsets
    private val statusInset = insets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()).top
    private val navInset = insets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars()).bottom

    val annotations = Annotations(service).apply { reservedTop = statusInset.toFloat() }
    private val pointer = Pointer(service)
    private val status = TextView(service).apply {
        setTextColor(Color.WHITE)
        textSize = 13f
        maxLines = 5
        ellipsize = android.text.TextUtils.TruncateAt.END
        maxWidth = (wm.maximumWindowMetrics.bounds.width() * 0.86f).roundToInt()
        setPadding(dp(12), dp(6), dp(12), dp(6))
        background = GradientDrawable().apply {
            cornerRadius = dp(16).toFloat()
            setColor(0xE6121216.toInt())
        }
        visibility = View.GONE
    }
    // Flipping one nearly transparent pixel makes the system compose a new frame on a still screen.
    private val pixel = View(service).apply { setBackgroundColor(0x01000000) }
    private var pixelOdd = false
    private val layer = FrameLayout(service).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        addView(annotations, MATCH_PARENT, MATCH_PARENT)
        addView(pointer, MATCH_PARENT, MATCH_PARENT)
        addView(pixel, FrameLayout.LayoutParams(1, 1))
    }
    private var persistent: String? = null
    private val bannerDone = Runnable { showStatus(persistent) }
    private val bar = ControlBar(service)
    private val dock = LinearLayout(service).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        addView(status, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { bottomMargin = dp(6) })
        addView(bar, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
    }
    private var dockParams: WindowManager.LayoutParams? = null
    private val restoreDock = Runnable { setDockTouchable(true) }

    fun nudge() {
        if (layer.parent == null) return
        pixelOdd = !pixelOdd
        pixel.setBackgroundColor(if (pixelOdd) 0x02000000 else 0x01000000)
    }

    private fun dp(v: Int) = (v * density).roundToInt()

    private fun params(w: Int, h: Int, extra: Int) = WindowManager.LayoutParams(
        w, h, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or extra,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        setFitInsetsTypes(0)
    }

    fun show() {
        if (layer.parent != null) return
        wm.addView(layer, params(MATCH_PARENT, MATCH_PARENT,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON))
        val p = params(WRAP_CONTENT, WRAP_CONTENT, 0).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = navInset + dp(12)
            title = "Skydive"
        }
        wm.addView(dock, p)
        dockParams = p
    }

    /** Closed overlays never let a gesture through: the session has ended. Main thread only. */
    var closed = false
        private set

    fun close() {
        closed = true
        main.removeCallbacks(restoreDock)
        main.removeCallbacks(bannerDone)
        pointer.stop()
        if (layer.parent != null) wm.removeViewImmediate(layer)
        if (dock.parent != null) wm.removeViewImmediate(dock)
        dockParams = null
    }

    /** The standing status line, shown whenever no banner is up. */
    fun setStatus(text: String?) {
        persistent = text
        if (!main.hasCallbacks(bannerDone)) showStatus(text)
    }

    /** A message from ChatGPT, shown for a while above the controls. */
    fun banner(text: String) {
        main.removeCallbacks(bannerDone)
        showStatus(text)
        main.postDelayed(bannerDone, (6_500L + 40L * text.length).coerceAtMost(20_000L))
    }

    private fun showStatus(text: String?) {
        status.text = text
        status.visibility = if (text.isNullOrBlank()) View.GONE else View.VISIBLE
    }

    fun setMic(available: Boolean, muted: Boolean) = bar.setMic(available, muted)

    fun movePointer(x: Float, y: Float, press: Boolean = false) = pointer.moveTo(x, y, press)

    fun hidePointer() = pointer.hide()

    /** Keep the dock above the keyboard, or above the navigation bar when there is none. */
    fun keyboardTop(top: Int?) {
        val p = dockParams ?: return
        val screen = wm.maximumWindowMetrics.bounds.height()
        val lift = if (top != null && top in 1 until screen) maxOf(navInset, screen - top) else navInset
        val y = lift + dp(12)
        if (p.y == y) return
        p.y = y
        wm.updateViewLayout(dock, p)
    }

    /**
     * Touches injected by the accessibility service land on the topmost window. When one is aimed at
     * the dock, make the dock untouchable for the length of the gesture so the app below receives it.
     */
    fun clearWay(x: Float, y: Float, x2: Float = x, y2: Float = y, then: (open: Boolean) -> Unit) {
        if (closed) return then(false)
        main.removeCallbacks(restoreDock)
        if (dock.parent == null || !dock.isShown) return then(true)
        val at = IntArray(2).also(dock::getLocationOnScreen)
        val m = dp(6)
        val area = Box((at[0] - m).toFloat(), (at[1] - m).toFloat(), (at[0] + dock.width + m).toFloat(), (at[1] + dock.height + m).toFloat())
        if (!Geometry.pathEntersBox(floatArrayOf(x, y, x2, y2), 0f, area)) return then(true)
        setDockTouchable(false)
        main.postDelayed({ then(!closed) }, 50)
    }

    fun gestureDone() {
        main.removeCallbacks(restoreDock)
        main.postDelayed(restoreDock, 500)
    }

    private fun setDockTouchable(touchable: Boolean) {
        val p = dockParams ?: return
        val flag = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        val next = if (touchable) p.flags and flag.inv() else p.flags or flag
        if (next != p.flags) {
            p.flags = next
            wm.updateViewLayout(dock, p)
        }
        dock.animate().alpha(if (touchable) 1f else 0.3f).setDuration(120).start()
    }

    /** An arrow pointer that glides to each target and rings on press. */
    private class Pointer(context: Context) : View(context) {
        private val d = context.resources.displayMetrics.density
        private var x = -1f
        private var y = -1f
        private var ring = 0f
        private var visible = false
        private var glide: ValueAnimator? = null
        private var pulse: ValueAnimator? = null
        private val arrow = Path().apply {
            moveTo(0f, 0f)
            lineTo(0f, 22f)
            lineTo(6f, 17f)
            lineTo(10.5f, 26f)
            lineTo(14f, 24.3f)
            lineTo(9.6f, 15.5f)
            lineTo(17f, 15.5f)
            close()
        }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
            strokeWidth = 1.6f
            color = 0xFF111111.toInt()
        }
        private val ripple = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3 * d
            color = 0xFF3D7BFF.toInt()
        }

        fun moveTo(tx: Float, ty: Float, press: Boolean) {
            glide?.cancel()
            if (!visible || x < 0) {
                x = tx
                y = ty
                visible = true
                if (press) ring() else invalidate()
                return
            }
            val sx = x
            val sy = y
            glide = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 140
                interpolator = DecelerateInterpolator()
                addUpdateListener {
                    val f = it.animatedValue as Float
                    x = sx + (tx - sx) * f
                    y = sy + (ty - sy) * f
                    invalidate()
                }
                if (press) addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) = ring()
                })
                start()
            }
        }

        private fun ring() {
            pulse?.cancel()
            pulse = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 380
                addUpdateListener {
                    ring = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        fun hide() {
            visible = false
            invalidate()
        }

        fun stop() {
            glide?.cancel()
            pulse?.cancel()
        }

        override fun onDraw(canvas: Canvas) {
            if (!visible) return
            if (ring in 0.001f..0.999f) {
                ripple.alpha = ((1f - ring) * 255).toInt()
                canvas.drawCircle(x, y, (6 + 22 * ring) * d, ripple)
            }
            canvas.save()
            canvas.translate(x, y)
            canvas.scale(d * 1.15f, d * 1.15f)
            canvas.drawPath(arrow, fill)
            canvas.drawPath(arrow, outline)
            canvas.restore()
        }
    }

    private inner class ControlBar(context: Context) : LinearLayout(context) {
        private val mic = Glyph(context, Glyph.MIC) { onToggleMic() }
        private val keys = Glyph(context, Glyph.KEYBOARD) { onType() }
        private val stop = Glyph(context, Glyph.STOP) { onStop() }

        init {
            orientation = HORIZONTAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = dp(30).toFloat()
                setColor(0xF2121216.toInt())
                setStroke(dp(1), 0x33FFFFFF)
            }
            elevation = dp(8).toFloat()
            for (g in listOf(mic, keys, stop)) addView(g, LayoutParams(dp(46), dp(46)).apply { setMargins(dp(3), 0, dp(3), 0) })
            mic.contentDescription = context.getString(R.string.skydive_mute)
            keys.contentDescription = context.getString(R.string.skydive_type)
            stop.contentDescription = context.getString(R.string.skydive_stop)
        }

        fun setMic(available: Boolean, muted: Boolean) {
            mic.visibility = if (available) View.VISIBLE else View.GONE
            mic.shape = if (muted) Glyph.MIC_OFF else Glyph.MIC
            mic.contentDescription = context.getString(if (muted) R.string.skydive_unmute else R.string.skydive_mute)
            mic.invalidate()
        }
    }

    /** A round button that paints its own symbol. */
    private class Glyph(context: Context, var shape: Int, click: () -> Unit) : View(context) {
        companion object {
            const val MIC = 0
            const val MIC_OFF = 1
            const val KEYBOARD = 2
            const val STOP = 3
        }

        private val d = context.resources.displayMetrics.density
        private val disc = Paint(Paint.ANTI_ALIAS_FLAG)
        private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = 2.2f * d
        }
        private val r = RectF()

        init {
            isClickable = true
            isFocusable = true
            setOnClickListener { click() }
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            disc.color = if (shape == STOP) 0xFFE5484D.toInt() else 0x26FFFFFF
            canvas.drawCircle(cx, cy, minOf(cx, cy), disc)
            when (shape) {
                MIC, MIC_OFF -> {
                    ink.style = Paint.Style.FILL
                    r.set(cx - 4 * d, cy - 10 * d, cx + 4 * d, cy + 3 * d)
                    canvas.drawRoundRect(r, 4 * d, 4 * d, ink)
                    ink.style = Paint.Style.STROKE
                    r.set(cx - 7.5f * d, cy - 6 * d, cx + 7.5f * d, cy + 6.5f * d)
                    canvas.drawArc(r, 0f, 180f, false, ink)
                    canvas.drawLine(cx, cy + 6.5f * d, cx, cy + 10 * d, ink)
                    if (shape == MIC_OFF) canvas.drawLine(cx - 9 * d, cy - 10 * d, cx + 9 * d, cy + 10 * d, ink)
                }
                KEYBOARD -> {
                    ink.style = Paint.Style.STROKE
                    r.set(cx - 11 * d, cy - 7 * d, cx + 11 * d, cy + 7 * d)
                    canvas.drawRoundRect(r, 3 * d, 3 * d, ink)
                    ink.style = Paint.Style.FILL
                    for (row in 0..1) for (col in 0..3) {
                        canvas.drawCircle(cx - 6.3f * d + col * 4.2f * d, cy - 2.5f * d + row * 4 * d, 1.1f * d, ink)
                    }
                    canvas.drawLine(cx - 5 * d, cy + 4.3f * d, cx + 5 * d, cy + 4.3f * d, ink.apply { style = Paint.Style.STROKE })
                }
                STOP -> {
                    ink.style = Paint.Style.FILL
                    r.set(cx - 6 * d, cy - 6 * d, cx + 6 * d, cy + 6 * d)
                    canvas.drawRoundRect(r, 2 * d, 2 * d, ink)
                }
            }
        }
    }
}
