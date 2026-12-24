package com.milanime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class InputViewHealthPolicyTest {
    @Test fun normalSizeWithShownFalseDoesNotFallback() {
        // 13:32:08 真机误判根因：1256x1132 shown=false 被当成异常切 SafeInputView
        assertFalse(InputViewHealthPolicy.shouldFallback(1256, 1132, shown = false, screenHeightPx = 2760, windowVisible = true))
        assertFalse(InputViewHealthPolicy.shouldFallback(1256, 1132, shown = false, screenHeightPx = 2760, windowVisible = false))
        assertFalse(InputViewHealthPolicy.shouldFallback(1256, 1132, shown = true, screenHeightPx = 2760, windowVisible = true))
    }
    @Test fun fullscreenExtractModeIsDisabledToAvoidSafeFallback() {
        // 横屏/全屏 App 默认进入 extract 全屏布局会把输入视图拉高，误触发 tooTall 切安全键盘
        val src = listOf(
            File("src/main/java/com/milanime/ImeService.kt"),
            File("app/src/main/java/com/milanime/ImeService.kt"),
        ).first { it.exists() }.readText()
        assertTrue(src.contains("override fun onEvaluateFullscreenMode(): Boolean = false"))
        assertTrue(src.contains("override fun onConfigureWindow("))
        assertTrue(src.contains("enforceBottomWrapWindow("))
        assertTrue(src.contains("onWindowShown"))
    }

    @Test fun zeroSizeOrTooTallFallsBack() {
        assertTrue("w=0 兜底", InputViewHealthPolicy.shouldFallback(0, 1132, shown = true, screenHeightPx = 2760, windowVisible = true))
        assertTrue("h=0 兜底", InputViewHealthPolicy.shouldFallback(1256, 0, shown = true, screenHeightPx = 2760, windowVisible = true))
        assertTrue("tooTall 兜底", InputViewHealthPolicy.shouldFallback(1256, 2200, shown = true, screenHeightPx = 2760, windowVisible = true))
    }
    @Test fun recordFailureOnlyWhenSizedAndVisible() {
        assertFalse(InputViewHealthPolicy.canRecordFailure(0, 1132, shown = true, windowVisible = true))
        assertFalse(InputViewHealthPolicy.canRecordFailure(1256, 1132, shown = false, windowVisible = true))
        assertFalse(InputViewHealthPolicy.canRecordFailure(1256, 1132, shown = true, windowVisible = false))
        assertTrue(InputViewHealthPolicy.canRecordFailure(1256, 1132, shown = true, windowVisible = true))
    }
}
