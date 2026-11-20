package com.opendive.app

/** Relative RGB balance from a user-selected neutral patch in an sRGB photo. */
internal data class PhotoWhiteBalance(val red: Float, val green: Float, val blue: Float) {
    companion object {
        fun fromPatch(pixels: IntArray): PhotoWhiteBalance? {
            if (pixels.isEmpty()) return null
            var red = 0
            var green = 0
            var blue = 0
            var count = 0
            for (pixel in pixels) {
                val r = (pixel shr 16) and 255
                val g = (pixel shr 8) and 255
                val b = pixel and 255
                val light = (54 * r + 183 * g + 19 * b) shr 8
                if (light !in 36..220 || minOf(r, g, b) < 10 || maxOf(r, g, b) >= 245) continue
                red += r
                green += g
                blue += b
                count++
            }
            if (count < maxOf(12, pixels.size / 2)) return null
            val neutral = (54f * red + 183f * green + 19f * blue) / 256f
            return PhotoWhiteBalance(
                (neutral / red).coerceIn(0.68f, 1.85f),
                (neutral / green).coerceIn(0.68f, 1.85f),
                (neutral / blue).coerceIn(0.68f, 1.85f)
            )
        }
    }
}
