package com.opendive.app.clip

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Test

class ClipTranslationTokenizerTest {
    @Test
    fun matchesSentencePieceIdsForChineseAndMixedDescriptions() {
        val tokenizer = ClipTranslationTokenizer(File("src/main/assets/clip/translation/pieces.tsv").inputStream())
        // Reference IDs from the model's source.spm, with EOS appended by Marian.
        val examples = mapOf(
            "纠缠在一起的电线" to longArrayOf(3, 25584, 22913, 2073, 11, 982, 738, 0),
            "一只趴在岩石上的橘色小猫" to longArrayOf(3, 6510, 29943, 27, 20221, 1253, 30420, 1721, 338, 5959, 0),
            "紅色雙層巴士" to longArrayOf(3, 16136, 1721, 11704, 25893, 10738, 0),
            "  黄色的手机  " to longArrayOf(3, 17076, 11, 2269, 0),
            "戴 GoPro 的潜水员" to longArrayOf(3, 4971, 1682, 6869, 3, 11, 17133, 1870, 0),
            "一个ＦＰＶ相机" to longArrayOf(3149, 325, 15079, 8854, 0)
        )
        for ((text, expected) in examples) assertArrayEquals(text, expected, tokenizer.encode(text))
    }
}
