package com.opendive.app

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object MediaStoreHelper {
    private val fmt = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)

    private fun captureTimestamp() = synchronized(fmt) { fmt.format(Date()) }

    fun getMediaDir(context: Context): File {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        val dir = File(base, "LicheeCamMedia")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun newPhotoFile(context: Context): File {
        return File(getMediaDir(context), "IMG_${captureTimestamp()}.jpg")
    }

    fun newVideoFile(context: Context): File {
        return File(getMediaDir(context), "VID_${captureTimestamp()}.mp4")
    }

    fun listMediaFiles(context: Context): List<File> {
        val dir = getMediaDir(context)
        val files = dir.listFiles { f ->
            f.isFile && (f.name.endsWith(".jpg", ignoreCase = true) || f.name.endsWith(".mp4", ignoreCase = true))
        } ?: return emptyList()
        return files.sortedByDescending { it.lastModified() }
    }

    fun formatSize(bytes: Long): String {
        return when {
            bytes >= 1024L * 1024L -> String.format(Locale.US, "%.2f MB", bytes / (1024f * 1024f))
            bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024f)
            else -> "$bytes B"
        }
    }

    fun exportToSystemGallery(context: Context, file: File, displayName: String = file.name): Boolean {
        val isVideo = displayName.endsWith(".mp4", ignoreCase = true)
        val mime = if (isVideo) "video/mp4" else "image/jpeg"
        val collection = if (isVideo) {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(
                    MediaStore.MediaColumns.RELATIVE_PATH,
                    "${Environment.DIRECTORY_DCIM}/OpenDive"
                )
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }

        val resolver = context.contentResolver
        val uri = resolver.insert(collection, values) ?: return false
        return try {
            val stream = resolver.openOutputStream(uri) ?: error("Could not open destination")
            stream.use { out ->
                FileInputStream(file).use { input ->
                    input.copyTo(out)
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
            true
        } catch (_: Exception) {
            resolver.delete(uri, null, null)
            false
        }
    }
}
