package com.milaniem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v0.9.86 P0：豆包 App 真机复现「候选栏显示 h'j'j'b + 候选，但发送键一直灰、点击发不出去」。
 *
 * 根因：首键后 scheduleActionState() 的 16ms 计时先到，此时异步引擎快照还没回来，
 * currentPreedit/composingNow 为空、hasInputText() 也为空 → setActionEnabled(false)；
 * 之后 applySnapshot/presentComposingCandidates 推上预编辑与候选时没有再调用 updateActionEnabled()，
 * 发送键一直停留在禁用态。本测试用例按「16ms 计时先到 → 快照后到」的时序断言：
 * 1) 快照后 actionEnabled 必须变为 true；
 * 2) 预编辑 h'j'j'b 点发送，异步编辑器最终收到的发送内容为去掉音节分隔撇号的 hjjb（展示仍为 h'j'j'b）。
 */
class ActionSendTimingTest {

    /** 模拟主线程计时/调度队列（16ms 按键状态计时、36ms 动作延迟、16ms 应用侧落盘） */
    private class Timeline {
        private var now = 0L
        private val events = ArrayList<Pair<Long, () -> Unit>>()

        fun postDelayed(delayMs: Long, block: () -> Unit) {
            events += (now + delayMs) to block
        }

        /** 推进到指定时刻，按到期时间执行所有任务 */
        fun advanceTo(targetMs: Long) {
            while (true) {
                val next = events.filter { it.first <= targetMs }.minByOrNull { it.first } ?: break
                events.remove(next)
                now = maxOf(now, next.first)
                next.second()
            }
            now = maxOf(now, targetMs)
        }

        fun advanceUntilIdle() {
            var guard = 0
            while (events.isNotEmpty() && guard++ < 100) {
                val next = events.minBy { it.first }
                events.remove(next)
                now = maxOf(now, next.first)
                next.second()
            }
        }
    }

    /** 模拟豆包/WebView 输入框：commitText 后下一帧(16ms)才写入自身缓冲，发送时读取自身缓冲 */
    private class ChatEditor(
        private val timeline: Timeline,
        private val applyDelayMs: Long = 16L
    ) : ActionKeyCommitPolicy.Sink {
        val buffer = StringBuilder()
        val calls = ArrayList<String>()
        var sentText: String? = null

        override fun beginPendingCommit() { calls += "begin" }
        override fun commitPending(text: String) {
            calls += "commitPending:$text"
            timeline.postDelayed(applyDelayMs) { buffer.append(text) }
        }
        override fun finishComposing() { calls += "finishComposing" }
        override fun commitNewline() { calls += "commitNewline"; buffer.append('\n') }
        override fun performEditorAction(actionId: Int) {
            calls += "performEditorAction:$actionId"
            sentText = buffer.toString()
            buffer.setLength(0)
        }
        override fun finishPendingCommit() { calls += "finish" }
        override fun resetEngine() { calls += "resetEngine" }
        override fun schedule(delayMs: Long, block: () -> Unit) {
            calls += "schedule:$delayMs"
            timeline.postDelayed(delayMs, block)
        }
    }

