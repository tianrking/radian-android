package com.opendive.app

import java.util.ArrayDeque

/** Bounds pending decoder input and resynchronizes an H.264 reference chain after a gap. */
internal class PreviewFrameQueue(private val capacity: Int = 4) {
    data class Frame(val data: ByteArray, val isKeyFrame: Boolean, val ptsUs: Long, val epoch: Long)

    private val lock = Object()
    private val pending = ArrayDeque<Frame>(capacity)
    private var waitingForIdr = true
    private var recoveringFromBackpressure = false

    @Volatile
    var epoch = 0L
        private set

    @Volatile
    var droppedForBackpressure = 0L
        private set

    /** Returns true when backpressure broke the reference chain and a fresh IDR is needed. */
    fun offer(data: ByteArray, length: Int, isKeyFrame: Boolean, ptsUs: Long): Boolean =
        synchronized(lock) {
            val overflow = pending.size == capacity
            if (overflow) {
                droppedForBackpressure += pending.size
                invalidateLocked()
                recoveringFromBackpressure = true
            }
            if (waitingForIdr && !isKeyFrame) {
                if (recoveringFromBackpressure) droppedForBackpressure++
                return@synchronized overflow
            }

            pending.addLast(Frame(data.copyOf(length), isKeyFrame, ptsUs, epoch))
            waitingForIdr = false
            recoveringFromBackpressure = false
            lock.notify()
            false
        }

    fun take(): Frame = synchronized(lock) {
        while (pending.isEmpty()) lock.wait()
        pending.removeFirst()
    }

    fun invalidate() = synchronized(lock) { invalidateLocked() }

    fun reset() = synchronized(lock) {
        invalidateLocked()
        droppedForBackpressure = 0L
    }

    private fun invalidateLocked() {
        pending.clear()
        waitingForIdr = true
        recoveringFromBackpressure = false
        epoch++
    }
}
