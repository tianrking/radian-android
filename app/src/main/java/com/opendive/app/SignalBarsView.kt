package com.opendive.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

/**
 * 4-bar real-time link signal strength indicator.
 */
class SignalBarsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var level: Int = 0 // 0..4
        set(value) {
            val clamped = value.coerceIn(0, 4)
            if (field != clamped) {
                field = clamped
                invalidate()
            }
        }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val barCount = 4
        val gap = w * 0.12f
        val barW = (w - gap * (barCount - 1)) / barCount
        val activeColor = when {
            level >= 3 -> Color.parseColor("#30D158")
            level == 2 -> Color.parseColor("#FF9F0A")
            level == 1 -> Color.parseColor("#FF3B30")
            else -> Color.parseColor("#484F58")
        }
        val inactiveColor = Color.parseColor("#30363D")

        for (i in 0 until barCount) {
            val barH = h * (0.32f + 0.22f * i)
            val left = i * (barW + gap)
            val top = h - barH
            paint.color = if (i < level) activeColor else inactiveColor
            canvas.drawRoundRect(left, top, left + barW, h, 2f, 2f, paint)
        }
    }
}
