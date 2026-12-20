package com.milaniem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionCommitPolicyTest {

    // ---------- shouldEnableAction ----------

    @Test
    fun `preedit non-empty with composing enables action`() {
        // shipping 处于拼音预编辑态、输入框其余位置为空：发送键不得置灰
        assertTrue(ActionCommitPolicy.shouldEnableAction("shipping", composingNow = true, hasSurroundingText = false))
    }

    @Test
    fun `empty preedit and no surrounding text disables action`() {
        assertFalse(ActionCommitPolicy.shouldEnableAction("", composingNow = false, hasSurroundingText = false))
    }

    @Test
    fun `empty preedit but surrounding text present enables action`() {
        assertTrue(ActionCommitPolicy.shouldEnableAction("", composingNow = false, hasSurroundingText = true))
    }

    @Test
    fun `composing flag alone enables action even when preedit blank`() {
        assertTrue(ActionCommitPolicy.shouldEnableAction("   ", composingNow = true, hasSurroundingText = false))
    }

    @Test
    fun `surrounding text enables action in english non-composing mode`() {
        assertTrue(ActionCommitPolicy.shouldEnableAction("", composingNow = false, hasSurroundingText = true))
    }

    // ---------- textToCommitOnAction ----------

    @Test
    fun `raw letter preedit is committed as-is`() {
        // shipping 原样上屏，不被中文候选替换
        assertEquals("shipping", ActionCommitPolicy.textToCommitOnAction("shipping", hasComposing = true))
    }

    @Test
    fun `empty preedit returns null`() {
        assertNull(ActionCommitPolicy.textToCommitOnAction("", hasComposing = true))
    }

    @Test
    fun `blank preedit returns null`() {
        assertNull(ActionCommitPolicy.textToCommitOnAction("   ", hasComposing = true))
    }

    @Test
    fun `non-composing returns null even if preedit present`() {
        assertNull(ActionCommitPolicy.textToCommitOnAction("shipping", hasComposing = false))
    }

    @Test
    fun `pinyin preedit is committed as original on action`() {
        assertEquals("nihao", ActionCommitPolicy.textToCommitOnAction("nihao", hasComposing = true))
    }
}
