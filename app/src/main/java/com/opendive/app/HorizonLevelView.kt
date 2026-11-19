package com.opendive.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs

/**
 * DJI / Insta360 style artificial horizon level indicator.
 * Turns green when level within +/- 1.5 degrees.
 */
class HorizonLevelView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var rollDeg: Float = 0f
        set(value) {
            field = value
            invalidate()
        }

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 3f
        strokeCap = Paint.Cap.ROUND
    }

    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(140, 255, 255, 255)
        strokeWidth = 2f
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        if (cx <= 0f || cy <= 0f) return

        val isLevel = abs(rollDeg) <= 1.5f
        linePaint.color = if (isLevel) Color.argb(220, 48, 209, 88) else Color.argb(190, 255, 255, 255)

        // Fixed center reference ticks
        canvas.drawLine(cx - 72f, cy, cx - 54f, cy, tickPaint)
        canvas.drawLine(cx + 54f, cy, cx + 72f, cy, tickPaint)

        // Rotating horizon line
        canvas.save()
        canvas.rotate(-rollDeg, cx, cy)
        canvas.drawLine(cx - 46f, cy, cx - 12f, cy, linePaint)
        canvas.drawLine(cx + 12f, cy, cx + 46f, cy, linePaint)
        canvas.restore()
    }
}
