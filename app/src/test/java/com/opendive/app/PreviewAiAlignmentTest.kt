package com.opendive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PreviewAiAlignmentTest {
    private val alignment = PreviewAiAlignment<String>()

    @Test
    fun fastEventsWaitForTheCorrespondingVideoFrame() {
        alignment.offer(90_000, "left")
        alignment.offer(93_000, "center")
        alignment.offer(96_000, "right")
        assertNull(alignment.onVideoFrame(87_000))
        assertEquals("left", alignment.onVideoFrame(90_000)?.result)
        assertEquals("center", alignment.onVideoFrame(93_000)?.result)
        assertEquals("right", alignment.onVideoFrame(96_000)?.result)
    }

    @Test
    fun missingOrTooLateResultClearsTheOverlay() {
        alignment.offer(90_500, "slight camera skew")
        assertEquals("slight camera skew", alignment.onVideoFrame(90_000)?.result)
        assertNull(alignment.onVideoFrame(93_000))
        alignment.offer(88_000, "out of order network delivery")
        val clear = alignment.onVideoFrame(96_000)
        assertNotNull(clear)
        assertNull(clear?.result)
        assertNull(alignment.onVideoFrame(99_000))
    }

    @Test
    fun matchesAcrossWrapAndRestoresLegacyBehaviorOnReconnect() {
        assertTrue(alignment.offer(null, "legacy"))
        val beforeWrap = PreviewAiAlignment.PTS_MASK - 20
        assertFalse(alignment.offer(beforeWrap, "hand"))
        assertFalse(alignment.offer(null, "untimed during a timed stream"))
        assertEquals("hand", alignment.onVideoFrame(14)?.result)
        alignment.reset()
        assertNull(alignment.onVideoFrame(15))
        assertTrue(alignment.offer(null, "legacy after reconnect"))
    }

    @Test
    fun delayedDecoderCallbackClearsAnOtherwiseMatchableOverlay() {
        alignment.offer(90_000, "left")
        alignment.offer(93_000, "right")
        assertEquals("left", alignment.onVideoFrame(90_000)?.result)
        val clear = alignment.onVideoFrame(93_000, timely = false)
        assertNotNull(clear)
        assertNull(clear?.result)
        assertEquals("right", alignment.onVideoFrame(93_000)?.result)
    }
}
