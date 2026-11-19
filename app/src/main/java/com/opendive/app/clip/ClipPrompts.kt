package com.opendive.app.clip

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** One search prompt with its ready-to-send embedding. */
data class ClipPrompt(
    /** Identifier used on the wire. Presets use 1..N, typed prompts start at [FIRST_CUSTOM_ID]. */
    val id: Int,
    /** What the app shows; any language. */
    val label: String,
    /** The English description the embedding was computed from. */
    val english: String,
    val scale: Float,
    /** 512 signed bytes; embedding[i] ~= quantised[i] * scale. */
    val quantised: ByteArray,
    val isPreset: Boolean,
    /** What the user entered. Existing saved prompts use their English description. */
    val description: String = english
) {
    /** Argument string of the camera's "CLIP SET" command. */
    fun wireArgs(): String {
        val label64 = Base64.encodeToString(utf8Prefix(label.ifBlank { english }, MAX_LABEL_BYTES), Base64.NO_WRAP)
        val emb64 = Base64.encodeToString(quantised, Base64.NO_WRAP)
        return "$id $label64 ${"%.9f".format(java.util.Locale.US, scale)} $emb64"
    }

    override fun equals(other: Any?): Boolean =
        other is ClipPrompt && other.id == id && other.label == label && other.english == english &&
            other.scale == scale && other.isPreset == isPreset && other.description == description &&
            other.quantised.contentEquals(quantised)

    override fun hashCode(): Int = 31 * (31 * id + label.hashCode()) + english.hashCode()

    companion object {
        const val FIRST_CUSTOM_ID = 100_000
        /** The camera keeps at most 95 bytes of a label; cut on a character boundary below it. */
        const val MAX_LABEL_BYTES = 90

        /** UTF-8 bytes of [text], cut after the last whole character that fits in [maxBytes]. */
        fun utf8Prefix(text: String, maxBytes: Int): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                val bytes = String(Character.toChars(cp)).toByteArray(Charsets.UTF_8)
                if (out.size() + bytes.size > maxBytes) break
                out.write(bytes)
                i += Character.charCount(cp)
            }
            return out.toByteArray()
        }
    }
}

/** A built-in search term with English and Chinese aliases. */
data class ClipPreset(val id: Int, val category: String, val chinese: String, val english: String, val scale: Float, val quantised: ByteArray) {
    val label: String
        get() = presetLabel(english)

    fun toPrompt() = ClipPrompt(id, label, english, scale, quantised, isPreset = true)

    fun matches(query: String): Boolean {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return true
        return chinese.contains(q) || english.lowercase().contains(q)
    }
}

private fun presetLabel(english: String): String =
    english.removePrefix("a ").removePrefix("an ").removePrefix("the ")
        .replaceFirstChar { it.titlecase() }

/** The preset library shipped in assets/clip (built by tools/export_clip_text.py). */
class ClipCatalog private constructor(val categories: List<String>, val presets: List<ClipPreset>, val dim: Int) {

    fun byCategory(category: String): List<ClipPreset> = presets.filter { it.category == category }

    fun search(query: String, limit: Int = 12): List<ClipPreset> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val lower = q.lowercase()
        // Exact names first, then names that start with the query, then anything containing it.
        return presets.filter { it.matches(q) }.sortedBy {
            when {
                it.chinese == q || it.english.lowercase() == lower -> 0
                it.chinese.startsWith(q) || it.english.lowercase().removePrefix("a ").removePrefix("an ").startsWith(lower) -> 1
                else -> 2
            }
        }.take(limit)
    }

    /** The preset whose Chinese name or English description is exactly [text], if any. */
    fun exact(text: String): ClipPreset? {
        val q = text.trim()
        val lower = q.lowercase()
        return presets.firstOrNull {
            it.chinese == q || it.english.lowercase() == lower ||
                it.english.lowercase().removePrefix("a ").removePrefix("an ").removePrefix("the ") == lower
        }
    }

    companion object {
        private val categoryLabels = mapOf(
            "水下生物" to "Marine life", "水下环境" to "Reef and water", "潜水" to "Diving",
            "人物" to "People", "动物" to "Animals", "交通" to "Vehicles",
            "物品" to "Objects", "场景" to "Scenes"
        )

        fun load(context: Context): ClipCatalog {
            val meta = JSONObject(context.assets.open("clip/presets.json").bufferedReader(Charsets.UTF_8).use { it.readText() })
            val raw = context.assets.open("clip/presets.bin").use { it.readBytes() }
            val buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            val magic = ByteArray(4).also { buf.get(it) }
            require(String(magic, Charsets.US_ASCII) == "CLPP") { "presets.bin: bad magic" }
            val version = buf.int
            val count = buf.int
            val dim = buf.int
            val arr = meta.getJSONArray("presets")
            require(version == 1 && count == arr.length() && raw.size == 16 + count * (4 + dim)) { "presets.bin does not match presets.json" }
            val list = ArrayList<ClipPreset>(count)
            for (i in 0 until count) {
                val o = arr.getJSONObject(i)
                val scale = buf.float
                val q = ByteArray(dim).also { buf.get(it) }
                val category = o.getString("cat")
                list.add(ClipPreset(i + 1, categoryLabels[category] ?: category, o.getString("zh"), o.getString("en"), scale, q))
            }
            val cats = meta.getJSONArray("categories")
            return ClipCatalog(List(cats.length()) { categoryLabels[cats.getString(it)] ?: cats.getString(it) }, list, dim)
        }
    }
}

