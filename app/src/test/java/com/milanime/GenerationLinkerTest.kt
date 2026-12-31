package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class GenerationLinkerTest {
    @Test fun linksImmutableGenerationCopiesAndIsIdempotent() {
        val root = Files.createTempDirectory("milanime-gen-link").toFile()
        try {
            val contentId = "dict-vtest"
            val srcDir = File(root, "dict").apply { mkdirs() }
            val genDir = GenerationLinker.generationDir(root, contentId).apply { mkdirs() }
            for (name in GenerationLinker.LINKABLE_FILES) {
                File(srcDir, name).writeText("asset-$name")
                File(genDir, name).writeText("asset-$name")
            }
            // 非白名单文件不得被改动
            val db = File(genDir, "msime-pinyin.db").apply { writeText("user-db-copy") }

            val first = GenerationLinker.linkImmutableCopies(root, contentId)
            assertEquals(GenerationLinker.LINKABLE_FILES.size, first)
            for (name in GenerationLinker.LINKABLE_FILES) {
                val source = File(srcDir, name)
                val target = File(genDir, name)
                assertEquals("asset-$name", target.readText())
                assertTrue("$name 应硬链接到源文件", GenerationLinker.sameFile(source, target))
            }
            assertTrue("主词库是可变代次副本，不应被替换", !GenerationLinker.sameFile(File(srcDir, "msime-pinyin.db"), db))

            val second = GenerationLinker.linkImmutableCopies(root, contentId)
            assertEquals("重复调用不得重复链接", 0, second)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun skipsWhenGenerationDirectoryIsMissing() {
        val root = Files.createTempDirectory("milanime-gen-missing").toFile()
        try {
            assertEquals(0, GenerationLinker.linkImmutableCopies(root, "dict-vmissing"))
        } finally {
            root.deleteRecursively()
        }
    }
}
