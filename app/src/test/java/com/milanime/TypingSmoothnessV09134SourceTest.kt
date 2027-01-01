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

    @Test fun typingKeepsKeyboardBackgroundBlurConstant() {
        assertFalse("打字不应切换背景模糊", ime.contains("noteTypingActivity"))
        assertFalse("不应按连打状态暂停模糊", blurWindow.contains("suspendLiveBlur") || blurWindow.contains("BlurRefreshPolicy"))
        // v0.9.274：打字期间不切模糊；仅帧耗时降级时按档位收窄有效半径（有效半径由策略计算后传入）
        assertTrue("毛玻璃窗口按有效半径设置实时模糊", blurWindow.contains("window.setBackgroundBlurRadius(effective)"))
        assertTrue("有效半径来自降级策略", blurWindow.contains("GlassSettingsPolicy.degradedBlurRadiusPx(radiusPx, degradeLevel)"))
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
