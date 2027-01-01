package com.milanime

/**
 * 敏感输入框判定（纯 Kotlin，JVM 单测可覆盖）。
 * 与 android.text.InputType / android.view.inputmethod.EditorInfo 的常量值保持一致：
 * 命中密码类 variation、任何纯数字输入框（常见短信验证码/金额/号码）或 IME_FLAG_NO_PERSONALIZED_LEARNING 时，
 * 禁用学习、联想、上下文、校对与剪贴板采集。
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

    /** 密码类输入框（含可见密码与网页密码）：v0.9.280 起同时用于强制英文直输。 */
    fun isPasswordField(inputType: Int): Boolean {
        val cls = inputType and TYPE_MASK_CLASS
        if (cls != TYPE_CLASS_TEXT) return false
        val variation = inputType and TYPE_MASK_VARIATION
        return variation == TYPE_TEXT_VARIATION_PASSWORD ||
            variation == TYPE_TEXT_VARIATION_WEB_PASSWORD ||
            variation == TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
    }

    fun isSensitive(inputType: Int, imeOptions: Int): Boolean {
        if ((imeOptions and IME_FLAG_NO_PERSONALIZED_LEARNING) != 0) return true
        if (isPasswordField(inputType)) return true
        val cls = inputType and TYPE_MASK_CLASS
        if (cls == TYPE_CLASS_NUMBER) {
            // 纯数字输入框（含无 password variation 的短信验证码框）一律按敏感处理，宁可少采集也不落盘凭据。
            return true
        }
        return false
    }
}
