package com.milanime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** v0.9.262 拆分契约：语言切换/动作键/候选选择与动作门控状态收敛到 ImeActionController。 */
class ImeActionDelegationSourceTest {
    private val ime = File("src/main/java/com/milanime/ImeService.kt").readText()
    private val action = File("src/main/java/com/milanime/ImeActionController.kt").readText()

    @Test fun imeServiceNoLongerOwnsActionAndSelection() {
        assertFalse(ime.contains("private var actionCommitPending = false"))
        assertFalse(ime.contains("private var pendingActionToken = 0"))
        assertFalse(ime.contains("private var selectInFlight = false"))
        assertFalse(ime.contains("private fun performActionKey() {"))
        assertTrue(ime.contains("private val actionController: ImeActionController by lazy"))
        assertTrue(ime.contains("private fun toggleLanguage() = actionController.toggleLanguage()"))
        assertTrue(ime.contains("private fun performActionKey() = actionController.performActionKey()"))
        assertTrue(ime.contains("private fun onSelect(index: Int) = actionController.onSelect(index)"))
        assertTrue(ime.contains("private fun selectCandidate(displayIndex: Int) = actionController.selectCandidate(displayIndex)"))
    }

    @Test fun controllerOwnsActionGateAndSelection() {
        assertTrue(action.contains("fun toggleLanguage()"))
        assertTrue(action.contains("fun performActionKey()"))
        assertTrue(action.contains("ActionKeyCommitPolicy.plan("))
        assertTrue(action.contains("ActionKeyCommitPolicy.execute(plan"))
        assertTrue(action.contains("actionCommitPending = true"))
        assertTrue(action.contains("pendingActionToken"))
        assertTrue(action.contains("fun onSelect(index: Int)"))
        assertTrue(action.contains("fun selectCandidate(displayIndex: Int)"))
        assertTrue(action.contains("NativeBridge.selectSnapshot(index)"))
        assertTrue(action.contains("selectInFlight = true"))
        assertTrue(action.contains("session != host.inputSessionToken"))
        assertTrue(action.contains("NativeBridge.setPredictionAllowed(predictionWant)"))
    }
}
