package com.opendive.app

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.io.File
import java.nio.ByteBuffer

/**
 * Records incoming Annex-B H.264 access units directly into a standard .mp4 file
 * using Android's MediaMuxer (zero re-encoding, zero CPU overhead).
 */
class Mp4Recorder(
    private var width: Int = 1280,
    private var height: Int = 720
) {
    private val lock = Any()
    private var muxer: MediaMuxer? = null
    private var trackIndex = -1
    private var muxerStarted = false
    private var recording = false
    private var waitingForIdr = true
    private var basePtsUs = -1L
    private var lastWrittenPtsUs = -1L
    private var frameCount = 0L
    private var outputFile: File? = null

    fun isRecording(): Boolean = synchronized(lock) { recording }

    fun getOutputFile(): File? = synchronized(lock) { outputFile }

    /** Current position on the written MP4 timeline, unavailable while waiting for a keyframe. */
    fun highlightPositionSeconds(): Int? = synchronized(lock) {
        if (recording && !waitingForIdr && lastWrittenPtsUs >= 0L) {
            (lastWrittenPtsUs / 1_000_000L).toInt()
        } else {
            null
        }
    }

    fun updateVideoSize(w: Int, h: Int) {
        synchronized(lock) {
            if (w > 0 && h > 0 && !muxerStarted) {
                width = w
                height = h
            }
        }
    }

    fun notifyPacketLoss() {
        synchronized(lock) {
            if (recording) {
                waitingForIdr = true
            }
        }
    }

    fun start(file: File) {
        synchronized(lock) {
            if (recording) return
            outputFile = file
            recording = true
            waitingForIdr = true
            muxerStarted = false
            trackIndex = -1
            frameCount = 0L
            basePtsUs = -1L
            lastWrittenPtsUs = -1L
            try {
                muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to create MediaMuxer", e)
                recording = false
                muxer = null
            }
        }
    }

    fun feedAccessUnit(data: ByteArray, length: Int, isKeyFrame: Boolean, ptsUs: Long = -1L) {
        synchronized(lock) {
            if (!recording) return
            val m = muxer ?: return

            if (waitingForIdr) {
                if (!isKeyFrame) return
                if (!muxerStarted) {
                    val (sps, pps) = H264HardwarePlayer.extractSpsPps(data, length)
                    if (sps == null || pps == null) return

                    try {
                        val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
                        fmt.setByteBuffer("csd-0", ByteBuffer.wrap(sps))
                        fmt.setByteBuffer("csd-1", ByteBuffer.wrap(pps))
                        trackIndex = m.addTrack(fmt)
                        m.start()
                        muxerStarted = true
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to start MediaMuxer", e)
                        stopInternalLocked(deleteIfEmpty = true)
                        return
                    }
                }
                waitingForIdr = false
            }

            if (!muxerStarted || trackIndex < 0) return

            val samplePtsUs = computeMonotonicPtsUsLocked(ptsUs)

            try {
                val info = MediaCodec.BufferInfo().apply {
                    offset = 0
                    size = length
                    presentationTimeUs = samplePtsUs
                    flags = if (isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                }
                m.writeSampleData(trackIndex, ByteBuffer.wrap(data, 0, length), info)
                lastWrittenPtsUs = samplePtsUs
                frameCount++
            } catch (e: Exception) {
                Log.e(TAG, "writeSampleData failed", e)
            }
        }
    }

    private fun computeMonotonicPtsUsLocked(rawPtsUs: Long): Long {
        val rawRelativeUs = if (rawPtsUs >= 0L) {
            if (basePtsUs < 0L) {
                basePtsUs = rawPtsUs
                0L
            } else {
                val rel = rawPtsUs - basePtsUs
                if (lastWrittenPtsUs >= 0L && (rel < lastWrittenPtsUs || rel - lastWrittenPtsUs > 5_000_000L)) {
                    val next = lastWrittenPtsUs + 33_333L
                    basePtsUs = rawPtsUs - next
                    next
                } else {
                    rel
                }
            }
        } else {
            frameCount * 33_333L
        }
        return if (lastWrittenPtsUs < 0L) {
            rawRelativeUs.coerceAtLeast(0L)
        } else {
            rawRelativeUs.coerceAtLeast(lastWrittenPtsUs + 1000L)
        }
    }

    fun stop(): File? {
        synchronized(lock) {
            return stopInternalLocked(deleteIfEmpty = frameCount == 0L)
        }
    }

    private fun stopInternalLocked(deleteIfEmpty: Boolean): File? {
        recording = false
        val file = outputFile
        if (muxerStarted) {
            try {
                muxer?.stop()
            } catch (e: Exception) {
                Log.w(TAG, "muxer.stop() warning", e)
            }
        }
        try {
            muxer?.release()
        } catch (_: Exception) {
        }
        muxer = null
        muxerStarted = false
        trackIndex = -1

        if (deleteIfEmpty && file != null && file.exists()) {
            file.delete()
            return null
        }
        return file
    }

    companion object {
        private const val TAG = "Mp4Recorder"
    }
}
