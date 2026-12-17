package com.mobilerun.portal.skydive

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
import android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
import android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
import android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
import android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
import android.view.WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.RequiresApi
import com.mobilerun.portal.R
import org.json.JSONObject
import kotlin.math.roundToInt

/** Cursor, ink, captions and the control bar. Only the control bar takes touches. */
@RequiresApi(Build.VERSION_CODES.R)
internal class SkydiveOverlays(
    private val ax: AccessibilityService,
    announcementMs: Long,
    private val controls: Controls,
) : AutoCloseable {
    interface Controls {
        val voice: Boolean
        val muted: Boolean
        fun stop()
        fun toggleMute()
        fun type()
    }

    private val wm = ax.getSystemService(WindowManager::class.java)!!
    private fun dp(v: Int) = (v * ax.resources.displayMetrics.density).roundToInt()
    private fun layout(w: Int, h: Int, flags: Int) = WindowManager.LayoutParams(
        w, h, TYPE_ACCESSIBILITY_OVERLAY, FLAG_NOT_FOCUSABLE or FLAG_LAYOUT_IN_SCREEN or flags, PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        setFitInsetsTypes(0)
        layoutInDisplayCutoutMode = LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }
    private val insets = wm.maximumWindowMetrics.windowInsets
    private val topInset = insets.getInsetsIgnoringVisibility(
        WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout(),
    ).top
    private val bottomInset = insets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars()).bottom
    private val banner = SkydiveAnnouncement(ax, announcementMs)
    private val ink = SkydiveInk(ax)
    private val pointer = SkydivePointer(ax)
    private val layer = FrameLayout(ax).apply {
        clipChildren = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        addView(ink, MATCH_PARENT, MATCH_PARENT)
        addView(pointer, MATCH_PARENT, MATCH_PARENT)
        addView(banner, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            .apply { setMargins(dp(16), topInset + dp(8), dp(16), dp(48)) })
    }
    private var reviewing = false
    private val bar = ControlBar(ax)
    private val main = Handler(Looper.getMainLooper())
    private var passing = false
    private val restoreBar = Runnable { setBarTouchable(true) }

    init {
        pointer.connecting()
        wm.addView(layer, layout(MATCH_PARENT, MATCH_PARENT, FLAG_NOT_TOUCHABLE or FLAG_KEEP_SCREEN_ON))
        wm.addView(bar, layout(WRAP_CONTENT, WRAP_CONTENT, 0).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = bottomInset + dp(12)
            title = "Skydive controls"
        })
        bar.render()
    }

    fun connected(voice: Boolean) {
        if (voice) pointer.greet() else pointer.finishConnecting()
        bar.render()
    }

    fun refreshControls() = bar.render()

    // Injected touches reach the topmost window. Let those aimed at the bar through to the app below.
    fun clearPath(bounds: RectF, then: () -> Unit) {
        main.removeCallbacks(restoreBar)
        if (bar.parent == null || passing || !bar.isShown) return then()
        val at = IntArray(2).also(bar::getLocationOnScreen)
        val margin = dp(8)
        val area = RectF((at[0] - margin).toFloat(), (at[1] - margin).toFloat(),
            (at[0] + bar.width + margin).toFloat(), (at[1] + bar.height + margin).toFloat())
        if (!RectF.intersects(area, bounds) && !area.contains(bounds.left, bounds.top)) return then()
        setBarTouchable(false)
        main.postDelayed(then, 64)
    }

    fun gestureFinished() {
        if (!passing) return
        main.removeCallbacks(restoreBar)
        main.postDelayed(restoreBar, 600)
    }

    private fun setBarTouchable(touchable: Boolean) {
        if (bar.parent == null) return
        passing = !touchable
        val params = bar.layoutParams as WindowManager.LayoutParams
        params.flags = if (touchable) params.flags and FLAG_NOT_TOUCHABLE.inv() else params.flags or FLAG_NOT_TOUCHABLE
        wm.updateViewLayout(bar, params)
        bar.animate().alpha(if (touchable) 1f else 0.35f).setDuration(120).start()
    }

    // Sit above the keyboard so neither covers the other.
    fun keyboardTop(top: Int?) {
        if (bar.parent == null) return
        val params = bar.layoutParams as WindowManager.LayoutParams
        val height = wm.maximumWindowMetrics.bounds.height()
        val y = (if (top != null && top in 1 until height) maxOf(bottomInset, height - top) else bottomInset) + dp(12)
        if (params.y == y) return
        params.y = y
        wm.updateViewLayout(bar, params)
    }

    fun dismissGreeting() = pointer.dismissGreeting()

    fun announce(value: String) = banner.show(value).also { if (it) pointer.dismissGreeting() }

    // Shown while the service reviews a sensitive step before running it.
    fun review(active: Boolean) {
        if (reviewing == active) return
        reviewing = active
        if (active) banner.show(ax.getString(R.string.skydive_reviewing), persistent = true) else banner.dismiss()
    }

    fun draw(params: JSONObject, width: Int, height: Int): Boolean {
        if (!layer.isAttachedToWindow) return false
        if (params.optBoolean("clear")) {
            ink.clear()
            return true
        }
        return ink.add(params, width, height).also { if (it) pointer.dismissGreeting() }
    }

    fun point(x: Float, y: Float, press: Boolean, travelMs: Long = 100) = pointer.point(x, y, press, travelMs)

    fun targetChanged(available: Boolean) {
        ink.clear()
        pointer.targetChanged(available)
        if (!reviewing) banner.dismiss()
    }

    /** A short non-interactive notice that outlives the session. */
    fun showEndPill(message: String): Boolean {
        if (layer.parent == null) return false
        close()
        val notice = TextView(ax).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            background = GradientDrawable().apply {
                setColor(0xff101014.toInt())
                cornerRadius = dp(32).toFloat()
                setStroke(maxOf(1, dp(1) - 1), 0x55ffffff)
            }
            text = message
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(Color.WHITE)
            includeFontPadding = false
            gravity = Gravity.CENTER
            setPadding(dp(17), dp(8), dp(17), dp(8))
            minimumHeight = dp(36)
        }
        wm.addView(notice, layout(WRAP_CONTENT, WRAP_CONTENT, FLAG_NOT_TOUCHABLE).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = topInset + dp(6)
            title = "Skydive session end"
        })
        notice.postDelayed({ if (notice.parent != null) wm.removeViewImmediate(notice) }, 5_000L)
        return true
    }

    override fun close() {
        main.removeCallbacks(restoreBar)
        targetChanged(false)
        banner.dismiss()
        if (layer.parent != null) wm.removeViewImmediate(layer)
        if (bar.parent != null) wm.removeViewImmediate(bar)
    }

    private inner class ControlBar(context: Context) : LinearLayout(context) {
        private val mic = button(R.drawable.ic_skydive_mic, R.string.skydive_mute) { controls.toggleMute() }
        private val keyboard = button(R.drawable.ic_skydive_keyboard, R.string.skydive_type) { controls.type() }
        private val stop = button(R.drawable.ic_skydive_stop, R.string.skydive_stop) { controls.stop() }

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = GradientDrawable().apply {
                setColor(0xf0101014.toInt())
                cornerRadius = dp(28).toFloat()
                setStroke(maxOf(1, dp(1) - 1), 0x33ffffff)
            }
            elevation = dp(6).toFloat()
            addView(mic)
            addView(keyboard)
            addView(stop)
        }

        private fun button(icon: Int, label: Int, action: () -> Unit) = ImageButton(context).apply {
            setImageResource(icon)
            contentDescription = context.getString(label)
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x1fffffff)
            }
            layoutParams = LayoutParams(dp(44), dp(44)).apply { setMargins(dp(3), 0, dp(3), 0) }
            setOnClickListener { action() }
        }

        fun render() {
            mic.visibility = if (controls.voice) View.VISIBLE else View.GONE
            mic.setImageResource(if (controls.muted) R.drawable.ic_skydive_mic_off else R.drawable.ic_skydive_mic)
            mic.contentDescription = ax.getString(if (controls.muted) R.string.skydive_unmute else R.string.skydive_mute)
            (stop.background as GradientDrawable).setColor(0xffe5484d.toInt())
        }
    }
}
