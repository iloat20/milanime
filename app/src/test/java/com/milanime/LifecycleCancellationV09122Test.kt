package com.milanime

import org.junit.Assert.assertTrue
import org.junit.Test

/** v0.9.122：旧会话联想回填必须可取消，避免离开输入框/隐藏键盘后仍被定时任务唤醒。 */
class LifecycleCancellationV09122Test {
    private val src = listOf(
        java.io.File("src/main/java/com/milanime/ImeService.kt"),
        java.io.File("app/src/main/java/com/milanime/ImeService.kt")
    ).first { it.exists() }.readText()
    private val session = java.io.File("src/main/java/com/milanime/ImeInputSessionController.kt").readText()
    private val presentation = java.io.File("src/main/java/com/milanime/ImePresentationController.kt").readText()

    @Test fun predictionRefillIsCancelledOnSessionExitAndHide() {
        val start = session.substringAfter("fun onStartInput").substringBefore("fun onFinishInput")
        assertTrue("onStartInput 取消联想回填", start.contains("host.cancelPredictionRefill()"))
        val finish = session.substringAfter("fun onFinishInput").substringBefore("fun onStartInputView")
        assertTrue("onFinishInput 取消联想回填", finish.contains("host.cancelPredictionRefill()"))
        val hidden = src.substringAfter("override fun onWindowHidden").substringBefore("super.onWindowHidden()")
        assertTrue("onWindowHidden 取消联想回填", hidden.contains("cancelPredictionRefill()"))
        val schedule = presentation.substringAfter("fun schedulePredictionRefill").substringBefore("/** 解析 native 打包快照")
        assertTrue("重新调度前先移除旧任务", schedule.contains("cancelPredictionRefill()"))
    }
}
