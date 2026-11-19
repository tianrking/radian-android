package com.opendive.app

/**
 * Unified OpenDive hardware specification (OpenDive Protocol v1.0).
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
            name = "OpenDive Nano · SG2002 轻量版",
            boardName = "OpenDive 通用固件 v1.0 · SG2002 开源硬件 (LicheeRV Nano 等)",
            chipSpec = "SOPHGO SG2002 · RISC-V + 1.0 TOPS TPU",
            sensorSpec = "GC4653 4MP · 720P 30fps H.264",
            maxResLabel = "720P · 30fps",
            bitrateTiersKbps = intArrayOf(800, 1500, 2500),
            featureTags = listOf("YOLO11n 端侧检测", "VPSS 硬件双通道", "ISP 水下还原", "UDP 零分片图传"),
            tierBadge = "首发适配 · 轻量级",
            accentColorHex = "#00B4D8",
            defaultIp = "192.168.88.1",
            defaultSsid = "opendive_ap_xxxxxx (密码 12345678)"
        ),
        HardwareProfile(
            id = "rv1126b_pro",
            name = "OpenDive Pro · RV1126B",
            boardName = "OpenDive 4K 算力板 (RV1126B / RK3566)",
            chipSpec = "Rockchip RV1126B · ARM + 2.0 TOPS NPU",
            sensorSpec = "IMX415 · 4K 30fps / 1080P 60fps",
            maxResLabel = "4K · 30fps",
            bitrateTiersKbps = intArrayOf(1500, 3000, 6000),
            featureTags = listOf("3DNR 暗光夜潜", "6轴 EIS 防抖", "MS5837 水深联动", "2TOPS NPU"),
            tierBadge = "进阶算力 · 4K防抖",
            accentColorHex = "#2F81F7",
            defaultIp = "192.168.88.1",
            defaultSsid = "opendive_ap_xxxxxx (密码 12345678)"
        ),
        HardwareProfile(
            id = "ambarella_ultra",
            name = "OpenDive Ultra · 深潜旗舰",
            boardName = "OpenDive 旗舰核心板 (Hi3519DV500 / 安霸)",
            chipSpec = "Dual-ISP HDR + 4.0 TOPS NPU",
            sensorSpec = "1/1.3\" 大底传感器 · 4K 60fps 10-bit",
            maxResLabel = "4K · 60fps",
            bitrateTiersKbps = intArrayOf(2500, 5000, 10000),
            featureTags = listOf("硬件级 AquaColor", "地平线锁定", "AI 生物高光打点", "双路高清图传"),
            tierBadge = "专业深潜 · 旗舰画质",
            accentColorHex = "#BF5AF2",
            defaultIp = "192.168.88.1",
            defaultSsid = "opendive_ap_xxxxxx (密码 12345678)"
        ),
        HardwareProfile(
            id = "custom_opendive",
            name = "OpenDive Generic · 通用开源设备",
            boardName = "符合 OpenDive Protocol v1.0 的任意自研板卡",
            chipSpec = "OpenDive 标准协议栈 (UDP 8555/8556/8557)",
            sensorSpec = "自适应分辨率 H.264 MPEG-TS",
            maxResLabel = "自适应 · 30/60fps",
            bitrateTiersKbps = intArrayOf(800, 1500, 3000),
            featureTags = listOf("标准 MPEG-TS", "UDP 8556 控制", "UDP 8557 AI JSON", "全架构兼容"),
            tierBadge = "开源生态 · 通用接入",
            accentColorHex = "#30D158",
            defaultIp = "192.168.88.1",
            defaultSsid = "opendive_ap_xxxxxx (密码 12345678)"
        )
    )

    fun byId(id: String?): HardwareProfile {
        val normalizedId = if (id == "sg2002_lichee") "sg2002_nano" else id
        return ALL.firstOrNull { it.id == normalizedId } ?: ALL.first()
    }
}
