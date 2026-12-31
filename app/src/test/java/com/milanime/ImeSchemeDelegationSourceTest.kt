package com.milanime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** v0.9.262 拆分契约：按键入口/Rust scheme 状态机宿主/方案命令脚本与同步 JNI 入口收敛到 ImeSchemeController。 */
class ImeSchemeDelegationSourceTest {
    private val ime = File("src/main/java/com/milanime/ImeService.kt").readText()
    private val scheme = File("src/main/java/com/milanime/ImeSchemeController.kt").readText()

    @Test fun imeServiceNoLongerOwnsSchemeEntry() {
        assertFalse(ime.contains("private fun schemeFlags(): Int"))
        assertFalse(ime.contains("private fun schemeFallback(key: String)"))
        assertFalse(ime.contains("private fun executeSchemeCommands(commands: Array<String>)"))
        assertFalse(ime.contains("NativeBridge.schemeKey("))
        assertTrue(ime.contains("private val schemeController: ImeSchemeController by lazy"))
        assertTrue(ime.contains("private fun onKey(key: String) = schemeController.onKey(key)"))
        assertTrue(ime.contains("private fun resetSchemeState() = schemeController.resetSchemeState()"))
        assertTrue(ime.contains("private fun schemeCursorMovedState() = schemeController.schemeCursorMovedState()"))
    }

    @Test fun controllerOwnsSchemeCommandsAndJni() {
        assertTrue(scheme.contains("fun onKey(key: String)"))
        assertTrue(scheme.contains("NativeBridge.schemeKey("))
        assertTrue(scheme.contains("private fun schemeFlags(): Int"))
        assertTrue(scheme.contains("private fun schemeFallback(key: String)"))
        assertTrue(scheme.contains("private fun executeSchemeCommands(commands: Array<String>)"))
        assertTrue(scheme.contains("\"push_letter\""))
        assertTrue(scheme.contains("\"commit_aux\""))
        assertTrue(scheme.contains("\"replace_before\""))
        assertTrue(scheme.contains("\"step_over\""))
        assertTrue(scheme.contains("NativeBridge.schemeReset(host.inputSessionToken)"))
        assertTrue(scheme.contains("NativeBridge.schemeCursorMoved(host.inputSessionToken)"))
        assertTrue(scheme.contains("NativeBridge.schemeExternalCommit()"))
        assertTrue(scheme.contains("host.recordSchemeJni("))
    }

    @Test fun serviceKeepsColdStartFallbackAndAuxCommit() {
        assertTrue(ime.contains("handleNotReadyKey(key: String)"))
        assertTrue(ime.contains("ImeEngineController.KeyQueueResult.QUEUED"))
        val aux = File("src/main/java/com/milanime/ImeAuxTextController.kt").readText()
        assertTrue(aux.contains("fun commitAuxiliaryText(text: String, pairedClosing: String? = null)"))
        assertTrue(aux.contains("fun pushLetter(c: Char)"))
        assertTrue(ime.contains("private fun commitAuxiliaryText(text: String, pairedClosing: String? = null)"))
        assertTrue(ime.contains("private fun pushLetter(c: Char)"))
        assertTrue(ime.contains("override fun dismissPrediction()"))
    }
}
