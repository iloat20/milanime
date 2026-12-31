package com.milanime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 源码级锁定：剪贴板独立回调只调用 toggleClipboard，绝不包含 hide/requestHideSelf。 */
class ToolbarIndependentCallbackTest {
    @Test fun clipboardCallbackPathNeverHidesKeyboard() {
        val f = listOf(File("src/main/java/com/milanime/ImeService.kt"), File("app/src/main/java/com/milanime/ImeService.kt")).firstOrNull { it.exists() }
        assertTrue("ImeService.kt 应可定位", f != null)
        val s = f!!.readText()
        assertTrue("存在独立剪贴板回调", s.contains("input.onClipboardClick"))
        assertTrue(s.contains("input.onClipboardClick = { guarded(\"input.onClipboardClick\") { toggleClipboard() } }"))
        val line = s.lineSequence().first { it.contains("input.onClipboardClick =") }
        assertFalse("剪贴板回调不得调用 requestHideSelf/hideKeyboard/hideSoftInput", line.contains("requestHideSelf") || line.contains("hideKeyboard") || line.contains("hideSoftInput"))
        assertTrue("设置独立回调", s.contains("input.onSettingsClick"))
        assertTrue("隐藏独立回调", s.contains("input.onHideClick"))
        val lifecycle = File("src/main/java/com/milanime/ImeLifecycleController.kt").readText()
        assertTrue("隐藏使用 closeConnection", lifecycle.contains("ic?.closeConnection()"))
        val hp = listOf(File("src/main/java/com/milanime/HidePolicy.kt"), File("app/src/main/java/com/milanime/HidePolicy.kt")).first { it.exists() }
        assertTrue("HidePolicy 为时间窗", hp.readText().contains("SUPPRESS_WINDOW_MS"))
    }
}
