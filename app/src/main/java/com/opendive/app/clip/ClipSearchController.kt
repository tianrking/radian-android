package com.opendive.app.clip

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Keeps the camera's open-vocabulary search set in step with what the user set up in the app.
 *
 * The app is the source of truth: the prompt list, the region switch and the sensitivity live
 * in [ClipPromptStore]. Every change is pushed to the camera and then confirmed with
 * "CLIP INFO"; if the camera's state does not match (a packet was lost, the camera restarted,
 * another phone changed it) everything is pushed again.
 */
class ClipSearchController(context: Context, private val link: Link, private val listener: Listener) {

    /** The control channel to the camera. Calls block and are made from a worker thread. */
    interface Link {
        fun isConnected(): Boolean
        /** Sends one command and returns the reply, null if the camera did not answer. */
        fun request(command: String, timeoutMs: Int = 900, attempts: Int = 3): String?
    }

    interface Listener {
        /** Something the editor shows has changed (prompt list, sync state, capabilities). */
        fun onClipChanged()
    }

    enum class SyncState { OFFLINE, SYNCING, SYNCED, FAILED, UNSUPPORTED }

    val store = ClipPromptStore(context)
    val catalog: ClipCatalog = ClipCatalog.load(context)

    @Volatile var syncState = SyncState.OFFLINE
        private set
    /** True when the camera's model reports regions (a cell grid), false if it only scores. */
    @Volatile var cameraHasRegions = true
        private set