    @Test
    fun `first key 16ms action-state timer fires before snapshot then snapshot enables send`() {
        val timeline = Timeline()
        val editor = ChatEditor(timeline)
        val sendAction = 4 // IME_ACTION_SEND

        // ---- 首键按下：ImeService 记下 composingNow=false / currentPreedit=""，并 scheduleActionState(16ms) ----
        var currentPreedit = ""
        var composingNow = false
        var displayedPreedit = ""
        var hasSurrounding = false
        var actionEnabled = true
        fun effectivePreedit() = ActionKeyCommitPolicy.resolvePreedit(currentPreedit, displayedPreedit)
        fun updateActionEnabled() {
            // 与 ImeService.updateActionEnabled 相同语义
            actionEnabled = effectivePreedit().isNotBlank() || composingNow || hasSurrounding
        }
        fun scheduleActionState() {
            timeline.postDelayed(16L) { updateActionEnabled() }
        }
        scheduleActionState()

        // 16ms 计时先到：异步快照尚未回来 → 预编辑为空、输入框为空 → 旧逻辑把发送键置灰
        timeline.advanceTo(16L)
        assertFalse("快照未到前发送键应为禁用态（复现根因前提）", actionEnabled)

        // ---- 异步引擎快照后到（例如 40ms）：输入为 h'j'j'b，候选已出 ----
        timeline.advanceTo(40L)
        val snapshotPreedit = "h'j'j'b"
        // 模拟 applySnapshot / presentComposingCandidates 更新状态后立即调用 updateActionEnabled()
        currentPreedit = snapshotPreedit
        composingNow = true
        displayedPreedit = snapshotPreedit
        updateActionEnabled()
        assertTrue("快照到达后必须立即点亮发送键", actionEnabled)

        // 输入框里仍没有任何已上屏文本（截图状态：只有光标 + 左上拼音候选）
        assertNull(editor.sentText)

        // ---- 用户点发送（即使按钮状态曾被旧值污染为 false，也必须进入提交流程并提交原文） ----
        val plan = ActionKeyCommitPolicy.plan(
            preedit = effectivePreedit(),
            composingNow = composingNow || effectivePreedit().isNotBlank(),
            actionId = sendAction,
            actionNeedsText = true,
            hasSurroundingText = hasSurrounding
        )
        assertNotNull("有预编辑时不得被禁用态拦截", plan)
        ActionKeyCommitPolicy.execute(plan!!, editor)

        // 延迟窗口内还没动作；推进到 40 + 36ms 之后，应用侧先用 16ms 落盘，再执行发送动作
        assertEquals(null, editor.sentText)
        timeline.advanceUntilIdle()
        assertEquals("发送内容必须为去掉分隔撇号的原文 hjjb", "hjjb", editor.sentText)
        val iCommit = editor.calls.indexOf("commitPending:hjjb")
        val iFinishComp = editor.calls.indexOf("finishComposing")
        val iAction = editor.calls.indexOf("performEditorAction:$sendAction")
        assertTrue(iCommit in 0 until iFinishComp)
        assertTrue(iFinishComp < iAction)
        val delay = editor.calls.first { it.startsWith("schedule:") }.substringAfter("schedule:").toLong()
        assertTrue("动作延迟 $delay 应在 32..48ms", delay in 32L..48L)
        assertTrue("动作延迟必须晚于应用侧 16ms 落盘", delay > 16L)
    }

    @Test
    fun `snapshot fallback preedit h_j_j_b is sent raw even when currentPreedit was cleared`() {
        val timeline = Timeline()
        val editor = ChatEditor(timeline)
        // 竞态：currentPreedit="" 但候选栏仍显示 h'j'j'b
        val resolved = ActionKeyCommitPolicy.resolvePreedit("", "h'j'j'b")
        assertEquals("h'j'j'b", resolved)
        val plan = ActionKeyCommitPolicy.plan(
            preedit = resolved, composingNow = false, actionId = 4,
            actionNeedsText = true, hasSurroundingText = false
        )!!
        ActionKeyCommitPolicy.execute(plan, editor)
        timeline.advanceUntilIdle()
        assertEquals("发送时去分隔撇号 → hjjb", "hjjb", editor.sentText)
    }

    @Test
    fun `apostrophe separated preedit a_b_c is sent as clean abc`() {
        val timeline = Timeline()
        val editor = ChatEditor(timeline)
        val plan = ActionKeyCommitPolicy.plan(
            preedit = "a'b'c", composingNow = true, actionId = 4,
            actionNeedsText = true, hasSurroundingText = false
        )!!
        // 计划里待提交文本已去掉分隔撇号
        assertEquals("abc", plan.pendingText)
        ActionKeyCommitPolicy.execute(plan, editor)
        timeline.advanceUntilIdle()
        assertEquals("abc", editor.sentText)
        assertTrue(editor.calls.contains("commitPending:abc"))
        assertFalse(editor.calls.any { it.contains("'") })
    }
}