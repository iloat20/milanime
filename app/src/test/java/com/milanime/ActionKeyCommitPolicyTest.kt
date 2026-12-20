package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 动作键（发送）P0 回归：
 * 未选候选直接点发送必须把预编辑原文（拼音 / 英文原词）发出去，而不是空串。
 *
 * v0.9.86 强化：旧测试用同步 FakeEditor，覆盖不到真实 WebView/Compose 编辑器的时序——
 * 这里模拟「commitText 之后应用侧下一帧(16ms)才把文本写入自身缓冲区，performEditorAction 时读缓冲区」，
 * 断言动作必须被延迟到原文落盘之后才执行，发送内容 == 预编辑原文。
 */
class ActionKeyCommitPolicyTest {

    /**
     * 可调度时钟的假编辑器：
     * @param commitApplyDelayMs >0 时模拟应用侧异步更新文本（commitText 后延迟若干 ms 才写入 buffer）
     */
    private class FakeEditor(
        initial: String = "",
        private val commitApplyDelayMs: Long = 0L
    ) : ActionKeyCommitPolicy.Sink {
        val buffer = StringBuilder(initial)
        val calls = ArrayList<String>()
        var sentText: String? = null
        var engineResets = 0
        private var nowMs = 0L
        private val tasks = ArrayList<Pair<Long, () -> Unit>>()

        override fun beginPendingCommit() { calls += "begin" }
        override fun commitPending(text: String) {
            calls += "commitPending:$text"
            if (commitApplyDelayMs <= 0L) {
                buffer.append(text)
            } else {
                // 模拟真实 App：commitText 调用返回后，应用侧到下一帧才把文本写进自己的输入缓冲
                scheduleRaw(commitApplyDelayMs) { buffer.append(text) }
            }
        }
        override fun finishComposing() { calls += "finishComposing" }
        override fun commitNewline() {
            calls += "commitNewline"
            buffer.append('\n')
        }
        override fun performEditorAction(actionId: Int) {
            calls += "performEditorAction:$actionId"
            sentText = buffer.toString() // 编辑器点发送：读取此刻输入框内容
            buffer.setLength(0)
        }
        override fun finishPendingCommit() { calls += "finish" }
        override fun resetEngine() { calls += "resetEngine"; engineResets++ }
        override fun schedule(delayMs: Long, block: () -> Unit) {
            calls += "schedule:$delayMs"
            scheduleRaw(delayMs, block)
        }

        private fun scheduleRaw(delayMs: Long, block: () -> Unit) {
            tasks += (nowMs + delayMs) to block
        }

        /** 推进主线程队列直到没有待执行任务（按到期时间排序） */
        fun advanceUntilIdle() {
            var guard = 0
            while (tasks.isNotEmpty() && guard++ < 100) {
                val next = tasks.minBy { it.first }
                tasks.remove(next)
                nowMs = maxOf(nowMs, next.first)
                next.second()
            }
        }

        fun pendingCount(): Int = tasks.size
    }

    private val sendAction = 4 // EditorInfo.IME_ACTION_SEND

    @Test
    fun `webview style editor applies commit next frame and still sends raw pinyin`() {
        for (original in listOf("shnjhcms", "nihaoma", "shipping", "hello")) {
            val editor = FakeEditor(commitApplyDelayMs = 16L)
            val plan = ActionKeyCommitPolicy.plan(
                original, composingNow = true, actionId = sendAction,
                actionNeedsText = true, hasSurroundingText = false
            )
            assertNotNull(plan)
            ActionKeyCommitPolicy.execute(plan!!, editor)

            // 同步阶段绝不能已执行动作（旧 bug：应用侧还没写入文本 → 发出空串）
            assertNull(editor.sentText)
            // 队列里还有 1 个应用侧落盘任务(16ms) + 1 个延迟动作任务(36ms)
            assertEquals(2, editor.pendingCount())
            assertTrue(editor.calls.contains("finishComposing"))

            editor.advanceUntilIdle()
            assertEquals("发送内容必须等于预编辑原文($original)", original, editor.sentText)
            assertEquals(1, editor.engineResets)

            // 顺序：begin → commit → finishComposing → schedule(36ms) → action → finish → reset
            val iCommit = editor.calls.indexOf("commitPending:$original")
            val iFinishComp = editor.calls.indexOf("finishComposing")
            val iSchedule = editor.calls.indexOfFirst { it.startsWith("schedule:") }
            val iAction = editor.calls.indexOf("performEditorAction:$sendAction")
            val iFinish = editor.calls.indexOf("finish")
            val iReset = editor.calls.indexOf("resetEngine")
            assertTrue(iCommit in 0 until iFinishComp)
            assertTrue(iFinishComp < iSchedule)
            assertTrue(iSchedule < iAction)
            assertTrue(iAction < iFinish)
            assertTrue(iFinish < iReset)

            // 延迟必须落在 24~48ms 安全窗，且大于应用侧落盘延迟 16ms
            val delay = editor.calls[iSchedule].substringAfter("schedule:").toLong()
            assertTrue("delay=$delay 应在 24..48ms", delay in 24L..48L)
            assertTrue(delay > 16L)
        }
    }

