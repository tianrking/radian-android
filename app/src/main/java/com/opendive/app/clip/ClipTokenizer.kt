package com.opendive.app.clip

import java.io.InputStream
import java.text.Normalizer
import java.util.Locale

/**
 * CLIP byte-pair tokenizer, a port of open_clip's SimpleTokenizer (lower-casing variant) that
 * MobileCLIP uses. Pure Kotlin so it can be unit-tested on the JVM against token ids produced
 * by the reference implementation (see tools/export_clip_text.py).
 *
 * @param merges the merge table bpe_simple_vocab_16e6.txt as plain text. (It is shipped
 *   uncompressed on purpose: the Android build unpacks .gz assets and renames them.)
 */
class ClipTokenizer(merges: InputStream, val contextLength: Int = 77) {

    private val byteEncoder = Array(256) { "" }
    private val encoder = HashMap<String, Int>(65536)
    private val bpeRanks = HashMap<String, Int>(65536)
    private val cache = HashMap<String, List<String>>()

    val startToken: Int
    val endToken: Int

    init {
        // Printable bytes map to themselves, the rest to code points from U+0100 upwards, so
        // that every byte has a visible, whitespace-free stand-in.
        val bytes = ArrayList<Int>(256)
        for (b in '!'.code..'~'.code) bytes.add(b)
        for (b in 0xA1..0xAC) bytes.add(b)
        for (b in 0xAE..0xFF) bytes.add(b)
        val chars = ArrayList(bytes)
        var extra = 0
        for (b in 0 until 256) {
            if (b !in bytes) {
                bytes.add(b)
                chars.add(256 + extra)
                extra++
            }
        }
        val vocab = ArrayList<String>(49408)
        for (i in bytes.indices) {
            val s = String(Character.toChars(chars[i]))
            byteEncoder[bytes[i]] = s
            vocab.add(s)
        }
        for (i in 0 until 256) vocab.add(vocab[i] + END_OF_WORD)

        val lines = merges.bufferedReader(Charsets.UTF_8).use { it.readLines() }
        val mergeCount = VOCAB_SIZE - 256 - 2 - 256
        require(lines.size > mergeCount) { "merge table is too short: ${lines.size} lines" }
        for (rank in 0 until mergeCount) {
            val parts = lines[rank + 1].trim().split(' ')
            require(parts.size == 2) { "bad merge line ${rank + 2}" }
            bpeRanks[parts[0] + " " + parts[1]] = rank
            vocab.add(parts[0] + parts[1])
        }
        vocab.add("<start_of_text>")
        vocab.add("<end_of_text>")
        for ((i, v) in vocab.withIndex()) encoder[v] = i
        startToken = encoder.getValue("<start_of_text>")
        endToken = encoder.getValue("<end_of_text>")
    }

    /** Token ids of [text], without the start / end markers. */
    fun encode(text: String): List<Int> {
        val ids = ArrayList<Int>()
        val m = TOKEN_PATTERN.matcher(clean(text))
        while (m.find()) {
            val sb = StringBuilder()
            for (b in m.group().toByteArray(Charsets.UTF_8)) sb.append(byteEncoder[b.toInt() and 0xFF])
            for (piece in bpe(sb.toString())) ids.add(encoder[piece] ?: continue)
        }
        return ids
    }

    /** The fixed-length model input: start marker, tokens, end marker, zero padding. */
    fun tokenize(text: String): LongArray {
        val ids = encode(text)
        val out = LongArray(contextLength)
        out[0] = startToken.toLong()
        val n = minOf(ids.size, contextLength - 2)
        for (i in 0 until n) out[i + 1] = ids[i].toLong()
        out[n + 1] = endToken.toLong()
        return out
    }

    /** True if [text] had to be cut to fit the model's context window. */
    fun isTruncated(text: String): Boolean = encode(text).size > contextLength - 2

    private fun bpe(token: String): List<String> {
        cache[token]?.let { return it }
        var word = ArrayList<String>(token.length)
        for (i in 0 until token.length - 1) word.add(token[i].toString())
        word.add(token[token.length - 1] + END_OF_WORD)
        while (word.size > 1) {
            var bestRank = Int.MAX_VALUE
            var bestAt = -1
            for (i in 0 until word.size - 1) {
                val r = bpeRanks[word[i] + " " + word[i + 1]] ?: continue
                if (r < bestRank) {
                    bestRank = r
                    bestAt = i
                }
            }
            if (bestAt < 0) break
            val first = word[bestAt]
            val second = word[bestAt + 1]
            val merged = ArrayList<String>(word.size)
            var i = 0
            while (i < word.size) {
                if (i < word.size - 1 && word[i] == first && word[i + 1] == second) {
                    merged.add(first + second)
                    i += 2
                } else {
                    merged.add(word[i])
                    i++
                }
            }
            word = merged
        }
        if (cache.size < 4096) cache[token] = word
        return word
    }

    companion object {
        const val VOCAB_SIZE = 49408
        private const val END_OF_WORD = "</w>"

        private val TOKEN_PATTERN = java.util.regex.Pattern.compile(
            "<start_of_text>|<end_of_text>|'s|'t|'re|'ve|'m|'ll|'d|[\\p{L}]+|[\\p{N}]|[^\\s\\p{L}\\p{N}]+",
            java.util.regex.Pattern.CASE_INSENSITIVE or java.util.regex.Pattern.UNICODE_CASE
        )
        private val WHITESPACE = Regex("\\s+")

        /**
         * The reference cleans text with ftfy before tokenizing. This covers the part of it
         * that matters for typed prompts: composed accents, straight quotes, half-width forms.
         */
        fun clean(text: String): String {
            val sb = StringBuilder(text.length)
            for (ch in Normalizer.normalize(text, Normalizer.Form.NFC)) {
                sb.append(
                    when (ch) {
                        '‘', '’', '‚', '‛' -> '\''
                        '“', '”', '„', '‟' -> '"'
                        '　' -> ' '
                        in '！'..'～' -> (ch.code - 0xFEE0).toChar()
                        else -> ch
                    }
                )
            }
            return WHITESPACE.replace(sb, " ").trim().lowercase(Locale.ROOT)
        }
    }
}
