package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** v0.9.88 回归：取消长按候选隐藏；sj 行内时间候选与「设计」的展示/引擎下标映射不串位。 */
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

    @Test fun sjInlineTimeAndDesignMappingStaysAligned() {
        // 模拟引擎对 sj 的输出（去重 + 神经重排后行内时间在前，设计被挪位）
        val snapshot = listOf("时间", "下午5:08", "数据", "🕒时间", "设计", "17:08", "17:08:33", "世界", "手机", "实际")
        val filtered = CandidateFilter.filter(snapshot, emptySet(), "s'j")
        val words = filtered.words
        val base = filtered.baseMap
        val ids = IntArray(words.size) { base?.get(it) ?: it }
        val ranked = CandidateRanker.rerank("s'j", words, ids, emptyList())
        val shown = ranked?.words ?: words
        val map = ranked?.map ?: ids
        val displayDesign = shown.indexOf("设计")
        assertTrue("展示列表应含设计", displayDesign >= 0)
        assertEquals("设计展示下标必须映射回快照里的设计", "设计", snapshot[map[displayDesign]])
        val displayTime = shown.indexOf("下午5:08")
        assertTrue("展示列表应含行内时间候选", displayTime >= 0)
        assertEquals("时间候选展示下标必须映射回自己", "下午5:08", snapshot[map[displayTime]])
        // 所有非合成候选的 engine 下标都必须指回同一个词，不得指向行内时间等邻居
        for (i in shown.indices) {
            val id = map[i]
            if (id >= 0) assertEquals("展示词与快照下标串位: i=$i", shown[i], snapshot[id])
        }
    }

    @Test fun dynamicInlineCandidatesNeverBreakMappingAcrossInputs() {
        // 日期/时间/星期/农历等行内动态词与普通词混排：过滤 + 重排后 map 必须始终指回原词
        val fixtures = listOf(
            "s'j" to listOf("时间", "下午5:08", "数据", "🕒时间", "设计", "17:08", "17:08:33", "世界", "手机", "实际"),
            "r'q" to listOf("日期", "2026年12月19日", "2026-12-19", "2026/12/19", "📅日期", "日期格式", "人群", "热情", "日前", "认清"),
            "x'q" to listOf("星期", "星期六", "周六", "星期六 2026-12-19", "星期几", "星期天", "星球", "兴起", "心情", "新起"),
            "n'l" to listOf("农历", "农历2026年", "农历日期", "2026年农历", "能力", "努力", "年龄", "内陆", "拿两", "鸟类"),
        )
        for ((preedit, snapshot) in fixtures) {
            val filtered = CandidateFilter.filter(snapshot, emptySet(), preedit)
            val base = filtered.baseMap
            val ids = IntArray(filtered.words.size) { base?.get(it) ?: it }
            val ranked = CandidateRanker.rerank(preedit, filtered.words, ids, emptyList())
            val shown = ranked?.words ?: filtered.words
            val map = ranked?.map ?: IntArray(shown.size) { i -> ids[i] }
            assertEquals("不应丢候选 $preedit", snapshot.size, shown.size)
            for (i in shown.indices) {
                val id = map[i]
                assertTrue("展示下标必须有合法引擎下标 $preedit i=$i id=$id", id in snapshot.indices)
                assertEquals("动态候选/普通词串位 $preedit i=$i", shown[i], snapshot[id])
            }
            // 每个普通词都能按映射定位到快照中的同名候选，模拟 NativeBridge.selectSnapshot 的解析输入
            for (word in listOf("设计", "世界", "热情", "星期", "能力")) {
                val di = shown.indexOf(word)
                if (di >= 0) assertEquals("按展示词反查失败 $preedit", word, snapshot[map[di]])
            }
        }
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
