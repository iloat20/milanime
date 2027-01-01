package com.milanime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v0.9.280：密码/邮箱/URI 等输入框类型强制英文直输与自动大写策略。 */
class EditorTypePolicyTest {
    private val text = 0x00000001
    private val number = 0x00000002
    private val uri = text or 0x10
    private val email = text or 0x20
    private val password = text or 0x80
    private val visiblePassword = text or 0x90
    private val webEmail = text or 0xd0
    private val webPassword = text or 0xe0
    private val forceAsciiFlag = 0x80000000.toInt()

    @Test fun passwordEmailUriAndForceAsciiLockEnglish() {
        assertTrue(EditorTypePolicy.forceAscii(password, 0))
        assertTrue(EditorTypePolicy.forceAscii(visiblePassword, 0))
        assertTrue(EditorTypePolicy.forceAscii(webPassword, 0))
        assertTrue(EditorTypePolicy.forceAscii(email, 0))
        assertTrue(EditorTypePolicy.forceAscii(webEmail, 0))
        assertTrue(EditorTypePolicy.forceAscii(uri, 0))
        assertTrue(EditorTypePolicy.forceAscii(text, forceAsciiFlag))
    }

    @Test fun plainTextAndPlainNumberAreNotForcedEnglish() {
        assertFalse(EditorTypePolicy.forceAscii(text, 0))
        assertFalse(EditorTypePolicy.forceAscii(number, 0))
        assertFalse(EditorTypePolicy.forceAscii(text, 0x01000000))
    }

    @Test fun explicitChineseHintWinsExceptPassword() {
        // 保持既有 HintLocalePolicy 契约：应用显式中文提示优先于邮箱/URI/FORCE_ASCII 的英文兜底
        assertFalse(EditorTypePolicy.forceAscii(email, 0, explicitChineseHint = true))
        assertFalse(EditorTypePolicy.forceAscii(uri, 0, explicitChineseHint = true))
        assertFalse(EditorTypePolicy.forceAscii(text, forceAsciiFlag, explicitChineseHint = true))
        // 密码类安全优先，即使 hint 声称中文也必须英文直输
        assertTrue(EditorTypePolicy.forceAscii(password, 0, explicitChineseHint = true))
        assertTrue(EditorTypePolicy.forceAscii(webPassword, 0, explicitChineseHint = true))
    }

    @Test fun autoCapsDisabledForEmailUriPasswordAndNumber() {
        assertTrue(EditorTypePolicy.allowAutoCapitalize(text, 0))
        assertFalse(EditorTypePolicy.allowAutoCapitalize(email, 0))
        assertFalse(EditorTypePolicy.allowAutoCapitalize(webEmail, 0))
        assertFalse(EditorTypePolicy.allowAutoCapitalize(uri, 0))
        assertFalse(EditorTypePolicy.allowAutoCapitalize(password, 0))
        assertFalse(EditorTypePolicy.allowAutoCapitalize(visiblePassword, 0))
        assertFalse(EditorTypePolicy.allowAutoCapitalize(webPassword, 0))
        assertFalse(EditorTypePolicy.allowAutoCapitalize(number, 0))
    }
}
