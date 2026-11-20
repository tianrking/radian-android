package com.opendive.app

/** Selects the closest usable AI result in the MPEG-TS presentation clock. */
internal class PreviewAiAlignment<T> {
    private data class Sample<T>(val pts: Long, val result: T)
    data class Update<T>(val result: T?)

    private val pending = ArrayDeque<Sample<T>>()
    private var timed = false
    private var visible: Sample<T>? = null

    /** Returns true when the caller should show an untimed, legacy result immediately. */
    @Synchronized
    fun offer(pts: Long?, result: T): Boolean {
        if (pts == null) return !timed
        timed = true
        if (pending.size == 16) pending.removeFirst()
        pending.addLast(Sample(pts, result))
        return false
    }

    @Synchronized
    fun onVideoFrame(pts: Long, timely: Boolean = true): Update<T>? {
        if (!timed) return null

        var best: Sample<T>? = null
        var bestDistance = Long.MAX_VALUE
        val iterator = pending.iterator()
        while (iterator.hasNext()) {
            val sample = iterator.next()
            val age = (pts - sample.pts + HALF) and PTS_MASK
            val signedAge = age - HALF
            if (signedAge > MAX_AGE) {
                iterator.remove()
            } else if (timely && signedAge >= -LEAD && kotlin.math.abs(signedAge) <= bestDistance) {
                best = sample
                bestDistance = kotlin.math.abs(signedAge)
            }
        }
        if (best === visible) return null
        visible = best
        return Update(best?.result)
    }

    @Synchronized
    fun reset() {
        pending.clear()
        visible = null
        timed = false
    }

    companion object {
        const val PTS_MASK = (1L shl 33) - 1
        private const val HALF = 1L shl 32
        private const val LEAD = 720L // 8 ms allows camera timestamp skew.
        private const val MAX_AGE = 3150L // 35 ms, approximately one 30 fps frame.
    }
}
