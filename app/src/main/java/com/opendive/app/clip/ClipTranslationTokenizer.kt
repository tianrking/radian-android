package com.opendive.app.clip

import java.io.InputStream
import java.text.Normalizer

/** Unigram vocabulary shared by the Chinese input and English output of the Marian model. */
internal class ClipTranslationTokenizer(vocabulary: InputStream) {
    private data class Piece(val id: Int, val score: Double)

    private val pieces = ArrayList<String>()
    private val scores = HashMap<String, Piece>()
    private val maxPieceLength: Int
    private val unknownScore: Double

    init {
        vocabulary.bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.forEach { line ->
                val tab = line.indexOf('\t')
                val piece = line.substring(tab + 1)
                val score = line.substring(0, tab).toDoubleOrNull()
                if (score != null) scores[piece] = Piece(pieces.size, score)
                pieces.add(piece)
            }
        }
        require(pieces.size == START && pieces.take(2) == listOf("</s>", "<unk>"))
        maxPieceLength = scores.keys.maxOf { it.length }
        unknownScore = scores.values.minOf { it.score } - 10.0
    }

    fun encode(text: String): LongArray {
        val normalised = Normalizer.normalize(text, Normalizer.Form.NFKC).trim().replace(whitespace, " ")
        val source = marker + normalised.replace(' ', marker)
        val scoresAt = DoubleArray(source.length + 1) { Double.NEGATIVE_INFINITY }
        val tokenAt = IntArray(source.length + 1)
        val previousAt = IntArray(source.length + 1)
        scoresAt[0] = 0.0

        fun visit(start: Int, end: Int, piece: Piece) {
            val total = scoresAt[start] + piece.score
            if (total <= scoresAt[end]) return
            scoresAt[end] = total
            tokenAt[end] = piece.id
            previousAt[end] = start
        }

        var start = 0
        while (start < source.length) {
            val next = start + Character.charCount(source.codePointAt(start))
            if (source.substring(start, next) !in scores) visit(start, next, Piece(UNKNOWN, unknownScore))
            var end = next
            while (end <= source.length && end - start <= maxPieceLength) {
                scores[source.substring(start, end)]?.let { visit(start, end, it) }
                if (end == source.length) break
                end += Character.charCount(source.codePointAt(end))
            }
            start = next
        }

        val reversed = ArrayList<Long>()
        var pos = source.length
        while (pos > 0) {
            val id = tokenAt[pos].toLong()
            if (id != UNKNOWN.toLong() || reversed.lastOrNull() != id) reversed.add(id)
            pos = previousAt[pos]
        }
        return (reversed.asReversed() + EOS.toLong()).toLongArray()
    }

    fun decode(tokens: List<Long>): String = buildString {
        for (token in tokens) {
            if (token > UNKNOWN && token < pieces.size) append(pieces[token.toInt()])
            if (token == UNKNOWN.toLong()) append('\uFFFD')
        }
    }.replace(marker, ' ').trim()

    companion object {
        const val EOS = 0
        const val START = 32000
        private const val UNKNOWN = 1
        private const val marker = '▁'
        private val whitespace = Regex("[\\p{Z}\\s]+")
    }
}
