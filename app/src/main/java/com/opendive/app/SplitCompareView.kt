package com.opendive.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View

/**
 * Interactive Split-Screen Compare UI (Left: Raw / Right: AquaColor Restored).
 * Renders real-time coral-red compensation on the right half while keeping drag smooth.
 */
class SplitCompareView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val sp = resources.displayMetrics.scaledDensity

    var splitRatio: Float = 0.5f
        private set

    var onSplitChanged: ((Float) -> Unit)? = null

    private val aquaOverlayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(42, 255, 78, 42)
        style = Paint.Style.FILL
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        strokeWidth = 2f * density
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2F81F7")
    }
    private val labelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(185, 9, 12, 16)
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 11.5f * sp
        isFakeBoldText = true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val x = w * splitRatio

        // Right half: real-time AquaColor warm red recovery tint
        canvas.save()
        canvas.clipRect(x, 0f, w, h)
        canvas.drawRect(x, 0f, w, h, aquaOverlayPaint)
        canvas.restore()

        linePaint.style = Paint.Style.FILL
        canvas.drawLine(x, 0f, x, h, linePaint)

        // Center draggable knob
        val r = 14f * density
        canvas.drawCircle(x, h / 2f, r, handlePaint)
        linePaint.style = Paint.Style.STROKE
        canvas.drawCircle(x, h / 2f, r, linePaint)
        linePaint.style = Paint.Style.FILL

        // Left & Right badges (above bottom exposure strip)
        val pad = 12f * density
        val badgeY = h - 78f * density
        val badgeH = 24f * density

        val rawLabel = "原片 Raw"
        val rawW = textPaint.measureText(rawLabel) + 16f * density
        canvas.drawRoundRect(pad, badgeY, pad + rawW, badgeY + badgeH, 8f * density, 8f * density, labelBgPaint)
        canvas.drawText(rawLabel, pad + 8f * density, badgeY + 16.5f * density, textPaint)

        val aquaLabel = "AquaColor 还原"
        val aquaW = textPaint.measureText(aquaLabel) + 16f * density
        canvas.drawRoundRect(w - pad - aquaW, badgeY, w - pad, badgeY + badgeH, 8f * density, 8f * density, labelBgPaint)
        canvas.drawText(aquaLabel, w - pad - aquaW + 8f * density, badgeY + 16.5f * density, textPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (width <= 0) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                splitRatio = (event.x / width.toFloat()).coerceIn(0.1f, 0.9f)
                onSplitChanged?.invoke(splitRatio)
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
