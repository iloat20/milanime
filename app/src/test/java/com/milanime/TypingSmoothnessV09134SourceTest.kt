package com.milanime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** v0.9.134 候选栏局部刷新、连打暂停实时模糊刷新与移除小 LLM 的源码约束。 */
class TypingSmoothnessV09134SourceTest {
    private val bar = File("src/main/java/com/milanime/CandidateBar.kt").readText()
    private val blurWindow = File("src/main/java/com/milanime/GlassBlurWindow.kt").readText()
    private val ime = File("src/main/java/com/milanime/ImeService.kt").readText()
    private val settings = File("src/main/java/com/milanime/SettingsActivity.kt").readText()
    private val manifest = File("src/main/AndroidManifest.xml").readText()

    @Test fun candidateBarInvalidatesChangedSlotsAndPreeditOnly() {
        assertTrue("按首个变化候选槽位起点计算脏区", bar.contains("invalidateCandidateRowFrom(firstChangedLeft ?: 0f)"))
        assertTrue("拼音区单独刷新", bar.contains("private fun invalidatePreeditArea()"))
        assertTrue("光标闪烁只刷新光标小矩形", bar.contains("invalidateCaret()"))
        assertTrue("onDraw 读取脏区裁剪", bar.contains("canvas.getClipBounds(drawClip)"))
        assertTrue("脏区外候选槽位跳过绘制", bar.contains("slotVisible(slot.rect, drawClip"))
    }

    @Test fun fastTypingThrottlesLiveBlurWithoutStaticBackdropReuse() {
        assertTrue("按键入口记录连打活动", ime.contains("glassBlurWindow?.noteTypingActivity()"))
        assertTrue("选词入口同样暂停实时模糊刷新", ime.contains("private fun selectCandidate(displayIndex: Int) {\n        glassBlurWindow?.noteTypingActivity()"))
        assertTrue("连打期间有效模糊半径为 0", blurWindow.contains("BlurRefreshPolicy.effectiveBlurRadius(radiusPx, suspended)"))
        assertTrue("停手后自动恢复实时模糊", blurWindow.contains("resumeLiveBlurRunnable"))
        assertTrue("恢复后直接设置系统实时模糊半径", blurWindow.contains("window.setBackgroundBlurRadius(effectiveRadius)"))
        assertFalse("不再依赖静态磨砂底图绘制类", blurWindow.contains("StaticFrostedBackdropDrawable"))
        assertFalse("不再复用静态底图策略", blurWindow.contains("StaticBackdropPolicy"))
        assertFalse("静态底图源码应已删除", File("src/main/java/com/milanime/StaticFrostedBackdropDrawable.kt").exists())
        assertFalse("静态底图策略应已删除", File("src/main/java/com/milanime/StaticBackdropPolicy.kt").exists())
    }

    @Test fun smallLlmSemanticEnhancementIsFullyRemoved() {
        assertFalse("ImeService 不再引用小 LLM", ime.contains("Llm") || ime.contains("llm"))
        assertFalse("设置页不再暴露小 LLM 导入/开关", settings.contains("Llm") || settings.contains("小 LLM"))
        assertFalse("Manifest 不再声明 :llm 服务", manifest.contains("LlmService") || manifest.contains(":llm"))
        assertFalse("小 LLM 原生库应已删除", File("src/main/jniLibs/arm64-v8a/libmilanime_llm.so").exists())
        for (name in listOf("LlmEnhancer.kt", "LlmNative.kt", "LlmPack.kt", "LlmPendingQueue.kt", "LlmRerankPolicy.kt", "LlmService.kt")) {
            assertFalse("$name 应已删除", File("src/main/java/com/milanime/$name").exists())
        }
    }
}
