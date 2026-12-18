package com.example.miniime

import android.text.InputType
import org.junit.Assert.assertEquals
import org.junit.Test

class HintLocalePolicyTest {

    @Test
    fun zhHintSwitchesToChinese() {
        assertEquals(true, HintLocalePolicy.resolve(listOf("zh-CN"), InputType.TYPE_CLASS_TEXT, 0))
        assertEquals(true, HintLocalePolicy.resolve(listOf("cmn-Hans-CN"), InputType.TYPE_CLASS_TEXT, 0))
    }

    @Test
    fun enHintSwitchesToEnglish() {
        assertEquals(false, HintLocalePolicy.resolve(listOf("en-US"), InputType.TYPE_CLASS_TEXT, 0))
    }

    @Test
    fun skipsUnsupportedLocalesAndUsesFirstSupported() {
        assertEquals(true, HintLocalePolicy.resolve(listOf("ja-JP", "zh-CN", "en-US"), InputType.TYPE_CLASS_TEXT, 0))
        assertEquals(null, HintLocalePolicy.resolve(listOf("ja-JP", "ko-KR"), InputType.TYPE_CLASS_TEXT, 0))
    }

    @Test
    fun emailAndUriFallbackToEnglishOnlyWithoutHint() {
        val email = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        val uri = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        assertEquals(false, HintLocalePolicy.resolve(null, email, 0))
        assertEquals(false, HintLocalePolicy.resolve(emptyList(), uri, 0))
        assertEquals(null, HintLocalePolicy.resolve(null, InputType.TYPE_CLASS_TEXT, 0))
    }

    @Test
    fun forceAsciiOverridesToEnglishButExplicitChineseHintWins() {
        val forceAscii = android.view.inputmethod.EditorInfo.IME_FLAG_FORCE_ASCII
        assertEquals(false, HintLocalePolicy.resolve(null, InputType.TYPE_CLASS_TEXT, forceAscii))
        assertEquals(true, HintLocalePolicy.resolve(listOf("zh-CN"), InputType.TYPE_CLASS_TEXT, forceAscii))
    }
}
