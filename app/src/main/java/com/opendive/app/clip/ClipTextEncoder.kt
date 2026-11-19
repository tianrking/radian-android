package com.opendive.app.clip

import android.content.Context
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.LongBuffer
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Turns a typed search prompt into the 512-number embedding the camera compares frames with.
 *
 * The model (assets/clip/text_encoder.onnx, about 100 MB) is the text half of MobileCLIP2-S0;
 * the camera runs the image half. It is copied out of the APK and loaded the first time a
 * prompt is encoded, and released again by [release]. All methods block: call them off the
 * main thread.
 */
class ClipTextEncoder(context: Context) {

    private val appContext = context.applicationContext
    private val lock = Any()
    private var env: OrtEnvironment? = null
    private var session: OrtSession? = null
    private var tokenizer: ClipTokenizer? = null

    /** L2-normalised embedding of "a photo of [text]". */
    fun encode(text: String): FloatArray = synchronized(lock) {
        ensureLoaded()
        val ids = tokenizer!!.tokenize(TEMPLATE.replace("{}", text.trim()))
        OnnxTensor.createTensor(env, LongBuffer.wrap(ids), longArrayOf(1, ids.size.toLong())).use { input ->
            session!!.run(mapOf(INPUT_NAME to input)).use { result ->
                @Suppress("UNCHECKED_CAST")
                val out = (result[0].value as Array<FloatArray>)[0]
                normalise(out.copyOf())
            }
        }
    }

    /** True if [text] is longer than the model can read (the rest would be ignored). */
    fun isTooLong(text: String): Boolean = synchronized(lock) {
        ensureTokenizer()
        tokenizer!!.isTruncated(TEMPLATE.replace("{}", text.trim()))
    }

    val isLoaded: Boolean get() = synchronized(lock) { session != null }

    /** Frees the model (about 180 MB of memory). It is loaded again on the next [encode]. */
    fun release() = synchronized(lock) {
        try { session?.close() } catch (_: Exception) {}
        session = null
    }

    private fun ensureTokenizer() {
        if (tokenizer == null) {
            tokenizer = appContext.assets.open(VOCAB_ASSET).use { ClipTokenizer(it) }
        }
    }

    private fun ensureLoaded() {
        ensureTokenizer()
        if (session != null) return
        val modelFile = extractClipModel(appContext, MODEL_ASSET)
        val environment = env ?: OrtEnvironment.getEnvironment().also { env = it }
        val options = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(Runtime.getRuntime().availableProcessors().coerceIn(1, 4))
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
        session = options.use { environment.createSession(modelFile.absolutePath, it) }
    }

    companion object {
        const val DIM = 512
        const val TEMPLATE = "a photo of {}"
        private const val MODEL_ASSET = "clip/text_encoder.onnx"
        private const val VOCAB_ASSET = "clip/bpe_simple_vocab_16e6.txt"
        private const val INPUT_NAME = "tokens"

        fun normalise(v: FloatArray): FloatArray {
            var sum = 0.0
            for (x in v) sum += x.toDouble() * x.toDouble()
            val inv = if (sum > 1e-12) (1.0 / sqrt(sum)).toFloat() else 0f
            for (i in v.indices) v[i] *= inv
            return v
        }

        /**
         * The camera's wire format for one embedding: v[i] is sent as an 8-bit integer q[i]
         * with a common scale, v[i] ~= q[i] * scale. The rounding changes similarity scores
         * by about 0.0005, far below what matters.
         */
        fun quantise(v: FloatArray): Pair<Float, ByteArray> {
            var max = 0f
            for (x in v) max = maxOf(max, abs(x))
            val scale = if (max > 0f) max / 127f else 1f / 127f
            val q = ByteArray(v.size)
            for (i in v.indices) q[i] = (v[i] / scale).roundToInt().coerceIn(-127, 127).toByte()
            return scale to q
        }
    }
}

/** Gives ONNX Runtime a file path and keeps the extracted model across launches. */
internal fun extractClipModel(context: Context, asset: String): File {
    val dir = File(context.filesDir, asset.substringBeforeLast('/')).apply { mkdirs() }
    val target = File(dir, asset.substringAfterLast('/'))
    val stamp = File(dir, target.nameWithoutExtension + ".stamp")
    val expectedSize = context.assets.openFd(asset).use { it.length }
    val version = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
    val wanted = "$expectedSize:$version"
    if (target.length() == expectedSize && stamp.exists() && stamp.readText() == wanted) return target

    val tmp = File.createTempFile(target.name, ".part", dir)
    try {
        context.assets.open(asset).use { input ->
            tmp.outputStream().use { output -> input.copyTo(output, 1 shl 20) }
        }
        check(tmp.length() == expectedSize) { "Incomplete copy of $asset" }
        android.system.Os.rename(tmp.absolutePath, target.absolutePath)
        stamp.writeText(wanted)
        return target
    } finally {
        tmp.delete()
    }
}
