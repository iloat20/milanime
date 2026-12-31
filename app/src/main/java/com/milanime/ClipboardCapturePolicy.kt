package com.milanime

/**
 * 剪贴板采集边界（纯 Kotlin，JVM 可测）：
 * - 默认关闭剪贴板历史，只有用户在设置页显式开启后才采集；
 * - 只在输入视图可见、非敏感输入框、且会话仍有效时采集；
 * - 纯 4~8 位数字（常见短信验证码/支付码）即使不在密码框也直接丢弃。
 */
object ClipboardCapturePolicy {
    fun isInputTypeSensitive(inputType: Int, imeOptions: Int): Boolean =
        SensitiveInputPolicy.isSensitive(inputType, imeOptions)

    fun shouldCapture(
        historyEnabled: Boolean,
        inputViewVisible: Boolean,
        sensitiveInput: Boolean,
        clipLoaded: Boolean,
    ): Boolean = historyEnabled && inputViewVisible && !sensitiveInput && clipLoaded

    /** 过滤常见一次性验证码（纯 4~8 位数字）和空文本；其他文本仍按长度上限由 ClipboardStore 判定。 */
    fun isLikelyOtpOrSecret(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return true
        if (t.length in 4..8 && t.all { it in '0'..'9' }) return true
        return false
    }
}
