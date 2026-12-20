package com.milanime

/**
 * 敏感输入框判定（纯 Kotlin，JVM 单测可覆盖）。
 * 与 android.text.InputType / android.view.inputmethod.EditorInfo 的常量值保持一致：
 * 命中密码类 variation 或 IME_FLAG_NO_PERSONALIZED_LEARNING 时，禁用学习、联想、上下文与校对。
 */
object SensitiveInputPolicy {
    const val IME_FLAG_NO_PERSONALIZED_LEARNING = 0x01000000
    private const val TYPE_MASK_CLASS = 0x0000000f
    private const val TYPE_MASK_VARIATION = 0x00000ff0
    private const val TYPE_CLASS_TEXT = 1
    private const val TYPE_CLASS_NUMBER = 2
    private const val TYPE_TEXT_VARIATION_PASSWORD = 0x00000080
    private const val TYPE_TEXT_VARIATION_VISIBLE_PASSWORD = 0x00000090
    private const val TYPE_TEXT_VARIATION_WEB_PASSWORD = 0x000000e0
    private const val TYPE_NUMBER_VARIATION_PASSWORD = 0x00000010

    fun isSensitive(inputType: Int, imeOptions: Int): Boolean {
        if ((imeOptions and IME_FLAG_NO_PERSONALIZED_LEARNING) != 0) return true
        val cls = inputType and TYPE_MASK_CLASS
        val variation = inputType and TYPE_MASK_VARIATION
        if (cls == TYPE_CLASS_TEXT) {
            return variation == TYPE_TEXT_VARIATION_PASSWORD ||
                variation == TYPE_TEXT_VARIATION_WEB_PASSWORD ||
                variation == TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }
        if (cls == TYPE_CLASS_NUMBER) {
            return variation == TYPE_NUMBER_VARIATION_PASSWORD
        }
        return false
    }
}
