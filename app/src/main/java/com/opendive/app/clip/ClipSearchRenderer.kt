package com.opendive.app.clip

import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.text.TextPaint
import android.text.TextUtils
import com.opendive.app.AiFrameResult
import com.opendive.app.R
import java.nio.ByteBuffer
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Draws open-vocabulary ("Scene search") results over the live picture: a soft coloured region where
 * each prompt matches, a name tag at its centre, and a compact list of matches.
 *
 * The camera reports a coarse similarity grid (8x8 today) a few times per second. Values are
 * eased towards each new report so regions glide instead of jumping.
 */
class ClipSearchRenderer(private val resources: Resources, private val density: Float, private val sp: Float) {

    /** Draw the regions and name tags (the list is always drawn). */
    var showRegions = true
    /** How many prompts the camera is looking for; shown when nothing matches. */
    var activeCount = 0
    var useBuiltInBank = false
    var userLabelOf: (Int) -> String? = { null }
    /** Colour of a prompt id, so the list, the regions and the editor agree. */
    var colorOf: (Int) -> Int = { id -> PALETTE[(id and 0x7FFFFFFF) % PALETTE.size] }

    private class Region(val cols: Int, val rows: Int) {
        val shown = FloatArray(cols * rows)
        val target = FloatArray(cols * rows)
        val bitmap: Bitmap = Bitmap.createBitmap(cols, rows, Bitmap.Config.ALPHA_8)
        val pixels = ByteBuffer.allocate(bitmap.byteCount)
        var label = ""
    }

    private class Row(val id: Int, var label: String, var target: Float) {
        var shown = 0f
        var present = true
    }

    private val regions = HashMap<Int, Region>()
    private val rows = ArrayList<Row>()
    private var lastStepMs = 0L
    private var hasResult = false

