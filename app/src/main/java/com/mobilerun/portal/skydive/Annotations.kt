package com.mobilerun.portal.skydive

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** Drawings and written notes from the model, in screen pixels. Never touchable. */
internal class Annotations(context: Context) : View(context) {
    private sealed class Mark(val box: Box) {
        class Stroke(box: Box, val points: FloatArray, val radius: Float, val path: Path, val paint: Paint, val edge: Paint) : Mark(box)
        class Note(box: Box, val text: String, val layout: StaticLayout) : Mark(box)
    }

    private val density = resources.displayMetrics.density
    private val marks = ArrayList<Mark>()
    private val noteFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xEB15161A.toInt() }
    private val noteEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = density
        color = 0x40FFFFFF
    }

    /** Space at the top (status bar) where nothing is drawn. */
    var reservedTop = 0f

    val isEmpty get() = marks.isEmpty()

    fun clear() {
        if (marks.isEmpty()) return
        marks.clear()
        invalidate()
    }

    fun stroke(points: FloatArray, color: Int, width: Float) {
        if (points.size < 2) return
        val path = Path().apply {
            moveTo(points[0], points[1])
            if (points.size == 2) lineTo(points[0] + 0.1f, points[1])
            for (i in 2 until points.size step 2) lineTo(points[i], points[i + 1])
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = width
            this.color = color
        }
        // A thin contrasting edge keeps the line visible on any background.
        val edge = Paint(paint).apply {
            strokeWidth = width + 2 * density
            this.color = if (Color.luminance(color) > 0.6f) 0x99000000.toInt() else 0xB3FFFFFF.toInt()
        }
        var left = Float.MAX_VALUE
        var top = Float.MAX_VALUE
        var right = -Float.MAX_VALUE
        var bottom = -Float.MAX_VALUE
        for (i in points.indices step 2) {
            left = min(left, points[i]); right = max(right, points[i])
            top = min(top, points[i + 1]); bottom = max(bottom, points[i + 1])
        }
        add(Mark.Stroke(Box(left, top, right, bottom).grow(width / 2), points, width / 2, path, paint, edge))
    }

    /** Writes [text] with its top-left near (x, y). A note over an earlier one replaces it. */
    fun note(text: String, x: Float, y: Float, color: Int, size: Float) {
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = size.coerceIn(14 * density, 30 * density)
            this.color = if (Color.luminance(color) < 0.25f) Color.WHITE else color
        }
        val padX = 12 * density
        val padY = 7 * density
        val margin = 8 * density
        val widest = (width - 2 * (margin + padX)).coerceAtLeast(1f)
        val wrap = ceil(min(widest, Layout.getDesiredWidth(text, paint))).toInt().coerceAtLeast(1)
        val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, wrap)
            .setIncludePad(false)
            .setLineSpacing(2 * density, 1f)
            .setMaxLines(12)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()
        val w = layout.width + 2 * padX
        val h = layout.height + 2 * padY
        val left = (x - padX).coerceIn(margin, max(margin, width - w - margin))
        val top = (y - padY).coerceIn(reservedTop + margin, max(reservedTop + margin, height - h - margin))
        val box = Box(left, top, left + w, top + h)
        marks.removeAll { it is Mark.Note && (it.text == text || Geometry.overlap(it.box, box) >= 0.4f) }
        add(Mark.Note(box, text, layout))
    }

    /** Removes every mark the eraser path passes over. */
    fun erase(points: FloatArray, width: Float) {
        val reach = max(width, 12 * density) / 2
        val removed = marks.removeAll { mark ->
            Geometry.pathEntersBox(points, reach, mark.box) &&
                (mark !is Mark.Stroke || Geometry.pathsWithin(points, mark.points, reach + mark.radius))
        }
        if (removed) invalidate()
    }

    private fun add(mark: Mark) {
        if (marks.size >= 80) marks.removeAt(0)
        marks.add(mark)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.save()
        canvas.clipRect(0f, reservedTop, width.toFloat(), height.toFloat())
        val corner = 14 * density
        for (mark in marks) when (mark) {
            is Mark.Stroke -> {
                canvas.drawPath(mark.path, mark.edge)
                canvas.drawPath(mark.path, mark.paint)
            }
            is Mark.Note -> {
                val b = mark.box
                canvas.drawRoundRect(b.left, b.top, b.right, b.bottom, corner, corner, noteFill)
                canvas.drawRoundRect(b.left, b.top, b.right, b.bottom, corner, corner, noteEdge)
                canvas.save()
                canvas.translate(mark.box.left + 12 * density, mark.box.top + 7 * density)
                mark.layout.draw(canvas)
                canvas.restore()
            }
        }
        canvas.restore()
    }
}
