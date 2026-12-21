package com.milanime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyPreviewPolicyTest {
    @Test fun lettersOnLetterPageShowPreview() {
        assertTrue(KeyPreviewPolicy.shouldShow(true, true, true, KeyboardUi.PAGE_LETTERS))
    }

    @Test fun numericKeypadNeverShowsPreview() {
        assertFalse(KeyPreviewPolicy.shouldShow(true, true, true, KeyboardUi.PAGE_NUM))
        assertFalse(KeyPreviewPolicy.shouldShow(true, true, false, KeyboardUi.PAGE_NUM))
        assertFalse(KeyPreviewPolicy.shouldShow(true, false, true, KeyboardUi.PAGE_NUM))
    }

    @Test fun emojiAndFunctionKeysAndDisabledFlagNeverShowPreview() {
        assertFalse(KeyPreviewPolicy.shouldShow(true, true, true, KeyboardUi.PAGE_EMOJI))
        assertFalse(KeyPreviewPolicy.shouldShow(true, false, true, KeyboardUi.PAGE_LETTERS))
        assertFalse(KeyPreviewPolicy.shouldShow(true, true, false, KeyboardUi.PAGE_LETTERS))
        assertFalse(KeyPreviewPolicy.shouldShow(false, true, true, KeyboardUi.PAGE_LETTERS))
    }
}