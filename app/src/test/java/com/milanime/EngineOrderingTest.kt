package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class EngineOrderingTest {
    private val ime = File("src/main/java/com/milanime/ImeService.kt").readText()
    private val pres = File("src/main/java/com/milanime/ImePresentationController.kt").readText()

    @Test fun keyCommandsNeverDroppedByGenerationBeforeJni() {
        // 按键是状态变更命令：单线程队列严格 FIFO，worker 内不得按 engineInputGeneration 丢弃
        assertFalse(pres.contains("gen != engineInputGeneration) return@execute"))
        val push = pres.substringAfter("fun pushSnapshotAsync").substringBefore("private fun localPredictions")
        assertTrue(push.contains("NativeBridge.pushKeySnapshot(key)"))
        assertTrue("仅主线程回写按 epoch 丢弃陈旧展示", push.contains("gen != engineInputGeneration) return@mainPost"))
    }

    @Test fun selectAndAuxCommitAreAsyncOrderedAfterPriorKeys() {
        // 主线程路径不再 FutureTask.get / engineCall 同步等待
        assertFalse(ime.contains("FutureTask("))
        assertFalse(ime.contains("task.get()"))
        assertFalse(ime.contains("private fun <T> engineCall"))
        val action = File("src/main/java/com/milanime/ImeActionController.kt").readText()
        val select = action.substringAfter("fun selectCandidate(displayIndex: Int)").substringBefore("private companion object")
        assertTrue(select.contains("enginePostResult"))
        assertTrue(select.contains("NativeBridge.selectSnapshot(index)"))
        assertTrue("连点防重复", select.contains("selectInFlight"))
        assertTrue("输入框切换丢弃旧会话结果", select.contains("session != host.inputSessionToken"))
        val auxController = File("src/main/java/com/milanime/ImeAuxTextController.kt").readText()
        val aux = auxController.substringAfter("fun commitAuxiliaryText").substringBefore("fun applyEditorAction")
        assertTrue(aux.contains("enginePostResult"))
        assertTrue(aux.contains("NativeBridge.selectSnapshot(first)"))
        assertTrue(aux.contains("NativeBridge.reset()"))
    }

    @Test fun destroyUsesBoundedLatchInsteadOfMainThreadWait() {
        val lifecycle = File("src/main/java/com/milanime/ImeLifecycleController.kt").readText()
        val destroy = lifecycle.substringAfter("fun onDestroy()").substringBefore("companion object")
        assertTrue(destroy.contains("CountDownLatch"))
        assertTrue(destroy.contains("done.await("))
        assertFalse(destroy.contains("engineCall"))
        assertTrue("服务销毁委托生命周期控制器", ime.contains("lifecycleController.onDestroy()"))
    }

    @Test fun runtimeAssetsRestoreSentenceModelAndKeepPrivacy() {
        val names = DictInstaller.RUNTIME_FINGERPRINTS.map { it.name }
        assertEquals("sentence-model.safetensors", DictInstaller.SENTENCE_MODEL_FILE)
        assertTrue("v0.9.96 恢复 4.5 MiB 键盘句模型", "sentence-model.safetensors" in names)
        assertTrue("资产清单必须包含下一词索引以首次安装复制", "msime-nextword.bin" in names)
        val model = File("src/main/assets/dict/sentence-model.safetensors")
        assertTrue("sentence-model.safetensors 随包存在", model.isFile)
        assertEquals("句模型大小必须与生成清单一致", DictInstaller.SENTENCE_MODEL_BYTES, model.length())
        val corrector = File("src/main/java/com/milanime/PinyinSeq2SeqCorrector.kt").readText()
        assertTrue("输出缓冲复用", corrector.contains("logitsBuf"))
    }

    @Test fun lexiconRebuildVersionAndAssetFingerprintAreSynced() {
        val engine = File("../rust/src/engine.rs").readText()
        val gradle = File("../app/build.gradle.kts").readText()
        val idx = File("src/main/assets/dict/msime-pinyin.qj")
        assertEquals(DictManifestData.DATA_VERSION, DictInstaller.DATA_VERSION)
        assertEquals("dict-v" + DictInstaller.DATA_VERSION.replace('.', '_'), DictManifestData.CONTENT_ID)
        val fp = DictInstaller.RUNTIME_FINGERPRINTS.first { it.name == "msime-pinyin.qj" }
        assertEquals("索引实际字节与生成清单一致", fp.bytes, idx.length())
        assertFalse("Rust 不再硬编码词典内容 ID", engine.contains("pub const DICT_CONTENT_ID"))
        assertTrue("Rust 必须从 .qj META 读取版本", engine.contains("QINGJIAN") && engine.contains("strip_prefix(\"version\")"))
        assertTrue("versionCode 为数字", Regex("versionCode = \\d+").containsMatchIn(gradle))
        assertTrue("versionName 为数字点分", Regex("versionName = \"[0-9.]+\"").containsMatchIn(gradle))
        assertTrue("qwen .gram 随包指纹", DictInstaller.RUNTIME_FINGERPRINTS.any { it.name == "qwen14b-zh-hans.gram" })
        assertTrue("引擎默认接入 octagram 搭配模型", engine.contains("qwen14b-zh-hans.gram") && engine.contains("MILANIME_NO_GRAM"))
    }
}
