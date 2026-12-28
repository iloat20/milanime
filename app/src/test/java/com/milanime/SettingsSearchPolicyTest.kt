package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsSearchPolicyTest {
    @Test fun matchesCaseInsensitiveAndAllTokens() {
        assertTrue(SettingsSearchPolicy.matches("剪贴板", "清空剪贴板历史"))
        assertTrue(SettingsSearchPolicy.matches("FUZZY 模糊", "模糊音（fuzzy）开关"))
        assertFalse(SettingsSearchPolicy.matches("模糊 高度", "模糊音开关"))
        assertTrue(SettingsSearchPolicy.matches("  模糊   音 ", "模糊音开关"))
        assertTrue(SettingsSearchPolicy.matches("   ", "任意"))
    }

    @Test fun firstMatchIndex() {
        val entries = listOf("键盘高度", "候选个数", "清空剪贴板历史")
        assertEquals(2, SettingsSearchPolicy.firstMatch("剪贴板", entries))
        assertEquals(0, SettingsSearchPolicy.firstMatch("高度", entries))
        assertEquals(-1, SettingsSearchPolicy.firstMatch("不存在", entries))
        assertEquals(-1, SettingsSearchPolicy.firstMatch(" ", entries))
    }
}