    @Test
    fun `synchronous editor still commits finishComposing before delayed action`() {
        val editor = FakeEditor()
        val original = "shipping"
        val plan = ActionKeyCommitPolicy.plan(
            original, composingNow = true, actionId = sendAction,
            actionNeedsText = true, hasSurroundingText = false
        )!!
        ActionKeyCommitPolicy.execute(plan, editor)
        // 动作必须等主线程延迟任务，不是同轮同步调用
        assertNull(editor.sentText)
        assertEquals(1, editor.pendingCount())
        editor.advanceUntilIdle()
        assertEquals(original, editor.sentText)
        assertEquals(
            listOf(
                "begin", "commitPending:$original", "finishComposing",
                "schedule:${ActionKeyCommitPolicy.ACTION_DISPATCH_DELAY_MS}",
                "performEditorAction:$sendAction", "finish", "resetEngine"
            ),
            editor.calls
        )
    }

    @Test
    fun `pinyin preedit without candidate selection is sent as raw pinyin`() {
        val editor = FakeEditor()
        val preedit = "shnjhcms"
        val plan = ActionKeyCommitPolicy.plan(preedit, composingNow = true, actionId = sendAction,
            actionNeedsText = true, hasSurroundingText = false)!!
        ActionKeyCommitPolicy.execute(plan, editor)
        editor.advanceUntilIdle()
        assertEquals("shnjhcms", editor.sentText)
        assertTrue(editor.calls.indexOf("commitPending:shnjhcms") < editor.calls.indexOf("performEditorAction:$sendAction"))
        assertTrue(editor.calls.indexOf("performEditorAction:$sendAction") < editor.calls.indexOf("resetEngine"))
    }

    @Test
    fun `committed text before send is never cleared by pending state cleanup`() {
        val editor = FakeEditor()
        val plan = ActionKeyCommitPolicy.plan("nihao", composingNow = true, actionId = sendAction,
            actionNeedsText = true, hasSurroundingText = false)!!
        ActionKeyCommitPolicy.execute(plan, editor)
        editor.advanceUntilIdle()
        assertEquals("nihao", editor.sentText)
        assertEquals(1, editor.engineResets)
    }

    @Test
    fun `search go and done actions also send raw preedit after delay`() {
        for (action in listOf(3, 6, 2)) { // SEARCH / DONE / GO
            val editor = FakeEditor(commitApplyDelayMs = 16L)
            val plan = ActionKeyCommitPolicy.plan("shnjhcms", composingNow = true, actionId = action,
                actionNeedsText = false, hasSurroundingText = false)!!
            ActionKeyCommitPolicy.execute(plan, editor)
            editor.advanceUntilIdle()
            assertEquals("shnjhcms", editor.sentText)
            assertTrue(editor.calls.contains("performEditorAction:$action"))
        }
    }

