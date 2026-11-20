package com.opendive.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.net.Uri
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.widget.MediaController
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.chip.Chip
import com.opendive.app.databinding.ActivityMediaViewerBinding
import org.json.JSONArray
import java.io.File
import java.util.Locale

class MediaViewerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMediaViewerBinding
    private var photo: Bitmap? = null
    private var balance: PhotoWhiteBalance? = null
    private var showCorrected = false
    private var sampling = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMediaViewerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnClose.setOnClickListener { finish() }

        val path = intent.getStringExtra("file_path") ?: return finish()
        val file = File(path)
        if (!file.exists()) {
            finish()
            return
        }

        binding.tvFileName.text = file.name
        binding.btnExport.setOnClickListener { export(file) }

        if (file.name.endsWith(".mp4", ignoreCase = true)) {
            binding.videoView.visibility = View.VISIBLE
            binding.highlightBar.visibility = View.VISIBLE
            setupAiHighlights(file)

            val mc = MediaController(this)
            mc.setAnchorView(binding.videoView)
            binding.videoView.setMediaController(mc)
            binding.videoView.setVideoURI(Uri.fromFile(file))
            binding.videoView.setOnPreparedListener { mp ->
                mp.isLooping = true
                binding.videoView.start()
            }
        } else {
            val saved = savedInstanceState?.getFloatArray("photo_balance")
            if (saved?.size == 3) balance = PhotoWhiteBalance(saved[0], saved[1], saved[2])
            showCorrected = savedInstanceState?.getBoolean("photo_corrected") == true
            openPhoto(file)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        balance?.let { outState.putFloatArray("photo_balance", floatArrayOf(it.red, it.green, it.blue)) }
        outState.putBoolean("photo_corrected", showCorrected)
    }

    private fun openPhoto(file: File) {
        binding.btnExport.isEnabled = false
        Thread {
            val decoded = BitmapFactory.decodeFile(file.absolutePath)
            runOnUiThread {
                if (isFinishing || isDestroyed) {
                    decoded?.recycle()
                    return@runOnUiThread
                }
                if (decoded == null) {
                    Toast.makeText(this, R.string.photo_open_failed, Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                photo = decoded
                binding.ivPhoto.setImageBitmap(decoded)
                binding.ivPhoto.visibility = View.VISIBLE
                binding.photoBalanceBar.visibility = View.VISIBLE
                binding.btnExport.isEnabled = true
                updatePhotoPreview()
            }
        }.start()
        binding.btnSampleNeutral.setOnClickListener {
            sampling = true
            updatePhotoPreview()
        }
        binding.btnComparePhoto.setOnClickListener {
            showCorrected = sampling || !showCorrected
            sampling = false
            updatePhotoPreview()
        }
        binding.ivPhoto.setOnTouchListener { _, event ->
            if (!sampling) return@setOnTouchListener false
            if (event.actionMasked == MotionEvent.ACTION_UP) {
                binding.ivPhoto.performClick()
                sampleNeutral(event.x, event.y)
            }
            true
        }
    }

    private fun sampleNeutral(x: Float, y: Float) {
        val source = photo ?: return
        val view = binding.ivPhoto
        val drawable = view.drawable ?: return
        val inverse = Matrix()
        if (!view.imageMatrix.invert(inverse)) return
        val position = floatArrayOf(x - view.paddingLeft, y - view.paddingTop)
        inverse.mapPoints(position)
        if (position[0] < 0 || position[0] >= drawable.intrinsicWidth ||
            position[1] < 0 || position[1] >= drawable.intrinsicHeight) return

        val px = (position[0] * source.width / drawable.intrinsicWidth).toInt()
        val py = (position[1] * source.height / drawable.intrinsicHeight).toInt()
        val radius = (minOf(source.width, source.height) / 70).coerceIn(4, 20)
        val left = maxOf(0, px - radius)
        val top = maxOf(0, py - radius)
        val width = minOf(source.width, px + radius + 1) - left
        val height = minOf(source.height, py + radius + 1) - top
        val pixels = IntArray(width * height)
        source.getPixels(pixels, 0, width, left, top, width, height)
        val next = PhotoWhiteBalance.fromPatch(pixels)
        if (next == null) {
            binding.tvPhotoBalance.setText(R.string.photo_balance_retry)
            return
        }
        balance = next
        showCorrected = true
        sampling = false
        updatePhotoPreview()
    }

    private fun updatePhotoPreview() {
        val corrected = showCorrected && !sampling && balance != null
        binding.ivPhoto.colorFilter = if (corrected) balance?.filter() else null
        binding.tvPhotoBalance.setText(when {
            sampling -> R.string.photo_balance_pick
            corrected -> R.string.photo_balance_applied
            balance != null -> R.string.photo_balance_original
            else -> R.string.photo_balance_ready
        })
        binding.btnComparePhoto.visibility = if (balance != null) View.VISIBLE else View.GONE
        binding.btnComparePhoto.setText(if (corrected) R.string.photo_balance_show_original else R.string.photo_balance_show_corrected)
        binding.btnExport.setText(if (corrected) R.string.photo_export_corrected else R.string.photo_export_original)
    }

    private fun PhotoWhiteBalance.filter() = ColorMatrixColorFilter(ColorMatrix().apply {
        setScale(red, green, blue, 1f)
    })

    private fun export(file: File) {
        val source = photo
        val gains = balance.takeIf { showCorrected && !sampling && source != null }
        binding.btnExport.isEnabled = false
        Thread {
            val ok = runCatching {
                if (gains != null && source != null) exportCorrected(file, source, gains)
                else MediaStoreHelper.exportToSystemGallery(this, file)
            }.getOrDefault(false)
            runOnUiThread {
                binding.btnExport.isEnabled = true
                val message = when {
                    !ok -> getString(R.string.photo_export_failed)
                    gains != null -> getString(R.string.photo_corrected_saved)
                    source != null -> getString(R.string.photo_original_saved)
                    else -> "Saved to DCIM/OpenDive"
                }
                Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    private fun exportCorrected(file: File, source: Bitmap, gains: PhotoWhiteBalance): Boolean {
        val copy = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        try {
            Canvas(copy).drawBitmap(source, 0f, 0f, Paint().apply { colorFilter = gains.filter() })
            val temp = File.createTempFile("photo-aqua-", ".jpg", cacheDir)
            try {
                val encoded = temp.outputStream().use { copy.compress(Bitmap.CompressFormat.JPEG, 95, it) }
                return encoded && MediaStoreHelper.exportToSystemGallery(this, temp, "${file.nameWithoutExtension}_Aqua.jpg")
            } finally {
                temp.delete()
            }
        } finally {
            copy.recycle()
        }
    }

    private fun setupAiHighlights(file: File) {
        val sidecar = File(file.parentFile, "${file.name}.highlights.json")
        val loaded = ArrayList<AiHighlight>()
        if (sidecar.exists()) {
            try {
                val arr = JSONArray(sidecar.readText())
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val time = o.optInt("ts", -1)
                    val label = o.optString("label")
                    if (time in 0..Int.MAX_VALUE / 1000 && label.isNotBlank()) {
                        loaded.add(AiHighlight(time, label, o.optDouble("score", 0.5).toFloat()))
                    }
                }
            } catch (_: Exception) {
            }
        }
        binding.tvHighlights.visibility = if (loaded.isNotEmpty()) View.VISIBLE else View.GONE
        binding.chipHighlights.removeAllViews()
        for (hl in loaded) {
            val chip = Chip(this).apply {
                text = String.format(Locale.US, "%02d:%02d %s", hl.timestampSec / 60, hl.timestampSec % 60, hl.label)
                textSize = 11f
                setOnClickListener {
                    binding.videoView.seekTo(hl.timestampSec * 1000)
                    binding.videoView.start()
                }
            }
            binding.chipHighlights.addView(chip)
        }
        binding.btnClip15s.setOnClickListener {
            val curSec = binding.videoView.currentPosition / 1000
            binding.btnClip15s.isEnabled = false
            binding.btnClip15s.text = "Trimming…"
            Thread {
                val baseName = file.nameWithoutExtension
                val outClip = File(MediaStoreHelper.getMediaDir(this), "${baseName}_HL_${curSec}s.mp4")
                val ok = runCatching {
                    Mp4ClipTrimmer.trim(file, outClip, curSec, 15) &&
                        MediaStoreHelper.exportToSystemGallery(this, outClip)
                }.getOrDefault(false)
                runOnUiThread {
                    binding.btnClip15s.isEnabled = true
                    binding.btnClip15s.setText(R.string.export_clip)
                    Toast.makeText(
                        this,
                        if (ok) "Clip exported: ${outClip.name}" else getString(R.string.photo_export_failed),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }.start()
        }
    }
}