/** What the user has set up for open-vocabulary search; survives app restarts. */
class ClipPromptStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences("opendive_clip", Context.MODE_PRIVATE)

    /** The prompts the camera should look for, in the order the user added them. */
    @Volatile var prompts: List<ClipPrompt> = emptyList()
        private set
    /** Draw where in the picture each prompt matches. */
    @Volatile var showRegions: Boolean = true
        private set
    /** 0 (strict) .. 100 (lenient); see [thresholdFor]. */
    @Volatile var sensitivity: Int = DEFAULT_SENSITIVITY
        private set
    /** Use the camera's built-in word list instead of [prompts]. */
    @Volatile var useBuiltInBank: Boolean = false
        private set
    private var nextCustomId = ClipPrompt.FIRST_CUSTOM_ID
    var initialised: Boolean = false
        private set

    init { load() }

    val threshold: Float get() = thresholdFor(sensitivity)

    fun nextId(): Int = nextCustomId++.also { save() }

    fun contains(id: Int): Boolean = prompts.any { it.id == id }

    /** Adds [p] or replaces an existing entry in place. False if the list is full. */
    fun put(p: ClipPrompt, replaces: Int? = null): Boolean {
        val i = prompts.indexOfFirst { it.id == (replaces ?: p.id) }
        prompts = when {
            i >= 0 -> prompts.toMutableList().also { it[i] = p }
            prompts.size >= MAX_PROMPTS -> return false
            else -> prompts + p
        }
        save()
        return true
    }

    fun remove(id: Int) {
        prompts = prompts.filter { it.id != id }
        save()
    }

    fun clear() {
        prompts = emptyList()
        save()
    }

    fun setShowRegions(on: Boolean) { showRegions = on; save() }
    fun setSensitivity(value: Int) { sensitivity = value.coerceIn(0, 100); save() }
    fun setUseBuiltInBank(on: Boolean) { useBuiltInBank = on; save() }

    /** First run: start with a few prompts so the feature shows something right away. */
    fun seedDefaults(catalog: ClipCatalog) {
        if (initialised) return
        initialised = true
        prompts = STARTER.mapNotNull { name -> catalog.exact(name)?.toPrompt() }
        save()
    }

    private fun load() {
        initialised = prefs.getBoolean("initialised", false)
        showRegions = prefs.getBoolean("show_regions", true)
        sensitivity = prefs.getInt("sensitivity", DEFAULT_SENSITIVITY)
        useBuiltInBank = prefs.getBoolean("use_bank", false)
        nextCustomId = prefs.getInt("next_id", ClipPrompt.FIRST_CUSTOM_ID)
        val list = ArrayList<ClipPrompt>()
        try {
            val arr = JSONArray(prefs.getString("prompts", "[]"))
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val q = Base64.decode(o.getString("q"), Base64.NO_WRAP)
                if (q.size != ClipTextEncoder.DIM) continue
                val english = o.getString("en")
                val preset = o.optBoolean("preset", false)
                val label = if (preset) presetLabel(english) else o.getString("label")
                list.add(ClipPrompt(o.getInt("id"), label, english, o.getDouble("scale").toFloat(),
                    q, preset, o.optString("description", english)))
            }
        } catch (_: Exception) {
            // A damaged entry only loses the saved list; the user can add prompts again.
        }
        prompts = list
    }

    private fun save() {
        val arr = JSONArray()
        for (p in prompts) {
            arr.put(
                JSONObject().put("id", p.id).put("label", p.label).put("en", p.english)
                    .put("description", p.description)
                    .put("scale", p.scale.toDouble()).put("q", Base64.encodeToString(p.quantised, Base64.NO_WRAP))
                    .put("preset", p.isPreset)
            )
        }
        prefs.edit()
            .putBoolean("initialised", initialised)
            .putBoolean("show_regions", showRegions)
            .putInt("sensitivity", sensitivity)
            .putBoolean("use_bank", useBuiltInBank)
            .putInt("next_id", nextCustomId)
            .putString("prompts", arr.toString())
            .apply()
    }

    companion object {
        /** The camera holds 32; the app stops earlier so the result list stays readable. */
        const val MAX_PROMPTS = 24
        const val DEFAULT_SENSITIVITY = 58
        private val STARTER = listOf("a person", "a scuba diver", "a sea turtle", "a school of fish", "a coral reef")

        /**
         * Sensitivity to similarity threshold: 0 -> 0.26 (only clear matches), 100 -> 0.14
         * (also weak ones). The default lands on 0.19, where tests on sample photos found
         * 88 % of what was there with no false reports.
         */
        fun thresholdFor(sensitivity: Int): Float = 0.26f - 0.12f * (sensitivity.coerceIn(0, 100) / 100f)
    }
}
