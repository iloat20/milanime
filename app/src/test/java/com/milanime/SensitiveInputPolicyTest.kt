package com.milanime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 隐私契约：密码框、纯数字框、IME_FLAG_NO_PERSONALIZED_LEARNING 输入框绝不学习/联想/上报上下文/采集剪贴板。 */
class SensitiveInputPolicyTest {
    private val textPlain = 0x00000001
    private val textPassword = textPlain or 0x80
    private val textVisiblePassword = textPlain or 0x90
    private val textWebPassword = textPlain or 0xe0
    private val numberPlain = 0x00000002
    private val numberPassword = numberPlain or 0x10

    @Test fun passwordVariationsAreSensitive() {
        assertTrue(SensitiveInputPolicy.isSensitive(textPassword, 0))
        assertTrue(SensitiveInputPolicy.isSensitive(textVisiblePassword, 0))
        assertTrue(SensitiveInputPolicy.isSensitive(textWebPassword, 0))
        assertTrue(SensitiveInputPolicy.isSensitive(numberPassword, 0))
        assertFalse(SensitiveInputPolicy.isSensitive(textPlain, 0))
        // 纯数字输入框（常见短信验证码框无 password variation）也按敏感处理，避免 OTP 被学习/采集。
        assertTrue(SensitiveInputPolicy.isSensitive(numberPlain, 0))
    }

    @Test fun noPersonalizedLearningFlagIsSensitiveEvenForPlainText() {
        assertTrue(SensitiveInputPolicy.isSensitive(textPlain, 0x01000000))
        assertTrue(SensitiveInputPolicy.isSensitive(numberPlain, 0x01000000))
        assertTrue(SensitiveInputPolicy.isSensitive(textPassword, 0x01000000))
        assertFalse(SensitiveInputPolicy.isSensitive(textPlain, 0x00000004))
    }
}
