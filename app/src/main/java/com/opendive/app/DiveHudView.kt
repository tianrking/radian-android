package com.opendive.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import java.util.Locale

/**
 * Dive Telemetry OSD overlay showing real-time depth, temperature, max depth,
 * dive duration, vertical speed, and a live depth/velocity sparkline curve.
 */
class DiveHudView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var telemetry = DiveTelemetry()
    private val vzHistory = ArrayList<Float>(32)

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(175, 9, 12, 16)
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(60, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#8B949E")
        textSize = 24f
    }
    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F0F6FC")
        textSize = 36f
        isFakeBoldText = true
    }
    private val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00B4D8")
        textSize = 36f
        isFakeBoldText = true
    }
    private val curvePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#30D158")
        style = Paint.Style.STROKE
        strokeWidth = 3f
        strokeCap = Paint.Cap.ROUND
    }
    private val curvePath = Path()

    fun updateTelemetry(t: DiveTelemetry) {
        telemetry = t
        vzHistory.add(t.vzMps)
        if (vzHistory.size > 30) vzHistory.removeAt(0)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        canvas.drawRoundRect(0f, 0f, w, h, 24f, 24f, bgPaint)
        canvas.drawRoundRect(0f, 0f, w, h, 24f, 24f, borderPaint)

        val pad = 22f
        canvas.drawText("Depth", pad, pad + 22f, labelPaint)
        canvas.drawText(String.format(Locale.US, "%.1fm", telemetry.depthM), pad, pad + 60f, accentPaint)

        canvas.drawText("Water temp", w * 0.36f, pad + 22f, labelPaint)
        canvas.drawText(String.format(Locale.US, "%.1f℃", telemetry.tempC), w * 0.36f, pad + 60f, valuePaint)

        val min = telemetry.diveSec / 60
        val sec = telemetry.diveSec % 60
        canvas.drawText("Duration", w * 0.70f, pad + 22f, labelPaint)
        canvas.drawText(String.format(Locale.US, "%02d:%02d", min, sec), w * 0.70f, pad + 60f, valuePaint)

        canvas.drawText(
            String.format(Locale.US, "Max %.1f m · Rate %+.1f m/s", telemetry.maxDepthM, telemetry.vzMps),
            pad,
            h - 22f,
            labelPaint
        )

        // Draw sparkline curve on bottom right
        if (vzHistory.size >= 2) {
            val gx0 = w * 0.68f
            val gx1 = w - pad
            val gy0 = h - 52f
            val gy1 = h - 16f
            val midY = (gy0 + gy1) / 2f
            curvePath.reset()
            for (i in vzHistory.indices) {
                val x = gx0 + (gx1 - gx0) * i / (vzHistory.size - 1).coerceAtLeast(1)
                val v = vzHistory[i].coerceIn(-1.5f, 1.5f)
                val y = midY - (v / 1.5f) * ((gy1 - gy0) / 2f)
                if (i == 0) curvePath.moveTo(x, y) else curvePath.lineTo(x, y)
            }
            canvas.drawPath(curvePath, curvePaint)
        }
    }
}
