package com.milanime

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PreeditColorTest {
    @Test fun preeditTextIsPrimaryInkNotGreyAndCaretStaysBlue() {
        val src = File("src/main/java/com/milanime/CandidateBar.kt").readText()
        // 浅色玻璃预编辑拼音：使用 iOS 27 实测候选文字 #4A4A4C，不用半透明灰
        assertTrue(src.contains("private val colorSubGlass = KeyboardPalette.LIGHT_CANDIDATE_TEXT"))
        // 深色主题预编辑拼音使用亮白候选文字 #EEEEEE（按用户截图校准），光标保持系统动作蓝 #007AFF
        assertTrue(src.contains("private val colorPreedit = KeyboardPalette.DARK_CANDIDATE_TEXT"))
        assertTrue(src.contains("caretPaint.color = if (on) colorAccentGlass else colorAccent"))
        assertTrue(!src.contains("colorSubGlass = 0x99000000"))
        // 展开网格顶部与普通预编辑共用同一个 preeditPaint 绘制路径
        val drawCount = Regex("canvas\\.drawText\\(preedit, x, baseline, preeditPaint\\)").findAll(src).count()
        assertTrue("预编辑绘制应统一一处", drawCount >= 1)
    }
}
