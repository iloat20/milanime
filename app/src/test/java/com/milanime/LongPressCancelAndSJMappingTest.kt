package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 回归：取消长按候选隐藏；折叠/展开网格共享展示下标；异步选词 epoch/会话隔离。 */
class LongPressCancelAndSJMappingTest {
    private val ime = File("src/main/java/com/milanime/ImeService.kt").readText()
    private val pres = File("src/main/java/com/milanime/ImePresentationController.kt").readText()
    private val bar = File("src/main/java/com/milanime/CandidateBar.kt").readText()
    private val safe = File("src/main/java/com/milanime/SafeInputView.kt").readText()

    @Test fun candidateLongPressHideEntireChainIsRetired() {
        assertFalse("长按候选回调已从接口移除", File("src/main/java/com/milanime/ImeInputView.kt").readText().contains("onCandidateLongPressListener"))
        assertFalse("候选栏不再暴露长按回调", bar.contains("onLongPressListener") || bar.contains("longPressRunnable") || bar.contains("longPressFired"))
        assertFalse("不再写入隐藏词表", ime.contains("hiddenWords") || ime.contains("hidden_words\""))
        assertFalse("不再向引擎同步隐藏词", File("src/main/java/com/milanime/NativeBridge.kt").readText().contains("setHiddenWords"))
        assertFalse("兜底键盘不再消费候选长按", safe.contains("onCandidateLongPressListener"))
        assertFalse("兜底键盘仍保留空格长按打开设置回调", !File("src/main/java/com/milanime/ImeInputView.kt").readText().contains("var onLongPressListener"))
        assertTrue("普通候选点选路径保留", bar.contains("onSelectListener?.onSelect(targetIndex)"))
    }

    @Test fun collapsedAndExpandedGridShareSameDisplayIndex() {
        // 折叠槽位与展开网格槽位都以展示列表下标 i 构造 Slot(KIND_SELECT, i)，
        // 点击始终回调 ACTION_DOWN 命中的 downIndex（不按抬手位置重算邻居）。
        assertTrue(bar.contains("Slot(KIND_SELECT, i, RectF(l, top, r, top + rowHpx))"))
        assertTrue(bar.contains("Slot(KIND_SELECT, i, RectF(c.left, c.top, c.right, c.bottom))"))
        assertTrue(bar.contains("targetIndex = di"))
        assertTrue(bar.contains("onSelectListener?.onSelect(targetIndex)"))
        // onSelect → selectCandidate 经过同一 displayMap/localWordsByDisplay 映射
        val action = File("src/main/java/com/milanime/ImeActionController.kt").readText()
        val select = action.substringAfter("fun selectCandidate(displayIndex: Int)").substringBefore("private companion object")
        assertTrue(select.contains("val index = host.engineIndex(displayIndex)"))
        assertTrue(select.contains("NativeBridge.selectSnapshot(index)"))
        assertTrue("本地联想候选直接上屏不走引擎下标", select.contains("localWordAt(displayIndex)"))
    }

    @Test fun asyncSelectGuardsKeepDisplayAndCommitOnSameSessionAndEpoch() {
        val action = File("src/main/java/com/milanime/ImeActionController.kt").readText()
        val select = action.substringAfter("fun selectCandidate(displayIndex: Int)").substringBefore("private companion object")
        assertTrue("点击时立即取当前展示映射", select.indexOf("engineIndex(displayIndex)") < select.indexOf("enginePostResult"))
        assertTrue("异步返回前作废旧展示 epoch", select.contains("invalidateEngineSnapshots()"))
        assertTrue("输入框切换丢弃旧结果", select.contains("session != host.inputSessionToken"))
        assertTrue("在途防连点", select.contains("selectInFlight = true"))
        // 展示快照回写按 epoch 丢弃；select 结果只按会话 token 判断，避免选词后被自己 +1 的 epoch 误丢
        val push = pres.substringAfter("fun pushSnapshotAsync").substringBefore("private fun localPredictions")
        assertTrue(push.contains("gen != engineInputGeneration) return@mainPost"))
        assertFalse(select.contains("gen != engineInputGeneration"))
    }
}
