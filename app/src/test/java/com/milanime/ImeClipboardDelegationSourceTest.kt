package com.milanime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** v0.9.255 拆分契约：剪贴板状态/面板/监听收敛到 ImeClipboardController，ImeService 只留委托。 */
class ImeClipboardDelegationSourceTest {
    private val ime = File("src/main/java/com/milanime/ImeService.kt").readText()
    private val controller = File("src/main/java/com/milanime/ImeClipboardController.kt").readText()

    @Test fun imeServiceNoLongerOwnsClipboardStateOrPanel() {
        assertFalse(ime.contains("private var clipboardPanel"))
        assertFalse(ime.contains("private val clipHistory"))
        assertFalse(ime.contains("private var clipboardOpen"))
        assertFalse(ime.contains("private var clipListener"))
        assertFalse(ime.contains("private var clipboardManager"))
        assertTrue(ime.contains("private val clipboardController: ImeClipboardController by lazy"))
        assertTrue(ime.contains("private fun unregisterClipboardListener() = clipboardController.unregisterListener()"))
    }

    @Test fun controllerOwnsCapturePrivacyAndListenerLifecycle() {
        assertTrue(controller.contains("ClipboardCapturePolicy.shouldCapture"))
        assertTrue(controller.contains("ClipboardCapturePolicy.isLikelyOtpOrSecret"))
        assertTrue(controller.contains("Prefs.clipboardHistoryEnabled"))
        assertTrue(controller.contains("addPrimaryClipChangedListener"))
        assertTrue(controller.contains("removePrimaryClipChangedListener"))
        assertTrue(controller.contains("ClipboardStore.isStorable"))
        assertTrue(controller.contains("onPick = { text -> pick(text) }"))
        assertFalse("控制器不得在构造时主动注册监听", controller.contains("init {"))
    }
}
