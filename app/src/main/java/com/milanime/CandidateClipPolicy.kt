package com.milanime

/**
 * 候选文字是否必须裁剪到槽位矩形。
 *
 * 槽位宽度已按当前候选集合的实测宽度分配，绝大多数情况下文字完整落在槽内，
 * 此时跳过 `save/clipRect/restore` 可以少一次裁剪状态切换，减轻每次按键的
 * RenderThread 录制与 GPU 批次打断；只有极端窄屏/超长候选确实溢槽时才兜底裁剪，
 * 仍保证不压到分隔竖线和右侧箭头。
 */
internal object CandidateClipPolicy {
    private const val EPSILON_PX = 0.5f

    fun shouldClip(textWidthPx: Float, slotWidthPx: Float): Boolean =
        textWidthPx.isFinite() && slotWidthPx.isFinite() &&
            textWidthPx > slotWidthPx + EPSILON_PX
}