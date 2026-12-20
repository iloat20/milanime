package com.milaniem

import android.text.InputType
import android.view.inputmethod.EditorInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class EnglishSessionTest {
    private val entries = listOf(
        EnglishSession.Entry("the", 10_000_000_000L),
        EnglishSession.Entry("this", 3_000_000_000L),
        EnglishSession.Entry("that", 2_000_000_000L),
        EnglishSession.Entry("tea", 300_000_000L),
        EnglishSession.Entry("ten", 200_000_000L),
        EnglishSession.Entry("hello", 800_000_000L),
        EnglishSession.Entry("help", 400_000_000L),
        EnglishSession.Entry("hell", 50_000_000L),
        EnglishSession.Entry("receive", 300_000_000L),
        EnglishSession.Entry("recipe", 20_000_000L),
        EnglishSession.Entry("their", 500_000_000L),
    )

    @Test fun damerauSupportsAdjacentTransposition() {
        assertEquals(1, EnglishDistance.distance("teh", "the"))
        assertEquals(1, EnglishDistance.distance("recieve", "receive"))
        assertEquals(1, EnglishDistance.distance("ab", "ba"))
        assertEquals(3, EnglishDistance.distance("kitten", "sitting"))
        assertEquals(0, EnglishDistance.distance("hello", "hello"))
    }

    @Test fun typoAndPrefixCandidates() {
        val s = EnglishSession(entries)
        assertEquals("the", s.candidates("teh").first())
        assertEquals("receive", s.candidates("recieve").first())
        // hello 前缀：hel 首选补全 hello
        assertTrue(s.candidates("hel").contains("hello"))
        assertEquals("hello", s.candidates("hel").first())
        // 完整合法词 hello 排第一，空格保持原文
        assertEquals("hello", s.candidates("hello").first())
        assertEquals("hello", s.bestCandidate("hello"))
        // 最多 8 个候选
        assertTrue(s.candidates("th").size <= 8)
    }

    @Test fun userHistoryAndContextPromoteCandidate() {
        val s = EnglishSession(entries)
        assertEquals("hello", s.candidates("hel").first())
        s.learn("help")
        s.learn("help")
        assertEquals("help", s.candidates("hel").first())
        val s2 = EnglishSession(entries)
        s2.learn("hello", "say")
        s2.learn("help", "please")
        assertEquals("help", s2.candidates("hel", "please").first())
        assertEquals("hello", s2.candidates("hel", "say").first())
    }

    @Test fun inputTypeProtectionDisablesCorrection() {
        val normal = EnglishInputPolicy.forInputType(InputType.TYPE_CLASS_TEXT)
        assertTrue(normal.allowCandidates && normal.allowCorrection && normal.allowAutoCaps)
        val email = EnglishInputPolicy.forInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
        assertFalse(email.allowCandidates || email.allowCorrection || email.allowAutoCaps)
        val webEmail = EnglishInputPolicy.forInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS)
        assertFalse(webEmail.allowCandidates)
        val uri = EnglishInputPolicy.forInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        assertFalse(uri.allowCandidates || uri.allowAutoCaps)
        val pwd = EnglishInputPolicy.forInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        assertFalse(pwd.allowCandidates || pwd.allowAutoCaps)
        val number = EnglishInputPolicy.forInputType(InputType.TYPE_CLASS_NUMBER)
        assertFalse(number.allowCandidates || number.allowCorrection)
        val phone = EnglishInputPolicy.forInputType(InputType.TYPE_CLASS_PHONE)
        assertFalse(phone.allowCandidates)
        val noSug = EnglishInputPolicy.forInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        assertFalse(noSug.allowCandidates || noSug.allowAutoCaps)
        val noLearn = EnglishInputPolicy.forInputType(InputType.TYPE_CLASS_TEXT, EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)
        assertFalse(noLearn.allowCandidates)
    }

    @Test fun protectedTokensAreNeverRewritten() {
        assertFalse(EnglishInputPolicy.isCandidateToken("user@example.com"))
        assertFalse(EnglishInputPolicy.isCandidateToken("https://a.com"))
        assertFalse(EnglishInputPolicy.isCandidateToken("abc123"))
        assertFalse(EnglishInputPolicy.isCandidateToken("user_name"))
        assertFalse(EnglishInputPolicy.isCandidateToken("a.b"))
        assertFalse(EnglishInputPolicy.isCandidateToken("a/b"))
        assertFalse(EnglishInputPolicy.isCandidateToken("a:b"))
        assertNull(EnglishInputPolicy.replacementFor("user@example.com", "the", true, true))
        assertNull(EnglishInputPolicy.replacementFor("user_name", "the", true, true))
        assertNull(EnglishInputPolicy.replacementFor("https://a.com", "the", true, true))
        assertTrue(EnglishInputPolicy.isCandidateToken("hello"))
        // 候选生成同样拒绝对受保护 token 给建议
        assertTrue(EnglishSession(entries).candidates("user@example.com").isEmpty())
        assertTrue(EnglishSession(entries).candidates("https://a.com").isEmpty())
        assertTrue(EnglishSession(entries).candidates("12345").isEmpty())
    }

    @Test fun autoCapitalizationAndShiftPreserved() {
        assertEquals("The", EnglishInputPolicy.caseWord("t", "the", sentenceStart = true, allowAutoCaps = true))
        assertEquals("the", EnglishInputPolicy.caseWord("the", "the", sentenceStart = false, allowAutoCaps = true))
        assertEquals("The", EnglishInputPolicy.caseWord("T", "the", sentenceStart = false, allowAutoCaps = true))
        assertEquals("I", EnglishInputPolicy.caseWord("i", "i", sentenceStart = false, allowAutoCaps = true))
        assertEquals("i", EnglishInputPolicy.caseWord("i", "i", sentenceStart = true, allowAutoCaps = false))
        assertTrue(EnglishInputPolicy.sentenceStartsNew(null))
        assertTrue(EnglishInputPolicy.sentenceStartsNew('.'))
        assertTrue(EnglishInputPolicy.sentenceStartsNew('?') && EnglishInputPolicy.sentenceStartsNew('!'))
        assertTrue(EnglishInputPolicy.sentenceStartsNew('\n'))
        assertFalse(EnglishInputPolicy.sentenceStartsNew('a'))
    }

    @Test fun replacementBoundaryDoesNotDeleteEarlierText() {
        // 光标前恰好是当前词才替换；前面有额外字符/选区/特殊 token 一律拒绝（保留原文，不误删前文）
        assertTrue(EnglishInputPolicy.canReplace("hello", "hello", hasSelection = false))
        assertFalse(EnglishInputPolicy.canReplace("hello", "shello", hasSelection = false))
        assertFalse(EnglishInputPolicy.canReplace("hello", "hello", hasSelection = true))
        assertFalse(EnglishInputPolicy.canReplace("user@example.com", "user@example.com", hasSelection = false))
        // 替换结果大小写与候选词一致，保证“点候选替换当前词不留残字”
        assertEquals("Hello", EnglishInputPolicy.replacementFor("hel", "hello", true, true))
        assertEquals("Receive", EnglishInputPolicy.replacementFor("recieve", "receive", true, true))
    }

    @Test fun englishProofreaderModelParityUnchanged() {
        val vectors = arrayOf(
            floatArrayOf(0.5f, 1.0f, 1.0f, 0.0f, 0.0f, 0.9f, 0.8f, 0.8f, 0.6f, 1.0f),
            floatArrayOf(0.3f, 0.0f, 0.0f, 0.2f, 0.2f, 0.7f, 0.4f, 0.3f, 0.4f, 0.8f),
            floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f),
            floatArrayOf(1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f),
            floatArrayOf(0.25f, 0.0f, 1.0f, 0.25f, 0.5f, 0.75f, 0.5f, 0.25f, 0.125f, 0.6f),
        )
        val expected = floatArrayOf(0.99718964f, 0.98964286f, 0.0015411079f, 0.99997240f, 0.99952579f)
        for (i in vectors.indices) {
            assertEquals("proofreader parity #$i", expected[i], EnglishProofreaderModel.score(vectors[i]), 1e-5f)
        }
    }

    @Test fun englishPathIsIndependentFromChineseSelectSnapshot() {
        val ime = File("src/main/java/com/milaniem/ImeService.kt").readText()
        val select = ime.substringAfter("private fun selectEnglishCandidate").substringBefore("/** 把文本提交到当前输入框")
        assertFalse("英文候选点击不得走 NativeBridge.selectSnapshot", select.contains("NativeBridge.selectSnapshot"))
        assertTrue("英文候选直接按展示下标取英文列表", select.contains("englishCandidates.getOrNull(index)"))
        val onSelect = ime.substringAfter("private fun onSelect(index: Int)").substringBefore("private fun selectCandidate")
        assertTrue(onSelect.contains("if (!chineseMode)"))
        assertTrue(onSelect.contains("selectEnglishCandidate(index)"))
        // 中文路径保留 v0.9.88 的展示下标→引擎下标映射
        assertTrue(ime.contains("val index = engineIndex(displayIndex)"))
        assertTrue(ime.contains("NativeBridge.selectSnapshot(index)"))
        // 旧同步 12k 词表校对/预热已移除
        assertFalse(ime.contains("maybeProofreadEnglishWord"))
        assertFalse(ime.contains("NeuralProofreader.get("))
        // 中文组字快照不会覆盖英文候选栏
        val apply = ime.substringAfter("private fun applySnapshot").substringBefore("val composing")
        assertTrue(apply.contains("if (!chineseMode) return"))
    }
}
