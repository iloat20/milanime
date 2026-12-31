package com.milanime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** v0.9.261 拆分契约：上屏/退格/上下文/本地记忆/成对标点收敛到 ImeTextController，纯裁剪逻辑在 TextContextOps。 */
class ImeTextDelegationSourceTest {
    private val ime = File("src/main/java/com/milanime/ImeService.kt").readText()
    private val text = File("src/main/java/com/milanime/ImeTextController.kt").readText()
    private val ops = File("src/main/java/com/milanime/TextContextOps.kt").readText()

    @Test fun imeServiceNoLongerOwnsTextEditingState() {
        assertFalse(ime.contains("private val contextHistory = StringBuilder()"))
        assertFalse(ime.contains("private val localPredictorLazy = lazy"))
        assertFalse(ime.contains("private val typedHistoryLazy = lazy"))
        assertFalse(ime.contains("private fun quickDeleteBeforeCursor() {"))
        assertTrue(ime.contains("private val textController: ImeTextController by lazy"))
        assertTrue(ime.contains("private val contextHistory: StringBuilder get() = textController.contextHistory"))
        assertTrue(ime.contains("private var lastCommittedToken: String"))
        assertTrue(ime.contains("private val localPredictor: LocalPredictor get() = textController.localPredictor"))
        assertTrue(ime.contains("private fun commitText(text: String, fromScheme: Boolean = false) ="))
    }

    @Test fun controllerOwnsCommitDeleteAndContext() {
        assertTrue(text.contains("fun commitText(text: String, fromScheme: Boolean = false)"))
        assertTrue(text.contains("fun deleteBackward()"))
        assertTrue(text.contains("fun quickDeleteBeforeCursor()"))
        assertTrue(text.contains("fun appendPairedClosing(closing: String, session: Long)"))
        assertTrue(text.contains("fun stepOverPairedClosing(closing: String): Boolean"))
        assertTrue(text.contains("fun replaceBeforeForScheme("))
        assertTrue(text.contains("fun readTextBeforeCursor(maxChars: Int): CharSequence?"))
        assertTrue(text.contains("fun readTextAfterCursor(maxChars: Int): CharSequence?"))
        assertTrue(text.contains("host.schemeExternalCommit()"))
        assertTrue(text.contains("NativeBridge.noteBackspace()"))
        assertTrue(text.contains("NativeBridge.setRescoringContext(ctx)"))
        assertTrue(text.contains("TextContextOps.trimToLastLimit(contextHistory)"))
    }

    @Test fun pureContextOpsCovered() {
        assertTrue(ops.contains("const val CONTEXT_LIMIT = 64"))
        assertTrue(ops.contains("fun trimToLastLimit(sb: StringBuilder)"))
        assertTrue(ops.contains("fun deleteLastCodePoint(sb: StringBuilder): Int"))
        assertTrue(ops.contains("fun trailingHanToken(sb: CharSequence): String"))
        assertTrue(ops.contains("Character.isLowSurrogate(sb[sb.length - n])"))
    }
}
