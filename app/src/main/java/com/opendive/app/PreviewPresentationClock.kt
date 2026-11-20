package com.opendive.app

/** Maps the video timeline to the SurfaceView's monotonic display clock. */
internal class PreviewPresentationClock {
    private var offsetNs = 0L
    private var lastPtsUs: Long? = null
    private var averageLeadNs = TARGET_LEAD_NS

    fun reset() {
        lastPtsUs = null
    }

    fun renderAtNs(ptsUs: Long, nowNs: Long): Long {
        val ptsNs = ptsUs * 1_000L
        val previous = lastPtsUs
        lastPtsUs = ptsUs
        val leadNs = ptsNs + offsetNs - nowNs
        if (previous == null || ptsUs <= previous || leadNs > MAX_LEAD_NS || leadNs < -LATE_RESET_NS) {
            averageLeadNs = TARGET_LEAD_NS
            offsetNs = nowNs + TARGET_LEAD_NS - ptsNs
            return nowNs + TARGET_LEAD_NS
        }

        // Correct slow source/display clock drift without following each network or decode burst.
        averageLeadNs += (leadNs - averageLeadNs) / 32
        val correctionNs = (TARGET_LEAD_NS - averageLeadNs).coerceIn(-MAX_SLEW_NS, MAX_SLEW_NS)
        offsetNs += correctionNs
        averageLeadNs += correctionNs
        return nowNs + (leadNs + correctionNs).coerceIn(0L, MAX_LEAD_NS)
    }

    private companion object {
        const val TARGET_LEAD_NS = 20_000_000L
        const val MAX_LEAD_NS = 42_000_000L
        const val LATE_RESET_NS = 50_000_000L
        const val MAX_SLEW_NS = 100_000L
    }
}