    @Test
    fun `candidate bar preedit fallback when currentPreedit was cleared by async snapshot race`() {
        // 模拟：currentPreedit="" 但候选栏仍显示原文（异步竞态）
        for (shown in listOf("shnjhcms", "nihaoma", "shipping", "hello")) {
            val resolved = ActionKeyCommitPolicy.resolvePreedit("", shown)
            assertEquals(shown, resolved)
            val editor = FakeEditor(commitApplyDelayMs = 16L)
            val plan = ActionKeyCommitPolicy.plan(resolved, composingNow = false, actionId = sendAction,
                actionNeedsText = true, hasSurroundingText = false)!!
            ActionKeyCommitPolicy.execute(plan, editor)
            editor.advanceUntilIdle()
            assertEquals(shown, editor.sentText)
        }
        // currentPreedit 非空时优先用 currentPreedit
        assertEquals("nihao", ActionKeyCommitPolicy.resolvePreedit("nihao", "old"))
    }

    @Test
    fun `already committed text without preedit sends surrounding content directly`() {
        val editor = FakeEditor("你好")
        val plan = ActionKeyCommitPolicy.plan("", composingNow = false, actionId = sendAction,
            actionNeedsText = true, hasSurroundingText = true)!!
        ActionKeyCommitPolicy.execute(plan, editor)
        assertEquals("你好", editor.sentText)
        assertEquals(listOf("performEditorAction:$sendAction"), editor.calls) // 不重复 commit，不延迟，不 reset
    }

    @Test
    fun `selected candidate already on screen plus no preedit performs action only`() {
        val editor = FakeEditor("三年级")
        val plan = ActionKeyCommitPolicy.plan("", composingNow = false, actionId = 6,
            actionNeedsText = false, hasSurroundingText = true)!!
        ActionKeyCommitPolicy.execute(plan, editor)
        assertEquals("三年级", editor.sentText)
        assertEquals(listOf("performEditorAction:6"), editor.calls)
    }

    @Test
    fun `empty field send is disabled and performs nothing`() {
        val editor = FakeEditor()
        val plan = ActionKeyCommitPolicy.plan("", composingNow = false, actionId = sendAction,
            actionNeedsText = true, hasSurroundingText = false)
        assertNull(plan)
        assertEquals(0, editor.calls.size)
    }

    @Test
    fun `no editor action commits preedit then newline synchronously`() {
        val editor = FakeEditor()
        val plan = ActionKeyCommitPolicy.plan("shipping", composingNow = true, actionId = ActionKeyCommitPolicy.ACTION_NEWLINE,
            actionNeedsText = false, hasSurroundingText = false)!!
        ActionKeyCommitPolicy.execute(plan, editor)
        assertEquals("shipping\n", editor.buffer.toString())
        assertNull(editor.sentText)
        assertEquals(
            listOf("begin", "commitPending:shipping", "finishComposing", "commitNewline", "finish", "resetEngine"),
            editor.calls
        )
    }

    @Test
    fun `blank preedit with surrounding text does not commit whitespace`() {
        val editor = FakeEditor("abc")
        val plan = ActionKeyCommitPolicy.plan("   ", composingNow = false, actionId = sendAction,
            actionNeedsText = true, hasSurroundingText = true)!!
        assertNull(plan.pendingText)
        assertFalse(plan.appendNewline)
        ActionKeyCommitPolicy.execute(plan, editor)
        assertEquals("abc", editor.sentText)
        assertEquals(listOf("performEditorAction:$sendAction"), editor.calls)
    }

    @Test
    fun `password field send with empty preedit behaves same as normal field`() {
        // 密码框只影响采集/学习（ImeService.privateInput），不影响发送链路：已有密文 + 无预编辑 → 直接发送
        val editor = FakeEditor("secret")
        val plan = ActionKeyCommitPolicy.plan("", composingNow = false, actionId = sendAction,
            actionNeedsText = true, hasSurroundingText = true)!!
        ActionKeyCommitPolicy.execute(plan, editor)
        assertEquals("secret", editor.sentText)
        assertEquals(listOf("performEditorAction:$sendAction"), editor.calls)
    }

    @Test
    fun `dispatch delay is clamped into safe window`() {
        assertEquals(24L, ActionKeyCommitPolicy.sanitizeDelayMs(0L))
        assertEquals(24L, ActionKeyCommitPolicy.sanitizeDelayMs(10L))
        assertEquals(36L, ActionKeyCommitPolicy.sanitizeDelayMs(36L))
        assertEquals(48L, ActionKeyCommitPolicy.sanitizeDelayMs(200L))
        assertEquals(36L, ActionKeyCommitPolicy.ACTION_DISPATCH_DELAY_MS)
    }

