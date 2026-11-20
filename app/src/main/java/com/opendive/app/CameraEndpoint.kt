package com.opendive.app

internal data class CameraEndpoint(val host: String, val controlPort: Int) {
    companion object {
        const val DEFAULT_CONTROL_PORT = 8556

        fun parse(address: String): CameraEndpoint? {
            val parts = address.trim().replace('：', ':').split(':', limit = 2)
            val host = parts[0].trim()
            if (host.isEmpty() || host.any { it.isWhitespace() || it == '/' }) return null
            val port = if (parts.size == 1) DEFAULT_CONTROL_PORT
                else parts[1].trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            return CameraEndpoint(host, port)
        }
    }
}
