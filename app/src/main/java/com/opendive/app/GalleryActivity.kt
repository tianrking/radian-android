package com.opendive.app

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.opendive.app.databinding.ActivityGalleryBinding
import com.opendive.app.databinding.ItemMediaGridBinding
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class GalleryActivity : AppCompatActivity() {

    private lateinit var binding: ActivityGalleryBinding
    private val items = ArrayList<File>()
    private lateinit var adapter: MediaAdapter
    private val thumbExecutor = Executors.newFixedThreadPool(2)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityGalleryBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnBack.setOnClickListener { finish() }

        adapter = MediaAdapter()
        binding.recyclerView.layoutManager = GridLayoutManager(this, 3)
        binding.recyclerView.adapter = adapter

        reloadFiles()
    }

    override fun onResume() {
        super.onResume()
        reloadFiles()
    }

    private fun reloadFiles() {
        items.clear()
        items.addAll(MediaStoreHelper.listMediaFiles(this))
        adapter.notifyDataSetChanged()
        binding.tvCount.text = resources.getQuantityString(R.plurals.gallery_items, items.size, items.size)
        binding.tvEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun confirmDelete(file: File) {
        AlertDialog.Builder(this)
            .setTitle("Delete file")
            .setMessage("Delete ${file.name}?")
            .setPositiveButton("Delete") { _, _ ->
                if (file.exists()) file.delete()
                reloadFiles()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun onDestroy() {
        thumbExecutor.shutdownNow()
        super.onDestroy()
    }

    inner class MediaAdapter : RecyclerView.Adapter<MediaAdapter.VH>() {
        private val dateFmt = SimpleDateFormat("MM-dd HH:mm", Locale.US)

        inner class VH(val b: ItemMediaGridBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val b = ItemMediaGridBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return VH(b)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val file = items[position]
            val isVideo = file.name.endsWith(".mp4", ignoreCase = true)
            holder.b.tvTypeBadge.text = if (isVideo) "MP4" else "JPG"
            holder.b.tvTypeBadge.setTextColor(
                if (isVideo) Color.parseColor("#FF3B30") else Color.parseColor("#00B4D8")
            )
            holder.b.tvName.text = file.name
            holder.b.tvMeta.text = "${MediaStoreHelper.formatSize(file.length())} · ${dateFmt.format(Date(file.lastModified()))}"

            holder.b.ivThumb.setImageDrawable(null)
            holder.b.ivThumb.tag = file.absolutePath
            thumbExecutor.execute {
                val bmp = loadThumb(file, isVideo)
                holder.b.ivThumb.post {
                    if (holder.b.ivThumb.tag == file.absolutePath && bmp != null) {
                        holder.b.ivThumb.setImageBitmap(bmp)
                    }
                }
            }

            holder.b.root.setOnClickListener {
                val intent = Intent(this@GalleryActivity, MediaViewerActivity::class.java)
                intent.putExtra("file_path", file.absolutePath)
                startActivity(intent)
            }

            holder.b.btnDelete.setOnClickListener {
                confirmDelete(file)
            }
        }

        private fun loadThumb(file: File, isVideo: Boolean): Bitmap? {
            return try {
                if (isVideo) {
                    val mmr = MediaMetadataRetriever()
                    mmr.setDataSource(file.absolutePath)
                    val frame = mmr.getFrameAtTime(0)
                    mmr.release()
                    frame
                } else {
                    val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                    BitmapFactory.decodeFile(file.absolutePath, opts)
                }
            } catch (_: Exception) {
                null
            }
        }
    }
}
