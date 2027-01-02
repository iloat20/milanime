package com.milanime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** v0.9.286：静默失败黑盒审计对应的源码回归。 */
class SilentFailureAuditV09286Test {
    private fun source(path: String): String =
        listOf(File(path), File("app/$path")).first { it.exists() }.readText()

    @Test fun keyboardZeroHeightDiagnosticWaitsForStableLayout() {
        val native = source("src/main/java/com/milanime/NativeInputView.kt")
        assertFalse(
            "不得在首次 measure 时直接 post 零高诊断条",
            native.contains("post { showErrorLine("),
        )
        assertTrue(native.contains("scheduleZeroHeightProbe()"))
        assertTrue(native.contains("KeyboardHeightDiagnosticPolicy.decide("))
        assertTrue(native.contains("cancelZeroHeightProbe()"))
        val safe = source("src/main/java/com/milanime/SafeInputView.kt")
        assertFalse(
            "SafeInputView 同样不得在首帧直接写零高诊断",
            safe.contains("post {\n                if (keyArea.visibility == VISIBLE && keyArea.height == 0"),
        )
        assertTrue(safe.contains("scheduleKeyAreaProbe()"))
        assertTrue(safe.contains("KeyboardHeightDiagnosticPolicy.decide("))
    }

    @Test fun phonoInitFailuresAreLoggedOnArm64() {
        val phono = source("src/main/java/com/milanime/PhonoBridge.kt")
        assertTrue(phono.contains("PhonoP2C 初始化失败，停用增量候选"))
        assertTrue(phono.contains("PhonoP2C 推理异常，停止输出增量候选"))
        assertTrue(phono.contains("logInitFailure(lastError)"))
        assertTrue(phono.contains("logInitFailure(lastError, t)"))
    }

    @Test fun backdropMountAndLayerBitmapFailuresAreLogged() {
        val backdrop = source("src/main/java/com/milanime/NativeBackdrop.kt")
        assertTrue(backdrop.contains("原生 Backdrop 挂载失败，回退纯模糊路径"))
        assertTrue(backdrop.contains("mountFailureLogged"))
        val keyboard = source("src/main/java/com/milanime/KeyboardView.kt")
        assertTrue(keyboard.contains("键盘基础层位图分配失败"))
        assertTrue(keyboard.contains("键盘玻璃层位图分配失败"))
    }
}
