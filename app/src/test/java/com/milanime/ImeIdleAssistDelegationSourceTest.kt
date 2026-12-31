package com.milanime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** v0.9.256 拆分契约：空闲态助手收敛到 ImeIdleAssistController，服务只保留视图衔接与薄委托。 */
class ImeIdleAssistDelegationSourceTest {
    private val ime = File("src/main/java/com/milanime/ImeService.kt").readText()
    private val idle = File("src/main/java/com/milanime/ImeIdleAssistController.kt").readText()

    @Test fun imeServiceNoLongerOwnsAuxState() {
        assertFalse(ime.contains("private var auxMode"))
        assertFalse(ime.contains("private var auxEmailMatch"))
        assertFalse(ime.contains("private var auxArith"))
        assertFalse(ime.contains("private val auxRefreshRunnable"))
        assertTrue(ime.contains("private val idleAssistController: ImeIdleAssistController by lazy"))
        val action = File("src/main/java/com/milanime/ImeActionController.kt").readText()
        assertTrue(action.contains("if (host.selectIdleAssist(index)) return"))
    }

    @Test fun controllerOwnsPoliciesAndPrivacyGates() {
        assertTrue(idle.contains("EmailSuffixPolicy.match"))
        assertTrue(idle.contains("ArithmeticResultPolicy.evaluate"))
        assertTrue(idle.contains("Prefs.emailSuffixEnabled"))
        assertTrue(idle.contains("Prefs.arithmeticResultEnabled"))
        assertTrue(idle.contains("host.privateInput"))
        assertTrue(idle.contains("host.clipboardOpen"))
        assertTrue(idle.contains("host.actionCommitPending"))
    }

    @Test fun deadTouchOffsetsAreNoLongerMaintainedPerKey() {
        assertFalse("无消费者的触点偏移队列已移除", ime.contains("recentTouchDx") || ime.contains("recentTouchDy"))
        assertFalse("服务不再为每键注册触点偏移回调", ime.contains("onKeyTouchListener = { key, dx, dy -> guarded"))
    }
}
