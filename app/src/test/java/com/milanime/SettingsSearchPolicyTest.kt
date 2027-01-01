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

    @Test fun bestMatchPrefersVisibleTitleOverEarlierDescriptionMention() {
        // 回归 v0.9.280：诊断按钮说明里提到「剪贴板」，但「剪贴板」应定位到真正的剪贴板历史开关
        val primary = listOf("复制现场诊断信息", "导出诊断 ZIP（不含输入内容）", "剪贴板历史（默认关闭）", "清空剪贴板历史")
        val secondary = listOf(
            "把设备信息与最近异常拼成文本放进剪贴板",
            "压缩包不包含剪贴板正文",
            "默认关闭，不读取系统剪贴板",
            "删除本地保存的剪贴板历史"
        )
        assertEquals(2, SettingsSearchPolicy.bestMatch("剪贴板", primary, secondary))
        assertEquals(3, SettingsSearchPolicy.bestMatch("清空 剪贴板", primary, secondary))
        assertEquals(-1, SettingsSearchPolicy.bestMatch(" ", primary, secondary))
    }

    @Test fun bestMatchFallsBackToDescriptionWhenTitleMisses() {
        val primary = listOf("复制现场诊断信息", "剪贴板历史（默认关闭）")
        val secondary = listOf("把设备信息拼成文本放进剪贴板", "默认关闭")
        assertEquals(0, SettingsSearchPolicy.bestMatch("设备信息", primary, secondary))
        assertEquals(1, SettingsSearchPolicy.bestMatch("剪贴板", primary, secondary))
        assertEquals(-1, SettingsSearchPolicy.bestMatch("不存在", primary, secondary))
    }
}
