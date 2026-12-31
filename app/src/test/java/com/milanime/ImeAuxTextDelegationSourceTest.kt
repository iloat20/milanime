package com.milanime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** v0.9.265 拆分契约：辅助文本上屏/字母入队/编辑器动作收敛到 ImeAuxTextController。 */
class ImeAuxTextDelegationSourceTest {
    private val ime = File("src/main/java/com/milanime/ImeService.kt").readText()
    private val aux = File("src/main/java/com/milanime/ImeAuxTextController.kt").readText()

    @Test fun imeServiceNoLongerOwnsAuxTextAndEditorAction() {
        assertFalse("组字收拢逻辑已迁出", ime.contains("staleDiscarded"))
        assertFalse("字母按键表已迁出", ime.contains("LETTER_KEYS"))
        assertTrue(ime.contains("private val auxTextController: ImeAuxTextController by lazy"))
        assertTrue(ime.contains("private fun pushLetter(c: Char) = auxTextController.pushLetter(c)"))
        assertTrue(ime.contains("private fun commitAuxiliaryText(text: String, pairedClosing: String? = null) = auxTextController.commitAuxiliaryText(text, pairedClosing)"))
        assertTrue(ime.contains("private fun applyEditorAction(attribute: EditorInfo?) = auxTextController.applyEditorAction(attribute)"))
    }

    @Test fun controllerOwnsAuxCommitAndEditorActionPolicy() {
        assertTrue(aux.contains("fun pushLetter(c: Char)"))
        assertTrue(aux.contains("NativeBridge.pushKeySnapshot") || aux.contains("host.pushSnapshotAsync"))
        assertTrue(aux.contains("NativeBridge.selectSnapshot(first)"))
        assertTrue(aux.contains("NativeBridge.reset()"))
        assertTrue(aux.contains("host.enginePostResult"))
        assertTrue(aux.contains("session != host.inputSessionToken"))
        assertTrue(aux.contains("fun applyEditorAction(attribute: EditorInfo?)"))
        assertTrue(aux.contains("EditorInfo.IME_ACTION_SEND && !multiline"))
        assertTrue(aux.contains("EditorInfo.IME_ACTION_DONE"))
    }
}
