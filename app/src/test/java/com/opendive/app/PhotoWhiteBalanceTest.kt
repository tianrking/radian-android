package com.opendive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PhotoWhiteBalanceTest {
    private fun rgb(r: Int, g: Int, b: Int) = (r shl 16) or (g shl 8) or b

    @Test fun neutralPatchPreservesColor() {
        assertEquals(PhotoWhiteBalance(1f, 1f, 1f), PhotoWhiteBalance.fromPatch(IntArray(20) { rgb(96, 96, 96) }))
    }

    @Test fun balancesGreenBlueCastWithoutChangingPatchBrightness() {
        val gains = checkNotNull(PhotoWhiteBalance.fromPatch(IntArray(20) { rgb(70, 107, 120) }))
        assertEquals(70 * gains.red, 107 * gains.green, 0.01f)
        assertEquals(107 * gains.green, 120 * gains.blue, 0.01f)
        assertEquals((54 * 70 + 183 * 107 + 19 * 120) / 256f, 107 * gains.green, 0.01f)
    }

    @Test fun limitsNoiseGainAndRejectsClippedOrDarkPatches() {
        assertEquals(1.85f, checkNotNull(PhotoWhiteBalance.fromPatch(IntArray(20) { rgb(16, 112, 150) })).red)
        assertNull(PhotoWhiteBalance.fromPatch(IntArray(20) { rgb(4, 5, 4) }))
        assertNull(PhotoWhiteBalance.fromPatch(IntArray(20) { rgb(95, 251, 255) }))
    }
}
