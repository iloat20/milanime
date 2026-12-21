package com.milanime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyReleaseRedrawPolicyTest {
    @Test fun lettersCoalesceWithCandidateUpdate() {
        assertTrue(KeyReleaseRedrawPolicy.shouldCoalesceWithCandidateUpdate("a"))
        assertTrue(KeyReleaseRedrawPolicy.shouldCoalesceWithCandidateUpdate("z"))
    }

    @Test fun backspaceCoalescesBecauseComposingDeletionIsAsync() {
        assertTrue(KeyReleaseRedrawPolicy.shouldCoalesceWithCandidateUpdate("backspace"))
    }

    @Test fun synchronousKeysClearImmediately() {
        assertFalse(KeyReleaseRedrawPolicy.shouldCoalesceWithCandidateUpdate(" "))
        assertFalse(KeyReleaseRedrawPolicy.shouldCoalesceWithCandidateUpdate(","))
        assertFalse(KeyReleaseRedrawPolicy.shouldCoalesceWithCandidateUpdate("1"))
        assertFalse(KeyReleaseRedrawPolicy.shouldCoalesceWithCandidateUpdate("action"))
        assertFalse(KeyReleaseRedrawPolicy.shouldCoalesceWithCandidateUpdate("A"))
        assertFalse(KeyReleaseRedrawPolicy.shouldCoalesceWithCandidateUpdate(""))
        assertFalse(KeyReleaseRedrawPolicy.shouldCoalesceWithCandidateUpdate(null))
    }
}