package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream

class DiagnosticsZipBuilderTest {
    @Test fun buildsReadableZipAndSanitizesNames() {
        val bytes = DiagnosticsZipBuilder.build(linkedMapOf(
            "../diagnostics.txt" to "版本=0.9.232\n",
            "summary" to "ok",
            "a/b" to "content",
        ))
        val seen = HashMap<String, String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                seen[e.name] = zip.readBytes().toString(Charsets.UTF_8)
            }
        }
        assertTrue(seen.containsKey("_diagnostics.txt"))
        assertEquals("版本=0.9.232\n", seen["_diagnostics.txt"])
        assertEquals("ok", seen["summary"])
        assertEquals("content", seen["a_b"])
    }

    @Test fun truncatesHugeEntry() {
        val big = "x".repeat(DiagnosticsZipBuilder.MAX_ENTRY_CHARS + 100)
        val bytes = DiagnosticsZipBuilder.build(mapOf("d" to big))
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            val text = zip.nextEntry!!.let { zip.readBytes().toString(Charsets.UTF_8) }
            assertTrue(text.length < big.length)
            assertTrue(text.endsWith("(truncated)"))
        }
    }
}
