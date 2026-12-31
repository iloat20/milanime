package com.milanime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** v0.9.232 本地工具/空闲助手接线守卫：纯源码断言，防止后续重构把入口或隐私门禁丢掉。 */
class LocalToolsIntegrationTest {
    private fun src(name: String): String {
        val candidates = listOf(
            File("src/main/java/com/milanime/$name"),
            File("app/src/main/java/com/milanime/$name"),
        )
        return candidates.firstOrNull { it.exists() }?.readText()
            ?: error("找不到源码 $name（cwd=${File(".").absolutePath}）")
    }

    @Test fun idleAssistWiringKeepsPrivacyAndSelectionInterception() {
        val s = src("ImeService.kt")
        val c = src("ImeIdleAssistController.kt")
        assertTrue(c.contains("fun refresh()"))
        assertTrue(c.contains("EmailSuffixPolicy.match(before)"))
        assertTrue(c.contains("ArithmeticResultPolicy.evaluate(before)"))
        assertTrue(c.contains("if (host.privateInput)"))
        assertTrue(c.contains("host.showAuxCandidates(match.suffixes)"))
        assertTrue(c.contains("host.showAuxCandidates(listOf(result.label()))"))
        assertTrue(src("ImeActionController.kt").contains("if (host.selectIdleAssist(index)) return"))
        assertTrue(s.contains("inputView?.setState(\"\", candidates, false)"))
        assertTrue(s.contains("private val idleAssistController: ImeIdleAssistController by lazy"))
    }

    @Test fun toolsPanelRemovedAndSchemeWired() {
        val svc = src("ImeService.kt")
        assertFalse(svc.contains("input.onToolsClick"))
        assertFalse(svc.contains("ToolsPanel"))
        assertFalse(svc.contains("performTextEditAction"))
        assertTrue(svc.contains("input.onQuickDeleteListener"))
        assertTrue(svc.contains("private fun quickDeleteBeforeCursor()"))
        // v0.9.234：按键方案状态机全部在 Rust，宿主只执行返回命令（v0.9.262 起宿主实现位于 ImeSchemeController）
        val scheme = src("ImeSchemeController.kt")
        assertTrue(scheme.contains("NativeBridge.schemeKey("))
        assertTrue(scheme.contains("private fun executeSchemeCommands(commands: Array<String>)"))
        assertTrue(scheme.contains("NativeBridge.schemeReset(host.inputSessionToken)"))
        assertTrue(scheme.contains("NativeBridge.schemeCursorMoved(host.inputSessionToken)"))
        assertFalse(svc.contains("lastSpaceAt"))
        assertFalse(svc.contains("spaceConvertMark"))
        assertFalse(svc.contains("pairedPunctuationStack"))
        val kb = src("KeyboardView.kt")
        assertTrue(kb.contains("BackspacePolicy.repeatDelayMs(ptrRepeatCount[slot]++)"))
        assertTrue(kb.contains("BackspacePolicy.shouldArmQuickDelete(dyDp)"))
        assertTrue(kb.contains("onQuickDeleteListener?.invoke()"))
        val native = src("NativeInputView.kt")
        assertFalse(native.contains("onToolsClick"))
        assertTrue(native.contains("kb.onQuickDeleteListener"))
        val bar = src("CandidateBar.kt")
        assertFalse(bar.contains("onToolsClick"))
        assertFalse(bar.contains("TOOL_TOOLS"))
        assertFalse(File("src/main/java/com/milanime/ToolsPanel.kt").exists() || File("app/src/main/java/com/milanime/ToolsPanel.kt").exists())
    }

    @Test fun settingsAndClipboardEnhancementsPresent() {
        val st = src("SettingsActivity.kt")
        assertTrue(st.contains("locateSettingQuery"))
        assertTrue(st.contains("showInfoDialog"))
        assertTrue(st.contains("exportDiagnosticsZip"))
        assertTrue(st.contains("Prefs.setEmailSuffixEnabled"))
        assertTrue(st.contains("Prefs.setArithmeticResultEnabled"))
        assertTrue(st.contains("Prefs.setQuickDeleteEnabled"))
        assertTrue(st.contains("Prefs.setCornerQuotesEnabled"))
        assertTrue(st.contains("aboutText"))
        val cp = src("ClipboardPanel.kt")
        // 剪贴板打不开的根因回归：searchKeyButtons 必须在 init 块之前初始化
        val initIdx = cp.indexOf("    init {")
        val buttonsFieldIdx = cp.indexOf("private val searchKeyButtons")
        assertTrue(initIdx > 0 && buttonsFieldIdx in 0 until initIdx)
        assertTrue(cp.contains("toggleSearch"))
        assertTrue(cp.contains("rebuildSearchKeyboard"))
        assertTrue(cp.contains("没有匹配"))
        assertTrue(cp.contains("ClipboardStore.MAX_ITEMS"))
        val store = src("ClipboardStore.kt")
        assertTrue(store.contains("MAX_ITEM_CHARS = 10_000"))
        assertTrue(store.contains("MAX_ITEM_BYTES = 100_000"))
        assertTrue(store.contains("fun updateAt"))
        assertTrue(store.contains("fun filter"))
    }
}
