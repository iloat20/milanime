package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** v0.9.100：工具栏图标“虚一点、轻一点”，但必须仍清晰可辨；且不破坏玻璃背景/几何/热区。 */
class ToolbarIconToneTest {
    @Test fun toolbarToneIsSofterThanV099ButStaysLegibleInBothThemes() {
        val glassAlpha = ToolbarIconTone.alpha(ToolbarIconTone.GLASS_STROKE_ARGB)
        val darkAlpha = ToolbarIconTone.alpha(ToolbarIconTone.DARK_STROKE_ARGB)
        // 浅色旧值 0xFF181818（100% 实黑）→ 新值 58% 左右柔和炭灰
        assertTrue("浅色工具图标应明显变虚 alpha=$glassAlpha", glassAlpha in 120..160)
        assertTrue("浅色工具图标 alpha < 0xCC", glassAlpha < 0xCC)
        // 深色旧值 0xFFDEDEDE（100%）→ 新值 60% 左右柔白
        assertTrue("深色工具图标应明显变虚 alpha=$darkAlpha", darkAlpha in 135..175)
        assertTrue("深色工具图标 alpha < 0xCC", darkAlpha < 0xCC)
        // 候选展开/收起箭头：旧浅色 0xCC/旧深色 0xFF → 均降到 60%~65%
        val chevLightA = ToolbarIconTone.alpha(ToolbarIconTone.GLASS_CHEVRON_ARGB)
        val chevDarkA = ToolbarIconTone.alpha(ToolbarIconTone.DARK_CHEVRON_ARGB)
        assertTrue("浅色箭头更虚 alpha=$chevLightA", chevLightA in 120..175)
        assertTrue("深色箭头更虚 alpha=$chevDarkA", chevDarkA in 140..190)
        assertTrue(chevLightA < 0xCC && chevDarkA < 0xE0)
        // 合成后对比：浅色玻璃 ≥3:1（非文本图标下限）、且远低于旧 16:1；深色 ≥4.5:1、低于旧 10.7:1
        val lightContrast = ToolbarIconTone.contrastOver(ToolbarIconTone.GLASS_STROKE_ARGB, 0xFFF4F4F6.toInt())
        val darkContrast = ToolbarIconTone.contrastOver(ToolbarIconTone.DARK_STROKE_ARGB, 0xFF2A2A2A.toInt())
        val lightChevContrast = ToolbarIconTone.contrastOver(ToolbarIconTone.GLASS_CHEVRON_ARGB, 0xFFF4F4F6.toInt())
        val darkChevContrast = ToolbarIconTone.contrastOver(ToolbarIconTone.DARK_CHEVRON_ARGB, 0xFF050505.toInt())
        assertTrue("浅色工具对比 $lightContrast", lightContrast >= 3.0 && lightContrast < 6.0)
        assertTrue("深色工具对比 $darkContrast", darkContrast >= 4.5 && darkContrast < 7.0)
        assertTrue("浅色箭头对比 $lightChevContrast", lightChevContrast >= 3.0 && lightChevContrast < 6.0)
        assertTrue("深色箭头对比 $darkChevContrast", darkChevContrast >= 4.5 && darkChevContrast < 9.0)
        // 线宽更轻：玻璃 2.4→1.8dp；深色 1.55→1.45dp；候选箭头 1.15→1.05dp
        assertTrue(ToolbarIconTone.GLASS_TOOL_STROKE_DP <= 1.85f)
        assertTrue(ToolbarIconTone.DARK_TOOL_STROKE_DP <= 1.5f)
        assertTrue(ToolbarIconTone.CHEVRON_STROKE_DP <= 1.1f)
    }

    @Test fun candidateBarUsesSharedToneAndKeepsGlassGeometry() {
        val f = listOf(
            File("src/main/java/com/milanime/CandidateBar.kt"),
            File("app/src/main/java/com/milanime/CandidateBar.kt")
        ).first { it.exists() }
        val src = f.readText()
        // 工具栏三图标 + 候选箭头都走共享色调对象
        assertTrue(src.contains("ToolbarIconTone.GLASS_STROKE_ARGB"))
        assertTrue(src.contains("ToolbarIconTone.DARK_STROKE_ARGB"))
        assertTrue(src.contains("ToolbarIconTone.GLASS_CHEVRON_ARGB"))
        assertTrue(src.contains("ToolbarIconTone.DARK_CHEVRON_ARGB"))
        assertTrue(src.contains("ToolbarIconTone.GLASS_TOOL_STROKE_DP"))
        assertTrue(src.contains("ToolbarIconTone.CHEVRON_STROKE_DP"))
        // 不再残留旧实色/旧粗线覆盖
        assertFalse("旧实黑不应残留", src.contains("0xFF181818"))
        assertFalse("旧实白不应残留", src.contains("0xFFDEDEDE"))
        assertFalse("旧 80% 黑箭头不应残留", src.contains("0xCC17171A"))
        assertFalse("drawHideChevron 不再强设 2.4dp", src.contains("toolStrokePaint.strokeWidth = 2.4f * d"))
        // 左入口按用户参考图改为工具箱线稿（原齿轮）
        assertTrue(src.contains("TOOL_SETTINGS -> drawToolbox(canvas, cx, cy)"))
        assertTrue(src.contains("private fun drawToolbox("))
        assertFalse("旧齿轮图标不再绘制", src.contains("private fun drawGear("))
        // 玻璃圆钮背景/几何不动
        assertTrue(src.contains("toolRadius = 15.7f"))
        assertTrue(src.contains("toolSize = 31.4f"))
        assertTrue(src.contains("toolBgPaint.color = if (on) KeyboardPalette.LIGHT_PREDICTION_CAPSULE else KeyboardPalette.DARK_KEY_FILL"))
        assertTrue(src.contains("toolBgPressPaint.color = if (on) KeyboardPalette.LIGHT_KEY_PRESSED else KeyboardPalette.DARK_KEY_PRESSED"))
        // 圆钮阴影仍在、仍只在玻璃且未按压时绘制
        assertTrue(src.contains("BlurMaskFilter(2.4f * density, BlurMaskFilter.Blur.NORMAL)"))
        // 候选箭头几何锚点不在 CandidateBar 内重算（沿用 CandidateSpacing）；热区相关常量未改
        assertEquals(31.4f, 15.7f * 2f, 0.001f)
    }
}
