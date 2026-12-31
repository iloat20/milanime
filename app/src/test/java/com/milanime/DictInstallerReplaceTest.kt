package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DictInstallerReplaceTest {
    @Test fun replaceAtomicallyReplacesExistingFile() {
        val dir = Files.createTempDirectory("milanime-replace").toFile()
        try {
            val src = File(dir, "new.bin").apply { writeText("new") }
            val dst = File(dir, "target.bin").apply { writeText("old") }
            assertTrue(DictInstaller.replaceAtomically(src, dst))
            assertEquals("new", dst.readText())
            assertFalse(src.exists())
            assertFalse(File(dir, "target.bin.bak").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun replaceAtomicallyFailsWithoutDeletingOldTargetWhenSourceMissing() {
        val dir = Files.createTempDirectory("milanime-replace-missing").toFile()
        try {
            val src = File(dir, "missing.bin")
            val dst = File(dir, "target.bin").apply { writeText("old") }
            assertFalse(DictInstaller.replaceAtomically(src, dst))
            assertEquals("旧目标不能被删除或破坏", "old", dst.readText())
        } finally {
            dir.deleteRecursively()
        }
    }
}
