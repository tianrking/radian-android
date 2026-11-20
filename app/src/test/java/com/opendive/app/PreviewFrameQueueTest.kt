package com.opendive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PreviewFrameQueueTest {
    private val data = byteArrayOf(0, 0, 1, 0x65)

    @Test
    fun overflowClearsReferenceChainAndRequestsAnIdrOnce() {
        val queue = PreviewFrameQueue(capacity = 2)
        queue.offer(data, data.size, true, 0)
        val old = queue.take()
        queue.offer(data, data.size, false, 1)
        queue.offer(data, data.size, false, 2)

        assertTrue(queue.offer(data, data.size, false, 3))
        assertFalse(queue.offer(data, data.size, false, 4))
        assertNotEquals(old.epoch, queue.epoch)
        assertEquals(4L, queue.droppedForBackpressure)
        assertFalse(queue.offer(data, data.size, true, 5))
        assertEquals(5L, queue.take().ptsUs)
    }

    @Test
    fun overflowWithIdrRestartsWithoutRequestingAnotherIdr() {
        val queue = PreviewFrameQueue(capacity = 1)
        queue.offer(data, data.size, true, 0)
        assertFalse(queue.offer(data, data.size, true, 1))
        assertEquals(1L, queue.take().ptsUs)
        assertEquals(1L, queue.droppedForBackpressure)
    }

    @Test
    fun transportLossInvalidatesPendingFramesAndHasItsOwnAccounting() {
        val queue = PreviewFrameQueue()
        queue.offer(data, data.size, true, 0)
        queue.invalidate()
        assertFalse(queue.offer(data, data.size, false, 1))
        assertFalse(queue.offer(data, data.size, true, 2))
        assertEquals(2L, queue.take().ptsUs)
        assertEquals(0L, queue.droppedForBackpressure)
    }

    @Test
    fun parameterSetAloneIsNotARandomAccessPicture() {
        val parameterSet = byteArrayOf(0, 0, 0, 1, 0x67, 0x42)
        assertFalse(TsDemuxer.containsKeyNal(parameterSet, parameterSet.size))
        assertTrue(TsDemuxer.containsKeyNal(data, data.size))
    }
}
