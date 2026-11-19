package com.opendive.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View

/**
 * Compact 32-bin RGB live histogram for judging exposure underwater or under bright sunlight.
 */
class LiveHistogramView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val bins = 32
    private val rNorm = FloatArray(bins)
    private val gNorm = FloatArray(bins)
    private val bNorm = FloatArray(bins)

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(180, 9, 12, 16)
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(65, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }
    private val rPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(215, 255, 69, 58)
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }
    private val gPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(215, 48, 209, 88)
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }
    private val bPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(215, 47, 129, 247)
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }
    private val path = Path()

    fun updateFromBitmap(bmp: Bitmap) {
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0) return

        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        val rCnt = IntArray(bins)
        val gCnt = IntArray(bins)
        val bCnt = IntArray(bins)

        for (px in pixels) {
            val r = (px ushr 16) and 0xFF
            val g = (px ushr 8) and 0xFF
            val b = px and 0xFF
            rCnt[r ushr 3]++
            gCnt[g ushr 3]++
            bCnt[b ushr 3]++
        }

        var maxC = 1
        for (i in 0 until bins) {
            if (rCnt[i] > maxC) maxC = rCnt[i]
            if (gCnt[i] > maxC) maxC = gCnt[i]
            if (bCnt[i] > maxC) maxC = bCnt[i]
        }

        val inv = 1f / maxC.toFloat()
        for (i in 0 until bins) {
            rNorm[i] = (rCnt[i] * inv).coerceIn(0f, 1f)
            gNorm[i] = (gCnt[i] * inv).coerceIn(0f, 1f)
            bNorm[i] = (bCnt[i] * inv).coerceIn(0f, 1f)
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        canvas.drawRoundRect(0f, 0f, w, h, 14f, 14f, bgPaint)
        canvas.drawRoundRect(0f, 0f, w, h, 14f, 14f, borderPaint)

        drawCurve(canvas, rNorm, rPaint, w, h)
        drawCurve(canvas, gNorm, gPaint, w, h)
        drawCurve(canvas, bNorm, bPaint, w, h)
    }

    private fun drawCurve(canvas: Canvas, values: FloatArray, paint: Paint, w: Float, h: Float) {
        val padX = 8f
        val padY = 8f
        val spanW = w - padX * 2f
        val spanH = h - padY * 2f
        path.reset()
        for (i in 0 until bins) {
            val x = padX + spanW * i / (bins - 1).toFloat()
            val y = h - padY - values[i] * spanH
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        canvas.drawPath(path, paint)
    }
}
