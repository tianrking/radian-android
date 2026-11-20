package com.opendive.app

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer

/**
 * Low-latency hardware H.264 decoder backed by Android MediaCodec.
 * Decouples UDP RX from MediaCodec input and output via a bounded frame queue,
 * a dedicated LicheeDecIn input thread, and a dedicated LicheeDecOut render thread.
 */
class H264HardwarePlayer(
    private val width: Int = 1280,
    private val height: Int = 720,
    private val onKeyframeNeeded: (() -> Unit)? = null,
    private val onFrameRendered: ((Long, Boolean) -> Unit)? = null,
    private val onVideoSizeChanged: ((Int, Int) -> Unit)? = null
) {
    private val lifecycleLock = Any()
    private val codecStateLock = Object()
    private val frameQueue = PreviewFrameQueue()
    private val sourcePts = LinkedHashMap<Long, Long>()

    val droppedForBackpressure: Long
        get() = frameQueue.droppedForBackpressure

    @Volatile
    private var workersRunning = false
    private var decInThread: Thread? = null
    private var decOutThread: Thread? = null

    @Volatile
    private var codec: MediaCodec? = null
    @Volatile
    private var surface: Surface? = null
    @Volatile
    private var configured = false
    @Volatile
    private var codecReady = false
    @Volatile
    private var waitingForIdr = true
    private var activeCodecUsers = 0

    private var activeEpoch = 0L
    private var basePtsUs = -1L
    private var lastQueuedPtsUs = -1L
    private val bufferInfo = MediaCodec.BufferInfo()

    @Volatile
    var decodedFrames: Long = 0
        private set

    fun setSurface(newSurface: Surface?) {
        synchronized(lifecycleLock) {
            if (surface === newSurface) return
            surface = newSurface
            if (newSurface == null) {
                stopWorkersLocked()
            } else {
                if (configured) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        val updated = updateOutputSurfaceSafely(newSurface)
                        if (!updated) {
                            releaseCodecSafely()
                        }
                    } else {
                        releaseCodecSafely()
                    }
                }
                ensureWorkersStartedLocked()
            }
        }
    }

    fun reset() {
        synchronized(lifecycleLock) {
            stopWorkersLocked()
            frameQueue.reset()
            synchronized(sourcePts) { sourcePts.clear() }
            decodedFrames = 0
            basePtsUs = -1L
            lastQueuedPtsUs = -1L
            activeEpoch = frameQueue.epoch
            waitingForIdr = true
        }
    }

    fun feedAccessUnit(data: ByteArray, length: Int, isKeyFrame: Boolean, ptsUs: Long = -1L) {
        if (length <= 0) return
        val activeSurface = surface ?: return
        if (!activeSurface.isValid) return

        if (!workersRunning) {
            synchronized(lifecycleLock) {
                if (surface?.isValid == true) {
                    ensureWorkersStartedLocked()
                }
            }
        }
        if (!workersRunning) return

        if (frameQueue.offer(data, length, isKeyFrame, ptsUs)) {
            onKeyframeNeeded?.invoke()
        }
    }

    fun notifyPacketLoss() {
        frameQueue.invalidate()
    }

    private fun ensureWorkersStartedLocked() {
        if (workersRunning) return
        workersRunning = true
        decInThread = Thread({ runDecoderInputLoop() }, "LicheeDecIn").apply { start() }
        decOutThread = Thread({ runDecoderOutputLoop() }, "LicheeDecOut").apply { start() }
    }

    private fun stopWorkersLocked() {
        workersRunning = false
        synchronized(codecStateLock) {
            codecReady = false
            waitingForIdr = true
            codecStateLock.notifyAll()
        }
        val inT = decInThread
        val outT = decOutThread
        decInThread = null
        decOutThread = null
        inT?.interrupt()
        outT?.interrupt()
        frameQueue.invalidate()
        try {
            inT?.join(1000L)
        } catch (_: InterruptedException) {
        }
        try {
            outT?.join(1000L)
        } catch (_: InterruptedException) {
        }
        releaseCodecSafely()
    }

    private fun runDecoderInputLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
        while (workersRunning) {
            val frame = try {
                frameQueue.take()
            } catch (_: InterruptedException) {
                if (!workersRunning) break
                continue
            }

            if (!workersRunning) break
            if (frame.epoch != frameQueue.epoch) continue
            val activeSurface = surface
            if (activeSurface == null || !activeSurface.isValid) {
                waitingForIdr = true
                continue
            }

            if (frame.epoch != activeEpoch) {
                if (!frame.isKeyFrame) {
                    waitingForIdr = true
                    continue
                }
                activeEpoch = frame.epoch
                waitingForIdr = false
            } else if (waitingForIdr) {
                if (!frame.isKeyFrame) continue
                waitingForIdr = false
            }

            if (!configured) {
                if (!frame.isKeyFrame) {
                    waitingForIdr = true
                    continue
                }
                val spsPps = extractSpsPps(frame.data, frame.data.size)
                if (!initCodec(activeSurface, spsPps.first, spsPps.second)) {
                    waitingForIdr = true
                    continue
                }
            }

            val submitPtsUs = computeNormalizedPts(frame.ptsUs)
            val mc = acquireActiveCodec()
            if (mc == null) {
                waitingForIdr = true
                continue
            }

            var codecBroken = false
            try {
                var inIdx = -1
                var attempts = 0
                while (workersRunning && codecReady) {
                    inIdx = mc.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0 || !frame.isKeyFrame || attempts >= 2) break
                    attempts++
                }

                if (inIdx >= 0) {
                    val inBuf = mc.getInputBuffer(inIdx)
                    if (inBuf == null || frame.epoch != frameQueue.epoch) {
                        mc.queueInputBuffer(inIdx, 0, 0, submitPtsUs, 0)
                        if (inBuf == null) waitForNextKeyframe()
                    } else {
                        inBuf.clear()
                        if (frame.data.size > inBuf.capacity()) {
                            Log.w(TAG, "Frame too large (${frame.data.size} > ${inBuf.capacity()}), dropping")
                            mc.queueInputBuffer(inIdx, 0, 0, submitPtsUs, 0)
                            waitForNextKeyframe()
                        } else {
                            inBuf.put(frame.data, 0, frame.data.size)
                            val flags = if (frame.isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                            if (onFrameRendered != null && frame.ptsUs >= 0) synchronized(sourcePts) {
                                if (sourcePts.size == 64) sourcePts.remove(sourcePts.keys.first())
                                sourcePts[submitPtsUs] = (frame.ptsUs * 90L + 500L) / 1000L
                            }
                            mc.queueInputBuffer(inIdx, 0, frame.data.size, submitPtsUs, flags)
                            lastQueuedPtsUs = submitPtsUs
                        }
                    }
                } else {
                    // Input queue full: drop frame and wait for next IDR to prevent latency buildup
                    waitForNextKeyframe()
                }
            } catch (e: Exception) {
                if (workersRunning && codecReady) {
                    Log.e(TAG, "MediaCodec input error, resetting decoder", e)
                    codecBroken = true
                }
            } finally {
                releaseActiveCodec()
            }

            if (codecBroken) {
                releaseCodecSafely()
                waitForNextKeyframe()
            }
        }
    }

    private fun waitForNextKeyframe() {
        waitingForIdr = true
        if (workersRunning) onKeyframeNeeded?.invoke()
    }

    private fun runDecoderOutputLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
        val presentation = PreviewPresentationClock()
        var presentedEpoch = frameQueue.epoch
        while (workersRunning) {
            val mc = waitForAndAcquireActiveCodec() ?: continue
            var codecBroken = false
            var newWidth = 0
            var newHeight = 0

            try {
                val outIdx = mc.dequeueOutputBuffer(bufferInfo, 10_000L)
                when {
                    outIdx >= 0 -> {
                        val render = bufferInfo.size > 0 && (surface?.isValid == true)
                        if (render) {
                            val epoch = frameQueue.epoch
                            if (epoch != presentedEpoch) {
                                presentation.reset()
                                presentedEpoch = epoch
                            }
                            val renderAt = presentation.renderAtNs(bufferInfo.presentationTimeUs, System.nanoTime())
                            mc.releaseOutputBuffer(outIdx, renderAt)
                            decodedFrames++
                        } else {
                            mc.releaseOutputBuffer(outIdx, false)
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        presentation.reset()
                        val fmt = mc.outputFormat
                        Log.i(TAG, "Decoder output format: $fmt")
                        if (fmt.containsKey(MediaFormat.KEY_WIDTH) && fmt.containsKey(MediaFormat.KEY_HEIGHT)) {
                            val w = visibleDimension(fmt, MediaFormat.KEY_WIDTH, "crop-left", "crop-right")
                            val h = visibleDimension(fmt, MediaFormat.KEY_HEIGHT, "crop-top", "crop-bottom")
                            if (w > 0 && h > 0) {
                                newWidth = w
                                newHeight = h
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                if (workersRunning && codecReady) {
                    Log.e(TAG, "MediaCodec output error, resetting decoder", e)
                    codecBroken = true
                }
            } finally {
                releaseActiveCodec()
            }

            if (newWidth > 0 && newHeight > 0) {
                onVideoSizeChanged?.invoke(newWidth, newHeight)
            }
            if (codecBroken) {
                releaseCodecSafely()
            }
        }
    }

    private fun computeNormalizedPts(rawPtsUs: Long): Long {
        if (rawPtsUs < 0L) {
            return if (lastQueuedPtsUs < 0L) 0L else lastQueuedPtsUs + 33_333L
        }
        if (basePtsUs < 0L) {
            basePtsUs = rawPtsUs
            return 0L
        }
        val rel = rawPtsUs - basePtsUs
        if (lastQueuedPtsUs >= 0L && (rel < lastQueuedPtsUs || rel - lastQueuedPtsUs > 5_000_000L)) {
            val next = lastQueuedPtsUs + 33_333L
            basePtsUs = rawPtsUs - next
            return next
        }
        if (lastQueuedPtsUs >= 0L && rel <= lastQueuedPtsUs) {
            return lastQueuedPtsUs + 1_000L
        }
        return rel.coerceAtLeast(0L)
    }

    private fun acquireActiveCodec(): MediaCodec? {
        synchronized(codecStateLock) {
            if (!workersRunning || !codecReady) return null
            val mc = codec ?: return null
            activeCodecUsers++
            return mc
        }
    }

    private fun waitForAndAcquireActiveCodec(): MediaCodec? {
        synchronized(codecStateLock) {
            while (workersRunning && (!codecReady || codec == null)) {
                try {
                    codecStateLock.wait(50L)
                } catch (_: InterruptedException) {
                    if (!workersRunning) return null
                }
            }
            if (!workersRunning || !codecReady) return null
            val mc = codec ?: return null
            activeCodecUsers++
            return mc
        }
    }

    private fun releaseActiveCodec() {
        synchronized(codecStateLock) {
            if (activeCodecUsers > 0) {
                activeCodecUsers--
            }
            if (activeCodecUsers == 0) {
                codecStateLock.notifyAll()
            }
        }
    }

    private fun updateOutputSurfaceSafely(newSurface: Surface): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return false
        synchronized(codecStateLock) {
            if (!configured || codec == null) return false
            codecReady = false
            codecStateLock.notifyAll()
            while (activeCodecUsers > 0) {
                try {
                    codecStateLock.wait(20L)
                } catch (_: InterruptedException) {
                    return false
                }
            }
            val mc = codec ?: return false
            return try {
                mc.setOutputSurface(newSurface)
                codecReady = true
                codecStateLock.notifyAll()
                true
            } catch (e: Exception) {
                Log.w(TAG, "setOutputSurface failed, resetting codec", e)
                false
            }
        }
    }

    private fun initCodec(targetSurface: Surface, sps: ByteArray?, pps: ByteArray?): Boolean {
        synchronized(codecStateLock) {
            codecReady = false
            codecStateLock.notifyAll()
            while (activeCodecUsers > 0) {
                try {
                    codecStateLock.wait(20L)
                } catch (_: InterruptedException) {
                    return false
                }
            }
            releaseCodecAlreadyLocked()
            return try {
                val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
                format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 512 * 1024)
                if (sps != null) format.setByteBuffer("csd-0", ByteBuffer.wrap(sps))
                if (pps != null) format.setByteBuffer("csd-1", ByteBuffer.wrap(pps))
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }

                val mc = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                mc.configure(format, targetSurface, null, 0)
                if (onFrameRendered != null) {
                    synchronized(sourcePts) { sourcePts.clear() }
                    mc.setOnFrameRenderedListener({ sender, ptsUs, renderedAtNs ->
                        if (sender === codec && workersRunning && surface?.isValid == true) {
                            val pts = synchronized(sourcePts) { sourcePts.remove(ptsUs) }
                            if (pts != null) {
                                // Android may deliver frame callbacks in a batch after rendering.
                                val timely = System.nanoTime() - renderedAtNs <= 35_000_000L
                                onFrameRendered.invoke(pts, timely)
                            }
                        }
                    }, Handler(Looper.getMainLooper()))
                }
                mc.start()
                codec = mc
                configured = true
                codecReady = true
                codecStateLock.notifyAll()
                Log.i(TAG, "MediaCodec started (${width}x${height}, sps=${sps != null}, pps=${pps != null})")
                true
            } catch (e: Exception) {
                Log.e(TAG, "Failed to init MediaCodec", e)
                releaseCodecAlreadyLocked()
                false
            }
        }
    }

    private fun releaseCodecSafely() {
        synchronized(codecStateLock) {
            codecReady = false
            configured = false
            waitingForIdr = true
            codecStateLock.notifyAll()
            while (activeCodecUsers > 0) {
                try {
                    codecStateLock.wait(20L)
                } catch (_: InterruptedException) {
                    break
                }
            }
            releaseCodecAlreadyLocked()
        }
    }

    private fun releaseCodecAlreadyLocked() {
        configured = false
        codecReady = false
        waitingForIdr = true
        try {
            codec?.stop()
        } catch (_: Exception) {
        }
        try {
            codec?.release()
        } catch (_: Exception) {
        }
        codec = null
    }

    companion object {
        private const val TAG = "H264HardwarePlayer"

        private fun visibleDimension(format: MediaFormat, sizeKey: String, startKey: String, endKey: String): Int {
            val codedSize = format.getInteger(sizeKey)
            if (format.containsKey(startKey) && format.containsKey(endKey)) {
                val start = format.getInteger(startKey)
                val end = format.getInteger(endKey)
                if (start in 0 until codedSize && end in start until codedSize) return end - start + 1
            }
            return codedSize
        }

        fun extractSpsPps(data: ByteArray, len: Int): Pair<ByteArray?, ByteArray?> {
            var sps: ByteArray? = null
            var pps: ByteArray? = null

            val starts = ArrayList<Int>(8)
            var i = 0
            while (i + 3 < len) {
                if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                    if (data[i + 2] == 1.toByte()) {
                        starts.add(i)
                        i += 3
                        continue
                    } else if (i + 4 < len && data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()) {
                        starts.add(i)
                        i += 4
                        continue
                    }
                }
                i++
            }

            for (idx in starts.indices) {
                val start = starts[idx]
                val scLen = if (data[start + 2] == 1.toByte()) 3 else 4
                val end = if (idx + 1 < starts.size) starts[idx + 1] else len
                if (start + scLen < end) {
                    val nalType = data[start + scLen].toInt() and 0x1F
                    if (nalType == 7 && sps == null) {
                        sps = data.copyOfRange(start, end)
                    } else if (nalType == 8 && pps == null) {
                        pps = data.copyOfRange(start, end)
                    }
                }
            }
            return Pair(sps, pps)
        }
    }
}
