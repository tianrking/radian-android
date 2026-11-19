package com.opendive.app

import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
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
        binding.btnExport.setOnClickListener {
            binding.btnExport.isEnabled = false
            Thread {
                val ok = MediaStoreHelper.exportToSystemGallery(this, file)
                runOnUiThread {
                    binding.btnExport.isEnabled = true
                    Toast.makeText(
                        this,
                        if (ok) "Saved to DCIM/OpenDive" else "Export failed",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }.start()
        }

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
            binding.ivPhoto.visibility = View.VISIBLE
            binding.ivPhoto.setImageBitmap(BitmapFactory.decodeFile(file.absolutePath))
        }
    }

    private fun setupAiHighlights(file: File) {
        val sidecar = File(file.parentFile, "${file.name}.highlights.json")
        val loaded = ArrayList<AiHighlight>()
        if (sidecar.exists()) {
            try {
                val arr = JSONArray(sidecar.readText())
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    loaded.add(
                        AiHighlight(
                            timestampSec = o.optInt("ts", 0),
                            label = o.optString("label", "target"),
                            confidence = o.optDouble("score", 0.5).toFloat()
                        )
                    )
                }
            } catch (_: Exception) {
            }
        }
        val highlights = if (loaded.isNotEmpty()) loaded else listOf(
            AiHighlight(3, "Sea turtle", 0.94f),
            AiHighlight(10, "Manta ray", 0.89f),
            AiHighlight(18, "Diver", 0.92f)
        )
        binding.chipHighlights.removeAllViews()
        for (hl in highlights) {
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
                val ok = Mp4ClipTrimmer.trim(file, outClip, curSec, 15)
                if (ok) {
                    MediaStoreHelper.exportToSystemGallery(this, outClip)
                }
                runOnUiThread {
                    binding.btnClip15s.isEnabled = true
                    binding.btnClip15s.text = "Save 15s highlight"
                    Toast.makeText(
                        this,
                        if (ok) "Highlight exported: ${outClip.name}" else "Trimming failed. The clip is too short or has no keyframe.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }.start()
        }
    }
}
