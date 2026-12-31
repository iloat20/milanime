package com.milanime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** v0.9.260 拆分契约：引擎执行器/初始化单飞/冷启动按键暂存/学习库容量维护收敛到 ImeEngineController。 */
class ImeEngineDelegationSourceTest {
    private val ime = File("src/main/java/com/milanime/ImeService.kt").readText()
    private val engine = File("src/main/java/com/milanime/ImeEngineController.kt").readText()
    private val session = File("src/main/java/com/milanime/ImeInputSessionController.kt").readText()

    @Test fun imeServiceNoLongerOwnsEngineLifecycle() {
        assertFalse(ime.contains("private var engineStarting = false"))
        assertFalse(ime.contains("private val pendingEngineKeys"))
        assertFalse(ime.contains("private var pendingOverflowNotified"))
        assertFalse(ime.contains("private val engineEnsureRunnable"))
        assertFalse(ime.contains("private var engineWorker:"))
        assertFalse(ime.contains("private fun ensureEngineStarted()"))
        assertFalse(ime.contains("private fun doInit(startTime: Long)"))
        assertFalse(ime.contains("private var learningPruneChecked"))
        assertTrue(ime.contains("private val engineController: ImeEngineController by lazy"))
        assertTrue(ime.contains("private val engineReady: Boolean get() = engineController.engineReady"))
        assertTrue(ime.contains("private val engineWorker: java.util.concurrent.ThreadPoolExecutor get() = engineController.engineWorker"))
    }

    @Test fun controllerOwnsSingleFlightInitQueueAndPrune() {
        assertTrue(engine.contains("EngineExecutor.newEngineExecutor()"))
        assertTrue(engine.contains("const val ENGINE_START_FALLBACK_MS = 500L"))
        assertTrue(engine.contains("const val MAX_PENDING_ENGINE_KEYS = 64"))
        assertTrue(engine.contains("fun queuePendingKey(key: String): KeyQueueResult"))
        assertTrue(engine.contains("if (eligible && pendingEngineKeys.size < MAX_PENDING_ENGINE_KEYS)"))
        assertTrue(engine.contains("if (pendingEngineKeys.size >= MAX_PENDING_ENGINE_KEYS && !pendingOverflowNotified)"))
        assertTrue(engine.contains("GenerationLinker.linkImmutableCopies(ctx.filesDir)"))
        assertTrue(engine.contains("DictInstaller.ensureRerankModel(ctx)"))
        assertTrue(engine.contains("ok = NativeBridge.init(dictDir)"))
        assertTrue(engine.contains("host.dispatchKey(k)"))
        assertTrue(engine.contains("fun maybePruneLearning()"))
        assertTrue(engine.contains("engineReady = false"))
    }

    @Test fun serviceDelegatesQueueAndPrune() {
        assertTrue(ime.contains("when (engineController.queuePendingKey(key))"))
        assertTrue(session.contains("host.clearPendingKeys(resetOverflow = true)"))
        assertTrue(ime.contains("engineController.maybePruneLearning()"))
        val hidden = ime.substringAfter("override fun onWindowHidden()").substringBefore("super.onWindowHidden()")
        assertTrue(hidden.contains("engineController.clearPendingKeys()"))
        assertTrue(hidden.contains("engineController.maybePruneLearning()"))
    }
}
