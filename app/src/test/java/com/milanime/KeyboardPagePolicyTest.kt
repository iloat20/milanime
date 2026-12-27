package com.milanime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyboardPagePolicyTest {
    @Test fun actionKeyOnlyVisibleOnLettersPage() {
        assertTrue(KeyboardPagePolicy.showsActionKey(KeyboardPagePolicy.PAGE_LETTERS))
        assertFalse(KeyboardPagePolicy.showsActionKey(KeyboardPagePolicy.PAGE_NUM))
        assertFalse(KeyboardPagePolicy.showsActionKey(KeyboardPagePolicy.PAGE_SYMBOL))
    }
}
