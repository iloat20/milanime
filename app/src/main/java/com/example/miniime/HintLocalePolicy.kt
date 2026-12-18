package com.example.miniime

import android.text.InputType
import java.util.Locale

/**
 * EditorInfo.hintLocales 语言提示策略。
 *
 * 返回 true 表示应切到中文模式，false 表示英文模式，null 表示保持当前语言。
 * MiniIME 只内置中文（全拼）与英文两套输入链路，遇到其他语言提示不强行切换。
 */
internal object HintLocalePolicy {

    fun resolve(languageTags: List<String>?, inputType: Int, imeOptions: Int): Boolean? {
        // 1) 优先遵循应用显式给出的 hintLocales（按顺序取第一个中文或英文）
        languageTags?.forEach { raw ->
            val lang = raw.trim().lowercase(Locale.ROOT)
                .substringBefore('-')
                .substringBefore('_')
            when (lang) {
                "zh", "cmn", "yue" -> return true
                "en" -> return false
            }
        }

        // 2) 应用强制 ASCII：直接英文
        if ((imeOptions and android.view.inputmethod.EditorInfo.IME_FLAG_FORCE_ASCII) != 0) return false

        // 3) 未给 hintLocales 时，对明确的邮箱/URI 输入类型兜底英文
        val cls = inputType and InputType.TYPE_MASK_CLASS
        if (cls == InputType.TYPE_CLASS_TEXT) {
            val variation = inputType and InputType.TYPE_MASK_VARIATION
            if (variation == InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS ||
                variation == InputType.TYPE_TEXT_VARIATION_URI
            ) {
                return false
            }
        }
        return null
    }
}
