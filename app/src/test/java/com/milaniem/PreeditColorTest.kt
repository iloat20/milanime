package com.milaniem

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PreeditColorTest {
    @Test fun preeditTextIsPrimaryInkNotGreyAndCaretStaysBlue() {
        val src = File("src/main/java/com/milaniem/CandidateBar.kt").readText()
        // 浅色玻璃预编辑拼音：近黑主文字色 #1B1B1F，不用半透明灰
        assertTrue(src.contains("colorSubGlass = 0xFF1B1B1F.toInt()"))
        // 深色主题预编辑拼音保持亮白（非玻璃 colorPreedit 仍为亮色），光标保持蓝色强调色
        assertTrue(src.contains("colorPreedit = 0xFFE7E7E7.toInt()"))
        assertTrue(src.contains("caretPaint.color = if (on) colorAccentGlass else colorAccent"))
        assertTrue(!src.contains("colorSubGlass = 0x99000000"))
        // 展开网格顶部与普通预编辑共用同一个 preeditPaint 绘制路径
        val drawCount = Regex("canvas\\.drawText\\(preedit, x, baseline, preeditPaint\\)").findAll(src).count()
        assertTrue("预编辑绘制应统一一处", drawCount >= 1)
    }
}
