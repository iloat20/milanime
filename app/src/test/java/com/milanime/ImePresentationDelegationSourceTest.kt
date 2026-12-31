package com.milanime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** v0.9.259 拆分契约：快照解码/展示代次/长句与联想回填收敛到 ImePresentationController。 */
class ImePresentationDelegationSourceTest {
    private val ime = File("src/main/java/com/milanime/ImeService.kt").readText()
    private val pres = File("src/main/java/com/milanime/ImePresentationController.kt").readText()

    @Test fun imeServiceNoLongerOwnsPresentationPipeline() {
        assertFalse(ime.contains("private var presentationSeq"))
        assertFalse(ime.contains("private var sentenceRefillSeq"))
        assertFalse(ime.contains("private val sentencePollTask"))
        assertFalse(ime.contains("private var predictionRefill1"))
        assertFalse(ime.contains("private var lastAppliedSnapshotDigest"))
        assertFalse(ime.contains("private fun applySnapshot(s: Array<String>, offset: Int = 0) {"))
        assertTrue(ime.contains("private val presentationController: ImePresentationController by lazy"))
        assertTrue(ime.contains("private fun applySnapshot(s: Array<String>, offset: Int = 0) = presentationController.applySnapshot(s, offset)"))
        assertTrue(ime.contains("private fun invalidateEngineSnapshots() = presentationController.invalidateSnapshots()"))
    }

    @Test fun controllerKeepsGenerationGuardsAsyncOrderingAndStaleChecks() {
        assertTrue(pres.contains("if (host.destroyed || gen != engineInputGeneration) return@mainPost"))
        assertTrue(pres.contains("private fun pollSentenceRefill()"))
        assertTrue(pres.contains("if (host.destroyed || sentenceRefillSeq != seq || seq != presentationSeq) return@mainPost"))
        assertTrue(pres.contains("if (!host.chineseMode) return"))
        assertTrue(pres.contains("host.mainPostTask(sentencePollTask, SENTENCE_POLL_INTERVAL_MS)"))
        assertTrue(pres.contains("host.mainPostTask(r3, 240L)"))
        assertTrue(pres.contains("if (host.actionCommitPending) return"))
        assertTrue(pres.contains("SnapshotWords(s, start, rawCount)"))
    }

    @Test fun serviceStateDelegatesToController() {
        assertTrue(ime.contains("private var composingNow: Boolean"))
        assertTrue(ime.contains("get() = presentationController.composingNow"))
        assertTrue(ime.contains("private var currentPreedit: String"))
        assertTrue(ime.contains("get() = presentationController.currentPreedit"))
        assertTrue(ime.contains("private var displayMap: IntArray?"))
        assertTrue(ime.contains("get() = presentationController.displayMap"))
        assertTrue(ime.contains("if (appearanceController.onConfigurationChanged(newConfig)) inputView?.invalidate()"))
        assertTrue(ime.contains("presentationController.invalidateSnapshots()"))
    }
}
