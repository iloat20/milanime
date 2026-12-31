package com.milanime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** P2-5 静态生命周期/后台清理约束：延迟 Runnable、剪贴板监听、后台线程与按需模型均须在隐藏/销毁时清理。 */
class LifecycleCleanupSourceTest {
    private val bar = File("src/main/java/com/milanime/CandidateBar.kt").readText()
    private val keyboard = File("src/main/java/com/milanime/KeyboardView.kt").readText()
    private val ime = File("src/main/java/com/milanime/ImeService.kt").readText()
    private val clipboard = File("src/main/java/com/milanime/ImeClipboardController.kt").readText()
    private val appearance = File("src/main/java/com/milanime/ImeAppearanceController.kt").readText()
    private val session = File("src/main/java/com/milanime/ImeInputSessionController.kt").readText()
    private val lifecycle = File("src/main/java/com/milanime/ImeLifecycleController.kt").readText()

    @Test fun candidateBarStopsAllDelayedCallbacksOnDetachAndHide() {
        val detach = bar.substringAfter("override fun onDetachedFromWindow()").substringBefore("private fun restartCaretBlink")
        assertTrue("detach 停止光标闪烁", detach.contains("mainHandler.removeCallbacks(caretRunnable)"))
        assertTrue("detach 停止 row fling（View 队列）", detach.contains("removeCallbacks(rowFlingRunnable)"))
        assertTrue(detach.contains("rowFlingRunning = false"))
        assertTrue("隐藏停止光标", bar.substringAfter("fun setWindowVisible(visible: Boolean)").contains("mainHandler.removeCallbacks(caretRunnable)"))
        assertTrue("隐藏停止 row fling", bar.substringAfter("fun setWindowVisible(visible: Boolean)").contains("stopRowFling(true)"))
    }

    @Test fun keyboardAndServiceStopPendingWork() {
        val kd = keyboard.substringAfter("override fun onDetachedFromWindow()").substringBefore("super.onDetachedFromWindow()")
        assertTrue("键盘 detach 取消长按/连删/预览", kd.contains("cancelPendingInput()"))
        val cancel = keyboard.substringAfter("fun cancelPendingInput()").substringBefore("override fun onDetachedFromWindow()")
        assertTrue("取消按压时清理待合并的抬起重绘回调", cancel.contains("cancelPendingReleaseClear()"))
        val hidden = ime.substringAfter("override fun onWindowHidden()").substringBefore("super.onWindowHidden()")
        assertTrue("隐藏停止 syncGlass", hidden.contains("appearanceController.cancelGlassSync()"))
        assertTrue("外观控制器取消 syncGlass 回调", appearance.contains("host.removeMainCallbacks(syncGlassRunnable)"))
        assertTrue("隐藏停止 autoCaps/actionState 延迟", hidden.contains("inputSessionController.cancelPendingChecks()"))
        assertTrue("会话控制器移除 autoCaps 延迟", session.contains("host.removeMainCallbacks(autoCapsRunnable)"))
        assertTrue("会话控制器移除 actionState 延迟", session.contains("host.removeMainCallbacks(actionStateRunnable)"))
        assertTrue("隐藏取消键盘按压任务", hidden.contains("inputView?.cancelPendingInput()"))
        assertTrue("隐藏停止异步展示代际/长句回填", hidden.contains("clearPresentation()"))
        val destroy = lifecycle.substringAfter("fun onDestroy()").substringBefore("companion object")
        assertTrue("销毁解绑剪贴板监听", destroy.contains("host.unregisterClipboardListener()"))
        assertTrue("销毁清理全部 Handler 消息", destroy.contains("host.clearMainCallbacks()"))
        assertTrue("销毁停纠错线程", destroy.contains("host.correctionWorker.shutdownNow()"))
        assertTrue("销毁清空展示代际", destroy.contains("host.clearPresentation()"))
        assertFalse("小 LLM 已移除", ime.contains("LlmEnhancer") || ime.contains("syncLlmPack"))
        assertTrue("销毁有界等待 native shutdown", destroy.contains("CountDownLatch") && destroy.contains("done.await(400"))
        assertFalse("销毁不得主线程 FutureTask.get", destroy.contains("FutureTask(") || destroy.contains("task.get("))
    }

    @Test fun heavyModelsRemainLazyAndClipboardListenerUnregisters() {
        // TFLite 纠错仅按需懒加载（不在 warm 无条件预热）；旧小 LLM 增强已彻底移除
        val warm = ime.substringAfter("private fun warmAuxiliaryDecoders()").substringBefore("private fun drainPendingEngineKeys")
        assertFalse("warm 不得无条件预热 TFLite", warm.contains("PinyinSeq2SeqCorrector.get("))
        assertFalse("warm 不得预热旧 NeuralProofreader", warm.contains("NeuralProofreader.get("))
        assertTrue("服务保留剪贴板监听注销入口", ime.contains("private fun unregisterClipboardListener() = clipboardController.unregisterListener()"))
        assertTrue("剪贴板监听注册/注销成对存在", clipboard.contains("private fun registerListener()") && clipboard.contains("fun unregisterListener()"))
        val unreg = clipboard.substringAfter("fun unregisterListener()").take(400)
        assertTrue(unreg.contains("removePrimaryClipChangedListener"))
        assertTrue("销毁 flush 本地联想", lifecycle.substringAfter("fun onDestroy()").contains("localPredictor.flush()"))
        assertTrue("销毁 flush 已上屏记忆", lifecycle.substringAfter("fun onDestroy()").contains("typedHistoryStore.flush()"))
    }
}