    @Test fun pendingTextStripsSyllableApostrophesButKeepsEnglishWords() {
        // 展示/原文 a'b'c → 提交 abc；h'j'j'b → hjjb；纯英文原词不变
        assertEquals("abc", ActionKeyCommitPolicy.sanitizePendingText("a'b'c"))
        assertEquals("hjjb", ActionKeyCommitPolicy.sanitizePendingText("h'j'j'b"))
        assertEquals("shipping", ActionKeyCommitPolicy.sanitizePendingText("shipping"))
        assertEquals("dont", ActionKeyCommitPolicy.sanitizePendingText("don't"))
        assertEquals("abc", ActionKeyCommitPolicy.sanitizePendingText("a'b'c"))
        // plan 的 pendingText 已经是清洗后的文本，展示用 preedit 入参不受影响
        val planAbc = ActionKeyCommitPolicy.plan("a'b'c", composingNow = true, actionId = 4,
            actionNeedsText = true, hasSurroundingText = false)!!
        assertEquals("abc", planAbc.pendingText)
        val planH = ActionKeyCommitPolicy.plan("h'j'j'b", composingNow = true, actionId = 4,
            actionNeedsText = true, hasSurroundingText = false)!!
        assertEquals("hjjb", planH.pendingText)
        val planShip = ActionKeyCommitPolicy.plan("shipping", composingNow = true, actionId = 4,
            actionNeedsText = true, hasSurroundingText = false)!!
        assertEquals("shipping", planShip.pendingText)
        // resolvePreedit 仍返回显示原文（供门控/组字判断），清洗发生在 pendingText
        assertEquals("a'b'c", ActionKeyCommitPolicy.resolvePreedit("", "a'b'c"))
    }

    @Test fun executeCommitsCleanedTextForSendAndNewline() {
        // 发送：commitPending 收到 abc（无撇号）
        val sink = RecordingSink()
        val plan = ActionKeyCommitPolicy.plan("a'b'c", composingNow = true, actionId = 4,
            actionNeedsText = true, hasSurroundingText = false)!!
        ActionKeyCommitPolicy.execute(plan, sink)
        sink.runScheduled()
        assertEquals("abc", sink.committed)
        assertFalse(sink.events.any { it.contains("'") })
        assertTrue(sink.events.indexOf("commitPending:abc") < sink.events.indexOf("performEditorAction:4"))

        // 换行：同样提交 hjjb 后再补换行
        val sink2 = RecordingSink()
        val plan2 = ActionKeyCommitPolicy.plan("h'j'j'b", composingNow = true,
            actionId = ActionKeyCommitPolicy.ACTION_NEWLINE, actionNeedsText = false, hasSurroundingText = false)!!
        ActionKeyCommitPolicy.execute(plan2, sink2)
        assertEquals("hjjb", sink2.committed)
        assertEquals("hjjb\n", sink2.buffer.toString())
    }

    /** 记录提交文本/事件的轻量 Sink */
    private class RecordingSink : ActionKeyCommitPolicy.Sink {
        val events = ArrayList<String>()
        val buffer = StringBuilder()
        var committed: String? = null
        private var pendingBlock: (() -> Unit)? = null
        override fun beginPendingCommit() { events += "begin" }
        override fun commitPending(text: String) { committed = text; buffer.append(text); events += "commitPending:$text" }
        override fun finishComposing() { events += "finishComposing" }
        override fun commitNewline() { buffer.append("\n"); events += "commitNewline" }
        override fun performEditorAction(actionId: Int) { events += "performEditorAction:$actionId" }
        override fun finishPendingCommit() { events += "finish" }
        override fun resetEngine() { events += "resetEngine" }
        override fun schedule(delayMs: Long, block: () -> Unit) { events += "schedule:$delayMs"; pendingBlock = block }
        fun runScheduled() { pendingBlock?.invoke(); pendingBlock = null }
    }
}
