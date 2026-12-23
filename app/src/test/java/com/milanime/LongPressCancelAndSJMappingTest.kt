package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 回归：取消长按候选隐藏；折叠/展开网格共享展示下标；异步选词 epoch/会话隔离。 */
class LongPressCancelAndSJMappingTest {
    private val ime = File("src/main/java/com/milanime/ImeService.kt").readText()
    private val bar = File("src/main/java/com/milanime/CandidateBar.kt").readText()
    private val safe = File("src/main/java/com/milanime/SafeInputView.kt").readText()

    @Test fun candidateLongPressNoLongerHidesOrPersistsWords() {
        assertFalse("长按隐藏回调接线已移除", ime.contains("input.onCandidateLongPressListener"))
        assertFalse("不再在长按时写入隐藏词表", ime.contains("hiddenWords.add(word)"))
        assertFalse("不再持久化隐藏词表", ime.contains("persistHiddenWords("))
        assertFalse("不再反序列化旧隐藏词表", ime.contains("sp.getStringSet(\"hidden_words\""))
        assertFalse("兜底键盘不再消费候选长按", safe.contains("onCandidateLongPressListener"))
        assertTrue("没有长按监听时不启动长按计时，松手按普通点选", bar.contains("onLongPressListener != null"))
    }

    @Test fun collapsedAndExpandedGridShareSameDisplayIndex() {
        // 折叠槽位与展开网格槽位都以展示列表下标 i 构造 Slot(KIND_SELECT, i)，
        // 点击始终回调 ACTION_DOWN 命中的 downIndex（不按抬手位置重算邻居）。
        assertTrue(bar.contains("Slot(KIND_SELECT, i, RectF(l, top, r, top + rowHpx))"))
        assertTrue(bar.contains("Slot(KIND_SELECT, i, RectF(c.left, c.top, c.right, c.bottom))"))
        assertTrue(bar.contains("targetIndex = di"))
        assertTrue(bar.contains("onSelectListener?.onSelect(targetIndex)"))
        // onSelect → selectCandidate 经过同一 displayMap/localWordsByDisplay 映射
        val select = ime.substringAfter("private fun selectCandidate").substringBefore("private fun localPredictions")
        assertTrue(select.contains("val index = engineIndex(displayIndex)"))
        assertTrue(select.contains("NativeBridge.selectSnapshot(index)"))
        assertTrue("本地联想候选直接上屏不走引擎下标", select.contains("localWordAt(displayIndex)"))
    }

    @Test fun asyncSelectGuardsKeepDisplayAndCommitOnSameSessionAndEpoch() {
        val select = ime.substringAfter("private fun selectCandidate").substringBefore("private fun localPredictions")
        assertTrue("点击时立即取当前展示映射", select.indexOf("engineIndex(displayIndex)") < select.indexOf("enginePostResult"))
        assertTrue("异步返回前作废旧展示 epoch", select.contains("invalidateEngineSnapshots()"))
        assertTrue("输入框切换丢弃旧结果", select.contains("session != inputSessionToken"))
        assertTrue("在途防连点", select.contains("selectInFlight = true"))
        // 展示快照回写按 epoch 丢弃；select 结果只按会话 token 判断，避免选词后被自己 +1 的 epoch 误丢
        val push = ime.substringAfter("private fun pushSnapshotAsync").substringBefore("private fun attachFrameMetrics")
        assertTrue(push.contains("gen != engineInputGeneration) return@post"))
        assertFalse(select.contains("gen != engineInputGeneration"))
    }
}
