package com.milanime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class EngineOrderingTest {
    private val ime = File("src/main/java/com/milanime/ImeService.kt").readText()

    @Test fun keyCommandsNeverDroppedByGenerationBeforeJni() {
        // 按键是状态变更命令：单线程队列严格 FIFO，worker 内不得按 engineInputGeneration 丢弃
        assertFalse(ime.contains("gen != engineInputGeneration) return@execute"))
        val push = ime.substringAfter("private fun pushSnapshotAsync").substringBefore("private fun attachFrameMetrics")
        assertTrue(push.contains("NativeBridge.pushKeySnapshot(key)"))
        assertTrue("仅主线程回写按 epoch 丢弃陈旧展示", push.contains("gen != engineInputGeneration) return@post"))
    }

    @Test fun selectAndAuxCommitAreAsyncOrderedAfterPriorKeys() {
        // 主线程路径不再 FutureTask.get / engineCall 同步等待
        assertFalse(ime.contains("FutureTask("))
        assertFalse(ime.contains("task.get()"))
        assertFalse(ime.contains("private fun <T> engineCall"))
        val select = ime.substringAfter("private fun selectCandidate").substringBefore("private fun localPredictions")
        assertTrue(select.contains("enginePostResult"))
        assertTrue(select.contains("NativeBridge.selectSnapshot(index)"))
        assertTrue("连点防重复", select.contains("selectInFlight"))
        assertTrue("输入框切换丢弃旧会话结果", select.contains("session != inputSessionToken"))
        val aux = ime.substringAfter("private fun commitAuxiliaryText").substringBefore("private fun commitPunctuation")
        assertTrue(aux.contains("enginePostResult"))
        assertTrue(aux.contains("NativeBridge.selectSnapshot(first)"))
        assertTrue(aux.contains("NativeBridge.reset()"))
    }

    @Test fun destroyUsesBoundedLatchInsteadOfMainThreadWait() {
        val destroy = ime.substringAfter("override fun onDestroy()").substringBefore("companion object")
        assertTrue(destroy.contains("CountDownLatch"))
        assertTrue(destroy.contains("done.await("))
        assertFalse(destroy.contains("engineCall"))
    }

    @Test fun runtimeAssetsRestoreSentenceModelAndKeepPrivacy() {
        val installer = File("src/main/java/com/milanime/DictInstaller.kt").readText()
        assertTrue("v0.9.96 恢复 4.5 MiB 键盘句模型", installer.contains("SENTENCE_MODEL_FILE = \"sentence-model.safetensors\""))
        assertTrue("资产指纹清单必须包含句模型与下一词索引以首次安装复制", installer.contains("AssetFingerprint(SENTENCE_MODEL_FILE, SENTENCE_MODEL_BYTES") && installer.contains("AssetFingerprint(\"msime-nextword.bin\""))
        val model = File("src/main/assets/dict/sentence-model.safetensors")
        assertTrue("sentence-model.safetensors 随包存在", model.isFile)
        assertTrue("句模型大小 4,486,280 B", model.length() == 4_486_280L)
        val corrector = File("src/main/java/com/milanime/PinyinSeq2SeqCorrector.kt").readText()
        assertTrue("输出缓冲复用", corrector.contains("logitsBuf"))
    }

    @Test fun lexiconRebuildVersionAndAssetFingerprintAreSynced() {
        val installer = File("src/main/java/com/milanime/DictInstaller.kt").readText()
        val engine = File("../rust/src/engine.rs").readText()
        val gradle = File("../app/build.gradle.kts").readText()
        val idx = File("src/main/assets/dict/msime-pinyin.qj")
        assertTrue(installer.contains("DATA_VERSION = \"2.4.14\""))
        assertTrue(installer.contains("AssetFingerprint(\"msime-pinyin.qj\", 19_112_044L"))
        assertTrue(engine.contains("DICT_CONTENT_ID: &str = \"dict-v2_4_14\""))
        assertTrue(gradle.contains("versionCode = 235"))
        assertTrue(gradle.contains("versionName = \"0.9.194\""))
        assertTrue("索引实际字节与常量一致", idx.length() == 19_112_044L)
        assertTrue("qwen .gram 随包指纹", installer.contains("AssetFingerprint(\"qwen14b-zh-hans.gram\", 11_935_788L"))
        assertTrue("引擎默认接入 octagram 搭配模型", engine.contains("qwen14b-zh-hans.gram") && engine.contains("MILANIME_NO_GRAM"))
    }
}
