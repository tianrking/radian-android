package com.opendive.app

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.max

/**
 * Lossless MP4 highlight trimmer backed by MediaExtractor + MediaMuxer.
 * Cuts a 15-second clip around a detected highlight without re-encoding.
 */
object Mp4ClipTrimmer {
    fun trim(srcFile: File, dstFile: File, centerSec: Int, durationSec: Int = 15): Boolean {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        return try {
            extractor.setDataSource(srcFile.absolutePath)
            var videoTrackIdx = -1
            var videoFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("video/")) {
                    videoTrackIdx = i
                    videoFormat = fmt
                    break
                }
            }
            if (videoTrackIdx < 0 || videoFormat == null) return false

            extractor.selectTrack(videoTrackIdx)
            val startUs = max(0L, (centerSec - durationSec / 2) * 1_000_000L)
            val endUs = startUs + durationSec * 1_000_000L
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            muxer = MediaMuxer(dstFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val outTrack = muxer.addTrack(videoFormat)
            muxer.start()

            val buf = ByteBuffer.allocate(512 * 1024)
            val info = MediaCodec.BufferInfo()
            var basePtsUs = -1L
            var framesWritten = 0

            while (true) {
                val sampleSize = extractor.readSampleData(buf, 0)
                if (sampleSize < 0) break
                val pts = extractor.sampleTime
                if (pts > endUs) break

                if (basePtsUs < 0L) basePtsUs = pts
                info.offset = 0
                info.size = sampleSize
                info.presentationTimeUs = (pts - basePtsUs).coerceAtLeast(0L)
                @Suppress("DEPRECATION")
                info.flags = if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                    MediaCodec.BUFFER_FLAG_KEY_FRAME
                } else {
                    0
                }
                muxer.writeSampleData(outTrack, buf, info)
                framesWritten++
                extractor.advance()
            }

            framesWritten > 0
        } catch (_: Exception) {
            false
        } finally {
            try {
                muxer?.stop()
            } catch (_: Exception) {
            }
            try {
                muxer?.release()
            } catch (_: Exception) {
            }
            try {
                extractor.release()
            } catch (_: Exception) {
            }
        }
    }
}
