package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** v0.9.257 拆分契约：纠错词缓存 / TFLite 提示缓存 / 异步探测收敛到 ImeCorrectionController。 */
class ImeCorrectionDelegationSourceTest {
    private val ime = File("src/main/java/com/milanime/ImeService.kt").readText()
    private val correction = File("src/main/java/com/milanime/ImeCorrectionController.kt").readText()

    @Test fun imeServiceNoLongerOwnsCorrectionStateOrCache() {
        assertFalse(ime.contains("private var correctionPreedit"))
        assertFalse(ime.contains("private val modelHintCache"))
        assertFalse(ime.contains("private val modelHintInFlight"))
        assertFalse(ime.contains("private fun pinyinModelHint("))
        assertFalse(ime.contains("private fun scheduleCorrectionProbe("))
        assertTrue(ime.contains("private val correctionController: ImeCorrectionController by lazy"))
        assertTrue(ime.contains("private fun clearCorrectionState() = correctionController.clear()"))
        assertTrue(ime.contains("correctionController.clearCache()"))
    }

    @Test fun controllerKeepsPrivacyGatesAndAsyncGuards() {
        assertTrue(correction.contains("if (host.privateInput || preedit.isEmpty()) return emptyList()"))
        assertTrue(correction.contains("if (!host.engineAvailable || !host.cachedAutocorrect) return"))
        assertTrue(correction.contains("modelHintInFlight.size >= MAX_MODEL_HINT_IN_FLIGHT"))
        assertTrue(correction.contains("if (host.destroyed || gen != host.engineInputGeneration || host.currentPreedit != preedit) return@mainPost"))
        assertTrue(correction.contains("PinyinSeq2SeqCorrector.get(host.appContext).correct(preedit)"))
        assertTrue(correction.contains("NativeBridge.probeAutoCorrection(modelHint)"))
    }

    @Test fun modelHintCacheIsBoundedLruAndCachesNull() {
        val cache = ModelHintCache(2)
        cache["a"] = "A"
        cache["b"] = null
        assertTrue(cache.containsKey("b"))
        assertNull(cache["b"])
        // 访问 a 使其变为最近使用，再插入 c 应淘汰 b
        assertEquals("A", cache["a"])
        cache["c"] = "C"
        assertEquals(2, cache.size)
        assertTrue(cache.containsKey("a"))
        assertTrue(cache.containsKey("c"))
        assertFalse(cache.containsKey("b"))
        cache.clear()
        assertEquals(0, cache.size)
    }
}
