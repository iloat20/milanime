package com.milanime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** v0.9.133 候选栏局部刷新与快速连打静态磨砂底图的源码约束。 */
class TypingSmoothnessV09133SourceTest {
    private val bar = File("src/main/java/com/milanime/CandidateBar.kt").readText()
    private val blurWindow = File("src/main/java/com/milanime/GlassBlurWindow.kt").readText()
    private val ime = File("src/main/java/com/milanime/ImeService.kt").readText()
    private val drawable = File("src/main/java/com/milanime/StaticFrostedBackdropDrawable.kt").readText()

    @Test fun candidateBarInvalidatesChangedSlotsAndPreeditOnly() {
        assertTrue("按首个变化候选槽位起点计算脏区", bar.contains("invalidateCandidateRowFrom(firstChangedLeft ?: 0f)"))
        assertTrue("拼音区单独刷新", bar.contains("private fun invalidatePreeditArea()"))
        assertTrue("光标闪烁只刷新光标小矩形", bar.contains("invalidateCaret()"))
        assertTrue("onDraw 读取脏区裁剪", bar.contains("canvas.getClipBounds(drawClip)"))
        assertTrue("脏区外候选槽位跳过绘制", bar.contains("slotVisible(slot.rect, drawClip"))
    }

    @Test fun fastTypingFreezesLiveBlurAndReusesStaticBackdrop() {
        assertTrue("按键入口记录连打活动", ime.contains("glassBlurWindow?.noteTypingActivity()"))
        assertTrue("选词入口同样冻结实时模糊", ime.contains("private fun selectCandidate(displayIndex: Int) {\n        glassBlurWindow?.noteTypingActivity()"))
        assertTrue("连打期间有效模糊半径为 0", blurWindow.contains("StaticBackdropPolicy.effectiveBlurRadius(radiusPx, frozen)"))
        assertTrue("窗口按冻结状态切换背景", blurWindow.contains("background?.update(frozen, darkTheme, ct, cb)"))
        assertTrue("停手后自动恢复实时模糊", blurWindow.contains("exitTypingFreezeRunnable"))
        assertTrue("静态磨砂底图缓存位图复用", drawable.contains("private fun ensureBitmap(): Bitmap"))
        assertFalse("不再在连打帧直接设置实时模糊半径", blurWindow.contains("window.setBackgroundBlurRadius(radiusPx)"))
    }
}