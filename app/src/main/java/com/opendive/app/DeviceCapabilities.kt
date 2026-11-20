package com.opendive.app

import org.json.JSONObject
import org.json.JSONArray

internal data class DeviceModel(val id: String, val task: String, val label: String) {
    val description: String
        get() = if (task.isEmpty()) label else "$label · " +
            task.replace('_', ' ').replaceFirstChar { it.uppercase() }

    companion object {
        fun legacy(id: String): DeviceModel = DeviceModel(id, when (id) {
            "clip" -> "open_vocab_search"
            "marine" -> "image_classification"
            "seg" -> "segmentation"
            "pose" -> "pose_estimation"
            "hand" -> "hand_landmarks"
            "obb" -> "oriented_object_detection"
            "ocr" -> "text_recognition"
            "emotion" -> "facial_expression"
            else -> ""
        }, id)
    }
}

internal data class CatalogModel(val model: DeviceModel, val kind: String, val installed: Boolean)

internal data class DeviceCapabilities(
    val minor: Int,
    val board: String,
    val soc: String,
    val sensor: String,
    val preview: String,
    val models: Map<String, DeviceModel>,
    val clipEmbeddingModel: String?,
    val controls: Set<String>?,
    val aiControls: Set<String>?,
    val supportsUdpH264: Boolean,
    val runtime: String
) {
    fun supports(control: String): Boolean = controls == null || control in controls
    fun supportsAi(control: String): Boolean =
        if (aiControls != null) control in aiControls else models.isNotEmpty()

    companion object {
        val modelId = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,30}")
        private val controlId = Regex("[a-z][a-z0-9_]{0,63}")

        private fun controls(array: JSONArray) = buildSet {
            for (i in 0 until array.length()) {
                val control = array.getString(i)
                require(controlId.matches(control) && add(control))
            }
        }

        fun legacyInventory(reply: String?): Pair<List<String>, String?>? = try {
            val root = JSONObject(reply ?: "")
            val entries = root.getJSONArray("models")
            val models = (0 until entries.length()).map { entries.getString(it) }
                .filter(modelId::matches).distinct()
            models to root.optString("current").takeIf { it in models }
        } catch (_: Exception) {
            null
        }

        fun catalogPage(reply: String, offset: Int): Pair<List<CatalogModel>, Int?> {
            val root = JSONObject(reply)
            val entries = root.getJSONArray("models")
            require(entries.length() <= 8)
            val models = (0 until entries.length()).map { i ->
                val entry = entries.getJSONObject(i)
                val id = entry.getString("id")
                val task = entry.getString("task")
                val kind = entry.getString("kind")
                require(modelId.matches(id) && controlId.matches(task))
                require(kind == "model" || kind == "algorithm")
                CatalogModel(DeviceModel(id, task, entry.getString("label").take(64)),
                    kind, entry.getBoolean("installed"))
            }
            val next = if (root.get("next") == JSONObject.NULL) null else root.getInt("next")
            require(next == null || (models.isNotEmpty() && next == offset + models.size))
            return models to next
        }

        fun parse(reply: String): DeviceCapabilities? = try {
            val root = JSONObject(reply)
            val version = root.getJSONObject("protocol")
            val device = root.getJSONObject("device")
            val video = root.getJSONObject("preview")
            val ai = root.getJSONObject("ai")
            val minor = version.getInt("minor")
            require(version.getInt("major") == 1 && minor >= 1)
            val controls = if (minor >= 2) controls(root.getJSONArray("controls")) else null
            val aiControls = if (minor >= 3) controls(ai.getJSONArray("controls")) else null
            val entries = ai.getJSONArray("models")
            val inventory = LinkedHashMap<String, DeviceModel>()
            for (i in 0 until entries.length()) {
                val item = entries.getJSONObject(i)
                val id = item.getString("id")
                require(modelId.matches(id) && id !in inventory)
                val task = item.getString("task")
                require(controlId.matches(task))
                inventory[id] = DeviceModel(id, task, item.optString("label").ifBlank { id }.take(64))
            }
            val clip = ai.optJSONObject("clip_user")
            val acceptsClipEmbeddings = clip != null &&
                inventory[clip.optString("model_id")]?.task == "open_vocab_search" &&
                clip.optString("embedding_space") == "mobileclip2-s0-dfndr2b-v1" &&
                clip.optInt("dimensions") == com.opendive.app.clip.ClipTextEncoder.DIM
            val width = video.getInt("width")
            val height = video.getInt("height")
            val fps = video.getDouble("fps")
            require(width > 0 && height > 0 && fps.isFinite() && fps > 0)
            val transports = video.getJSONArray("transports")
            val udpH264 = video.getString("codec") == "h264" &&
                (0 until transports.length()).any { transports.getString(it) == "udp-ts" }
            val rate = if (fps == fps.toInt().toDouble()) fps.toInt().toString() else fps.toString()
            val clipTarget = if (acceptsClipEmbeddings) clip?.optString("model_id") else null
            DeviceCapabilities(minor, device.getString("board"), device.getString("soc"),
                device.getString("sensor"), "${width}×${height} · $rate fps",
                inventory, clipTarget, controls, aiControls, udpH264, ai.optString("runtime"))
        } catch (_: Exception) {
            null
        }
    }
}
