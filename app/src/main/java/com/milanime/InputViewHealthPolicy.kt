package com.milanime

/**
 * 输入视图首帧健康判定（纯 Kotlin 可测）。
 * 关键：尺寸正常 (w>0 && h>0) 且未占满整屏时，即使 isShown=false / windowVisibility 暂不可见（刚弹出、切换、动画中）
 * 也绝不判失败或切 SafeInputView；仅尺寸非法 (w<=0/h<=0) 或 tooTall 才兜底。
 */
object InputViewHealthPolicy {
    fun isTooTall(heightPx: Int, screenHeightPx: Int): Boolean =
        screenHeightPx > 0 && heightPx > screenHeightPx * 3 / 4

    fun shouldFallback(widthPx: Int, heightPx: Int, shown: Boolean, screenHeightPx: Int, windowVisible: Boolean): Boolean {
        if (widthPx <= 0 || heightPx <= 0) return true
        return isTooTall(heightPx, screenHeightPx)
    }

    /** 仅在尺寸已量出且窗口已可见时才允许记录/切换，避免过渡态误报。 */
    fun canRecordFailure(widthPx: Int, heightPx: Int, shown: Boolean, windowVisible: Boolean): Boolean =
        shown && windowVisible && widthPx > 0 && heightPx > 0
}
