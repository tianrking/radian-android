package com.opendive.app

/**
 * Radian connection presets. The connected camera reports runtime capabilities.
 * Every compatible open-source camera board uses UDP 8555 (MPEG-TS),
 * UDP 8556 (Control), and UDP 8557 (Edge AI JSON), differing only in
 * SoC, sensor, resolution ceiling, bitrate tiers, and ISP/AI capabilities.
 */
data class HardwareProfile(
    val id: String,
    val name: String,
    val boardName: String,
    val chipSpec: String,
    val sensorSpec: String,
    val maxResLabel: String,
    val bitrateTiersKbps: IntArray,
    val featureTags: List<String>,
    val tierBadge: String,
    val accentColorHex: String,
    val defaultIp: String,
    val defaultSsid: String
)

object HardwareProfiles {
    val ALL = listOf(
        HardwareProfile(
            id = "sg2002_nano",
            name = "Radian Nano · SG2002",
            boardName = "LicheeRV Nano · GC4653",
            chipSpec = "SOPHGO SG2002 · RISC-V + 1.0 TOPS TPU",
            sensorSpec = "GC4653 4MP · 720P 30fps H.264",
            maxResLabel = "720p · 30 fps",
            bitrateTiersKbps = intArrayOf(800, 1500, 2500),
            featureTags = listOf("On-device AI", "Scene search", "Underwater color"),
            tierBadge = "Bench-tested",
            accentColorHex = "#00B4D8",
            defaultIp = "192.168.88.1",
            defaultSsid = "opendive_ap_xxxxxx (password 12345678)"
        ),
        HardwareProfile(
            id = "rv1126b_pro",
            name = "Radian Pro · RV1126B",
            boardName = "KICKPI K12S-C · IMX415",
            chipSpec = "Rockchip RV1126B",
            sensorSpec = "Sony IMX415 · H.264",
            maxResLabel = "Up to 1440p · 30 fps",
            bitrateTiersKbps = intArrayOf(2000, 4000, 7000),
            featureTags = listOf("Hardware H.264", "On-device AI", "Scene search"),
            tierBadge = "Radian 1.2",
            accentColorHex = "#2F81F7",
            defaultIp = "10.42.0.1",
            defaultSsid = "radian-rv1126-mac"
        ),
        HardwareProfile(
            id = "ambarella_ultra",
            name = "Radian Ultra · planned",
            boardName = "Ambarella / HiSilicon profile · planned",
            chipSpec = "Hardware evaluation",
            sensorSpec = "Sensor options under evaluation",
            maxResLabel = "Planned",
            bitrateTiersKbps = intArrayOf(2500, 5000, 10000),
            featureTags = listOf("Integration planned"),
            tierBadge = "Planned hardware",
            accentColorHex = "#BF5AF2",
            defaultIp = "192.168.88.1",
            defaultSsid = "opendive_ap_xxxxxx (password 12345678)"
        ),
        HardwareProfile(
            id = "custom_opendive",
            name = "Radian · Compatible device",
            boardName = "Custom device implementing the Radian protocol",
            chipSpec = "Radian protocol (UDP 8555/8556/8557)",
            sensorSpec = "Adaptive H.264 MPEG-TS video",
            maxResLabel = "Device-dependent",
            bitrateTiersKbps = intArrayOf(800, 1500, 3000),
            featureTags = listOf("MPEG-TS preview", "UDP control", "AI JSON events"),
            tierBadge = "Protocol-compatible",
            accentColorHex = "#30D158",
            defaultIp = "192.168.88.1",
            defaultSsid = "opendive_ap_xxxxxx (password 12345678)"
        )
    )

    fun byId(id: String?): HardwareProfile {
        val normalizedId = if (id == "sg2002_lichee") "sg2002_nano" else id
        return ALL.firstOrNull { it.id == normalizedId } ?: ALL.first()
    }

    internal fun fromCapabilities(capabilities: DeviceCapabilities): HardwareProfile? = when (capabilities.soc) {
        "rv1126b" -> byId("rv1126b_pro")
        "sg2002" -> byId("sg2002_nano")
        else -> null
    }
}
