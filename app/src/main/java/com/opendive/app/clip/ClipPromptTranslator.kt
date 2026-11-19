package com.opendive.app.clip

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import java.nio.LongBuffer

/** Runs the bundled Marian Chinese-to-English model on the search worker. */
internal class ClipPromptTranslator(context: Context) {
    private val context = context.applicationContext
    private val environment by lazy { OrtEnvironment.getEnvironment() }
    private val tokenizer by lazy {
        ClipTranslationTokenizer(this.context.assets.open("$ASSETS/pieces.tsv"))
    }
    private var encoder: OrtSession? = null
    private var decoder: OrtSession? = null

    fun translate(text: String): String {
        val source = tokenizer.encode(text)
        check(source.size <= 256) { "Description exceeds translation context" }
        val enc = encoder ?: open("encoder.onnx").also { encoder = it }
        val dec = decoder ?: open("decoder.onnx").also { decoder = it }
        val target = mutableListOf(ClipTranslationTokenizer.START.toLong())
        tensor(source).use { input ->
            enc.run(mapOf("tokens" to input)).use { memory ->
                val state = memory[0] as OnnxTensor
                repeat(63) {
                    val next = tensor(target.toLongArray()).use { prefix ->
                        dec.run(mapOf("tokens" to prefix, "memory" to state)).use { output ->
                            val logits = (output[0] as OnnxTensor).floatBuffer
                            var best = 0
                            var score = logits.get(0)
                            for (id in 1 until ClipTranslationTokenizer.START) {
                                val value = logits.get(id)
                                if (value > score) {
                                    best = id
                                    score = value
                                }
                            }
                            best
                        }
                    }
                    if (next == ClipTranslationTokenizer.EOS) return tokenizer.decode(target).trimEnd('.')
                    target.add(next.toLong())
                }
            }
        }
        error("Translation did not finish within the output limit")
    }

    fun release() {
        encoder?.close()
        decoder?.close()
        encoder = null
        decoder = null
    }

    private fun open(name: String): OrtSession = OrtSession.SessionOptions().use { options ->
        options.setIntraOpNumThreads(2)
        options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        environment.createSession(extractClipModel(context, "$ASSETS/$name").absolutePath, options)
    }

    private fun tensor(tokens: LongArray): OnnxTensor =
        OnnxTensor.createTensor(environment, LongBuffer.wrap(tokens), longArrayOf(1, tokens.size.toLong()))

    companion object {
        private const val ASSETS = "clip/translation"
    }
}
