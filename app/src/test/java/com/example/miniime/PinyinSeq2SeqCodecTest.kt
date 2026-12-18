package com.example.miniime

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PinyinSeq2SeqCodecTest {
    @Test fun encode_padsToSixteenAndMapsLetters() {
        val enc = PinyinSeq2SeqCodec.encode("zhonngguo")!!
        assertEquals(PinyinSeq2SeqCodec.MAX_IN, enc.size)
        assertEquals('z' - 'a' + 1, enc[0])
        assertEquals('o' - 'a' + 1, enc[8])
        assertEquals(0, enc[9])
    }

    @Test fun encode_rejectsNonLettersTooLongAndTooShort() {
        assertNull(PinyinSeq2SeqCodec.encode("ab"))
        assertNull(PinyinSeq2SeqCodec.encode("abc1"))
        assertNull(PinyinSeq2SeqCodec.encode("abcdefghijklmnopq"))
    }

    @Test fun decode_skipsPadSlotsAndKeepsSlotOrder() {
        val logits = FloatArray(PinyinSeq2SeqCodec.MAX_OUT * PinyinSeq2SeqCodec.VOCAB)
        // 3 个槽位/输入字符：第一个槽位 z、第二槽位 h、第三槽位空(PAD)
        fun put(slot: Int, token: Int, score: Float = 5f) {
            logits[slot * PinyinSeq2SeqCodec.VOCAB + token] = score
        }
        put(0, 'z' - 'a' + 1)
        put(1, 'h' - 'a' + 1)
        put(2, PinyinSeq2SeqCodec.PAD, 9f)
        put(3, 'o' - 'a' + 1)
        assertEquals("zho", PinyinSeq2SeqCodec.decode(logits))
    }

    @Test fun decode_emptyOnMalformedLogits() {
        assertEquals("", PinyinSeq2SeqCodec.decode(FloatArray(3)))
    }
}
