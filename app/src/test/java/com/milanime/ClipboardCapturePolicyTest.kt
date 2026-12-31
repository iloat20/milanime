package com.milanime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipboardCapturePolicyTest {
    @Test fun defaultOffAndHiddenOrSensitiveNeverCapture() {
        assertFalse(ClipboardCapturePolicy.shouldCapture(false, true, false, true))
        assertFalse(ClipboardCapturePolicy.shouldCapture(true, false, false, true))
        assertFalse(ClipboardCapturePolicy.shouldCapture(true, true, true, true))
        assertFalse(ClipboardCapturePolicy.shouldCapture(true, true, false, false))
        assertTrue(ClipboardCapturePolicy.shouldCapture(true, true, false, true))
    }

    @Test fun passwordNumberAndNoPersonalizedLearningAreSensitive() {
        val text = 0x1
        val number = 0x2
        assertTrue(ClipboardCapturePolicy.isInputTypeSensitive(text or 0x80, 0))
        assertTrue(ClipboardCapturePolicy.isInputTypeSensitive(number, 0))
        assertTrue(ClipboardCapturePolicy.isInputTypeSensitive(text, 0x01000000))
        assertFalse(ClipboardCapturePolicy.isInputTypeSensitive(text, 0))
    }

    @Test fun otpAndEmptyTextFiltered() {
        assertTrue(ClipboardCapturePolicy.isLikelyOtpOrSecret("123456"))
        assertTrue(ClipboardCapturePolicy.isLikelyOtpOrSecret("  1234 "))
        assertTrue(ClipboardCapturePolicy.isLikelyOtpOrSecret("12345678"))
        assertTrue(ClipboardCapturePolicy.isLikelyOtpOrSecret(""))
        assertFalse(ClipboardCapturePolicy.isLikelyOtpOrSecret("123"))
        assertFalse(ClipboardCapturePolicy.isLikelyOtpOrSecret("123456789"))
        assertFalse(ClipboardCapturePolicy.isLikelyOtpOrSecret("你好世界"))
        assertFalse(ClipboardCapturePolicy.isLikelyOtpOrSecret("order 123456"))
    }
}