    private val encoder = ClipTextEncoder(context)
    private val translator = ClipPromptTranslator(context)
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "ClipSearch").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())
    private var pendingThreshold: Runnable? = null
    private val releaseEncoder = Runnable { post { releaseModels() } }
    @Volatile private var released = false
    @Volatile private var deviceAcceptsEmbeddings = false

    init {
        store.seedDefaults(catalog)
    }

    /** Colour of a prompt: its position in the list, so the editor and the overlay agree. */
    fun colorOf(id: Int): Int {
        val i = store.prompts.indexOfFirst { it.id == id }
        val palette = ClipSearchRenderer.PALETTE
        return palette[(if (i >= 0) i else (id and 0x7FFFFFFF)) % palette.size]
    }

    // ------------------------------------------------------------------ connection

    fun onConnected(acceptsEmbeddings: Boolean) {
        deviceAcceptsEmbeddings = acceptsEmbeddings
        if (!acceptsEmbeddings) return setState(SyncState.UNSUPPORTED)
        post { fullSync() }
    }

    fun onDisconnected() {
        deviceAcceptsEmbeddings = false
        setState(SyncState.OFFLINE)
    }

    /** Pushes everything again, e.g. after the user switched to the search model. */
    fun resync() {
        if (link.isConnected()) post { fullSync() }
    }

    // ------------------------------------------------------------------ edits (main thread)

    fun togglePreset(preset: ClipPreset): AddResult {
        if (store.contains(preset.id)) {
            removePrompt(preset.id)
            return AddResult.REMOVED
        }
        if (store.prompts.size >= ClipPromptStore.MAX_PROMPTS) return AddResult.FULL
        val p = preset.toPrompt()
        store.put(p)
        listener.onClipChanged()
        push { send("CLIP SET " + p.wireArgs()) }
        return AddResult.ADDED
    }

    fun removePrompt(id: Int) {
        store.remove(id)
        listener.onClipChanged()
        push { send("CLIP DEL $id") }
    }

    fun clearPrompts() {
        store.clear()
        listener.onClipChanged()
        push { send("CLIP CLEAR") }
    }

    enum class AddResult { ADDED, REMOVED, FULL, DUPLICATE, UNSUPPORTED_LANGUAGE, EMPTY, TOO_LONG, TRANSLATION_FAILED, ENCODER_FAILED }

    /**
     * Adds what the user typed. A preset name (Chinese or English) is taken from the library;
     * anything else is encoded on the worker, after translating Chinese descriptions locally.
     * [done] is called on the main thread.
     */
    fun addText(text: String, done: (AddResult) -> Unit) {
        val typed = text.trim().replace(Regex("\\s+"), " ")
        if (typed.isEmpty()) return done(AddResult.EMPTY)
        catalog.exact(typed)?.let { preset ->
            if (store.contains(preset.id)) return done(AddResult.DUPLICATE)
            return done(togglePreset(preset))
        }
        if (!supportedLanguage(typed)) return done(AddResult.UNSUPPORTED_LANGUAGE)
        if (store.prompts.any { it.description.equals(typed, ignoreCase = true) }) return done(AddResult.DUPLICATE)
        if (store.prompts.size >= ClipPromptStore.MAX_PROMPTS) return done(AddResult.FULL)
        encodeAndPut(id = null, label = typed, description = typed, done = done)
    }

    /**
     * Changes the display name and / or the description of a prompt. Changing the
     * description computes a new embedding.
     */
    fun editPrompt(id: Int, label: String, description: String, done: (AddResult) -> Unit) {
        val old = store.prompts.firstOrNull { it.id == id } ?: return done(AddResult.EMPTY)
        val typed = description.trim().replace(Regex("\\s+"), " ")
        val newLabel = label.trim().ifEmpty { typed }
        if (typed.isEmpty()) return done(AddResult.EMPTY)
        if (typed.equals(old.description, ignoreCase = true) || typed.equals(old.english, ignoreCase = true)) {
            val p = old.copy(label = newLabel, description = typed)
            store.put(p)
            listener.onClipChanged()
            push { send("CLIP SET " + p.wireArgs()) }
            return done(AddResult.ADDED)
        }
        if (!supportedLanguage(typed)) return done(AddResult.UNSUPPORTED_LANGUAGE)
        if (store.prompts.any { it.id != id && it.description.equals(typed, ignoreCase = true) }) return done(AddResult.DUPLICATE)
        // A preset whose description is rewritten becomes the user's own prompt.
        encodeAndPut(id = if (old.isPreset) null else id, label = newLabel, description = typed, replaces = id, done = done)
    }

    private fun encodeAndPut(id: Int?, label: String, description: String, replaces: Int? = null, done: (AddResult) -> Unit) {
        main.removeCallbacks(releaseEncoder)
        worker.execute {
            val needsTranslation = hasHan(description)
            val english = try {
                if (needsTranslation) translator.translate(description) else description
            } catch (e: Exception) {
                android.util.Log.w(TAG, "translation failed", e)
                null
            }
            val result = try {
                if (english == null || (needsTranslation &&
                        (english.isBlank() || !supportedLanguage(english) || hasHan(english) || '\uFFFD' in english))) {
                    AddResult.TRANSLATION_FAILED
                } else if (encoder.isTooLong(english)) {
                    AddResult.TOO_LONG
                } else {
                    val (scale, q) = ClipTextEncoder.quantise(encoder.encode(english))
                    main.post {
                        if (released) return@post
                        if (replaces != null && !store.contains(replaces)) {
                            done(AddResult.EMPTY)
                            return@post
                        }
                        if (store.prompts.any { it.id != replaces && it.english.equals(english, ignoreCase = true) }) {
                            done(AddResult.DUPLICATE)
                            return@post
                        }
                        val prompt = ClipPrompt(id ?: store.nextId(), label, english, scale, q,
                            isPreset = false, description = description)
                        if (store.put(prompt, replaces)) {
                            listener.onClipChanged()
                            push {
                                val removed = replaces == null || replaces == prompt.id || send("CLIP DEL $replaces")
                                removed && send("CLIP SET " + prompt.wireArgs())
                            }
                            done(AddResult.ADDED)
                        } else {
                            done(AddResult.FULL)
                        }
                    }
                    null
                }
            } catch (e: Throwable) {
                android.util.Log.w(TAG, "text encoder failed", e)
                AddResult.ENCODER_FAILED
            }
            if (result != null) main.post { if (!released) done(result) }
            // The encoder holds a lot of memory; let it go once the user stops typing prompts.
            main.post {
                if (!released) {
                    main.removeCallbacks(releaseEncoder)
                    main.postDelayed(releaseEncoder, 90_000L)
                }
            }
        }
    }

    fun setShowRegions(on: Boolean) {
        store.setShowRegions(on)
        listener.onClipChanged()
        push { send("CLIP MAP " + if (on) 1 else 0) }
    }

    /** The slider moves continuously; the camera is told once it has settled. */
    fun setSensitivity(value: Int) {
        store.setSensitivity(value)
        pendingThreshold?.let { main.removeCallbacks(it) }
        val r = Runnable { push { send(thresholdCommand()) } }
        pendingThreshold = r
        main.postDelayed(r, 220L)
    }

    fun setUseBuiltInBank(on: Boolean) {
        store.setUseBuiltInBank(on)
        listener.onClipChanged()
        push { send("CLIP SRC " + if (on) "bank" else "user") }
    }

    fun release() {
        released = true
        main.removeCallbacksAndMessages(null)
        worker.execute { releaseModels() }
        worker.shutdown()
    }

    private fun releaseModels() {
        encoder.release()
        translator.release()
    }

    // ------------------------------------------------------------------ worker thread

    private fun post(task: () -> Unit) {
        if (released) return
        try { worker.execute(task) } catch (_: Exception) {}
    }

    /** Runs one incremental change, then makes sure the camera really has the whole state. */
    private fun push(change: () -> Boolean) {
        if (!link.isConnected() || !deviceAcceptsEmbeddings) return
        post {
            if (!deviceAcceptsEmbeddings || syncState == SyncState.UNSUPPORTED) return@post
            setState(SyncState.SYNCING)
            val ok = change() && verify()
            if (ok) setState(SyncState.SYNCED) else fullSync()
        }
    }

    private fun send(command: String): Boolean {
        if (!deviceAcceptsEmbeddings) return false
        val timeout = if (command.startsWith("CLIP SET ")) 2600 else 900
        repeat(3) {
            val reply = link.request(command, timeoutMs = timeout) ?: return false
            if (reply.startsWith("OK")) return true
            if (!reply.startsWith("ERR CLIP_BUSY")) return false
            Thread.sleep(200L)
        }
        return false
    }

    private fun thresholdCommand() = String.format(Locale.US, "CLIP THRESH %.3f", store.threshold)

    private class CameraState(val userSource: Boolean, val threshold: Float, val map: Boolean, val hasRegions: Boolean, val ids: Set<Int>)

    /** null = no usable answer. Sets UNSUPPORTED for firmware without user prompts. */
    private fun queryCamera(): CameraState? {
        val reply = link.request("CLIP INFO", timeoutMs = 2600, attempts = 2) ?: return null
        if (reply.startsWith("ERR CLIP_CMD") || reply.startsWith("ERR UNKNOWN")) {
            setState(SyncState.UNSUPPORTED)
            return null
        }
        return try {
            val o = JSONObject(reply)
            val ids = HashSet<Int>()
            o.optJSONArray("ids")?.let { for (i in 0 until it.length()) ids.add(it.getInt(i)) }
            val grid = o.optJSONArray("grid")
            // grid is [0,0] while another model is loaded: unknown, keep assuming regions exist.
            val cells = if (grid != null && grid.length() == 2) grid.getInt(0) * grid.getInt(1) else 0
            CameraState(o.optString("src") == "user", o.optDouble("thresh", 0.0).toFloat(), o.optInt("map", 0) == 1, cells != 1, ids)
        } catch (_: Exception) {
            null
        }
    }

    private fun matches(s: CameraState): Boolean {
        val want = store.prompts.map { it.id }.toSet()
        return s.ids == want && s.userSource == !store.useBuiltInBank && s.map == store.showRegions &&
            kotlin.math.abs(s.threshold - store.threshold) < 0.002f
    }

    private fun verify(): Boolean {
        val s = queryCamera() ?: return false
        updateRegions(s)
        return matches(s)
    }

    private fun updateRegions(s: CameraState) {
        if (cameraHasRegions != s.hasRegions) {
            cameraHasRegions = s.hasRegions
            main.post { if (!released) listener.onClipChanged() }
        }
    }

    private fun fullSync() {
        if (!link.isConnected()) return setState(SyncState.OFFLINE)
        if (!deviceAcceptsEmbeddings) return
        setState(SyncState.SYNCING)
        repeat(2) {
            val before = queryCamera()
            if (syncState == SyncState.UNSUPPORTED) return
            if (before == null) return@repeat
            val prompts = store.prompts
            val want = prompts.map { it.id }.toSet()
            var ok = true
            for (id in before.ids - want) ok = send("CLIP DEL $id") && ok
            for (p in prompts) ok = send("CLIP SET " + p.wireArgs()) && ok
            ok = send("CLIP SRC " + if (store.useBuiltInBank) "bank" else "user") && ok
            ok = send(thresholdCommand()) && ok
            ok = send("CLIP MAP " + if (store.showRegions) 1 else 0) && ok
            if (ok && verify()) return setState(SyncState.SYNCED)
        }
        if (syncState != SyncState.UNSUPPORTED) setState(if (link.isConnected()) SyncState.FAILED else SyncState.OFFLINE)
    }

    private fun setState(s: SyncState) {
        if (syncState == s) return
        syncState = s
        main.post { if (!released) listener.onClipChanged() }
    }

    companion object {
        private const val TAG = "ClipSearch"

        private fun hasHan(text: String): Boolean = text.codePoints().anyMatch {
            Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN
        }

        private fun supportedLanguage(text: String): Boolean = text.codePoints().allMatch {
            when (Character.UnicodeScript.of(it)) {
                Character.UnicodeScript.HAN, Character.UnicodeScript.LATIN,
                Character.UnicodeScript.COMMON, Character.UnicodeScript.INHERITED -> true
                else -> false
            }
        }
    }
}
