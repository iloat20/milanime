package com.milanime

/**
 * 输入框类型行为策略（纯 Kotlin，JVM 单测覆盖；v0.9.280）。
 *
 * 密码 / 邮箱 / URI / IME_FLAG_FORCE_ASCII 输入框应走英文直输，不进入中文组字与候选；
 * 邮箱 / URI / 密码框关闭英文句首自动大写，避免邮箱首字母被改成大写。
 */
object EditorTypePolicy {
    const val IME_FLAG_FORCE_ASCII = 0x80000000.toInt()
    private const val TYPE_MASK_CLASS = 0x0000000f
    private const val TYPE_MASK_VARIATION = 0x00000ff0
    private const val TYPE_CLASS_TEXT = 1
    private const val TYPE_TEXT_VARIATION_URI = 0x00000010
    private const val TYPE_TEXT_VARIATION_EMAIL_ADDRESS = 0x00000020
    private const val TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS = 0x000000d0

    fun isEmailOrUriField(inputType: Int): Boolean {
        val cls = inputType and TYPE_MASK_CLASS
        if (cls != TYPE_CLASS_TEXT) return false
        val variation = inputType and TYPE_MASK_VARIATION
        return variation == TYPE_TEXT_VARIATION_EMAIL_ADDRESS ||
            variation == TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS ||
            variation == TYPE_TEXT_VARIATION_URI
    }

    /**
     * 是否强制英文直输。
     * 密码类始终强制（安全优先）；邮箱/URI/FORCE_ASCII 在应用没有显式给出中文 hintLocales 时强制，
     * 保持既有 HintLocalePolicy「显式语言提示优先」的契约。
     */
    fun forceAscii(inputType: Int, imeOptions: Int, explicitChineseHint: Boolean = false): Boolean {
        if (SensitiveInputPolicy.isPasswordField(inputType)) return true
        if (explicitChineseHint) return false
        return isEmailOrUriField(inputType) || ((imeOptions and IME_FLAG_FORCE_ASCII) != 0)
    }

    /** 英文句首自动大写只用于普通文本输入框；邮箱/URI/密码/数字类输入框关闭。 */
    fun allowAutoCapitalize(inputType: Int, imeOptions: Int): Boolean {
        val cls = inputType and TYPE_MASK_CLASS
        if (cls != TYPE_CLASS_TEXT) return false
        if (SensitiveInputPolicy.isPasswordField(inputType)) return false
        if (isEmailOrUriField(inputType)) return false
        return true
    }
}
