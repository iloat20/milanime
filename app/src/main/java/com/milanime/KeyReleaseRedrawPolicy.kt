package com.milanime

/**
 * 按键抬起后是否推迟“按下高亮/预览气泡消失”的重绘，与候选栏的异步更新合并到同一帧。
 *
 * 中文打字时字母（以及组字中的退格）按键会先即时重绘一帧去掉高亮/气泡，几十微秒后引擎线程
 * 返回快照，又在下一帧重绘候选栏——一次按键因此产生 3 帧（按下、抬起清高亮、候选更新）。
 * 把“清高亮”推迟到候选状态到达时一起 invalidate（最多延迟一帧兜底），一次按键只保留
 * 「按下反馈」和「抬起 + 候选更新」两帧，减少 RenderThread/GPU 提交次数与尾帧排队。
 */
internal object KeyReleaseRedrawPolicy {
    const val KEY_BACKSPACE = "backspace"

    /**
     * 仅单字母和退格可能触发异步快照后的候选栏更新，值得合并重绘；
     * 空格、标点、动作键、翻页键等同步完成的按键仍立即清掉按下反馈。
     */
    fun shouldCoalesceWithCandidateUpdate(keyValue: String?): Boolean {
        if (keyValue == null || keyValue.isEmpty()) return false
        if (keyValue == KEY_BACKSPACE) return true
        if (keyValue.length != 1) return false
        val c = keyValue[0]
        return c in 'a'..'z'
    }
}