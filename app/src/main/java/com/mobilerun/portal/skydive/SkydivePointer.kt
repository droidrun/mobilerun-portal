package com.mobilerun.portal.skydive

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import com.mobilerun.portal.R
import kotlin.math.roundToInt

/** The cursor tip, pulse and injected touch all share the same screen coordinate.
 * Only the images move. Gesture delivery never waits for an animation. */
internal class SkydivePointer(context: Context) : FrameLayout(context) {
    private val d = resources.displayMetrics.density
    private val glide = PathInterpolator(.2f, 0f, .15f, 1f)
    private val ink = 0xff161522.toInt()
    // A visual position only. Input authorization and gesture coordinates belong to the current window.
    private var destination: PointF? = null
    private var available = false
    private var greeting: SkydiveAnnouncement? = null
    private var greetingPending = false
    private var connecting = false
    // The rounded tip of the rendered cursor is at (4, 4) inside its 44 dp box.
    private val cursor = ImageView(context).apply {
        setImageResource(R.drawable.skydive_cursor)
        setLayerType(LAYER_TYPE_SOFTWARE, Paint().apply {
            setShadowLayer(2.5f*d, 0f, 1f*d, 0xbd10142c.toInt())
        })
    }
    // Animate only rotation, around the tip. Gliding and pressing own translation and scale.
    private val idle = CursorIdle()
    private val rocking = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = CursorIdle.PERIOD_MS
        repeatCount = ValueAnimator.INFINITE
        addUpdateListener { cursor.rotation = idle.angle(it.currentPlayTime) }
    }
    private val pulse = object : View(context) {
        private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        override fun onDraw(canvas: Canvas) {
            pen.color = ink
            pen.strokeWidth = 5 * d
            canvas.drawCircle(width/2f, height/2f, 27*d, pen)
            pen.color = Color.WHITE
            pen.strokeWidth = 3 * d
            canvas.drawCircle(width/2f, height/2f, 27*d, pen)
        }
    }
    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        clipChildren = false // Let the greeting's shadow extend beyond the text view.
        // Touch coordinates and the parked cursor are measured from the left edge.
        layoutDirection = LAYOUT_DIRECTION_LTR
        addView(pulse, (62*d).toInt(), (62*d).toInt())
        addView(cursor, (44*d).toInt(), (44*d).toInt())
        cursor.pivotX = 4 * d
        cursor.pivotY = 4 * d
        targetChanged(false)
    }

    private fun prepareBubble() {
        if (greeting != null) return
        greeting = SkydiveAnnouncement(context, GREETING_MS, besideCursor = true).apply {
            // Keep the moving tip in front. A separate alpha layer would clip the soft shadow.
            translationZ = -1f
            forceHasOverlappingRendering(false)
        }
        addView(greeting, LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
            rightMargin = (12*d).roundToInt()
        })
    }

    fun connecting() {
        prepareBubble()
        connecting = true
        greetingPending = true
        showIfReady()
    }

    fun greet() {
        if (greeting != null && !connecting) return
        prepareBubble()
        connecting = false
        greetingPending = true
        if (!available) targetChanged(false) else showIfReady()
    }

    fun finishConnecting() {
        connecting = false
        dismissGreeting()
        if (!available) targetChanged(false)
    }

    fun dismissGreeting() {
        greetingPending = false
        greeting?.fadeOut()
    }

    fun targetChanged(available: Boolean) {
        this.available = available
        pulse.animate().cancel()
        pulse.alpha = 0f
        if (available || connecting) {
            showIfReady()
        } else {
            greeting?.dismiss()
            cursor.animate().cancel()
            cursor.alpha = 0f
            stopIdle()
        }
    }

    private fun stopIdle() {
        rocking.cancel()
        cursor.rotation = 0f
        idle.reset()
    }

    override fun onDetachedFromWindow() {
        stopIdle()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (oldw > 0 && oldh > 0) {
            cursor.animate().cancel()
            cursor.alpha = 0f
            destination = null
            if (connecting) greetingPending = true else dismissGreeting()
        }
        showIfReady()
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        val bubble = greeting ?: return
        if (bubble.visibility == VISIBLE) {
            // Align the bubble with the cursor body, including wrapped text.
            val top = (cursor.y + 17*d - bubble.height / 2f).roundToInt()
            bubble.offsetTopAndBottom(top - bubble.top)
        }
    }

    private fun showIfReady() {
        if ((!available && !connecting) || width == 0 || height == 0) return
        // Show connection status before Home is ready without enabling input.
        if (cursor.alpha == 0f) {
            val last = destination
            // Park the cursor just left of center, one-third down the screen.
            val startX = width * .38f - cursor.measuredWidth / 2f + cursor.pivotX
            val startY = height / 3f - 17*d + cursor.pivotY
            move(last?.x ?: startX, last?.y ?: startY, false, 0)
        }
        val bubble = greeting ?: return
        if (!isAttachedToWindow) return
        if (!rocking.isStarted && ValueAnimator.areAnimatorsEnabled()) rocking.start()
        if (!greetingPending) return
        // onSizeChanged runs after measuring the children. Change the text outside that layout.
        if (isInLayout) {
            post { showIfReady() }
            return
        }
        val params = bubble.layoutParams as LayoutParams
        params.leftMargin = (cursor.x + cursor.width + 8*d).roundToInt()
        val text = if (connecting) R.string.skydive_connecting else R.string.skydive_greeting
        greetingPending = !bubble.show(context.getString(text), persistent = connecting)
    }

    fun point(x: Float, y: Float, press: Boolean = false, travelMs: Long = 100) {
        if (!available) return
        dismissGreeting()
        move(x, y, press, travelMs)
    }

    private fun move(x: Float, y: Float, press: Boolean, travelMs: Long) {
        val moved = destination?.equals(x, y) != true
        if (moved) destination = PointF(x, y)
        if (width == 0 || height == 0) return
        if (rocking.isStarted && (moved || press)) {
            idle.move(rocking.currentPlayTime, if (press) maxOf(travelMs, PRESS_MS) else travelMs)
        }
        val left = x - cursor.pivotX
        val top = y - cursor.pivotY
        val sx = if (x + 41*d > width) -1f else 1f
        val sy = if (y + 41*d > height) -1f else 1f
        // A move and its click often arrive before the same display frame. Scale independently
        // so the click never cancels the trip to the point or delays the injected gesture.
        if (moved || cursor.alpha == 0f) {
            cursor.animate().cancel()
            cursor.scaleX = sx
            cursor.scaleY = sy
            if (cursor.alpha == 0f) {
                cursor.translationX = left
                cursor.translationY = top
                cursor.alpha = 1f
            } else {
                cursor.animate().translationX(left).translationY(top)
                    .setDuration(travelMs).setInterpolator(glide).start()
            }
        }
        if (!press) return
        pulse.animate().cancel()
        pulse.translationX = x - 31*d
        pulse.translationY = y - 31*d
        pulse.alpha = 1f
        pulse.scaleX = .25f
        pulse.scaleY = .25f
        pulse.animate().scaleX(1f).scaleY(1f).alpha(0f).setDuration(310).start()
        cursor.scaleX = sx * .82f
        cursor.scaleY = sy * .74f
        cursor.animate().scaleX(sx).scaleY(sy).setDuration(PRESS_MS)
            .setInterpolator(android.view.animation.OvershootInterpolator(2f)).start()
    }

    private companion object {
        const val GREETING_MS = 3_000L
        const val PRESS_MS = 190L
    }
}
