package com.opendive.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.os.SystemClock
import android.view.View
import java.util.Locale

data class AiKeypoint(
    val x: Float,
    val y: Float,
    val score: Float
)

data class AiDetection(
    val cls: Int,
    val label: String,
    val score: Float,
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float,
    val kps: List<AiKeypoint> = emptyList(),
    /** Open-vocabulary results only: text-to-image similarity (cosine), -1 if not reported. */
    val sim: Float = -1f,
    /** Open-vocabulary results only: where in the picture the prompt matches. */
    val cells: AiCellMap? = null
)

/**
 * Coarse similarity grid sent by the camera as "<cols>x<rows>:<one hex digit per cell>", row by
 * row from the top-left. Level 0 is clearly below the camera's reporting threshold, about 6 is
 * at the threshold, 15 is well above it.
 */
class AiCellMap(val cols: Int, val rows: Int, val levels: IntArray) {
    companion object {
        fun parse(text: String): AiCellMap? {
            val colon = text.indexOf(':')
            val x = text.indexOf('x')
            if (colon < 3 || x < 1 || x > colon) return null
            val cols = text.substring(0, x).toIntOrNull() ?: return null
            val rows = text.substring(x + 1, colon).toIntOrNull() ?: return null
            if (cols !in 1..32 || rows !in 1..32 || text.length - colon - 1 != cols * rows) return null
            val levels = IntArray(cols * rows)
            for (i in levels.indices) {
                val v = Character.digit(text[colon + 1 + i], 16)
                if (v < 0) return null
                levels[i] = v
            }
            return AiCellMap(cols, rows, levels)
        }
    }
}

data class AiSegMask(
    val width: Int,
    val height: Int,
    val pixels: IntArray
)

data class AiFrameResult(
    val model: String,
    val srcWidth: Int,
    val srcHeight: Int,
    val inferMs: Float,
    val dets: List<AiDetection>,
    val segMask: AiSegMask? = null,
    val task: String = DeviceModel.legacy(model).task,
    val modelLabel: String = model,
    val framePts90k: Long? = null
) {
    val isSearch: Boolean get() = task == "open_vocab_search"
}

/**
 * DJI / tactical-HUD style detection, segmentation mask, skeleton, OBB, OCR, and classification overlay.
 * Uses density-independent sizing so overlays look crisp on any DPI.
 */
class AiOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val sp = resources.displayMetrics.scaledDensity

    private var latestResult: AiFrameResult? = null
    private var lastUpdateMs = 0L
    private val expireOverlay = object : Runnable {
        override fun run() {
            val remaining = overlayTtlMs() - (SystemClock.uptimeMillis() - lastUpdateMs)
            if (remaining > 0) postDelayed(this, remaining)
            else clear()
        }
    }

    /** Draws open-vocabulary ("Scene search") results; see [ClipSearchRenderer]. */
    val clipRenderer = com.opendive.app.clip.ClipSearchRenderer(resources, density, sp)

    private var segBitmap: Bitmap? = null
    private var segBitmapW = 0
    private var segBitmapH = 0
    private var segOutPixels: IntArray = IntArray(0)

    var mirrorX: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    var flipY: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    private val palette = intArrayOf(
        Color.parseColor("#00B4D8"),
        Color.parseColor("#30D158"),
        Color.parseColor("#FF9F0A"),
        Color.parseColor("#58A6FF"),
        Color.parseColor("#FF375F"),
        Color.parseColor("#BF5AF2")
    )

    // 20 vivid high-contrast semantic filter colors for seg / qrcode masks
    private val segPalette = intArrayOf(
        Color.parseColor("#00E5FF"), // 0: Cyan (person)
        Color.parseColor("#FF2E63"), // 1: Neon Crimson
        Color.parseColor("#30D158"), // 2: Emerald Green
        Color.parseColor("#FFD60A"), // 3: Vivid Gold
        Color.parseColor("#BF5AF2"), // 4: Electric Purple
        Color.parseColor("#FF9F0A"), // 5: Bright Orange
        Color.parseColor("#0A84FF"), // 6: Azure Blue
        Color.parseColor("#FF375F"), // 7: Rose Pink
        Color.parseColor("#64D2FF"), // 8: Sky Ice
        Color.parseColor("#A8E600"), // 9: Lime Volt
        Color.parseColor("#FF6B35"), // 10: Coral Flame
        Color.parseColor("#5E5CE6"), // 11: Indigo Violet
        Color.parseColor("#00F5D4"), // 12: Aqua Mint
        Color.parseColor("#FF4DFF"), // 13: Magenta Neon
        Color.parseColor("#FFE66D"), // 14: Warm Canary
        Color.parseColor("#38BDF8"), // 15: Cerulean
        Color.parseColor("#FB7185"), // 16: Salmon Rose
        Color.parseColor("#34D399"), // 17: Mint Jade
        Color.parseColor("#FBBF24"), // 18: Marigold
        Color.parseColor("#C084FC")  // 19: Lavender Glow
    )

    private val segBitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val segDestRect = RectF()

    private val boxFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val boxStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
    }

    private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
        strokeCap = Paint.Cap.ROUND
    }

    private val labelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val labelStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.3f * density
    }

    private val labelTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 12f * sp
        isFakeBoldText = true
    }

    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 9, 12, 16)
        style = Paint.Style.FILL
    }

    private val badgeTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#30D158")
        textSize = 11f * sp
        isFakeBoldText = true
    }

    private val marineLabelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F0F6FC")
        textSize = 11.5f * sp
        isFakeBoldText = true
    }

    private val marineScorePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00E5FF")
        textSize = 11.5f * sp
        isFakeBoldText = true
    }

    private val legendTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F0F6FC")
        textSize = 11f * sp
        isFakeBoldText = true
    }

    private val limbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.6f * density
        strokeCap = Paint.Cap.ROUND
    }

    private val kpFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val kpStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
        color = Color.WHITE
    }

    private val swatchPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val rectF = RectF()
    private val obbPath = Path()

    fun updateDetections(result: AiFrameResult?) {
        if (result == null) {
            clear()
            return
        }
        val scheduleExpiry = latestResult == null ||
            (latestResult?.framePts90k == null) != (result.framePts90k == null)
        latestResult = result
        lastUpdateMs = SystemClock.uptimeMillis()
        if (scheduleExpiry) {
            removeCallbacks(expireOverlay)
            postDelayed(expireOverlay, overlayTtlMs())
        }
        if (result.isSearch) clipRenderer.setResult(result) else clipRenderer.reset()
        postInvalidateOnAnimation()
    }

    private fun overlayTtlMs(): Long = if (latestResult?.framePts90k != null) 150L else OVERLAY_TTL_MS

    fun clear() {
        removeCallbacks(expireOverlay)
        val hadResult = latestResult != null
        latestResult = null
        clipRenderer.reset()
        if (hadResult) postInvalidateOnAnimation()
    }

    override fun onDetachedFromWindow() {
        clear()
        segBitmap?.recycle()
        segBitmap = null
        segBitmapW = 0
        segBitmapH = 0
        super.onDetachedFromWindow()
    }

    private fun mapKpX(x: Float, srcW: Int, sx: Float): Float =
        (if (mirrorX) (srcW - x) else x) * sx

    private fun mapKpY(y: Float, srcH: Int, sy: Float): Float =
        (if (flipY) (srcH - y) else y) * sy

    private fun segColorForClass(cls: Int): Int {
        val idx = ((cls and 0x7FFFFFFF) % 250) % segPalette.size
        return segPalette[idx]
    }

    private fun isValidPoseKp(kp: AiKeypoint): Boolean =
        kp.x >= 0f && kp.y >= 0f && kp.score >= 0.50f

    private fun isValidGenericKp(kp: AiKeypoint, minScore: Float = 0.25f): Boolean =
        kp.x >= 0f && kp.y >= 0f && kp.score >= minScore

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val res = latestResult ?: return
        if (SystemClock.uptimeMillis() - lastUpdateMs >= overlayTtlMs()) return

        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 0f || vh <= 0f || res.srcWidth <= 0 || res.srcHeight <= 0) return

        val sx = vw / res.srcWidth.toFloat()
        val sy = vh / res.srcHeight.toFloat()

        // Draw semantic color filter bitmap underneath labels/reticles
        res.segMask?.let { mask ->
            drawSegMask(canvas, mask, vw, vh)
        }

        val modelLabel = res.modelLabel

        // Live TPU badge positioned below top HUD bar (60dp from top)
        val resultCount = res.dets.size
        val countFormat = when (res.task) {
            "open_vocab_search" -> R.plurals.scene_matches
            "image_classification" -> R.plurals.classification_labels
            "motion_detection" -> R.plurals.motion_regions
            else -> R.plurals.object_detections
        }
        val badgeText = String.format(
            Locale.US,
            if (res.isSearch) "%s · %.0f ms · %s" else "%s · %.1f ms · %s",
            modelLabel,
            res.inferMs,
            resources.getQuantityString(countFormat, resultCount, resultCount)
        )
        val bx = 14f * density
        val by = 60f * density
        val bh = 24f * density
        val btw = badgeTextPaint.measureText(badgeText)
        canvas.drawRoundRect(bx, by, bx + btw + 16f * density, by + bh, 8f * density, 8f * density, badgeBgPaint)
        canvas.drawText(badgeText, bx + 8f * density, by + 16.5f * density, badgeTextPaint)

        // Open-vocabulary search: regions, name tags and the list of matches. The renderer eases
        // towards each new result, so keep drawing while it is still moving.
        if (res.isSearch) {
            if (clipRenderer.draw(canvas, vw, vh, mirrorX, flipY, bx, by + bh + 6f * density)) {
                postInvalidateOnAnimation()
            }
            return
        }

        // Marine classification mode: render Top-N floating card beneath status pill (no screen-wide bbox)
        if (res.task == "image_classification") {
            drawMarineTopNCard(canvas, res.dets, bx, by + bh + 6f * density, vw)
            return
        }

        // Segmentation mode: no rectangular boxes or corner reticles, only sleek class pills + bottom-left legend
        if (res.task == "segmentation") {
            drawSegAnnotations(canvas, res, sx, sy, vw, vh)
            return
        }

        for (d in res.dets) {
            val baseX1 = minOf(d.x1, d.x2)
            val baseX2 = maxOf(d.x1, d.x2)
            val baseY1 = minOf(d.y1, d.y2)
            val baseY2 = maxOf(d.y1, d.y2)

            val srcX1 = if (mirrorX) (res.srcWidth - baseX2) else baseX1
            val srcX2 = if (mirrorX) (res.srcWidth - baseX1) else baseX2
            val srcY1 = if (flipY) (res.srcHeight - baseY2) else baseY1
            val srcY2 = if (flipY) (res.srcHeight - baseY1) else baseY2

            val left = (minOf(srcX1, srcX2) * sx).coerceIn(0f, vw)
            val top = (minOf(srcY1, srcY2) * sy).coerceIn(0f, vh)
            val right = (maxOf(srcX1, srcX2) * sx).coerceIn(0f, vw)
            val bottom = (maxOf(srcY1, srcY2) * sy).coerceAtLeast(top + 4f * density).coerceIn(0f, vh)

            when (res.task) {
                "oriented_object_detection" -> drawObbDetection(canvas, d, res, sx, sy, vw, vh, left, top, right, bottom)
                "hand_landmarks" -> drawHandDetection(canvas, d, res, sx, sy, vw, vh, left, top, right, bottom)
                "pose_estimation" -> drawPoseDetection(canvas, d, res, sx, sy, vw, vh, left, top, right, bottom)
                "facial_expression" -> drawEmotionDetection(canvas, d, res, sx, sy, vw, vh, left, top, right, bottom)
                "text_recognition" -> drawOcrDetection(canvas, d, vw, vh, left, top, right, bottom)
                else -> drawStandardDetection(canvas, d, res, sx, sy, vw, vh, left, top, right, bottom)
            }
        }
    }

    private fun drawSegMask(canvas: Canvas, mask: AiSegMask, vw: Float, vh: Float) {
        val sw = mask.width
        val sh = mask.height
        val src = mask.pixels
        if (sw <= 0 || sh <= 0 || src.size < sw * sh) return

        var bmp = segBitmap
        if (bmp == null || segBitmapW != sw || segBitmapH != sh) {
            bmp?.recycle()
            bmp = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888)
            segBitmap = bmp
            segBitmapW = sw
            segBitmapH = sh
            segOutPixels = IntArray(sw * sh)
        }
        val dst = segOutPixels
        val fillAlpha = 0x8C
        val edgeAlpha = 0xF0

        for (dy in 0 until sh) {
            val sy = if (flipY) (sh - 1 - dy) else dy
            val srcRow = sy * sw
            val dstRow = dy * sw
            for (dx in 0 until sw) {
                val sx = if (mirrorX) (sw - 1 - dx) else dx
                val v = src[srcRow + sx]
                if (v <= 0) {
                    dst[dstRow + dx] = 0
                } else {
                    val isEdge =
                        (sx > 0 && src[srcRow + sx - 1] != v) ||
                        (sx < sw - 1 && src[srcRow + sx + 1] != v) ||
                        (sy > 0 && src[(sy - 1) * sw + sx] != v) ||
                        (sy < sh - 1 && src[(sy + 1) * sw + sx] != v)
                    val base = segPalette[(v - 1) % segPalette.size]
                    val r = Color.red(base)
                    val g = Color.green(base)
                    val b = Color.blue(base)
                    dst[dstRow + dx] = if (isEdge) {
                        val er = r + ((255 - r) * 35) / 100
                        val eg = g + ((255 - g) * 35) / 100
                        val eb = b + ((255 - b) * 35) / 100
                        Color.argb(edgeAlpha, er, eg, eb)
                    } else {
                        Color.argb(fillAlpha, r, g, b)
                    }
                }
            }
        }

        bmp.setPixels(dst, 0, sw, 0, 0, sw, sh)
        segDestRect.set(0f, 0f, vw, vh)
        canvas.drawBitmap(bmp, null, segDestRect, segBitmapPaint)
    }

    private fun drawSegAnnotations(
        canvas: Canvas,
        res: AiFrameResult,
        sx: Float,
        sy: Float,
        vw: Float,
        vh: Float
    ) {
        val lh = 22f * density
        val dotR = 3.6f * density
        val padH = 8f * density
        val dotGap = 6f * density

        val legendEntries = LinkedHashMap<Int, Pair<String, Int>>()

        for (d in res.dets) {
            val segColor = segColorForClass(d.cls)
            val clsKey = (d.cls and 0x7FFFFFFF) % 250
            if (!legendEntries.containsKey(clsKey)) {
                legendEntries[clsKey] = d.label to segColor
            }

            val baseX1 = minOf(d.x1, d.x2)
            val baseX2 = maxOf(d.x1, d.x2)
            val baseY1 = minOf(d.y1, d.y2)
            val baseY2 = maxOf(d.y1, d.y2)

            val srcX1 = if (mirrorX) (res.srcWidth - baseX2) else baseX1
            val srcX2 = if (mirrorX) (res.srcWidth - baseX1) else baseX2
            val srcY1 = if (flipY) (res.srcHeight - baseY2) else baseY1
            val srcY2 = if (flipY) (res.srcHeight - baseY1) else baseY2

            val left = (minOf(srcX1, srcX2) * sx).coerceIn(0f, vw)
            val top = (minOf(srcY1, srcY2) * sy).coerceIn(0f, vh)
            val right = (maxOf(srcX1, srcX2) * sx).coerceIn(0f, vw)
            val bottom = (maxOf(srcY1, srcY2) * sy).coerceAtLeast(top + 4f * density).coerceIn(0f, vh)

            val text = String.format(Locale.US, "%s %.0f%%", d.label, d.score * 100f)
            val tw = labelTextPaint.measureText(text)
            val pillW = padH * 2f + dotR * 2f + dotGap + tw
            val centerX = (left + right) * 0.5f
            val pillLeft = (centerX - pillW * 0.5f).coerceIn(4f * density, (vw - pillW - 4f * density).coerceAtLeast(4f * density))
            val targetY = top + minOf(12f * density, (bottom - top) * 0.18f)
            val pillTop = targetY.coerceIn(4f * density, (vh - lh - 4f * density).coerceAtLeast(4f * density))

            labelBgPaint.color = Color.argb(218, 9, 12, 16)
            labelStrokePaint.color = segColor
            rectF.set(pillLeft, pillTop, pillLeft + pillW, pillTop + lh)
            canvas.drawRoundRect(rectF, lh * 0.5f, lh * 0.5f, labelBgPaint)
            canvas.drawRoundRect(rectF, lh * 0.5f, lh * 0.5f, labelStrokePaint)

            swatchPaint.color = segColor
            canvas.drawCircle(pillLeft + padH + dotR, pillTop + lh * 0.5f, dotR, swatchPaint)
            canvas.drawText(text, pillLeft + padH + dotR * 2f + dotGap, pillTop + 15.2f * density, labelTextPaint)
        }

        // Compact bottom-left color-swatch legend pill row for distinct detected classes
        if (legendEntries.isNotEmpty()) {
            val items = legendEntries.values.toList()
            val chipH = 22f * density
            val itemGap = 10f * density
            val dotRadius = 4f * density
            val textGap = 5f * density
            val padX = 10f * density
            val maxRowW = (vw * 0.62f).coerceAtLeast(180f * density)

            val rows = ArrayList<MutableList<Pair<String, Int>>>()
            var curRow = ArrayList<Pair<String, Int>>()
            var curW = padX * 2f
            for (item in items) {
                val itemW = dotRadius * 2f + textGap + legendTextPaint.measureText(item.first)
                val nextAdd = if (curRow.isEmpty()) itemW else itemGap + itemW
                if (curRow.isNotEmpty() && curW + nextAdd > maxRowW) {
                    rows.add(curRow)
                    curRow = ArrayList()
                    curW = padX * 2f + itemW
                } else {
                    curW += nextAdd
                }
                curRow.add(item)
            }
            if (curRow.isNotEmpty()) rows.add(curRow)

            val rowGap = 4f * density
            val containerH = rows.size * chipH + (rows.size - 1) * rowGap + 6f * density
            val startX = 14f * density
            val bottomY = (vh - 52f * density).coerceAtLeast(containerH + 10f * density)
            val topY = bottomY - containerH

            var maxUsedW = 0f
            for (row in rows) {
                var wAcc = padX * 2f
                row.forEachIndexed { idx, it ->
                    if (idx > 0) wAcc += itemGap
                    wAcc += dotRadius * 2f + textGap + legendTextPaint.measureText(it.first)
                }
                if (wAcc > maxUsedW) maxUsedW = wAcc
            }

            labelBgPaint.color = Color.argb(205, 9, 12, 16)
            labelStrokePaint.color = Color.argb(72, 255, 255, 255)
            rectF.set(startX, topY, (startX + maxUsedW).coerceAtMost(vw - 14f * density), bottomY)
            canvas.drawRoundRect(rectF, 11f * density, 11f * density, labelBgPaint)
            canvas.drawRoundRect(rectF, 11f * density, 11f * density, labelStrokePaint)

            var cy = topY + 3f * density
            for (row in rows) {
                var cx = startX + padX
                val midY = cy + chipH * 0.5f
                row.forEachIndexed { idx, (label, color) ->
                    if (idx > 0) cx += itemGap
                    swatchPaint.color = color
                    canvas.drawCircle(cx + dotRadius, midY, dotRadius, swatchPaint)
                    cx += dotRadius * 2f + textGap
                    canvas.drawText(label, cx, cy + 14.8f * density, legendTextPaint)
                    cx += legendTextPaint.measureText(label)
                }
                cy += chipH + rowGap
            }
        }
    }

    private fun drawMarineTopNCard(
        canvas: Canvas,
        dets: List<AiDetection>,
        cardX: Float,
        cardY: Float,
        vw: Float
    ) {
        val topList = dets.take(5)
        if (topList.isEmpty()) return

        val padX = 10f * density
        val padY = 8f * density
        val rowH = 26f * density
        val maxCardW = (vw * 0.44f).coerceIn(190f * density, 310f * density)

        var maxNameW = 0f
        for (d in topList) {
            val w = marineLabelPaint.measureText(d.label)
            if (w > maxNameW) maxNameW = w
        }
        val cardW = (padX * 2f + maxNameW + 76f * density).coerceIn(190f * density, maxCardW)
        val cardH = padY * 2f + topList.size * rowH

        labelBgPaint.color = Color.argb(210, 9, 12, 16)
        labelStrokePaint.color = Color.argb(120, 0, 229, 255)
        rectF.set(cardX, cardY, cardX + cardW, cardY + cardH)
        canvas.drawRoundRect(rectF, 10f * density, 10f * density, labelBgPaint)
        canvas.drawRoundRect(rectF, 10f * density, 10f * density, labelStrokePaint)

        val rankColors = intArrayOf(
            Color.parseColor("#FFD60A"),
            Color.parseColor("#00E5FF"),
            Color.parseColor("#30D158"),
            Color.parseColor("#58A6FF"),
            Color.parseColor("#BF5AF2")
        )

        topList.forEachIndexed { idx, d ->
            val ry = cardY + padY + idx * rowH
            val accent = rankColors[idx % rankColors.size]
            val rankStr = "#${idx + 1}"
            val pctStr = String.format(Locale.US, "%.0f%%", (d.score * 100f).coerceIn(0f, 100f))

            marineScorePaint.color = accent
            val rankW = marineScorePaint.measureText(rankStr)
            val pctW = marineScorePaint.measureText(pctStr)
            canvas.drawText(rankStr, cardX + padX, ry + 13.5f * density, marineScorePaint)

            val availNameW = (cardW - padX * 2f - rankW - pctW - 14f * density).coerceAtLeast(40f * density)
            val displayLabel = TextUtils.ellipsize(d.label, marineLabelPaint, availNameW, TextUtils.TruncateAt.END).toString()
            canvas.drawText(displayLabel, cardX + padX + rankW + 6f * density, ry + 13.5f * density, marineLabelPaint)
            canvas.drawText(pctStr, cardX + cardW - padX - pctW, ry + 13.5f * density, marineScorePaint)

            // Slim confidence progress bar
            val barTop = ry + 18.5f * density
            val barBottom = barTop + 3.2f * density
            val barLeft = cardX + padX
            val barFullW = cardW - padX * 2f
            swatchPaint.color = Color.argb(46, 255, 255, 255)
            rectF.set(barLeft, barTop, barLeft + barFullW, barBottom)
            canvas.drawRoundRect(rectF, 2f * density, 2f * density, swatchPaint)

            swatchPaint.color = accent
            val fillW = (barFullW * d.score.coerceIn(0f, 1f)).coerceAtLeast(3f * density)
            rectF.set(barLeft, barTop, barLeft + fillW, barBottom)
            canvas.drawRoundRect(rectF, 2f * density, 2f * density, swatchPaint)
        }
    }

    private fun drawPoseDetection(
        canvas: Canvas,
        d: AiDetection,
        res: AiFrameResult,
        sx: Float,
        sy: Float,
        vw: Float,
        vh: Float,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float
    ) {
        val color = palette[(d.cls and 0x7FFFFFFF) % palette.size]
        drawBoxAndCorners(canvas, color, left, top, right, bottom, fillAlpha = 20, strokeAlpha = 120)

        val kps = d.kps
        if (kps.size >= 17) {
            // Cyan head + nose-to-shoulder-midpoint neck line
            limbPaint.color = Color.parseColor("#00E5FF")
            drawPoseLimbGroup(canvas, kps, POSE_HEAD_EDGES, res.srcWidth, res.srcHeight, sx, sy)
            val nose = kps[0]
            val lShoulder = kps[5]
            val rShoulder = kps[6]
            if (isValidPoseKp(nose) && isValidPoseKp(lShoulder) && isValidPoseKp(rShoulder)) {
                val midX = (lShoulder.x + rShoulder.x) * 0.5f
                val midY = (lShoulder.y + rShoulder.y) * 0.5f
                canvas.drawLine(
                    mapKpX(nose.x, res.srcWidth, sx),
                    mapKpY(nose.y, res.srcHeight, sy),
                    mapKpX(midX, res.srcWidth, sx),
                    mapKpY(midY, res.srcHeight, sy),
                    limbPaint
                )
            }

            // Green torso
            limbPaint.color = Color.parseColor("#30D158")
            drawPoseLimbGroup(canvas, kps, POSE_TORSO_EDGES, res.srcWidth, res.srcHeight, sx, sy)

            // Blue left limbs
            limbPaint.color = Color.parseColor("#38BDF8")
            drawPoseLimbGroup(canvas, kps, POSE_LEFT_EDGES, res.srcWidth, res.srcHeight, sx, sy)

            // Orange right limbs
            limbPaint.color = Color.parseColor("#FF9F0A")
            drawPoseLimbGroup(canvas, kps, POSE_RIGHT_EDGES, res.srcWidth, res.srcHeight, sx, sy)

            // Crisp joint circles ONLY for valid keypoints (x >= 0, y >= 0, score >= 0.50)
            val kpRadius = 3.8f * density
            for (idx in kps.indices) {
                val kp = kps[idx]
                if (!isValidPoseKp(kp)) continue
                kpFillPaint.color = when {
                    idx <= 4 -> Color.parseColor("#00E5FF")
                    idx % 2 == 1 -> Color.parseColor("#38BDF8")
                    else -> Color.parseColor("#FF9F0A")
                }
                val kx = mapKpX(kp.x, res.srcWidth, sx)
                val ky = mapKpY(kp.y, res.srcHeight, sy)
                canvas.drawCircle(kx, ky, kpRadius, kpFillPaint)
                canvas.drawCircle(kx, ky, kpRadius, kpStrokePaint)
            }
        }

        val text = String.format(Locale.US, "%s %.0f%%", d.label, d.score * 100f)
        drawStandardLabelPill(canvas, text, color, left, top, vw, vh)
    }

    private fun drawPoseLimbGroup(
        canvas: Canvas,
        kps: List<AiKeypoint>,
        edges: Array<IntArray>,
        srcW: Int,
        srcH: Int,
        sx: Float,
        sy: Float
    ) {
        for (pair in edges) {
            val a = kps[pair[0]]
            val b = kps[pair[1]]
            if (isValidPoseKp(a) && isValidPoseKp(b)) {
                canvas.drawLine(
                    mapKpX(a.x, srcW, sx),
                    mapKpY(a.y, srcH, sy),
                    mapKpX(b.x, srcW, sx),
                    mapKpY(b.y, srcH, sy),
                    limbPaint
                )
            }
        }
    }

    private fun drawHandDetection(
        canvas: Canvas,
        d: AiDetection,
        res: AiFrameResult,
        sx: Float,
        sy: Float,
        vw: Float,
        vh: Float,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float
    ) {
        // Subtle box without cluttering corner reticles
        boxStrokePaint.color = Color.argb(64, 0, 245, 212)
        rectF.set(left, top, right, bottom)
        canvas.drawRoundRect(rectF, 6f * density, 6f * density, boxStrokePaint)

        val kps = d.kps
        if (kps.size >= 21) {
            // Palm bridge 5-9-13-17
            limbPaint.color = Color.parseColor("#E2E8F0")
            drawHandChain(canvas, kps, HAND_PALM_BRIDGE, res.srcWidth, res.srcHeight, sx, sy)

            // 5-color finger skeletons
            for (f in HAND_FINGER_CHAINS.indices) {
                limbPaint.color = HAND_FINGER_COLORS[f]
                drawHandChain(canvas, kps, HAND_FINGER_CHAINS[f], res.srcWidth, res.srcHeight, sx, sy)
            }

            // Joint circles colored by finger
            for (idx in 0 until 21) {
                val kp = kps[idx]
                if (kp.x < 0f || kp.y < 0f || kp.score <= 0f) continue
                val fingerIdx = when {
                    idx == 0 -> -1
                    idx <= 4 -> 0
                    idx <= 8 -> 1
                    idx <= 12 -> 2
                    idx <= 16 -> 3
                    else -> 4
                }
                val r = if (fingerIdx < 0) 4.4f * density else 3.2f * density
                kpFillPaint.color = if (fingerIdx < 0) Color.WHITE else HAND_FINGER_COLORS[fingerIdx]
                val kx = mapKpX(kp.x, res.srcWidth, sx)
                val ky = mapKpY(kp.y, res.srcHeight, sy)
                canvas.drawCircle(kx, ky, r, kpFillPaint)
                canvas.drawCircle(kx, ky, r, kpStrokePaint)
            }
        }

        // Glowing gesture label pill
        val gestureTag = formatHandLabel(d.label)
        val text = String.format(Locale.US, "%s %.0f%%", gestureTag, d.score * 100f)
        val tw = labelTextPaint.measureText(text)
        val lh = 22f * density
        val pillW = tw + 16f * density
        val pillLeft = ((left + right - pillW) * 0.5f).coerceIn(4f * density, (vw - pillW - 4f * density).coerceAtLeast(4f * density))
        val pillTop = (top - lh - 4f * density).coerceIn(4f * density, (vh - lh - 4f * density).coerceAtLeast(4f * density))

        labelBgPaint.color = Color.argb(225, 11, 18, 28)
        labelStrokePaint.color = Color.parseColor("#00F5D4")
        rectF.set(pillLeft, pillTop, pillLeft + pillW, pillTop + lh)
        canvas.drawRoundRect(rectF, lh * 0.5f, lh * 0.5f, labelBgPaint)
        canvas.drawRoundRect(rectF, lh * 0.5f, lh * 0.5f, labelStrokePaint)
        canvas.drawText(text, pillLeft + 8f * density, pillTop + 15.2f * density, labelTextPaint)
    }

    private fun drawHandChain(
        canvas: Canvas,
        kps: List<AiKeypoint>,
        indices: IntArray,
        srcW: Int,
        srcH: Int,
        sx: Float,
        sy: Float
    ) {
        for (i in 0 until indices.size - 1) {
            val a = kps[indices[i]]
            val b = kps[indices[i + 1]]
            if (a.x >= 0f && a.y >= 0f && a.score > 0f && b.x >= 0f && b.y >= 0f && b.score > 0f) {
                canvas.drawLine(
                    mapKpX(a.x, srcW, sx),
                    mapKpY(a.y, srcH, sy),
                    mapKpX(b.x, srcW, sx),
                    mapKpY(b.y, srcH, sy),
                    limbPaint
                )
            }
        }
    }

    private fun drawObbDetection(
        canvas: Canvas,
        d: AiDetection,
        res: AiFrameResult,
        sx: Float,
        sy: Float,
        vw: Float,
        vh: Float,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float
    ) {
        val color = palette[(d.cls and 0x7FFFFFFF) % palette.size]
        if (d.kps.size < 4) {
            drawStandardDetection(canvas, d, res, sx, sy, vw, vh, left, top, right, bottom)
            return
        }

        val x0 = mapKpX(d.kps[0].x, res.srcWidth, sx)
        val y0 = mapKpY(d.kps[0].y, res.srcHeight, sy)
        val x1 = mapKpX(d.kps[1].x, res.srcWidth, sx)
        val y1 = mapKpY(d.kps[1].y, res.srcHeight, sy)
        val x2 = mapKpX(d.kps[2].x, res.srcWidth, sx)
        val y2 = mapKpY(d.kps[2].y, res.srcHeight, sy)
        val x3 = mapKpX(d.kps[3].x, res.srcWidth, sx)
        val y3 = mapKpY(d.kps[3].y, res.srcHeight, sy)

        obbPath.reset()
        obbPath.moveTo(x0, y0)
        obbPath.lineTo(x1, y1)
        obbPath.lineTo(x2, y2)
        obbPath.lineTo(x3, y3)
        obbPath.close()

        boxFillPaint.color = Color.argb(46, Color.red(color), Color.green(color), Color.blue(color))
        boxStrokePaint.color = color
        val prevWidth = boxStrokePaint.strokeWidth
        boxStrokePaint.strokeWidth = 2.2f * density
        canvas.drawPath(obbPath, boxFillPaint)
        canvas.drawPath(obbPath, boxStrokePaint)
        boxStrokePaint.strokeWidth = prevWidth

        kpFillPaint.color = color
        val vr = 2.8f * density
        canvas.drawCircle(x0, y0, vr, kpFillPaint)
        canvas.drawCircle(x1, y1, vr, kpFillPaint)
        canvas.drawCircle(x2, y2, vr, kpFillPaint)
        canvas.drawCircle(x3, y3, vr, kpFillPaint)

        val text = String.format(Locale.US, "%s %.0f%%", d.label, d.score * 100f)
        drawStandardLabelPill(canvas, text, color, x0, y0, vw, vh)
    }

    private fun drawEmotionDetection(
        canvas: Canvas,
        d: AiDetection,
        res: AiFrameResult,
        sx: Float,
        sy: Float,
        vw: Float,
        vh: Float,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float
    ) {
        val color = emotionColor(d.label)
        drawBoxAndCorners(canvas, color, left, top, right, bottom)
        drawGenericKeypoints(canvas, d.kps, res.srcWidth, res.srcHeight, sx, sy)

        val tag = formatEmotionLabel(d.label)
        val text = String.format(Locale.US, "%s %.0f%%", tag, d.score * 100f)
        drawStandardLabelPill(canvas, text, color, left, top, vw, vh)
    }

    private fun drawOcrDetection(
        canvas: Canvas,
        d: AiDetection,
        vw: Float,
        vh: Float,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float
    ) {
        val ocrGreen = Color.parseColor("#30D158")
        drawBoxAndCorners(canvas, ocrGreen, left, top, right, bottom, fillAlpha = 26, strokeAlpha = 235)

        val displayText = d.label.ifBlank { "Text" }
        val tw = labelTextPaint.measureText(displayText)
        val lh = 21f * density
        val pillW = tw + 14f * density
        val pillLeft = left.coerceIn(4f * density, (vw - pillW - 4f * density).coerceAtLeast(4f * density))
        val pillTop = (top - lh - 3f * density).coerceIn(4f * density, (vh - lh - 4f * density).coerceAtLeast(4f * density))

        labelBgPaint.color = Color.argb(235, 9, 12, 16)
        labelStrokePaint.color = ocrGreen
        rectF.set(pillLeft, pillTop, pillLeft + pillW, pillTop + lh)
        canvas.drawRoundRect(rectF, 5f * density, 5f * density, labelBgPaint)
        canvas.drawRoundRect(rectF, 5f * density, 5f * density, labelStrokePaint)
        canvas.drawText(displayText, pillLeft + 7f * density, pillTop + 14.8f * density, labelTextPaint)
    }

    private fun drawStandardDetection(
        canvas: Canvas,
        d: AiDetection,
        res: AiFrameResult,
        sx: Float,
        sy: Float,
        vw: Float,
        vh: Float,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float
    ) {
        val color = palette[(d.cls and 0x7FFFFFFF) % palette.size]
        drawBoxAndCorners(canvas, color, left, top, right, bottom)
        drawGenericKeypoints(canvas, d.kps, res.srcWidth, res.srcHeight, sx, sy)
        val text = String.format(Locale.US, "%s %.0f%%", d.label, d.score * 100f)
        drawStandardLabelPill(canvas, text, color, left, top, vw, vh)
    }

    private fun drawBoxAndCorners(
        canvas: Canvas,
        color: Int,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        fillAlpha: Int = 28,
        strokeAlpha: Int = 145
    ) {
        boxFillPaint.color = Color.argb(fillAlpha, Color.red(color), Color.green(color), Color.blue(color))
        boxStrokePaint.color = Color.argb(strokeAlpha, Color.red(color), Color.green(color), Color.blue(color))
        cornerPaint.color = color

        rectF.set(left, top, right, bottom)
        canvas.drawRoundRect(rectF, 4f * density, 4f * density, boxFillPaint)
        canvas.drawRoundRect(rectF, 4f * density, 4f * density, boxStrokePaint)

        val bw = right - left
        val bhBox = bottom - top
        val len = (minOf(bw, bhBox) * 0.22f).coerceIn(6f * density, 18f * density)
        canvas.drawLine(left, top, left + len, top, cornerPaint)
        canvas.drawLine(left, top, left, top + len, cornerPaint)
        canvas.drawLine(right - len, top, right, top, cornerPaint)
        canvas.drawLine(right, top, right, top + len, cornerPaint)
        canvas.drawLine(left, bottom - len, left, bottom, cornerPaint)
        canvas.drawLine(left, bottom, left + len, bottom, cornerPaint)
        canvas.drawLine(right - len, bottom, right, bottom, cornerPaint)
        canvas.drawLine(right, bottom - len, right, bottom, cornerPaint)
    }

    private fun drawGenericKeypoints(
        canvas: Canvas,
        kps: List<AiKeypoint>,
        srcW: Int,
        srcH: Int,
        sx: Float,
        sy: Float
    ) {
        if (kps.isEmpty()) return
        val kpRadius = 3.0f * density
        kpFillPaint.color = Color.parseColor("#00F5D4")
        for (kp in kps) {
            if (isValidGenericKp(kp)) {
                val kx = mapKpX(kp.x, srcW, sx)
                val ky = mapKpY(kp.y, srcH, sy)
                canvas.drawCircle(kx, ky, kpRadius, kpFillPaint)
                canvas.drawCircle(kx, ky, kpRadius, kpStrokePaint)
            }
        }
    }

    private fun drawStandardLabelPill(
        canvas: Canvas,
        text: String,
        color: Int,
        anchorX: Float,
        anchorY: Float,
        vw: Float,
        vh: Float
    ) {
        val tw = labelTextPaint.measureText(text)
        val lh = 20f * density
        val pillW = tw + 12f * density
        val pillLeft = anchorX.coerceIn(4f * density, (vw - pillW - 4f * density).coerceAtLeast(4f * density))
        val pillTop = (anchorY - lh - 2f * density).coerceIn(2f * density, (vh - lh - 4f * density).coerceAtLeast(2f * density))
        labelBgPaint.color = color
        canvas.drawRoundRect(pillLeft, pillTop, pillLeft + pillW, pillTop + lh, 4f * density, 4f * density, labelBgPaint)
        canvas.drawText(text, pillLeft + 6f * density, pillTop + 14.5f * density, labelTextPaint)
    }

    private fun formatHandLabel(rawLabel: String): String {
        val parenIdx = rawLabel.indexOf('(')
        val gesture = (if (parenIdx >= 0) rawLabel.substring(0, parenIdx) else rawLabel).trim().uppercase(Locale.US)
        val sideSuffix = if (parenIdx >= 0) rawLabel.substring(parenIdx).trim() else ""
        val sideCn = when (sideSuffix.uppercase(Locale.US)) {
            "(L)" -> "Left"
            "(R)" -> "Right"
            else -> sideSuffix
        }
        val gestureCn = when (gesture) {
            "OK" -> "👌 OK"
            "PALM" -> "🖐 Open palm"
            "PEACE" -> "✌ Peace sign"
            "THUMB_UP" -> "👍 Thumbs up"
            "FIST" -> "✊ Fist"
            "POINT" -> "☝ Pointing"
            "HAND" -> "✋ Hand"
            else -> rawLabel
        }
        return if (sideCn.isNotEmpty() && gestureCn != rawLabel) "$gestureCn·$sideCn" else gestureCn
    }

    private fun formatEmotionLabel(rawLabel: String): String = when (rawLabel.trim().lowercase(Locale.US)) {
        "happy" -> "😊 Happy"
        "surprise" -> "😮 Surprised"
        "neutral" -> "😐 Neutral"
        "angry" -> "😠 Angry"
        "sad" -> "😢 Sad"
        "fear" -> "😨 Fearful"
        "disgust" -> "🤢 Disgusted"
        else -> rawLabel
    }

    private fun emotionColor(rawLabel: String): Int = when (rawLabel.trim().lowercase(Locale.US)) {
        "happy" -> Color.parseColor("#30D158")
        "surprise" -> Color.parseColor("#FFD60A")
        "neutral" -> Color.parseColor("#00B4D8")
        "angry" -> Color.parseColor("#FF3B30")
        "sad" -> Color.parseColor("#58A6FF")
        "fear" -> Color.parseColor("#BF5AF2")
        "disgust" -> Color.parseColor("#FF9F0A")
        else -> Color.parseColor("#00B4D8")
    }

    companion object {
        private const val OVERLAY_TTL_MS = 1200L
        private val POSE_HEAD_EDGES = arrayOf(
            intArrayOf(0, 1),
            intArrayOf(0, 2),
            intArrayOf(1, 3),
            intArrayOf(2, 4)
        )
        private val POSE_TORSO_EDGES = arrayOf(
            intArrayOf(5, 6),
            intArrayOf(5, 11),
            intArrayOf(6, 12),
            intArrayOf(11, 12)
        )
        private val POSE_LEFT_EDGES = arrayOf(
            intArrayOf(5, 7),
            intArrayOf(7, 9),
            intArrayOf(11, 13),
            intArrayOf(13, 15)
        )
        private val POSE_RIGHT_EDGES = arrayOf(
            intArrayOf(6, 8),
            intArrayOf(8, 10),
            intArrayOf(12, 14),
            intArrayOf(14, 16)
        )

        private val HAND_PALM_BRIDGE = intArrayOf(5, 9, 13, 17)
        private val HAND_FINGER_CHAINS = arrayOf(
            intArrayOf(0, 1, 2, 3, 4),     // Thumb
            intArrayOf(0, 5, 6, 7, 8),     // Index
            intArrayOf(0, 9, 10, 11, 12),  // Middle
            intArrayOf(0, 13, 14, 15, 16), // Ring
            intArrayOf(0, 17, 18, 19, 20)  // Pinky
        )
        private val HAND_FINGER_COLORS = intArrayOf(
            Color.parseColor("#FFD60A"), // Thumb: Gold
            Color.parseColor("#30D158"), // Index: Green
            Color.parseColor("#00E5FF"), // Middle: Cyan
            Color.parseColor("#BF5AF2"), // Ring: Purple
            Color.parseColor("#FF375F")  // Pinky: Rose
        )
    }
}
