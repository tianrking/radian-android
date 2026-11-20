package com.opendive.app

import org.json.JSONObject

internal data class DeviceCapabilities(
    val minor: Int,
    val board: String,
    val soc: String,
    val sensor: String,
    val preview: String,
    val models: Map<String, String>,
    val acceptsClipEmbeddings: Boolean,
    val controls: Set<String>?
) {
    fun supports(control: String): Boolean = controls == null || control in controls

    companion object {
        val modelId = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,30}")
        private val controlId = Regex("[a-z][a-z0-9_]{0,63}")

        fun parse(reply: String): DeviceCapabilities? = try {
            val root = JSONObject(reply)
            val version = root.getJSONObject("protocol")
            val device = root.getJSONObject("device")
            val video = root.getJSONObject("preview")
            val ai = root.getJSONObject("ai")
            val minor = version.getInt("minor")
            require(version.getInt("major") == 1 && minor >= 1)
            val controls: Set<String>? = if (minor >= 2) {
                val advertised = root.getJSONArray("controls")
                buildSet {
                    for (i in 0 until advertised.length()) {
                        val control = advertised.getString(i)
                        require(controlId.matches(control) && add(control))
                    }
                }
            } else {
                null
            }
            val entries = ai.getJSONArray("models")
            val inventory = LinkedHashMap<String, String>()
            for (i in 0 until entries.length()) {
                val item = entries.getJSONObject(i)
                val id = item.getString("id")
                require(modelId.matches(id) && id !in inventory)
                inventory[id] = item.optString("label").ifBlank { id }
            }
            val clip = ai.optJSONObject("clip_user")
            val acceptsClipEmbeddings = "clip" in inventory && clip != null &&
                clip.optString("model_id") == "clip" &&
                clip.optString("embedding_space") == "mobileclip2-s0-dfndr2b-v1" &&
                clip.optInt("dimensions") == com.opendive.app.clip.ClipTextEncoder.DIM
            val width = video.getInt("width")
            val height = video.getInt("height")
            val fps = video.getDouble("fps")
            require(width > 0 && height > 0 && fps.isFinite() && fps > 0)
            val rate = if (fps == fps.toInt().toDouble()) fps.toInt().toString() else fps.toString()
            DeviceCapabilities(minor, device.getString("board"), device.getString("soc"),
                device.getString("sensor"), "${width}×${height} · $rate fps",
                inventory, acceptsClipEmbeddings, controls)
        } catch (_: Exception) {
            null
        }
    }
}
