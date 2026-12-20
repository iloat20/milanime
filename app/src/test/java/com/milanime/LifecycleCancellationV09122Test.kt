package com.milanime

import org.junit.Assert.assertTrue
import org.junit.Test

/** v0.9.122：旧会话联想回填必须可取消，避免离开输入框/隐藏键盘后仍被定时任务唤醒。 */
class LifecycleCancellationV09122Test {
    private val src = listOf(
        java.io.File("src/main/java/com/milanime/ImeService.kt"),
        java.io.File("app/src/main/java/com/milanime/ImeService.kt")
    ).first { it.exists() }.readText()

    @Test fun predictionRefillIsCancelledOnSessionExitAndHide() {
        val start = src.substringAfter("override fun onStartInput").substringBefore("override fun onFinishInput")
        assertTrue("onStartInput 取消联想回填", start.contains("cancelPredictionRefill()"))
        val finish = src.substringAfter("override fun onFinishInput").substringBefore("onCreateInlineSuggestionsRequest")
        assertTrue("onFinishInput 取消联想回填", finish.contains("cancelPredictionRefill()"))
        val hidden = src.substringAfter("override fun onWindowHidden").substringBefore("super.onWindowHidden()")
        assertTrue("onWindowHidden 取消联想回填", hidden.contains("cancelPredictionRefill()"))
        val schedule = src.substringAfter("private fun schedulePredictionRefill").substringBefore("private fun promoteRemembered")
        assertTrue("重新调度前先移除旧任务", schedule.contains("cancelPredictionRefill()"))
    }
}
