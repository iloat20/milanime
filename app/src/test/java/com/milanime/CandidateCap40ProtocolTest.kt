package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** v0.9.101：每键 40 候选上限统一，以及 JNI 干净词面+来源单串协议对齐锁定。 */
class CandidateCap40ProtocolTest {
    private fun source(path: String): String =
        listOf(File(path), File("app/$path")).first { it.exists() }.readText()

    @Test fun fortyCandidateCapLockedAcrossKotlinAndRust() {
        assertEquals(40, CandidateUi.MAX_CANDIDATES)
        assertEquals(40, CandidateBar.MAX_CANDIDATES)
        val ui = source("src/main/java/com/milanime/UiConstants.kt")
        assertTrue(ui.contains("const val MAX_CANDIDATES = 40"))
        val bar = source("src/main/java/com/milanime/CandidateBar.kt")
        assertTrue(bar.contains("val shown = if (candidates.size > MAX_CANDIDATES) candidates.subList(0, MAX_CANDIDATES) else candidates"))
        val safe = source("src/main/java/com/milanime/SafeInputView.kt")
        assertTrue(safe.contains("candidates.take(CandidateUi.MAX_CANDIDATES)"))
        val rust = source("../rust/src/engine.rs")
        val policy = source("../rust/src/engine_policy.rs")
        assertTrue(policy.contains("max_candidates: 40,"))
        assertTrue(policy.contains("const MAX_CANDIDATES: usize = PRODUCTION_POLICY.max_candidates;"))
        assertTrue(rust.contains("expand_initial_candidates_limited(80)"))
        // 展开网格默认 5 列（40=8 行）；单字母仍沿用折叠首行 8 槽位布局几何不变
        assertEquals(5, ExpandedGridPolicy.COLS)
    }

    @Test fun jniSnapshotCarriesCleanWordsAndCuoyinHintWithoutSourcesOrMainThreadJni() {
        val ime = source("src/main/java/com/milanime/ImePresentationController.kt")
        assertTrue(ime.contains("if (s.size < offset + 4)"))
        assertTrue(ime.contains("val start = offset + 4"))
        assertTrue("快照第 4 槽为错音提示", ime.contains("val hint = s[offset + 3]"))
        assertTrue(ime.contains("SnapshotWords(s, start, rawCount)"))
        assertFalse("候选策略迁入 Rust 后 Kotlin 不再消费来源串", ime.contains("sourceDigits"))
        assertFalse("主线程零 JNI：不再调用 cuoyinHint", ime.contains("NativeBridge.cuoyinHint"))
        assertTrue(source("src/main/java/com/milanime/SnapshotWords.kt").contains("return source[start + index]"))
        assertFalse("逐候选 substring 解析必须移除", ime.contains("substring(2)"))
        val bridge = source("src/main/java/com/milanime/NativeBridge.kt")
        assertFalse("NativeBridge 不再声明 cuoyinHint", bridge.contains("fun cuoyinHint"))
        val rust = source("../rust/src/lib.rs")
        assertTrue(rust.contains("fn snapshot_hint(snap: &engine::UiSnapshot) -> &'static str"))
        assertTrue(rust.contains("let total = 4 + snap.candidates.len();"))
        assertTrue(rust.contains("let total = 5 + snap.candidates.len();"))
        assertFalse("sources 字符串不再跨 JNI 传输", rust.contains("fn source_digits"))
        assertFalse("Rust 不再导出 cuoyinHint JNI", rust.contains("Java_com_milanime_NativeBridge_cuoyinHint"))
        assertFalse("Rust 不再维护每候选编码串", rust.contains("encoded_candidate(i)"))
    }
}
