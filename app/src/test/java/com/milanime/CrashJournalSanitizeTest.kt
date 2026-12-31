package com.milanime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CrashJournalSanitizeTest {
    @Test fun sanitizedStackNeverContainsThrowableMessage() {
        val e = IllegalStateException("user typed secret-password-123")
        val text = CrashJournal.sanitizedStackTrace(e)
        assertTrue(text.contains("java.lang.IllegalStateException"))
        assertFalse(text.contains("secret-password-123"))
        assertFalse(text.contains("user typed"))
    }

    @Test fun legacySummaryRedactsExceptionMessageLines() {
        val raw = "time=2026-12-31 10:00:00\n" +
            "version=0.9.252\n" +
            "caught\n" +
            "java.lang.IllegalArgumentException: private text 13800138000\n" +
            "\tat com.milanime.Foo.bar(Foo.kt:12)\n"
        val out = CrashJournal.sanitizeSummaryText(raw)
        assertTrue(out.contains("exception=java.lang.IllegalArgumentException"))
        assertFalse(out.contains("13800138000"))
        assertFalse(out.contains("private text"))
        assertTrue(out.contains("Foo.kt:12"))
    }
}