    private val heatPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#9BA7B4")
        textSize = 10f * sp
        letterSpacing = 0.06f
        isFakeBoldText = true
    }
    private val labelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F0F6FC")
        textSize = 12.5f * sp
        isFakeBoldText = true
    }
    private val valuePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#C9D1D9")
        textSize = 11f * sp
    }
    private val tagPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 12f * sp
        isFakeBoldText = true
        setShadowLayer(3f * density, 0f, 1f * density, Color.argb(160, 0, 0, 0))
    }
    private val rect = RectF()
    private val tagRects = ArrayList<RectF>()

    fun reset() {
        regions.clear()
        rows.clear()
        hasResult = false
    }

    fun setResult(result: AiFrameResult) {
        hasResult = true
        val seen = HashSet<Int>()
        val withRegions = HashSet<Int>()
        for (d in result.dets) {
            seen.add(d.cls)
            val label = if (useBuiltInBank) d.label else userLabelOf(d.cls) ?: d.label
            val row = rows.firstOrNull { it.id == d.cls } ?: Row(d.cls, label, d.score).also { rows.add(it) }
            row.label = label
            row.target = d.score.coerceIn(0f, 1f)
            row.present = true

            val cells = d.cells ?: continue
            withRegions.add(d.cls)
            var region = regions[d.cls]
            if (region == null || region.cols != cells.cols || region.rows != cells.rows) {
                region = Region(cells.cols, cells.rows)
                regions[d.cls] = region
            }
            region.label = label
            for (i in region.target.indices) {
                // Level 0..15 from the camera; about 6 is the reporting threshold. Start showing
                // slightly below it so the region has a soft edge.
                region.target[i] = ((cells.levels[i] - 4) / 11f).coerceIn(0f, 1f).pow(1.15f)
            }
        }
        for (row in rows) if (row.id !in seen) { row.present = false; row.target = 0f }
        for ((id, region) in regions) if (id !in withRegions) region.target.fill(0f)
        // Keep the list in the camera's order (best match first), faded-out rows last.
        val order = result.dets.map { it.cls }
        rows.sortBy { val i = order.indexOf(it.id); if (i < 0) Int.MAX_VALUE else i }
    }

    /**
     * @return true while something is still easing towards its target; the caller should then
     * schedule another frame.
     */
    fun draw(canvas: Canvas, vw: Float, vh: Float, mirrorX: Boolean, flipY: Boolean, cardX: Float, cardY: Float): Boolean {
        val now = SystemClock.uptimeMillis()
        val dt = if (lastStepMs == 0L) 16L else (now - lastStepMs).coerceIn(1L, 100L)
        lastStepMs = now
        val k = 1f - exp(-dt / 110f)
        var animating = false

        // ---- ease values ----
        val gone = ArrayList<Int>()
        for ((id, region) in regions) {
            var any = false
            for (i in region.shown.indices) {
                val d = region.target[i] - region.shown[i]
                if (kotlin.math.abs(d) > 0.004f) {
                    region.shown[i] += d * k
                    animating = true
                } else {
                    region.shown[i] = region.target[i]
                }
                if (region.shown[i] > 0.01f) any = true
            }
            if (!any && region.target.all { it == 0f }) gone.add(id)
        }
        for (id in gone) regions.remove(id)
        val rowIt = rows.iterator()
        while (rowIt.hasNext()) {
            val row = rowIt.next()
            val d = row.target - row.shown
            if (kotlin.math.abs(d) > 0.004f) {
                row.shown += d * k
                animating = true
            } else {
                row.shown = row.target
                if (!row.present) rowIt.remove()
            }
        }

        // ---- regions ----
        tagRects.clear()
        if (showRegions) {
            for ((id, region) in regions) {
                val color = colorOf(id)
                for (row in 0 until region.rows) {
                    for (col in 0 until region.cols) {
                        val alpha = (region.shown[row * region.cols + col] * 255f).toInt()
                        region.pixels.put(row * region.bitmap.rowBytes + col, alpha.toByte())
                    }
                }
                region.pixels.rewind()
                region.bitmap.copyPixelsFromBuffer(region.pixels)
                heatPaint.color = color
                heatPaint.alpha = 118
                canvas.save()
                canvas.scale(if (mirrorX) -1f else 1f, if (flipY) -1f else 1f, vw / 2f, vh / 2f)
                rect.set(0f, 0f, vw, vh)
                canvas.drawBitmap(region.bitmap, null, rect, heatPaint)
                canvas.restore()
            }
            for ((id, region) in regions) drawTag(canvas, id, region, vw, vh, mirrorX, flipY)
        }

        drawCard(canvas, cardX, cardY, vw)
        return animating
    }

    private fun drawTag(canvas: Canvas, id: Int, region: Region, vw: Float, vh: Float, mirrorX: Boolean, flipY: Boolean) {
        var peak = 0f
        for (v in region.shown) peak = max(peak, v)
        if (peak < 0.22f) return
        // Centre of the strongest part of the region.
        val floor = peak * 0.6f
        var sx = 0f; var sy = 0f; var sw = 0f
        for (i in region.shown.indices) {
            val w = region.shown[i] - floor
            if (w <= 0f) continue
            sx += ((i % region.cols) + 0.5f) * w
            sy += ((i / region.cols) + 0.5f) * w
            sw += w
        }
        if (sw <= 0f) return
        var cx = sx / sw / region.cols * vw
        var cy = sy / sw / region.rows * vh
        if (mirrorX) cx = vw - cx
        if (flipY) cy = vh - cy

        val color = colorOf(id)
        val alpha = ((peak - 0.22f) / 0.25f).coerceIn(0f, 1f)
        val text = TextUtils.ellipsize(region.label, tagPaint, 180f * density, TextUtils.TruncateAt.END).toString()
        val tw = tagPaint.measureText(text)
        val padX = 9f * density
        val h = 24f * density
        val w = tw + padX * 2f + 12f * density
        val left = (cx - w / 2f).coerceIn(6f * density, max(6f * density, vw - w - 6f * density))
        var top = (cy - h / 2f).coerceIn(52f * density, max(52f * density, vh - h - 6f * density))
        // Do not stack tags on top of each other.
        rect.set(left, top, left + w, top + h)
        var tries = 0
        while (tries < 6 && tagRects.any { RectF.intersects(it, rect) }) {
            top = min(top + h + 4f * density, vh - h - 6f * density)
            rect.set(left, top, left + w, top + h)
            tries++
        }
        tagRects.add(RectF(rect))

        fill.color = Color.argb((205 * alpha).toInt(), 10, 14, 20)
        canvas.drawRoundRect(rect, h / 2f, h / 2f, fill)
        stroke.color = color
        stroke.alpha = (220 * alpha).toInt()
        stroke.strokeWidth = 1.4f * density
        canvas.drawRoundRect(rect, h / 2f, h / 2f, stroke)
        fill.color = color
        fill.alpha = (255 * alpha).toInt()
        canvas.drawCircle(rect.left + padX + 2f * density, rect.centerY(), 3.6f * density, fill)
        tagPaint.alpha = (255 * alpha).toInt()
        canvas.drawText(text, rect.left + padX + 10f * density, rect.centerY() + 4.3f * density, tagPaint)
    }

    private fun drawCard(canvas: Canvas, x: Float, y: Float, vw: Float) {
        val padX = 11f * density
        val padY = 9f * density
        val visible = rows.filter { it.shown > 0.01f || it.present }.take(5)

        if (visible.isEmpty()) {
            if (!hasResult) return
            val text = when {
                useBuiltInBank -> "Camera vocabulary · No matches"
                activeCount > 0 -> "No matches · $activeCount active"
                else -> "No search terms yet"
            }
            val w = valuePaint.measureText(text) + padX * 2f
            val h = 26f * density
            rect.set(x, y, x + w, y + h)
            fill.color = Color.argb(190, 10, 14, 20)
            canvas.drawRoundRect(rect, h / 2f, h / 2f, fill)
            valuePaint.color = Color.parseColor("#9BA7B4")
            canvas.drawText(text, x + padX, y + 17.5f * density, valuePaint)
            return
        }

        val count = visible.count { it.present }
        val title = "Scene search · ${resources.getQuantityString(R.plurals.scene_matches, count, count)}"
        val maxW = min(vw * 0.44f, 330f * density)
        var nameW = titlePaint.measureText(title)
        for (r in visible) nameW = max(nameW, labelPaint.measureText(r.label) + 62f * density)
        val w = (nameW + padX * 2f).coerceIn(190f * density, max(190f * density, maxW))
        val titleH = 17f * density
        val rowH = 29f * density
        val h = padY * 2f + titleH + visible.size * rowH - 4f * density

        rect.set(x, y, x + w, y + h)
        fill.color = Color.argb(214, 10, 14, 20)
        canvas.drawRoundRect(rect, 14f * density, 14f * density, fill)
        stroke.color = Color.argb(46, 255, 255, 255)
        stroke.strokeWidth = 1f * density
        canvas.drawRoundRect(rect, 14f * density, 14f * density, stroke)
        canvas.drawText(title, x + padX, y + padY + 9.5f * density, titlePaint)

        visible.forEachIndexed { i, row ->
            val ry = y + padY + titleH + i * rowH
            val color = colorOf(row.id)
            val a = if (row.present) 1f else (row.shown / max(0.05f, row.target.coerceAtLeast(row.shown))).coerceIn(0f, 1f)
            fill.color = color
            fill.alpha = (255 * a).toInt()
            canvas.drawCircle(x + padX + 4f * density, ry + 9f * density, 4f * density, fill)

            val pct = "${(row.shown * 100f).toInt().coerceIn(0, 100)}%"
            val pctW = valuePaint.measureText(pct)
            valuePaint.color = Color.parseColor("#C9D1D9")
            valuePaint.alpha = (255 * a).toInt()
            canvas.drawText(pct, x + w - padX - pctW, ry + 13f * density, valuePaint)

            labelPaint.alpha = (255 * a).toInt()
            val avail = w - padX * 2f - 16f * density - pctW - 8f * density
            val name = TextUtils.ellipsize(row.label, labelPaint, avail, TextUtils.TruncateAt.END).toString()
            canvas.drawText(name, x + padX + 16f * density, ry + 13.5f * density, labelPaint)

            val barL = x + padX + 16f * density
            val barR = x + w - padX
            val barT = ry + 19f * density
            val barB = barT + 3f * density
            fill.color = Color.argb(38, 255, 255, 255)
            rect.set(barL, barT, barR, barB)
            canvas.drawRoundRect(rect, 2f * density, 2f * density, fill)
            fill.color = color
            fill.alpha = (235 * a).toInt()
            rect.set(barL, barT, barL + (barR - barL) * row.shown.coerceIn(0f, 1f), barB)
            canvas.drawRoundRect(rect, 2f * density, 2f * density, fill)
        }
    }

    companion object {
        /** Distinct on dark video, readable for the common colour-vision deficiencies. */
        val PALETTE = intArrayOf(
            Color.parseColor("#00E5C7"),
            Color.parseColor("#FFB020"),
            Color.parseColor("#FF5C8A"),
            Color.parseColor("#58A6FF"),
            Color.parseColor("#B6E63A"),
            Color.parseColor("#B58CFF"),
            Color.parseColor("#FF7A45"),
            Color.parseColor("#7DD3FC")
        )
    }
}
