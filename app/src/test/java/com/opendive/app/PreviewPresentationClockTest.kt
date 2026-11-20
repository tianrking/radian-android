package com.opendive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PreviewPresentationClockTest {
    private val clock = PreviewPresentationClock()
    private val start = 3_000_000_000L

    @Test
    fun preservesSourceCadenceAcrossAReceiveBurst() {
        val first = clock.renderAtNs(0, start)
        val second = clock.renderAtNs(33_333, start + 42_000_000)
        val third = clock.renderAtNs(66_667, start + 59_000_000)
        assertTrue(second - first in 33_200_000..33_500_000)
        assertTrue(third - second in 33_200_000..33_500_000)
    }

    @Test
    fun moderatelyLateFrameIsReleasedImmediately() {
        clock.renderAtNs(0, start)
        val arrival = start + 65_000_000
        assertEquals(arrival, clock.renderAtNs(33_333, arrival))
    }

    @Test
    fun reanchorsAfterDiscontinuityOrLongStall() {
        clock.renderAtNs(0, start)
        var arrival = start + 1_000_000_000
        assertEquals(arrival + 20_000_000, clock.renderAtNs(33_333, arrival))
        arrival += 33_333_000
        assertEquals(arrival + 20_000_000, clock.renderAtNs(0, arrival))
        clock.reset()
        assertEquals(arrival + 20_000_000, clock.renderAtNs(1_000_000, arrival))
    }

    @Test
    fun acceleratedBurstCannotScheduleArbitrarilyFarAhead() {
        clock.renderAtNs(0, start)
        val next = clock.renderAtNs(66_667, start + 2_000_000)
        assertEquals(start + 22_000_000, next)
    }
}
