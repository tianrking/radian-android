package com.opendive.app.clip

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Base64

/**
 * The Kotlin tokenizer must produce exactly the token ids of the reference Python tokenizer;
 * a single different id gives a different text embedding. The expected ids come from
 * tools/export_clip_text.py.
 */
class ClipTokenizerTest {

    private fun newTokenizer(): ClipTokenizer =
        File("src/main/assets/clip/bpe_simple_vocab_16e6.txt").inputStream().use { ClipTokenizer(it) }

    @Test
    fun matchesReferenceTokenIds() {
        val tok = newTokenizer()
        val lines = javaClass.getResourceAsStream("/clip/tokenizer_vectors.txt")!!
            .bufferedReader(Charsets.US_ASCII).readLines().filter { it.isNotBlank() }
        assertTrue("no reference cases found", lines.size >= 8)
        for (line in lines) {
            val tab = line.indexOf('\t')
            val text = String(Base64.getDecoder().decode(line.substring(0, tab)), Charsets.UTF_8)
            val expected = line.substring(tab + 1).trim().split(' ').map { it.toLong() }.toLongArray()
            assertArrayEquals("token ids for \"$text\"", expected, tok.tokenize(text))
        }
    }

    @Test
    fun specialTokensAndPadding() {
        val tok = newTokenizer()
        assertEquals(49406, tok.startToken)
        assertEquals(49407, tok.endToken)
        val ids = tok.tokenize("a cat")
        assertEquals(77, ids.size)
        assertEquals(49406L, ids[0])
        assertEquals(49407L, ids[3])
        assertEquals(0L, ids[4])
    }

    @Test
    fun longTextIsCutAndStillEndsWithTheEndMarker() {
        val tok = newTokenizer()
        val long = "fish ".repeat(200)
        assertTrue(tok.isTruncated(long))
        val ids = tok.tokenize(long)
        assertEquals(49407L, ids[76])
    }
}
