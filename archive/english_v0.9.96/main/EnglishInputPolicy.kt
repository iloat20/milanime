package com.milaniem

import android.text.InputType
import android.view.inputmethod.EditorInfo

/**
 * 英文候选/纠错/自动大写的输入类型保护（纯 Kotlin，可 JVM 自测）。
 * 邮箱、URI、密码、数字、电话、无建议/代码、敏感输入一律关闭整词改写与自动大写。
 */
object EnglishInputPolicy {
    data class Policy(
        val allowCandidates: Boolean,
        val allowCorrection: Boolean,
        val allowAutoCaps: Boolean,
    )

    private val DISABLED_VARIATIONS = setOf(
        InputType.TYPE_TEXT_VARIATION_URI,
        InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
        InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS,
        InputType.TYPE_TEXT_VARIATION_PASSWORD,
        InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
        InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
    )

    fun forInputType(inputType: Int, imeOptions: Int = 0): Policy {
        if (inputType == 0) return Policy(true, true, true)
        val cls = inputType and InputType.TYPE_MASK_CLASS
        if (cls != InputType.TYPE_CLASS_TEXT) return Policy(false, false, false)
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        val noSuggestions = inputType and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS != 0
        val noLearning = imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0
        if (variation in DISABLED_VARIATIONS || noSuggestions || noLearning) {
            return Policy(false, false, false)
        }
        return Policy(true, true, true)
    }

    /** 当前词必须是纯 ASCII 字母（不含 @ . / : _、数字、空白或其它符号）才允许候选/整词替换。 */
    fun isCandidateToken(raw: String): Boolean {
        if (raw.isEmpty() || raw.length > 24) return false
        for (ch in raw) if (ch !in 'a'..'z' && ch !in 'A'..'Z') return false
        return true
    }

    fun sentenceStartsNew(prevChar: Char?): Boolean =
        prevChar == null || prevChar == '\n' || prevChar in ".!?。！？"

    /**
     * 把候选词转换为最终上屏大小写：
     * 句首/用户 Shift 首字母大写；独立代词 i -> I；其余保持候选原样。
     */
    fun caseWord(rawToken: String, candidate: String, sentenceStart: Boolean, allowAutoCaps: Boolean): String {
        if (candidate.isEmpty()) return candidate
        val typedUpper = rawToken.firstOrNull()?.isUpperCase() == true
        if (allowAutoCaps && (typedUpper || sentenceStart)) {
            return candidate.replaceFirstChar { it.uppercaseChar() }
        }
        if (allowAutoCaps && (candidate.equals("i", ignoreCase = true) && rawToken.equals("i", ignoreCase = true))) {
            return "I"
        }
        return candidate
    }

    /** 整词替换前置校验：无选区、光标前恰好是当前 token、且为纯字母（不会误删前文/残留前后缀）。 */
    fun canReplace(token: String, beforeCursor: String?, hasSelection: Boolean): Boolean =
        !hasSelection && isCandidateToken(token) && beforeCursor == token

    /** 纯函数边界兜底：英文 token 含受保护字符时返回 null（保留原文不改写）。 */
    fun replacementFor(rawToken: String, candidate: String, sentenceStart: Boolean, allowAutoCaps: Boolean): String? {
        if (!isCandidateToken(rawToken)) return null
        if (!isCandidateToken(candidate)) return null
        return caseWord(rawToken, candidate, sentenceStart, allowAutoCaps)
    }
}
