package com.opendive.app

enum class ScenePreset(
    val code: String,
    val label: String,
    val wbK: Int,
    val evX10: Int,
    val shutterUs: Int,
    val isoMax: Int
) {
    WIDE("WIDE", "Wide angle", 0, 0, 16667, 1600),
    MACRO("MACRO", "Macro", 5500, -3, 8333, 800),
    NIGHT("NIGHT", "Low light", 4500, 7, 33333, 6400),
    TIMELAPSE("TIMELAPSE", "Time lapse", 5200, 0, 16667, 800)
}

data class IspParams(
    val wbK: Int = 0, // 0 = Auto, 2800..8000 = Manual Kelvin
    val evX10: Int = 0, // -20..+20 => -2.0..+2.0 EV
    val shutterUs: Int = 16667,
    val isoMax: Int = 1600
)

data class EnhanceFlags(
    val aquaColor: Boolean = false,
    val dehaze: Boolean = false,
    val dnr3d: Boolean = false,
    val eis: Boolean = false,
    val horizonLock: Boolean = false
)

data class DiveTelemetry(
    val depthM: Float = 0f,
    val tempC: Float = 26.5f,
    val maxDepthM: Float = 0f,
    val diveSec: Int = 0,
    val vzMps: Float = 0f
)

data class AiHighlight(
    val timestampSec: Int,
    val label: String,
    val confidence: Float
)

interface HighlightClipExporter {
    fun exportHighlightClip(sourcePath: String, centerSec: Int, durationSec: Int, onDone: (Boolean, String) -> Unit)
}
